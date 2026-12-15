"""
GET 执行器（FastAPI，默认 :8690）。后端通过 X-Internal-Token 调用；接口约定见 docs/dev-contracts.md。

两类 Agent 的入口是分开的：
- /run            问数主 Agent（SSE 事件流）
- /memory/*       记忆 Agent（反思 / 合并 / RSI 提案）
"""
from __future__ import annotations

import asyncio
import json
import logging
import time
from contextlib import asynccontextmanager
from typing import Any

from fastapi import Depends, FastAPI, Header, HTTPException, Request
from fastapi.responses import StreamingResponse

from . import channels, cli_tools, config, convert, embedding, harness, knowledge, llm, mcp_client, metric_mv, metric_ops, query_edit, snapshot
from .agents import judge as judge_agent
from .agents import memory_agent, misc
from .agents.main_agent import Run
from .channels.feishu import ChannelManager

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
log = logging.getLogger("get.executor")

manager: ChannelManager | None = None
cancels: dict[int, asyncio.Event] = {}


def _warmup():
    """启动后在后台加载向量模型并连上 Milvus，第一次问数就不用等"""
    try:
        embedding.embed_query("预热")
        knowledge.client()
        log.info("embedding model and milvus are ready: %s", knowledge.status())
    except Exception as e:
        log.warning("warmup failed: %s", e)


@asynccontextmanager
async def lifespan(app: FastAPI):
    global manager
    manager = ChannelManager()
    asyncio.get_running_loop().run_in_executor(None, _warmup)
    yield
    manager.stop_all()
    await mcp_client.close_all()


app = FastAPI(title="GET Executor", lifespan=lifespan)


def auth(x_internal_token: str | None = Header(default=None)):
    if x_internal_token != config.INTERNAL_TOKEN:
        raise HTTPException(status_code=403, detail="invalid internal token")


def fail(status: int, message: str):
    raise HTTPException(status_code=status, detail=message)


@app.get("/health")
async def health():
    return {"ok": True, "embedding": embedding.info(), "milvus": {"uri": config.MILVUS_URI}, "running": len(cancels)}


@app.get("/health/deep", dependencies=[Depends(auth)])
async def health_deep():
    return {"ok": True, "embedding": embedding.info(), "milvus": await asyncio.to_thread(knowledge.status)}


# ------------------------------------------------------------------ 问数主 Agent

@app.post("/run", dependencies=[Depends(auth)])
async def run(request: Request):
    payload: dict[str, Any] = await request.json()
    run_id = int(payload.get("run_id") or 0)
    cancel = asyncio.Event()
    cancels[run_id] = cancel
    queue: asyncio.Queue = asyncio.Queue()

    async def emit(ev: dict):
        await queue.put(ev)

    async def worker():
        r = None
        status, err = "failed", None
        limit = float(payload.get("timeout_seconds") or 600)
        timed_out = False

        async def watchdog():
            nonlocal timed_out
            await asyncio.sleep(limit)
            timed_out = True
            cancel.set()

        dog = asyncio.create_task(watchdog())
        t0 = time.time()
        try:
            r = Run(payload, emit, cancel)
            status, err = await r.execute()
        except Exception as e:  # 兜底，保证 done 事件一定发出
            log.exception("run crashed")
            status, err = "failed", f"{type(e).__name__}: {e}"
        finally:
            dog.cancel()
        if timed_out:
            status, err = "failed", f"执行超时（{int(limit)} 秒）"
        await queue.put({"type": "done", "status": status, "final_text": r.final_text if r else "", "error": err,
                         "duration_ms": int((time.time() - t0) * 1000)})
        await queue.put(None)

    task = asyncio.create_task(worker())

    async def stream():
        try:
            while True:
                try:
                    ev = await asyncio.wait_for(queue.get(), timeout=15)
                except asyncio.TimeoutError:
                    yield ": ping\n\n"
                    continue
                if ev is None:
                    break
                yield "data: " + json.dumps(ev, ensure_ascii=False, default=str) + "\n\n"
        finally:
            cancels.pop(run_id, None)
            if not task.done():
                cancel.set()  # 后端断开连接：停止执行

    return StreamingResponse(stream(), media_type="text/event-stream", headers={"Cache-Control": "no-cache"})


@app.post("/runs/{run_id}/cancel", dependencies=[Depends(auth)])
async def cancel_run(run_id: int):
    ev = cancels.get(run_id)
    if ev:
        ev.set()
    return {"ok": ev is not None}


# ------------------------------------------------------------------ 模型直接调用

@app.post("/llm/complete", dependencies=[Depends(auth)])
async def llm_complete(body: dict):
    spec = body.get("model") or {}
    spec.setdefault("ref", f"{spec.get('provider', '')}/{spec.get('model', '')}")
    messages = body.get("messages") or [{"role": "user", "content": body.get("prompt") or ""}]
    try:
        r = await llm.complete_once(spec, body.get("system") or "", messages, max_tokens=int(body.get("max_tokens") or 2048),
                                    effort=body.get("effort") or "low", timeout=min(float(body.get("timeout") or 120), 600))
    except llm.LLMError as e:
        fail(502, str(e))
    return {"text": r.text, "usage": {"input_tokens": r.input_tokens, "output_tokens": r.output_tokens, "cache_read": r.cache_read,
                                      "cache_write": r.cache_write, "model_calls": 1}, "duration_ms": r.duration_ms}


# ------------------------------------------------------------------ MCP / 数据源

def _probe_sql(spec: dict) -> str:
    # JDBC 数据源由后端按数据库给探测语句（Oracle、达梦要 FROM DUAL，Db2 要 FROM SYSIBM.SYSDUMMY1）
    return spec.get("probe_sql") or "SELECT 1 AS ok"


@app.post("/mcp/test", dependencies=[Depends(auth)])
async def mcp_test(body: dict):
    spec = body.get("server") or {}
    t0 = time.time()
    out: dict[str, Any] = {"ok": False, "server_info": {}, "tools": [], "probe": {"ok": None}, "error": None}
    try:
        info, tools = await mcp_client.list_tools(spec)
        out.update({"ok": True, "server_info": info, "tools": tools})
        if mcp_client.tool_map(spec).get("query"):
            try:
                r = await mcp_client.query(spec, _probe_sql(spec), 5, timeout=30)
                out["probe"] = {"ok": True, "rows": r["rows"][:3], "sql": _probe_sql(spec)}
            except Exception as e:
                out["probe"] = {"ok": False, "error": str(e)[:600], "sql": _probe_sql(spec)}
        else:
            out["probe"] = {"ok": None, "error": "没有配置查询工具（toolMap.query），只验证了连接与工具清单"}
    except Exception as e:
        out["error"] = str(e)[:800]
    out["duration_ms"] = int((time.time() - t0) * 1000)
    return out


@app.post("/mcp/call", dependencies=[Depends(auth)])
async def mcp_call(body: dict):
    t0 = time.time()
    try:
        ok, text = await mcp_client.call_tool(body.get("server") or {}, body.get("tool") or "", body.get("args") or {})
    except Exception as e:
        ok, text = False, f"{type(e).__name__}: {e}"
    data = None
    try:
        data = json.loads(text)
    except Exception:
        pass
    return {"ok": ok, "result": text[:200000], "data": data if isinstance(data, (dict, list)) and len(text) < 200000 else None,
            "duration_ms": int((time.time() - t0) * 1000)}


@app.post("/datasource/tables", dependencies=[Depends(auth)])
async def ds_tables(body: dict):
    try:
        return {"tables": await mcp_client.list_tables(body.get("server") or {}, body.get("database") or None)}
    except Exception as e:
        fail(502, f"读取表清单失败：{e}")


@app.post("/datasource/describe", dependencies=[Depends(auth)])
async def ds_describe(body: dict):
    try:
        return await mcp_client.describe(body.get("server") or {}, body.get("database") or None, body.get("table") or "")
    except Exception as e:
        fail(502, f"读取表结构失败：{e}")


async def _table_meta(spec: dict, tables: list[str]) -> dict:
    return await mcp_client.table_meta(spec, tables)


@app.post("/datasource/query", dependencies=[Depends(auth)])
async def ds_query(body: dict):
    """经 Harness 校验 / 改写后的只读查询（指标试跑、收藏刷新等都走这里，与问数链路同一套约束）"""
    spec, sql = body.get("server") or {}, (body.get("sql") or "").strip()
    max_rows = max(1, min(int(body.get("max_rows") or 200), 5000))
    t0 = time.time()
    rules = harness.build_rules(body.get("harness"), body.get("user"))
    out: dict[str, Any] = {"ok": False, "columns": [], "rows": [], "row_count": 0, "truncated": False, "final_sql": sql,
                           "applied": [], "violations": [], "masked": [], "error": None}
    try:
        # 口径 SQL 里的 {time_filter} 占位符：没有时间条件时代入恒真条件，交给 Harness 再注入时间过滤
        sql = sql.replace("{time_filter}", "1 = 1")
        first = harness.guard_sql(sql, spec.get("ds_type"), rules, default_db=spec.get("database") or "", limit=None)
        meta = await _table_meta(spec, first.tables) if first.tables else {}
        g = harness.guard_sql(sql, spec.get("ds_type"), rules, table_meta=meta, time_range=body.get("time_range"),
                              default_db=spec.get("database") or "", limit=min(max_rows, rules.preview_rows if max_rows <= 200 else max_rows))
        out.update({"final_sql": g.sql, "applied": g.applied, "violations": g.violations})
        if not g.ok:
            out["error"] = "没有通过数据过滤 Harness 的校验：" + "；".join(g.violations)
        else:
            r = await mcp_client.query(spec, g.sql, max_rows)
            rows, masked = harness.mask_rows(r["columns"], r["rows"], rules, g.tables, g.mask_columns)
            out.update({"ok": True, "columns": r["columns"], "rows": rows, "row_count": r["row_count"], "truncated": r["truncated"], "masked": masked})
    except Exception as e:
        out["error"] = str(e)[:1200]
    out["duration_ms"] = int((time.time() - t0) * 1000)
    return out


@app.post("/snapshot/refresh", dependencies=[Depends(auth)])
async def snapshot_refresh(body: dict):
    """收藏快照重新取数：重跑保存的 SQL（经过 Harness），重建图表 / 表格 / 关键数字；shift_days 可把时间范围整体平移"""
    try:
        return await snapshot.refresh(body)
    except Exception as e:
        log.exception("snapshot refresh failed")
        return {"ok": False, "error": f"{type(e).__name__}: {str(e)[:800]}"}


@app.post("/query/edit/parse", dependencies=[Depends(auth)])
async def query_edit_parse(body: dict):
    """问数结果二次编辑：把原始 SQL 拆成分组 / 计算 / 过滤 / 计算字段筛选 / 排序 / TopN / 时间范围（见 query_edit.py）"""
    try:
        return await query_edit.parse(body)
    except Exception as e:
        log.exception("query edit parse failed")
        return {"editable": False, "reason": f"{type(e).__name__}: {str(e)[:300]}"}


@app.post("/query/edit/run", dependencies=[Depends(auth)])
async def query_edit_run(body: dict):
    """按改过的查询条件重新生成 SQL，经 Harness 校验后执行，重建图表 / 表格（不经过大模型）"""
    try:
        return await query_edit.run(body)
    except Exception as e:
        log.exception("query edit run failed")
        return {"ok": False, "error": f"{type(e).__name__}: {str(e)[:500]}"}


@app.post("/query/edit/values", dependencies=[Depends(auth)])
async def query_edit_values(body: dict):
    """过滤条件取值的候选（按出现次数排序的前 50 个，同样经过 Harness）"""
    try:
        return await query_edit.values(body)
    except Exception as e:
        log.exception("query edit values failed")
        return {"values": [], "error": f"{type(e).__name__}: {str(e)[:300]}"}


@app.post("/harness/check", dependencies=[Depends(auth)])
async def harness_check(body: dict):
    """SQL 预检：不执行，只返回校验结论与改写后的 SQL"""
    spec = body.get("server") or {}
    ds_type = body.get("ds_type") or spec.get("ds_type")
    rules = harness.build_rules(body.get("harness"), body.get("user"))
    sql = (body.get("sql") or "").replace("{time_filter}", "1 = 1")
    first = harness.guard_sql(sql, ds_type, rules, default_db=spec.get("database") or "", limit=None)
    meta = {}
    if spec and first.tables:
        try:
            meta = await _table_meta(spec, first.tables)
        except Exception:
            meta = {}
    g = harness.guard_sql(sql, ds_type, rules, table_meta=meta, time_range=body.get("time_range"),
                          default_db=spec.get("database") or "", limit=rules.preview_rows)
    return {**g.dict(), "rules": rules.summary}


# ------------------------------------------------------------------ 向量库

@app.post("/embed/index", dependencies=[Depends(auth)])
async def embed_index(body: dict):
    try:
        return await asyncio.to_thread(
            knowledge.index, body.get("space_id") or "", body.get("kind") or "memory", str(body.get("store_id") or ""),
            body.get("owner") or "system", str(body.get("ref_id") or ""), body.get("title") or "", body.get("path") or "",
            body.get("text") or "", body.get("status") or "active", body.get("meta") or {}, body.get("store_dir"), body.get("old_path"))
    except Exception as e:
        log.exception("index failed")
        fail(502, f"向量化失败：{e}")


@app.post("/embed/delete", dependencies=[Depends(auth)])
async def embed_delete(body: dict):
    try:
        if body.get("store_dir") and body.get("path"):
            # 记忆条目删掉了：关键词索引里它那一项也去掉
            try:
                await asyncio.to_thread(knowledge.update_keyword_index, str(body["store_dir"]), str(body["path"]), None)
            except Exception:
                pass
        return await asyncio.to_thread(knowledge.delete, body.get("kind") or "memory",
                                       str(body["store_id"]) if body.get("store_id") not in (None, "") else None,
                                       str(body["ref_id"]) if body.get("ref_id") not in (None, "") else None)
    except Exception as e:
        fail(502, f"删除向量失败：{e}")


@app.post("/embed/search", dependencies=[Depends(auth)])
async def embed_search(body: dict):
    try:
        res = await asyncio.to_thread(knowledge.search, body.get("space_id") or "", body.get("query") or "", body.get("kinds") or None,
                                      body.get("store_ids") or None, body.get("statuses") or None, int(body.get("top_k") or 8))
    except Exception as e:
        fail(502, f"向量检索失败：{e}")
    return {"model": config.EMBEDDING_MODEL, "dim": config.EMBEDDING_DIM, "provider": config.EMBEDDING_PROVIDER, "results": res}


@app.post("/docs/convert", dependencies=[Depends(auth)])
async def docs_convert(body: dict):
    try:
        return {"text": await asyncio.to_thread(convert.to_markdown, body["file_path"])}
    except Exception as e:
        fail(400, f"转换失败：{e}")


# ------------------------------------------------------------------ 指标登记 / 总结 / 评测

async def _guarded(coro, what: str):
    try:
        return await coro
    except llm.LLMError as e:
        fail(502, f"{what}失败：{e}")
    except Exception as e:
        log.exception("%s failed", what)
        fail(502, f"{what}失败：{type(e).__name__}: {e}")


@app.post("/metrics/extract", dependencies=[Depends(auth)])
async def metrics_extract(body: dict):
    return await _guarded(misc.extract_metrics(body), "AI 读取 SQL 登记指标")


@app.post("/metrics/auto-parse", dependencies=[Depends(auth)])
async def metrics_auto_parse(body: dict):
    """按提问频次自动解析指标：口径指纹归并 + 阈值判定 + 同口径识别 + 相似指标区分命名（见 metric_ops.py）"""
    return await _guarded(metric_ops.auto_parse(body), "指标自动解析")


@app.post("/metrics/series", dependencies=[Depends(auth)])
async def metrics_series(body: dict):
    """阈值定时任务按天取数：口径 SQL 改写成按天（再按一个维度）汇总，经 Harness 校验后执行"""
    return await metric_ops.series(body)


@app.post("/metrics/breakdown", dependencies=[Depends(auth)])
async def metrics_breakdown(body: dict):
    """报表里的指标图表取数：同一份数据的几个指标按维度汇总后合并（口径 SQL 改写，经 Harness 校验后执行）"""
    return await metric_ops.breakdown(body)


# ------------------------------------------------------------------ 指标物化加速（见 metric_mv.py）

async def _mv(coro, what: str):
    try:
        return await coro
    except mcp_client.DataSourceError as e:
        fail(502, f"{what}失败：{e}")
    except Exception as e:
        log.exception("%s failed", what)
        fail(502, f"{what}失败：{type(e).__name__}: {e}")


@app.post("/metrics/mv/plan", dependencies=[Depends(auth)])
async def metrics_mv_plan(body: dict):
    """分析口径、挑维度、生成建视图语句（不执行）；非 OLAP 或口径不支持时 supported=false 并说明原因"""
    return await _mv(metric_mv.plan(body), "生成物化视图方案")


@app.post("/metrics/mv/create", dependencies=[Depends(auth)])
async def metrics_mv_create(body: dict):
    return await _mv(metric_mv.create(body), "创建物化视图")


@app.post("/metrics/mv/drop", dependencies=[Depends(auth)])
async def metrics_mv_drop(body: dict):
    return await _mv(metric_mv.drop(body), "删除物化视图")


@app.post("/metrics/mv/refresh", dependencies=[Depends(auth)])
async def metrics_mv_refresh(body: dict):
    return await _mv(metric_mv.refresh(body), "刷新物化视图")


@app.post("/metrics/mv/status", dependencies=[Depends(auth)])
async def metrics_mv_status(body: dict):
    return await _mv(metric_mv.status(body), "查询物化视图状态")


@app.post("/metrics/mv/verify", dependencies=[Depends(auth)])
async def metrics_mv_verify(body: dict):
    """EXPLAIN 看改写是否命中 + 开 / 关改写对比耗时和结果"""
    return await _mv(metric_mv.verify(body), "验证物化加速")


@app.post("/charts/render", dependencies=[Depends(auth)])
async def charts_render(body: dict):
    """把图表描述画成 PNG（推送到钉钉 / 企业微信时用），返回 base64"""
    import base64

    from .channels import cards
    try:
        png = await asyncio.to_thread(cards.render_png, body.get("chart") or body)
    except Exception as e:
        fail(400, f"图表渲染失败：{type(e).__name__}: {e}")
    return {"png_base64": base64.b64encode(png).decode("ascii"), "bytes": len(png)}


@app.post("/summary", dependencies=[Depends(auth)])
async def summary(body: dict):
    return await _guarded(misc.summarize(body), "生成总结")


@app.post("/eval/judge", dependencies=[Depends(auth)])
async def eval_judge(body: dict):
    return await _guarded(judge_agent.judge(body), "评测")


# ------------------------------------------------------------------ 记忆 Agent（与 /run 分开的另一条链路）

@app.post("/memory/reflect", dependencies=[Depends(auth)])
async def memory_reflect(body: dict):
    return await _guarded(memory_agent.reflect(body), "记忆反思")


@app.post("/memory/merge", dependencies=[Depends(auth)])
async def memory_merge(body: dict):
    return await _guarded(memory_agent.merge(body), "记忆合并")


@app.post("/memory/propose", dependencies=[Depends(auth)])
async def memory_propose(body: dict):
    return await _guarded(memory_agent.propose(body), "RSI 记忆提案")


# ------------------------------------------------------------------ CLI 工具

@app.get("/cli/presets", dependencies=[Depends(auth)])
async def cli_presets():
    return await cli_tools.presets()


@app.post("/cli/test", dependencies=[Depends(auth)])
async def cli_test(body: dict):
    return await cli_tools.test(body.get("tool") or {})


@app.post("/cli/run", dependencies=[Depends(auth)])
async def cli_run(body: dict):
    """按策略执行一条命令：超过允许的风险级别、或不在清单里的命令会被拦下（blocked=true），不会执行"""
    return await cli_tools.run(body.get("tool") or {}, body.get("args") or [], bool(body.get("confirm")))


@app.post("/cli/help", dependencies=[Depends(auth)])
async def cli_help(body: dict):
    return await cli_tools.help_text(body.get("tool") or {}, body.get("args") or [])


@app.post("/cli/forget", dependencies=[Depends(auth)])
async def cli_forget(body: dict):
    await cli_tools.forget(body.get("tool") or {})
    return {"ok": True}


# ------------------------------------------------------------------ 消息通道

@app.get("/channels/types", dependencies=[Depends(auth)])
async def channel_types():
    return channels.types()


@app.post("/channels/test", dependencies=[Depends(auth)])
async def channel_test(body: dict):
    return await asyncio.to_thread(channels.test, body.get("channel") or body)


@app.post("/channels/send", dependencies=[Depends(auth)])
async def channel_send(body: dict):
    return await asyncio.to_thread(channels.send, body.get("channel") or {}, body.get("chat_id"), body.get("title"), body.get("text") or "", body.get("link"))


@app.post("/channels/send-card", dependencies=[Depends(auth)])
async def channel_send_card(body: dict):
    return await asyncio.to_thread(channels.send_card, body.get("channel") or {}, body.get("chat_id"), body.get("card") or {})


@app.post("/channels/render-card", dependencies=[Depends(auth)])
async def channel_render_card(body: dict):
    """不发送，返回各通道实际会发出的消息体（预览）"""
    try:
        return await asyncio.to_thread(channels.render_card, body.get("type") or "feishu", body.get("card") or {})
    except Exception as e:
        fail(400, f"卡片渲染失败：{type(e).__name__}: {e}")


@app.post("/channels/start", dependencies=[Depends(auth)])
async def channel_start(body: dict):
    try:
        await asyncio.to_thread(manager.start, body.get("channel") or body)
    except Exception as e:
        fail(400, str(e))
    return {"ok": True}


@app.post("/channels/stop", dependencies=[Depends(auth)])
async def channel_stop(body: dict):
    await asyncio.to_thread(manager.stop, body.get("channel_id"))
    return {"ok": True}


@app.get("/channels/status", dependencies=[Depends(auth)])
async def channel_status():
    return {"channels": manager.status()}


if __name__ == "__main__":
    import uvicorn
    uvicorn.run("app.main:app", host=config.HOST, port=config.PORT, reload=False)
