"""
问数主 Agent（代码编排的固定管线，不是让模型自由挑工具）：

  用户输入 → ① 向量化 → ② 检索（指标 / 数据表 / 用户记忆 + 大模型记忆 / Skill，记忆先过 Harness 过滤）
          → ③ 意图识别（指标 / 明细 / 分析）→ ④ 读取指标元数据（缺失则由 AI 生成并登记）
          → ⑤ 数据过滤 Harness（时间范围、用户筛选、行级权限、敏感字段）→ ⑥ 生成查询计划与 SQL
          → ⑦ 逐步校验并执行（跨表则分段：先查 A 再查 B，内存合并）→ ⑧ 整理图表 / 表格 → ⑨ 分析建议与话术

空间里还可以添加「扩展 Agent」（审核 Agent），挂在两个环节上把关，不通过就打回给主 Agent 重写：
  ⑥ 之后、⑦ 之前：SQL 审核（sql_review）——SQL 查的是不是用户要的数；
  ⑨ 之后：回答审核（answer_review）——文字和数据是否一致。
它们用自己的模型和提示词，用量单独记；没有添加时链路和原来完全一样。

主 Agent 对记忆库只读。写大模型记忆库是记忆 Agent 的事（agents/memory_agent.py），两条链路互不调用。
"""
from __future__ import annotations

import asyncio
import csv
import datetime as dt
import json
import logging
import re
import time
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any, Awaitable, Callable

from .. import charts, config, embedding, harness, knowledge, llm, mcp_client, prompts
from ..mcp_client import DataSourceError

log = logging.getLogger("get.main_agent")

INTENT_CN = {"metric": "指标", "detail": "明细", "analysis": "分析", "chat": "对话"}
WEEKDAY = ["一", "二", "三", "四", "五", "六", "日"]
BIND = re.compile(r"\{\{\s*([A-Za-z0-9_]+)\.([A-Za-z0-9_]+)\s*\}\}")
PURPOSES = ("trend", "breakdown", "total", "compare", "detail", "lookup", "custom")
REVIEW_ROLES = ("sql_review", "answer_review")
_latest_cache: dict[str, tuple[float, str | None]] = {}
_tables_cache: dict[str, tuple[float, list[dict]]] = {}


class Stopped(Exception):
    pass


class Failed(Exception):
    """可以直接展示给用户的失败原因"""


def _sql_lit(v) -> str:
    if isinstance(v, bool):
        return "1" if v else "0"
    if isinstance(v, (int, float)):
        return str(v)
    return "'" + str(v).replace("\\", "\\\\").replace("'", "''") + "'"


def _snake_metric(meta: dict) -> dict:
    """向量库里存的是后端实体的驼峰字段，这里统一成下划线"""
    g = meta.get
    return {"id": g("id"), "code": g("code"), "name": g("name"), "unit": g("unit") or "", "metric_type": g("metricType") or "atomic",
            "period": g("period") or "day", "domain": g("domain") or "", "security_level": g("securityLevel") or "L1",
            "dimensions": g("dimensions") or [], "source_tables": g("sourceTables") or [], "caliber": g("caliber") or "",
            "caliber_sql": g("caliberSql") or "", "time_column": g("timeColumn") or "", "plugin_id": g("pluginId"),
            "synonyms": g("synonyms") or [], "source": g("source") or "manual", "is_new": False}


def _parse_verdict(data) -> dict:
    """审核 Agent 的输出：{"verdict": "pass" | "reject", "summary": "", "issues": [{"step", "problem", "suggestion"}]}"""
    if not isinstance(data, dict):
        raise ValueError("需要一个 JSON 对象")
    v = str(data.get("verdict") or "").strip().lower()
    if v not in ("pass", "reject"):
        raise ValueError('verdict 只能是 "pass" 或 "reject"')
    issues = []
    for it in data.get("issues") or []:
        if isinstance(it, dict) and str(it.get("problem") or "").strip():
            issues.append({"step": str(it.get("step") or it.get("where") or "").strip()[:40], "problem": str(it["problem"]).strip()[:500],
                           "suggestion": str(it.get("suggestion") or "").strip()[:500]})
    if v == "reject" and not issues:
        # 打回必须说清楚哪里不对，否则主 Agent 没法改
        raise ValueError("verdict 为 reject 时 issues 不能为空：要写清楚哪里不对、应该怎么改")
    return {"pass": v == "pass", "summary": str(data.get("summary") or "").strip()[:300], "issues": issues[:8] if v == "reject" else []}


def _issues_text(v: dict) -> str:
    return "\n".join(f"- {(it['step'] + '：') if it['step'] else ''}{it['problem']}" + (f"（建议：{it['suggestion']}）" if it["suggestion"] else "")
                     for it in v.get("issues") or [])


class TagStream:
    """增量解析 <answer>…</answer><insights>…</insights>，把标签里的文本实时发给前端"""

    def __init__(self, emit: Callable[[str, str], Awaitable[None]]):
        self.emit, self.buf, self.pos, self.block = emit, "", 0, None

    async def feed(self, text: str):
        self.buf += text
        while True:
            if self.block is None:
                m = re.search(r"<(answer|insights)>", self.buf[self.pos:])
                if not m:
                    self.pos = max(self.pos, len(self.buf) - 12)
                    return
                self.block, self.pos = m.group(1), self.pos + m.end()
            else:
                close = f"</{self.block}>"
                end = self.buf.find(close, self.pos)
                if end >= 0:
                    if end > self.pos:
                        await self.emit(self.block, self.buf[self.pos:end])
                    self.pos, self.block = end + len(close), None
                    continue
                hold = self.buf.rfind("<", self.pos)
                cut = hold if hold >= 0 and len(self.buf) - hold <= len(close) else len(self.buf)
                if cut > self.pos:
                    await self.emit(self.block, self.buf[self.pos:cut])
                    self.pos = cut
                return


class Run:
    def __init__(self, payload: dict, emit: Callable[[dict], Awaitable[None]], cancel: asyncio.Event):
        self.p, self.emit, self.cancel = payload, emit, cancel
        self.space_id = payload.get("space_id") or ""
        self.question = (payload.get("question") or "").strip()
        self.history = payload.get("history") or []
        self.models = payload.get("models") or []
        self.user = payload.get("user") or {}
        self.agent_cfg = (payload.get("agent") or {}).get("config") or {}
        self.options = payload.get("options") or {}
        self.overrides = payload.get("overrides") or {}
        self.servers = {s.get("key"): s for s in payload.get("servers") or []}
        self.tables_brief = payload.get("tables") or []
        self.today = payload.get("today") or dt.date.today().isoformat()
        self.rules = harness.build_rules(payload.get("harness"), self.user)
        self.usage = llm.Usage()
        self.notes: list[str] = []
        self.final_text = ""
        self._seq = 0
        # 各阶段产物
        self.qvec: list[float] = []
        self.memories: list[dict] = []
        self.metric_cands: list[dict] = []
        self.table_cands: list[dict] = []
        self.skills: list[dict] = []
        self.slots: dict = {}
        self.metrics: list[dict] = []
        self.schemas: dict[str, dict] = {}
        self.table_meta: dict[str, dict] = {}
        self.time_range: dict | None = None
        self.plan: dict = {}
        self.results: dict[str, dict] = {}
        self.sql_steps: list[dict] = []
        self.combine_info: dict | None = None
        self.applied: list[str] = []
        # 扩展 Agent：空间里自己添加、已启用的审核 Agent（见文件开头的说明）
        self.reviewers = [r for r in payload.get("reviewers") or [] if isinstance(r, dict) and r.get("id") and r.get("role") in REVIEW_ROLES]
        self.reviews: list[dict] = []
        self.lib_metrics: list[dict] | None = None      # 指标库命中的指标（采用计划之前的 self.metrics）
        self._notes_base: list[str] | None = None       # 采用计划之前已有的说明
        self._drafts: list[dict] = []                   # 这份计划里 AI 新给出口径、等着登记的指标

    # ------------------------------------------------------------------ 基础设施

    def effort(self, key: str) -> str | None:
        e = (self.agent_cfg.get("effort") or {}).get(key)
        return e if e in llm.EFFORTS else None

    def check(self):
        if self.cancel.is_set():
            raise Stopped()

    @asynccontextmanager
    async def step(self, key: str, title: str):
        self.check()
        t0 = time.time()
        await self.emit({"type": "step", "key": key, "title": title, "status": "running"})
        detail: dict[str, Any] = {}
        try:
            yield detail
        except (Stopped, asyncio.CancelledError):
            await self.emit({"type": "step", "key": key, "status": "error", "detail": {**detail, "error": "已停止"},
                             "duration_ms": int((time.time() - t0) * 1000)})
            raise
        except Exception as e:
            await self.emit({"type": "step", "key": key, "status": "error", "detail": {**detail, "error": str(e)[:1200]},
                             "duration_ms": int((time.time() - t0) * 1000)})
            raise
        else:
            await self.emit({"type": "step", "key": key, "title": title, "status": "ok", "detail": detail,
                             "duration_ms": int((time.time() - t0) * 1000)})

    async def ask_json(self, purpose: str, system: str, user: str, parse, effort_key: str, max_tokens: int = 4000):
        async def on_model(ev: dict):
            await self.emit(ev)

        extra = (self.agent_cfg.get("extraPrompt") or "").strip()
        if extra and purpose in ("plan", "intent"):
            user += f"\n\n【空间管理员的补充要求】\n{extra[:2000]}"
        return await llm.complete_json(self.models, system, user, parse=parse, usage=self.usage, purpose=purpose, on_model=on_model,
                                       # 超时给足：网关拥堵时首字节可能要等一两分钟；用户随时可以点「停止」，会立即中断
                                       effort=self.effort(effort_key), max_tokens=max_tokens, cancel=self.cancel, timeout=240)

    async def tool(self, server: dict, name: str, args: dict, fn):
        """执行一次 MCP 调用并发出 tool_start / tool_end 事件"""
        self._seq += 1
        call_id = f"c{self._seq}"
        self.usage.tool_calls += 1
        await self.emit({"type": "tool_start", "call_id": call_id, "name": f"{server.get('key')}.{name}", "args": args})
        t0 = time.time()
        try:
            res = await fn()
        except Exception as e:
            await self.emit({"type": "tool_end", "call_id": call_id, "name": f"{server.get('key')}.{name}", "status": "error",
                             "result": str(e)[:2000], "duration_ms": int((time.time() - t0) * 1000)})
            raise
        summary = res
        if isinstance(res, dict) and isinstance(res.get("rows"), list):
            summary = {"columns": [c["name"] for c in res.get("columns") or []], "row_count": res.get("row_count"),
                       "truncated": res.get("truncated"), "sample": (res.get("rows") or [])[:5]}
        elif isinstance(res, dict) and "columns" in res:
            summary = {"table": res.get("table"), "comment": res.get("comment"), "columns": len(res.get("columns") or []), "time_column": res.get("time_column")}
        await self.emit({"type": "tool_end", "call_id": call_id, "name": f"{server.get('key')}.{name}", "status": "ok",
                         "result": json.dumps(summary, ensure_ascii=False, default=str)[:4000], "duration_ms": int((time.time() - t0) * 1000)})
        return res

    # ------------------------------------------------------------------ 入口

    async def execute(self) -> tuple[str, str | None]:
        try:
            if not self.question:
                raise Failed("问题不能为空")
            if not self.servers:
                raise Failed("还没有可用的数据源，请先在「数据源 · MCP」中添加并启用")
            payload = await self._run()
            payload["usage"] = {**self.usage.dict(), "duration_ms": 0}
            self.final_text = payload.get("answer") or ""
            await self.emit({"type": "result", "payload": payload})
            return "success", None
        except (Stopped, asyncio.CancelledError):
            return "stopped", None
        except Failed as e:
            return "failed", str(e)
        except llm.LLMError as e:
            return "failed", str(e)
        except DataSourceError as e:
            return "failed", f"数据源返回错误：{e}"
        except Exception as e:
            log.exception("run failed")
            return "failed", f"{type(e).__name__}: {e}"

    async def _run(self) -> dict:
        await self._embed()
        await self._retrieve()
        await self._intent()
        if self.slots["intent"] == "chat":
            return self._chat_payload()
        await self._metadata()
        await self._harness()
        await self._plan()
        await self._sql_review()
        await self._emit_metric_drafts()
        await self._query()
        view = await self._render()
        return await self._insight(view)

    # ------------------------------------------------------------------ ① 向量化

    async def _embed(self):
        async with self.step("embedding", "问题向量化") as d:
            text = self.question
            if self.history and len(self.question) < 30:
                prev = self.history[-1].get("rewritten") or self.history[-1].get("question") or ""
                text = f"{prev}\n{self.question}"
            self.qvec = await asyncio.to_thread(embedding.embed_query, text)
            d.update({"provider": config.EMBEDDING_PROVIDER, "model": config.EMBEDDING_MODEL, "dim": len(self.qvec), "text": text[:200]})

    # ------------------------------------------------------------------ ② 检索

    async def _retrieve(self):
        async with self.step("retrieve", "检索指标、数据表、记忆与 Skill") as d:
            mem = self.p.get("memory") or {}
            user_stores, llm_stores = mem.get("user_store_ids") or [], mem.get("llm_store_ids") or []
            statuses = mem.get("statuses") or ["active"]
            k = self.rules.memory["top_k"]

            def search_all():
                s = knowledge.search_vec
                return (s(self.space_id, self.qvec, ["metric"], None, ["active"], 6),
                        s(self.space_id, self.qvec, ["table"], None, ["active"], 6),
                        s(self.space_id, self.qvec, ["skill"], None, ["active"], 3),
                        s(self.space_id, self.qvec, ["memory"], user_stores, ["active"], k) if user_stores else [],
                        s(self.space_id, self.qvec, ["memory"], llm_stores, statuses, k) if llm_stores else [])

            metrics, tables, skills, um, lm = await asyncio.to_thread(search_all)
            # 记忆先过 Harness：阈值、个人范围、同源去重、人工优先、长度上限
            self.memories = harness.filter_memories(um, lm, self.rules, self.user.get("id"))
            self.metric_cands = [{**_snake_metric(h["meta"]), "score": h["score"]} for h in metrics if h["score"] >= 0.3 and h.get("meta")]
            self.table_cands = await self._table_candidates(tables)
            self.skills = self._pick_skills(skills)
            d.update({"metrics": [{"code": m["code"], "name": m["name"], "score": m["score"]} for m in self.metric_cands],
                      "tables": [{"table": t["full"], "score": t.get("score")} for t in self.table_cands],
                      "memory": {"user_hits": len(um), "llm_hits": len(lm), "kept": len(self.memories),
                                 "items": [{"owner": m["owner"], "title": m["title"], "score": m["score"]} for m in self.memories]},
                      "skills": [s["name"] for s in self.skills]})

    async def _table_candidates(self, hits: list[dict]) -> list[dict]:
        cands: dict[str, dict] = {}
        for h in hits:
            m = h.get("meta") or {}
            if m.get("server_key") not in self.servers or not m.get("table"):
                continue
            full = f"{m.get('database')}.{m.get('table')}".lower()
            cands[full] = {"full": full, "server_key": m["server_key"], "comment": m.get("comment") or "", "time_column": m.get("time_column"),
                           "score": h["score"]}
        for t in self.tables_brief:
            full = f"{t.get('database')}.{t.get('table')}".lower()
            if full in cands or t.get("server_key") not in self.servers:
                continue
            if len(self.tables_brief) <= 40 or len(cands) < 4:
                cands[full] = {"full": full, "server_key": t["server_key"], "comment": t.get("comment") or "", "time_column": t.get("time_column"), "score": None}
        if not cands:
            # 还没同步过表结构：直接向默认数据源要表清单
            server = next(iter(self.servers.values()))
            ck = f"{server.get('key')}:{server.get('database')}"
            cached = _tables_cache.get(ck)
            if not cached or time.time() - cached[0] > 300:
                tables = await self.tool(server, "list_tables", {"database": server.get("database")},
                                         lambda: mcp_client.list_tables(server, server.get("database")))
                _tables_cache[ck] = (time.time(), tables)
                cached = _tables_cache[ck]
            for t in cached[1][:60]:
                full = f"{t['database']}.{t['name']}".lower()
                cands[full] = {"full": full, "server_key": server["key"], "comment": t.get("comment") or "", "time_column": None, "score": None}
        return list(cands.values())

    def _pick_skills(self, hits: list[dict]) -> list[dict]:
        by_id = {s.get("id"): s for s in self.p.get("skills") or []}
        picked: dict[str, dict] = {}
        q = self.question.lower()
        for s in by_id.values():
            if any(w and str(w).lower() in q for w in s.get("trigger_words") or []):
                picked[s["id"]] = s
        for h in hits:
            if h["score"] >= 0.45 and h.get("ref_id") in by_id:
                picked.setdefault(h["ref_id"], by_id[h["ref_id"]])
        return list(picked.values())[:2]

    def _memory_text(self) -> str:
        if not self.memories:
            return "（无）"
        lines = []
        for m in self.memories:
            tag = "【人工】" if m.get("owner") == "user" else "【大模型】"
            lines.append(f"{tag}《{m.get('title')}》：{(m.get('text') or '').strip()}")
        return "\n".join(lines)

    def _history_text(self) -> str:
        if not self.history:
            return "（无）"
        lines = []
        for i, h in enumerate(self.history[-6:], 1):
            tr = h.get("time_range") or {}
            metrics = "、".join(m.get("name") or "" for m in h.get("metrics") or [])
            filters = "；".join(f.get("label") or f"{f.get('column')}{f.get('op')}{f.get('value')}" for f in h.get("filters") or [])
            lines.append(f"{i}. 问：{h.get('rewritten') or h.get('question')}｜意图：{INTENT_CN.get(h.get('intent'), h.get('intent'))}"
                         + (f"｜指标：{metrics}" if metrics else "")
                         + (f"｜时间：{tr.get('start')}~{tr.get('end')}" if tr.get("start") else "")
                         + (f"｜筛选：{filters}" if filters else "")
                         + (f"\n   答：{(h.get('answer') or '')[:300]}" if h.get("answer") else ""))
        return "\n".join(lines)

    # ------------------------------------------------------------------ ③ 意图识别

    async def _intent(self):
        async with self.step("intent", "意图识别") as d:
            day = dt.date.fromisoformat(self.today)
            metrics = "\n".join(
                f"- {m['code']}｜{m['name']}" + (f"（别名：{'、'.join(m['synonyms'][:5])}）" if m["synonyms"] else "")
                + (f"：{m['caliber'][:120]}" if m["caliber"] else "") + (f"（来源表：{'、'.join(m['source_tables'][:3])}）" if m["source_tables"] else "")
                for m in self.metric_cands) or "（指标库里没有检索到相关指标）"
            tables = "\n".join(f"- {t['full']}：{t['comment'][:80]}" for t in self.table_cands) or "（无）"
            user = (f"今天：{self.today}（星期{WEEKDAY[day.weekday()]}）\n\n【上文】\n{self._history_text()}\n\n【候选指标】\n{metrics}\n\n"
                    f"【候选数据表】\n{tables}\n\n【知识库片段】\n{self._memory_text()}\n\n【用户问题】\n{self.question}")
            slots = await self.ask_json("intent", prompts.INTENT_SYSTEM, user, self._parse_intent, "intent", 1500)
            self._apply_overrides(slots)
            self.slots = slots
            d.update({k: slots.get(k) for k in ("intent", "rewritten", "metric_codes", "metric_names", "need_new_metric", "tables",
                                                "time_range", "dimensions", "filters", "top_n", "chart_pref", "clarify")})

    def _parse_intent(self, data) -> dict:
        if not isinstance(data, dict):
            raise ValueError("需要一个 JSON 对象")
        intent = str(data.get("intent") or "").lower()
        if intent not in INTENT_CN:
            raise ValueError("intent 必须是 metric / detail / analysis / chat 之一")
        codes = {m["code"] for m in self.metric_cands}
        known = {t["full"] for t in self.table_cands}
        tr = data.get("time_range")
        if isinstance(tr, dict) and tr.get("start") and tr.get("end"):
            try:
                s, e = dt.date.fromisoformat(str(tr["start"])[:10]), dt.date.fromisoformat(str(tr["end"])[:10])
            except ValueError:
                raise ValueError("time_range 的 start / end 必须是 YYYY-MM-DD")
            if s > e:
                s, e = e, s
            tr = {"label": str(tr.get("label") or f"{s} ~ {e}"), "start": s.isoformat(), "end": e.isoformat(),
                  "grain": tr.get("grain") if tr.get("grain") in ("day", "week", "month") else "day", "days": (e - s).days + 1}
        else:
            tr = None
        filters = []
        for f in data.get("filters") or []:
            if isinstance(f, dict) and f.get("field") and f.get("value") not in (None, ""):
                filters.append({"field": str(f["field"]), "op": str(f.get("op") or "=").lower(), "value": f["value"]})
        clarify = data.get("clarify") or None
        if clarify:
            intent = "chat"
        top_n = data.get("top_n")
        return {"intent": intent, "rewritten": str(data.get("rewritten") or self.question).strip() or self.question,
                "metric_codes": [c for c in data.get("metric_codes") or [] if c in codes],
                "metric_names": [str(x) for x in data.get("metric_names") or [] if x],
                "need_new_metric": bool(data.get("need_new_metric")),
                "tables": [str(t).lower() for t in data.get("tables") or [] if str(t).lower() in known][:3],
                "time_range": tr, "dimensions": [str(x) for x in data.get("dimensions") or [] if x], "filters": filters,
                "top_n": int(top_n) if isinstance(top_n, (int, float)) and top_n else None,
                "chart_pref": data.get("chart_pref") if data.get("chart_pref") in ("line", "bar", "pie", "pareto") else None,
                "clarify": clarify, "reply": data.get("reply") or None,
                "suggestions": [str(x) for x in data.get("suggestions") or [] if x][:3]}

    def _apply_overrides(self, slots: dict):
        """用户干预：直接改时间范围 / 筛选条件 / 图表类型后重新查询"""
        o = self.overrides or {}
        tr = o.get("timeRange") or o.get("time_range")
        if isinstance(tr, dict) and tr.get("start") and tr.get("end"):
            try:
                s, e = dt.date.fromisoformat(str(tr["start"])[:10]), dt.date.fromisoformat(str(tr["end"])[:10])
                if s > e:
                    s, e = e, s
                slots["time_range"] = {"label": tr.get("label") or f"{s} ~ {e}", "start": s.isoformat(), "end": e.isoformat(),
                                       "grain": "day", "days": (e - s).days + 1, "override": True}
            except ValueError:
                pass
        if isinstance(o.get("filters"), list):
            slots["filters"] = [{"field": str(f.get("field") or f.get("column")), "op": str(f.get("op") or "=").lower(), "value": f.get("value")}
                                for f in o["filters"] if isinstance(f, dict) and (f.get("field") or f.get("column")) and f.get("value") not in (None, "")]
            self.notes.append("已按你调整的筛选条件重新查询")
        ct = o.get("chartType") or o.get("chart_type")
        if ct in ("line", "bar", "pie", "pareto"):
            slots["chart_pref"] = ct

    def _chat_payload(self) -> dict:
        s = self.slots
        answer = s.get("clarify") or s.get("reply") or "我是 GET 智能问数助手，可以帮你查指标、看明细、做分析。直接用一句话告诉我你想看什么数据就行。"
        return {"version": 1, "intent": "chat", "question": self.question, "rewritten": s.get("rewritten") or self.question, "answer": answer,
                "time_range": None, "filters": [], "metrics": [], "kpis": [], "charts": [], "sql_steps": [], "table": None,
                "insight": {"text": ""}, "guess": s.get("suggestions") or [], "skills_used": [], "memory_used": self._memory_used(), "notes": []}

    def _memory_used(self) -> list[dict]:
        return [{"owner": m.get("owner"), "ref_id": m.get("ref_id"), "title": m.get("title"), "score": m.get("score")} for m in self.memories]

    # ------------------------------------------------------------------ ④ 指标元数据 + 表结构

    async def _metadata(self):
        async with self.step("metadata", "读取指标元数据与表结构") as d:
            by_code = {m["code"]: m for m in self.metric_cands}
            self.metrics = [by_code[c] for c in self.slots["metric_codes"] if c in by_code]
            known = {t["full"]: t for t in self.table_cands}
            chosen: list[str] = list(self.slots["tables"])
            for m in self.metrics:
                for t in m.get("source_tables") or []:
                    t = str(t).lower()
                    if t in known and t not in chosen:
                        chosen.append(t)
            if not chosen:
                chosen = [t["full"] for t in self.table_cands[:2]]
            if not chosen:
                raise Failed("没有找到可以回答这个问题的数据表。请先在「数据源 · MCP」里同步表结构，或在问题里说明要查哪张表。")
            for full in chosen[:3]:
                cand = known[full]
                server = self.servers[cand["server_key"]]
                db, tb = full.split(".", 1)
                desc = await self.tool(server, "describe_table", {"database": db, "table": tb}, lambda s=server, a=db, b=tb: mcp_client.describe(s, a, b))
                tc = cand.get("time_column") or desc.get("time_column")
                self.schemas[full] = {**desc, "full": full, "server_key": cand["server_key"], "time_column": tc,
                                      "comment": desc.get("comment") or cand.get("comment") or ""}
                self.table_meta[full] = {"time_column": tc, "columns": [c["name"] for c in desc["columns"]]}
                if tc:
                    self.schemas[full]["latest"] = await self._latest(server, full, tc)
            need_new = not self.metrics and self.slots["intent"] in ("metric", "analysis")
            d.update({"metrics": [{"code": m["code"], "name": m["name"], "source": m["source"]} for m in self.metrics],
                      "need_new_metric": need_new, "metric_names": self.slots.get("metric_names"),
                      "tables": [{"table": f, "columns": len(s["columns"]), "time_column": s.get("time_column"), "latest": s.get("latest")}
                                 for f, s in self.schemas.items()]})

    async def _latest(self, server: dict, full: str, tc: str) -> str | None:
        """表里最新的业务日期（缓存 10 分钟），用于提示数据新鲜度"""
        ck = f"{server.get('key')}:{full}:{tc}"
        cached = _latest_cache.get(ck)
        if cached and time.time() - cached[0] < 600:
            return cached[1]
        try:
            r = await mcp_client.query(server, f"SELECT MAX({tc}) FROM {full}", 1, timeout=30)
            v = str(r["rows"][0][0])[:10] if r["rows"] and r["rows"][0][0] is not None else None
        except Exception:
            v = None
        _latest_cache[ck] = (time.time(), v)
        return v

    # ------------------------------------------------------------------ ⑤ 数据过滤 Harness

    async def _harness(self):
        async with self.step("harness", "数据过滤 Harness") as d:
            tr = self.slots.get("time_range")
            has_time = any(s.get("time_column") and not harness.time_exempt(full, self.rules) for full, s in self.schemas.items())
            if tr is None and has_time and (self.rules.require_time or self.slots["intent"] in ("metric", "analysis")):
                tr = harness.default_time_range(self.rules, self.today)
                self.notes.append(f"你没有指定时间，默认按{tr['label']}（{tr['start']} ~ {tr['end']}）统计")
            if tr and tr.get("days", 0) > self.rules.time_max_days:
                e = dt.date.fromisoformat(tr["end"])
                s = e - dt.timedelta(days=self.rules.time_max_days - 1)
                tr = {**tr, "start": s.isoformat(), "days": self.rules.time_max_days, "label": f"{s} ~ {e}"}
                self.notes.append(f"时间范围超过上限，已收窄为最近 {self.rules.time_max_days} 天")
            self.time_range = tr
            blocked = [b["reason"] for b in self.rules.blocked for full in self.schemas if harness.table_matches(full, b["table_pattern"])]
            if blocked:
                raise Failed("数据过滤 Harness 拦截了这次查询：" + "；".join(dict.fromkeys(blocked)))
            row_filters = [f"{rf['name']}：{rf['column']} {rf['op']} {rf['value']}" for rf in self.rules.row_filters
                           if any(harness.table_matches(full, rf["table_pattern"]) for full in self.schemas)]
            masked = {full: [c["name"] for c in s["columns"] if harness.is_sensitive_name(c["name"], self.rules, [full])] for full, s in self.schemas.items()}
            for full, s in self.schemas.items():
                latest = s.get("latest")
                if latest and tr and latest < tr["end"] and latest >= tr["start"] and not harness.time_exempt(full, self.rules):
                    self.notes.append(f"{full} 的数据最新到 {latest}")
            d.update({"time_range": tr, "user_filters": self.slots.get("filters"), "row_filters": row_filters,
                      "masked_columns": {k: v for k, v in masked.items() if v}, "rules": self.rules.summary,
                      "join_policy": self.rules.join_mode, "preview_rows": self.rules.preview_rows,
                      "memory_filter": {**self.rules.memory, "kept": len(self.memories)}})

    # ------------------------------------------------------------------ ⑥ 查询计划

    def _schema_text(self) -> str:
        parts = []
        for full, s in self.schemas.items():
            server = self.servers[s["server_key"]]
            head = f"### {full}（数据源 key：{s['server_key']}，SQL 方言：{server.get('ds_type')}）\n注释：{s.get('comment') or '无'}"
            dim = harness.time_exempt(full, self.rules)
            if s.get("time_column"):
                head += f"；时间字段：{s['time_column']}"
            if s.get("latest") and not dim:
                head += f"；数据最新日期：{s['latest']}"
            if dim:
                head += ("\n【维表】不要用问题的时间范围过滤这张表" +
                         (f"；同一主键有多条记录时，用 ROW_NUMBER() OVER (PARTITION BY 主键 ORDER BY {s['time_column']} DESC) 取最新的一条" if s.get("time_column") else ""))
            deny = harness._patterns_for(full, self.rules.deny)
            lines = []
            for c in s["columns"]:
                if deny and harness.matches(c["name"], deny):
                    continue
                cm = (c.get("comment") or "").replace("\n", " ")[:70]
                lines.append(f"- {c['name']} {c.get('type') or ''}" + (f" {cm}" if cm else "") + (" [键]" if c.get("key") else ""))
            parts.append(head + "\n字段：\n" + "\n".join(lines))
        return "\n\n".join(parts)

    def _plan_prompt(self, feedback: str | None = None) -> str:
        s, tr = self.slots, self.time_range
        if tr:
            start = dt.date.fromisoformat(tr["start"])
            prev_end = start - dt.timedelta(days=1)
            prev_start = prev_end - dt.timedelta(days=tr["days"] - 1)
            time_text = f"{tr['start']} ~ {tr['end']}（{tr['label']}，共 {tr['days']} 天）；上一个等长周期：{prev_start} ~ {prev_end}"
        else:
            time_text = "未指定（表没有时间字段，或用户没有要求）"
        lib = self.metrics if self.lib_metrics is None else self.lib_metrics
        if lib:
            mt = "指标库命中的指标（口径是权威定义）：\n" + "\n".join(
                f"- 编码 {m['code']}｜{m['name']}｜类型 {m['metric_type']}｜单位 {m['unit'] or '无'}｜口径：{m['caliber'] or '无'}"
                f"｜维度：{'、'.join(m['dimensions']) or '无'}｜来源表：{'、'.join(m['source_tables']) or '无'}｜时间字段：{m['time_column'] or '无'}"
                + (f"\n  口径 SQL：\n  {m['caliber_sql'][:3000]}" if m["caliber_sql"] else "") for m in lib)
        elif s["intent"] == "detail":
            mt = "明细查询，不需要指标定义（metrics 返回空数组）。"
        else:
            names = "、".join(s.get("metric_names") or []) or "（用户没有给出明确的指标名，请从问题里判断）"
            mt = f"指标库里没有匹配的指标，需要你根据表结构定义（is_new=true）。用户的叫法：{names}"
        skills = "\n\n".join(f"#### {k['name']}\n{(k.get('content') or '')[:1800]}" for k in self.skills) or "（无）"
        text = (f"【问题】{s['rewritten']}\n【意图】{s['intent']}（{INTENT_CN[s['intent']]}）\n【今天】{self.today}\n【时间范围】{time_text}\n"
                f"【用户筛选】{json.dumps(s.get('filters') or [], ensure_ascii=False)}\n【想看的维度】{json.dumps(s.get('dimensions') or [], ensure_ascii=False)}\n"
                f"【Top N】{s.get('top_n') or '无'}\n\n【指标元数据】\n{mt}\n\n【数据表】\n{self._schema_text()}\n\n"
                f"【Harness 约束】\n" + "\n".join(f"- {x}" for x in self.rules.summary or ["无"]) +
                f"\n\n【知识库片段】\n{self._memory_text()}\n\n【分析方法（Skill）】\n{skills}")
        if feedback:
            text += f"\n\n【上一次计划没有通过校验，请修正后重新输出完整计划】\n{feedback}"
        return text

    def _parse_plan(self, data) -> dict:
        if not isinstance(data, dict) or not isinstance(data.get("steps"), list) or not data["steps"]:
            raise ValueError("需要一个包含 steps 数组的 JSON 对象")
        steps, seen = [], set()
        for i, st in enumerate(data["steps"], 1):
            if not isinstance(st, dict) or not str(st.get("sql") or "").strip():
                raise ValueError(f"第 {i} 个步骤缺少 sql")
            sid = str(st.get("id") or f"s{i}")
            if sid in seen:
                raise ValueError(f"步骤 id 重复：{sid}")
            seen.add(sid)
            purpose = str(st.get("purpose") or "custom").lower()
            steps.append({"id": sid, "purpose": purpose if purpose in PURPOSES else "custom", "title": str(st.get("title") or sid),
                          "server": st.get("server") or "", "sql": str(st["sql"]).strip().rstrip(";"), "explain": str(st.get("explain") or ""),
                          "x": st.get("x") or None, "y": [str(y) for y in st.get("y") or [] if y],
                          "y_labels": [str(y) for y in st.get("y_labels") or []], "x_label": str(st.get("x_label") or ""),
                          "unit": str(st.get("unit") or "")})
        intent, tr = self.slots["intent"], self.time_range
        purposes = {s["purpose"] for s in steps}
        if intent == "metric" and tr and tr.get("days", 1) > 1 and "trend" not in purposes:
            raise ValueError("指标问题且时间范围超过 1 天，必须包含 purpose 为 trend 的按天汇总步骤")
        if intent == "detail" and "detail" not in purposes and not (data.get("combine") or {}).get("purpose") == "detail":
            raise ValueError("明细问题必须包含 purpose 为 detail 的步骤")
        metrics = []
        for m in data.get("metrics") or []:
            if isinstance(m, dict) and m.get("name"):
                metrics.append({"code": m.get("code") or None, "name": str(m["name"]), "unit": str(m.get("unit") or ""),
                                "metric_type": m.get("metric_type") if m.get("metric_type") in ("atomic", "derived", "composite") else "atomic",
                                "caliber": str(m.get("caliber") or ""), "caliber_sql": str(m.get("caliber_sql") or ""),
                                "dimensions": [str(x) for x in m.get("dimensions") or []], "source_tables": [str(x) for x in m.get("source_tables") or []],
                                "domain": str(m.get("domain") or ""), "period": m.get("period") or "day", "time_column": str(m.get("time_column") or ""),
                                "is_new": bool(m.get("is_new"))})
        combine = data.get("combine") if isinstance(data.get("combine"), dict) and data["combine"].get("left") and data["combine"].get("right") else None
        return {"steps": steps, "metrics": metrics, "additive": bool(data.get("additive", True)), "combine": combine,
                "detail_columns": [c for c in data.get("detail_columns") or [] if isinstance(c, dict) and c.get("name")],
                "applied_filters": [f for f in data.get("applied_filters") or [] if isinstance(f, dict) and f.get("column")],
                "notes": [str(n) for n in data.get("notes") or [] if n]}

    def _server_for(self, st: dict) -> dict:
        if st.get("server") in self.servers:
            return self.servers[st["server"]]
        low = st["sql"].lower()
        for full, s in self.schemas.items():
            if full in low or full.split(".", 1)[1] in low:
                return self.servers[s["server_key"]]
        return next(iter(self.servers.values()))

    def _guard(self, sql: str, server: dict, limit: int | None, lookup: bool = False) -> harness.GuardResult:
        allowed = {f"{t.get('database')}.{t.get('table')}".lower() for t in self.tables_brief} or None
        return harness.guard_sql(sql, server.get("ds_type"), self.rules, table_meta=self.table_meta, time_range=self.time_range,
                                 default_db=server.get("database") or "", limit=limit, today=self.today, allowed_tables=allowed, lookup=lookup)

    def _static_check(self, plan: dict) -> list[str]:
        problems = []
        for st in plan["steps"]:
            g = self._guard(BIND.sub("'__bind__'", st["sql"]), self._server_for(st), None, lookup=bool(BIND.search(st["sql"])))
            problems += [f"步骤 {st['id']}：{v}" for v in g.violations]
        return problems

    async def _make_plan(self, feedback: str | None = None, d: dict | None = None) -> dict:
        """让主 Agent 出一份计划；没过 Harness 的静态校验就带着问题再出一次。feedback 是审核 Agent 打回时的意见"""
        plan = await self.ask_json("plan", prompts.PLAN_SYSTEM, self._plan_prompt(feedback), self._parse_plan, "plan", 6000)
        problems = self._static_check(plan)
        if problems:
            if d is not None:
                d["replanned"] = problems
            fb = "\n".join(f"- {p}" for p in problems)
            plan = await self.ask_json("plan", prompts.PLAN_SYSTEM, self._plan_prompt(f"{feedback}\n\n{fb}" if feedback else fb),
                                       self._parse_plan, "plan", 6000)
        return plan

    def _adopt_plan(self, plan: dict):
        """采用一份计划。SQL 被审核打回、主 Agent 重写之后会再调一次：上一份计划带来的说明和 AI 口径一并换掉"""
        if self.lib_metrics is None:
            self.lib_metrics = list(self.metrics)
            self._notes_base = list(self.notes)
        self.plan = plan
        self.notes = list(self._notes_base or []) + plan["notes"]
        # 指标：库里有的以库为准；库里没有的用模型给出的定义，并登记为「AI 生成」（登记放在 SQL 审核之后，见 _emit_metric_drafts）
        lib = {m["code"]: m for m in self.lib_metrics}
        final = list(self.lib_metrics)
        drafts = []
        for m in plan["metrics"]:
            if m.get("code") in lib or any(x["name"] == m["name"] for x in final):
                continue
            m = {**m, "is_new": True, "source": "ai_generated", "security_level": "L1"}
            if not m["source_tables"]:
                m["source_tables"] = list(self.schemas)[:1]
            final.append(m)
            if self.agent_cfg.get("autoRegisterMetric", True) and self.slots["intent"] in ("metric", "analysis") and m["caliber_sql"]:
                src = self.schemas.get((m["source_tables"] or [""])[0].lower())
                plugin_id = self.servers[src["server_key"]].get("id") if src else None
                drafts.append({**m, "plugin_id": plugin_id, "code": None})
        self.metrics = final
        self._drafts = drafts

    def _plan_detail(self) -> dict:
        plan = self.plan
        return {"steps": [{"id": s["id"], "purpose": s["purpose"], "title": s["title"], "sql": s["sql"]} for s in plan["steps"]],
                "metrics": [{"name": m["name"], "is_new": m.get("is_new", False)} for m in self.metrics],
                "combine": plan["combine"], "notes": plan["notes"]}

    async def _plan(self):
        async with self.step("plan", "生成查询计划与 SQL") as d:
            plan = await self._make_plan(None, d)
            self._adopt_plan(plan)
            d.update(self._plan_detail())

    async def _emit_metric_drafts(self):
        """AI 新给出口径的指标：等 SQL 审核有了结论再登记，免得把被打回的口径登记进指标库"""
        for m in self._drafts:
            await self.emit({"type": "metric_draft", "metric": m})
        self._drafts = []

    # ------------------------------------------------------------------ 扩展 Agent：SQL 审核 / 回答审核

    def _reviewers(self, role: str) -> list[dict]:
        return [r for r in self.reviewers if r.get("role") == role]

    async def _ask_reviewer(self, rv: dict, system: str, user: str) -> dict:
        """调一次审核 Agent（用它自己的模型）。模型事件带上 agent_id，后端据此把用量记到这个 Agent 名下"""
        async def on_model(ev: dict):
            await self.emit({**ev, "agent_id": rv["id"], "agent_name": rv.get("name") or ""})

        effort = rv.get("effort") if rv.get("effort") in llm.EFFORTS else None
        return await llm.complete_json(rv.get("models") or [], system, user, parse=_parse_verdict, usage=self.usage, purpose=rv["role"],
                                       on_model=on_model, effort=effort, max_tokens=2500, cancel=self.cancel, timeout=180)

    @staticmethod
    def _review_tail(rv: dict, history: list[dict]) -> str:
        text = ""
        extra = (rv.get("prompt") or "").strip()
        if extra:
            text += f"\n\n【审核要点（空间管理员）】\n{extra[:3000]}"
        if history:
            text += "\n\n【你之前提过的意见】主 Agent 已经按意见重写，上面是重写后的版本，请重新审核，并确认这些问题是否改对了：\n" + "\n".join(
                f"第 {i} 次：{h['summary']}\n{_issues_text(h)}" for i, h in enumerate(history, 1))
        return text

    async def _finish_review(self, rv: dict, rec: dict, d: dict) -> bool:
        """记下审核结论、通知后端。返回 True 表示最后没有通过"""
        failed = rec["verdict"] != "pass"
        if failed:
            rec["action"] = "stopped" if rv.get("on_fail") == "stop" else "continued"
        d.update({k: rec[k] for k in ("verdict", "rounds", "rejected", "summary", "issues", "action")})
        if rec.get("error"):
            d["review_error"] = rec["error"]
        self.reviews.append(rec)
        await self.emit({"type": "review", **rec})
        return failed

    @staticmethod
    def _review_why(rec: dict) -> str:
        return (rec.get("summary") or "；".join(i["problem"] for i in rec.get("issues") or [])[:300] or "审核 Agent 没有给出原因").rstrip("。；")

    def _sql_review_prompt(self, rv: dict, history: list[dict]) -> str:
        s, tr = self.slots, self.time_range
        mt = "\n".join(
            f"- {m['name']}（{'AI 生成的口径' if m.get('is_new') else '指标库口径'}）：{m.get('caliber') or '无'}"
            + (f"\n  口径 SQL：{str(m['caliber_sql'])[:1500]}" if m.get("caliber_sql") else "") for m in self.metrics) or "无（明细查询，或没有指标定义）"
        blocks = []
        for st in self.plan["steps"]:
            server = self._server_for(st)
            limit = self.rules.preview_rows if st["purpose"] == "detail" else 2000
            g = self._guard(BIND.sub("'__bind__'", st["sql"]), server, limit, lookup=bool(BIND.search(st["sql"])))
            auto = "；".join(dict.fromkeys(g.applied)) if g.ok else ""
            blocks.append(f"-- 步骤 {st['id']}｜用途 {st['purpose']}｜{st['title']}｜方言 {server.get('ds_type')}\n{st['sql']}"
                          + (f"\n-- 主 Agent 的说明：{st['explain']}" if st.get("explain") else "")
                          + (f"\n-- 执行时平台还会自动加上：{auto}" if auto else ""))
        text = (f"【问题】{s['rewritten']}\n【意图】{s['intent']}（{INTENT_CN[s['intent']]}）\n【今天】{self.today}\n"
                f"【时间范围】{(tr['start'] + ' ~ ' + tr['end'] + '（' + tr['label'] + '，共 ' + str(tr['days']) + ' 天）') if tr else '未指定'}\n"
                f"【用户筛选】{json.dumps(s.get('filters') or [], ensure_ascii=False)}\n【想看的维度】{json.dumps(s.get('dimensions') or [], ensure_ascii=False)}\n"
                f"【Top N】{s.get('top_n') or '无'}\n\n【指标口径】\n{mt}\n\n【数据表】\n{self._schema_text()}\n\n"
                f"【待审核的 SQL】\n" + "\n\n".join(blocks))
        if self.plan.get("combine"):
            text += f"\n\n【多步结果的合并方式】{json.dumps(self.plan['combine'], ensure_ascii=False)}"
        return text + self._review_tail(rv, history)

    def _sql_reject_feedback(self, name: str, v: dict) -> str:
        lines = [f"「{name}」审核没有通过：{v['summary'] or '问题见下'}", _issues_text(v),
                 "上一次的 SQL 如下。有问题的地方按上面的意见改，没有问题的步骤保持不变："]
        lines += [f"-- 步骤 {st['id']}（{st['purpose']}）{st['title']}\n{st['sql']}" for st in self.plan["steps"]]
        return "\n".join(x for x in lines if x)

    async def _sql_review(self):
        """⑥ 之后、⑦ 之前：每个 SQL 审核 Agent 依次把关；不通过就带着意见让主 Agent 重写，最多打回 max_rounds 次"""
        for rv in self._reviewers("sql_review"):
            self.check()
            name = rv.get("name") or "SQL 审核"
            rounds = max(0, min(3, int(rv.get("max_rounds") or 0)))
            rec = {"agent_id": rv["id"], "name": name, "role": "sql_review", "verdict": "pass", "rounds": 0, "rejected": 0,
                   "summary": "", "issues": [], "action": "passed", "error": None}
            async with self.step(f"sql_review:{rv['id']}", f"{name} · 审核 SQL") as d:
                history: list[dict] = []
                while True:
                    try:
                        v = await self._ask_reviewer(rv, prompts.SQL_REVIEW_SYSTEM, self._sql_review_prompt(rv, history))
                    except llm.LLMError as e:
                        rec.update({"verdict": "error", "error": f"审核 Agent 调用失败：{str(e)[:400]}"})
                        break
                    rec["rounds"] += 1
                    rec.update({"summary": v["summary"], "issues": v["issues"], "verdict": "pass" if v["pass"] else "reject"})
                    if v["pass"]:
                        rec["action"] = "rewritten" if rec["rejected"] else "passed"
                        break
                    rec["rejected"] += 1
                    history.append(v)
                    if rec["rejected"] > rounds:
                        break
                    # 打回：带着审核意见让主 Agent 重写整份计划
                    try:
                        self._adopt_plan(await self._make_plan(self._sql_reject_feedback(name, v)))
                    except llm.LLMError as e:
                        rec["error"] = f"主 Agent 按意见重写 SQL 时失败：{str(e)[:400]}"
                        break
                failed = await self._finish_review(rv, rec, d)
                if failed:
                    why = self._review_why(rec)
                    if rec["action"] == "stopped":
                        raise Failed(f"「{name}」没有完成审核，已按设置终止本轮：{rec['error']}" if rec["verdict"] == "error"
                                     else f"SQL 没有通过「{name}」的审核，已按设置终止本轮：{why}")
                    self.notes.append(f"「{name}」没有完成审核（{rec['error']}），本轮 SQL 未经审核" if rec["verdict"] == "error"
                                      else f"SQL 没有通过「{name}」的审核，结果仅供参考：{why}")

    def _answer_review_prompt(self, rv: dict, facts: str, answer: str, insights: str, history: list[dict]) -> str:
        return (f"【主 Agent 写回答时依据的数据】\n{facts}\n\n【待审核的回答】\n{answer or '（空）'}\n\n【待审核的分析建议】\n{insights or '（空）'}"
                + self._review_tail(rv, history))

    async def _answer_review(self, reviewers: list[dict], user: str, facts: str, fallback: str,
                             answer: str, insights: str, guess: list[str]) -> tuple[str, str, list[str]]:
        """⑨ 之后：每个回答审核 Agent 依次把关；不通过就带着意见让主 Agent 重写，最多打回 max_rounds 次"""
        for rv in reviewers:
            self.check()
            name = rv.get("name") or "回答审核"
            rounds = max(0, min(3, int(rv.get("max_rounds") or 0)))
            rec = {"agent_id": rv["id"], "name": name, "role": "answer_review", "verdict": "pass", "rounds": 0, "rejected": 0,
                   "summary": "", "issues": [], "action": "passed", "error": None}
            async with self.step(f"answer_review:{rv['id']}", f"{name} · 审核回答") as d:
                history: list[dict] = []
                while True:
                    try:
                        v = await self._ask_reviewer(rv, prompts.ANSWER_REVIEW_SYSTEM, self._answer_review_prompt(rv, facts, answer, insights, history))
                    except llm.LLMError as e:
                        rec.update({"verdict": "error", "error": f"审核 Agent 调用失败：{str(e)[:400]}"})
                        break
                    rec["rounds"] += 1
                    rec.update({"summary": v["summary"], "issues": v["issues"], "verdict": "pass" if v["pass"] else "reject"})
                    if v["pass"]:
                        rec["action"] = "rewritten" if rec["rejected"] else "passed"
                        break
                    rec["rejected"] += 1
                    history.append(v)
                    if rec["rejected"] > rounds:
                        break
                    # 打回：带着审核意见让主 Agent 重写回答和分析建议（不流式，审核通过后才给用户看）
                    fb = (f"\n\n【上一版回答没有通过「{name}」的审核，请按意见重写，仍然按原来的格式输出】\n{v['summary']}\n{_issues_text(v)}"
                          f"\n\n上一版回答：\n{answer}\n\n上一版分析建议：\n{insights}")
                    try:
                        answer, insights, g2 = await self._write_insight(user + fb, stream=False)
                        guess = g2 or guess
                    except llm.LLMError as e:
                        rec["error"] = f"主 Agent 按意见重写回答时失败：{str(e)[:400]}"
                        break
                failed = await self._finish_review(rv, rec, d)
                if failed:
                    why = self._review_why(rec)
                    if rec["action"] == "stopped":
                        # 数据是查出来的、没有问题，只是文字解读没过审：不展示解读，数据照常给
                        answer, insights = f"已完成查询。{fallback}", ""
                        self.notes.append(f"「{name}」没有完成审核（{rec['error']}），已按设置不展示文字解读" if rec["verdict"] == "error"
                                          else f"文字解读没有通过「{name}」的审核，已按设置不展示：{why}")
                        break
                    self.notes.append(f"「{name}」没有完成审核（{rec['error']}），本轮文字解读未经审核" if rec["verdict"] == "error"
                                      else f"文字解读没有通过「{name}」的审核，仅供参考：{why}")
        return answer, insights, guess

    # ------------------------------------------------------------------ ⑦ 校验并执行

    def _bind(self, sql: str) -> str:
        def rep(m):
            sid, col = m.group(1), m.group(2)
            r = self.results.get(sid)
            if r is None:
                raise Failed(f"步骤引用了还没有执行的结果 {sid}")
            idx = {c["name"].lower(): i for i, c in enumerate(r["columns"])}.get(col.lower())
            if idx is None:
                raise Failed(f"步骤 {sid} 的结果里没有字段 {col}")
            vals = list(dict.fromkeys(row[idx] for row in r["rows"] if row[idx] is not None))
            if len(vals) > 500:
                self.notes.append(f"跨表分段查询时 {sid}.{col} 的取值超过 500 个，只用了前 500 个")
                vals = vals[:500]
            return ", ".join(_sql_lit(v) for v in vals) if vals else "NULL"

        return BIND.sub(rep, sql)

    async def _repair(self, st: dict, sql: str, error: str, server: dict) -> str:
        user = (f"【原问题】{self.slots['rewritten']}\n【步骤】{st['title']}（用途：{st['purpose']}）\n【SQL 方言】{server.get('ds_type')}\n"
                f"【失败的 SQL】\n{sql}\n\n【失败原因】\n{error[:1500]}\n\n【表结构】\n{self._schema_text()}")

        def parse(data):
            if not isinstance(data, dict) or not str(data.get("sql") or "").strip():
                raise ValueError("需要 {\"sql\": \"...\"}")
            return data

        fixed = await self.ask_json("repair", prompts.REPAIR_SYSTEM, user, parse, "plan", 3000)
        if fixed.get("explain"):
            st["explain"] = str(fixed["explain"])
        return str(fixed["sql"]).strip().rstrip(";")

    async def _run_step(self, st: dict) -> dict:
        self.check()
        server = self._server_for(st)
        limit = self.rules.preview_rows if st["purpose"] == "detail" else 2000
        lookup = bool(BIND.search(st["sql"]))   # 用上一步的键去关联：不套问题的时间范围
        sql = self._bind(st["sql"])
        first_sql = sql
        last_err = ""
        for attempt in range(3):
            g = self._guard(sql, server, limit, lookup=lookup)
            if not g.ok:
                last_err = "；".join(g.violations)
                if attempt == 2:
                    break
                sql = await self._repair(st, sql, "没有通过数据过滤 Harness 的校验：" + last_err, server)
                continue
            try:
                t0 = time.time()
                res = await self.tool(server, "run_query", {"sql": g.sql, "max_rows": limit}, lambda q=g.sql: mcp_client.query(server, q, limit))
            except DataSourceError as e:
                last_err = str(e)
                if attempt == 2:
                    break
                sql = await self._repair(st, sql, last_err, server)
                continue
            rows, masked = harness.mask_rows(res["columns"], res["rows"], self.rules, g.tables, g.mask_columns)
            res.update({"rows": rows, "masked": masked, "sql": g.sql, "bound_sql": sql, "applied": g.applied, "tables": g.tables,
                        "duration_ms": int((time.time() - t0) * 1000), "server": server, "lookup": lookup,
                        "repaired": sql != first_sql})
            self.applied += g.applied
            return res
        raise Failed(f"步骤「{st['title']}」执行失败：{last_err}")

    async def _query(self):
        async with self.step("query", "校验并执行查询") as d:
            for st in self.plan["steps"]:
                res = await self._run_step(st)
                self.results[st["id"]] = res
                # template / x / y…：收藏之后「重新取数」要用——template 是按键关联步骤绑定前的 SQL（重跑时重新代入上一步的键），
                # x / y / y_labels 让刷新后的图表沿用同样的类目、系列和名称。被模型修复过的步骤不存 template（原模板已经不可用）。
                self.sql_steps.append({"id": st["id"], "purpose": st["purpose"], "title": st["title"], "server": res["server"].get("key"),
                                       "database": res["server"].get("database"), "sql": res["sql"], "explain": st["explain"],
                                       "rows": res["row_count"], "duration_ms": res["duration_ms"], "applied": res["applied"],
                                       "template": st["sql"] if res.get("lookup") and not res.get("repaired") else None,
                                       "x": st.get("x"), "y": st.get("y") or [], "y_labels": st.get("y_labels") or [],
                                       "x_label": st.get("x_label") or "", "unit": st.get("unit") or ""})
            cb = self.plan.get("combine")
            if cb and cb["left"] in self.results and cb["right"] in self.results:
                try:
                    joined = charts.join_results(self.results[cb["left"]], self.results[cb["right"]], cb.get("on") or [], cb.get("how") or "left")
                    left = self.results[cb["left"]]
                    joined.update({"masked": list(dict.fromkeys((left.get("masked") or []) + (self.results[cb["right"]].get("masked") or []))),
                                   "sql": "", "bound_sql": "", "applied": [], "tables": left["tables"], "duration_ms": 0, "server": left["server"]})
                    self.results["combined"] = joined
                    self.plan["steps"].append({"id": "combined", "purpose": cb.get("purpose") or "detail", "title": cb.get("title") or "合并结果",
                                               "server": "", "sql": "", "explain": f"在内存中按 {cb.get('on')} 合并步骤 {cb['left']} 与 {cb['right']} 的结果",
                                               "x": cb.get("x"), "y": cb.get("y") or [], "y_labels": cb.get("y_labels") or [],
                                               "x_label": cb.get("x_label") or "", "unit": ""})
                    keys = "、".join(f"{a} = {b}" for a, b in (cb.get("on") or []) if a and b)
                    self.combine_info = {"left": cb["left"], "right": cb["right"], "on": cb.get("on") or [], "how": cb.get("how") or "left",
                                         "title": cb.get("title") or "合并结果", "rows": joined["row_count"],
                                         "purpose": cb.get("purpose") or "detail", "x": cb.get("x"), "y": cb.get("y") or [],
                                         "y_labels": cb.get("y_labels") or [], "x_label": cb.get("x_label") or "",
                                         "explain": f"把步骤 {cb['left']} 和 {cb['right']} 的结果按 {keys} 在内存中合并"
                                                    + ("，只保留两边都有的行" if cb.get("how") == "inner" else f"，保留 {cb['left']} 的全部行")}
                except Exception as e:
                    self.notes.append(f"分段结果合并失败（{e}），下面分别展示各步结果")
            d.update({"steps": [{"id": s["id"], "rows": s["rows"], "duration_ms": s["duration_ms"], "applied": s["applied"]} for s in self.sql_steps],
                      "segmented": len({t for s in self.results.values() for t in s.get("tables", [])}) > 1})

    # ------------------------------------------------------------------ ⑧ 整理图表 / 表格

    def _labels(self, res: dict) -> dict[str, str]:
        labels = {str(c["name"]).lower(): str(c.get("label") or "") for c in self.plan.get("detail_columns") or []}
        for s in self.schemas.values():
            for c in s["columns"]:
                labels.setdefault(c["name"].lower(), (c.get("comment") or "").split("，")[0].split(",")[0].split(" ")[0][:16])
        return {c["name"]: labels.get(c["name"].lower()) or c["name"] for c in res["columns"]}

    async def _detail_table(self, st: dict, res: dict) -> dict:
        labels = self._labels(res)
        table = {"title": st["title"], "columns": [{"name": c["name"], "label": labels[c["name"]], "type": c.get("type") or ""} for c in res["columns"]],
                 "rows": res["rows"], "total": res["row_count"], "shown": res["row_count"], "truncated": bool(res.get("truncated")),
                 "masked": res.get("masked") or [], "csv": None}
        export_dir = self.options.get("export_dir")
        if not res.get("bound_sql"):
            # 分段查询在内存里合并出来的结果：没有单条 SQL 可以重跑，直接把合并后的行写成 CSV
            if self.rules.can_export and export_dir and res["rows"]:
                try:
                    stamp = dt.datetime.now().strftime("%Y%m%d_%H%M%S")
                    path = Path(export_dir) / f"turn{self.p.get('turn_id') or 0}_{stamp}.csv"
                    path.parent.mkdir(parents=True, exist_ok=True)
                    with open(path, "w", newline="", encoding="utf-8-sig") as f:
                        w = csv.writer(f)
                        w.writerow([labels[c["name"]] for c in res["columns"]])
                        w.writerows([["" if v is None else v for v in r] for r in res["rows"]])
                    name = f"明细_{stamp}.csv"
                    await self.emit({"type": "artifact", "name": name, "path": str(path), "mime": "text/csv", "rows": len(res["rows"])})
                    table["csv"] = {"path": str(path), "name": name, "rows": len(res["rows"]), "capped": bool(res.get("truncated"))}
                except Exception as e:
                    self.notes.append(f"CSV 导出失败：{str(e)[:200]}")
            return table
        server = res["server"]
        # 总行数
        try:
            g0 = self._guard(res["bound_sql"], server, None, lookup=bool(res.get("lookup")))
            csql = harness.count_sql(g0.sql, server.get("ds_type")) if g0.ok else None
            if csql:
                cnt = await self.tool(server, "run_query", {"sql": csql}, lambda: mcp_client.query(server, csql, 1))
                n = charts.first_number(cnt)
                if n is not None:
                    table["total"] = int(n)
                    table["truncated"] = int(n) > res["row_count"]
        except Exception as e:
            log.info("count failed: %s", e)
        # 完整结果导出 CSV
        if not self.rules.can_export:
            self.notes.append("当前角色没有导出明细的权限，只展示前 %d 行" % self.rules.preview_rows)
        elif export_dir:
            try:
                g1 = self._guard(res["bound_sql"], server, self.rules.export_rows, lookup=bool(res.get("lookup")))
                stamp = dt.datetime.now().strftime("%Y%m%d_%H%M%S")
                path = str(Path(export_dir) / f"turn{self.p.get('turn_id') or 0}_{stamp}.csv")
                headers = [labels[c["name"]] for c in res["columns"]]
                args = {"sql": g1.sql, "path": path, "max_rows": self.rules.export_rows}
                out = await self.tool(server, "export_csv", args, lambda: mcp_client.export_csv(server, g1.sql, path, self.rules.export_rows, res.get("masked") or [], headers))
                if out is None:
                    # 外部 MCP Server 没有导出工具：用查询工具取回后在执行器里写 CSV（上限 5000 行）
                    cap = min(self.rules.export_rows, 5000)
                    full = await mcp_client.query(server, g1.sql, cap)
                    rows, _ = harness.mask_rows(full["columns"], full["rows"], self.rules, g1.tables, g1.mask_columns)
                    Path(path).parent.mkdir(parents=True, exist_ok=True)
                    with open(path, "w", newline="", encoding="utf-8-sig") as f:
                        w = csv.writer(f)
                        w.writerow(headers if len(headers) == len(full["columns"]) else [c["name"] for c in full["columns"]])
                        w.writerows([["" if v is None else v for v in r] for r in rows])
                    out = {"path": path, "rows": len(rows), "truncated": bool(full.get("truncated"))}
                name = f"明细_{stamp}.csv"
                await self.emit({"type": "artifact", "name": name, "path": out["path"], "mime": "text/csv", "rows": out["rows"]})
                table["csv"] = {"path": out["path"], "name": name, "rows": out["rows"], "capped": bool(out.get("truncated"))}
                if out.get("truncated"):
                    self.notes.append(f"CSV 已达到导出上限 {out['rows']} 行")
            except Exception as e:
                self.notes.append(f"CSV 导出失败：{str(e)[:200]}")
        return table

    async def _render(self) -> dict:
        async with self.step("render", "整理图表与表格") as d:
            intent, pref = self.slots["intent"], self.slots.get("chart_pref")
            steps = {s["id"]: s for s in self.plan["steps"]}
            name = self.metrics[0]["name"] if self.metrics else ""
            unit = self.metrics[0].get("unit") or "" if self.metrics else ""
            additive = bool(self.plan.get("additive", True))
            # 图表与关键数字的整理逻辑在 charts.build_view 里，收藏的「重新取数」复用同一份
            view = charts.build_view(self.plan["steps"], self.results, intent, pref, name, unit, additive, self.time_range, self.plan.get("combine"))
            chart_list, kpis = view["charts"], view["kpis"]
            table = await self._detail_table(*view["detail"]) if view["detail"] else None
            # 明细意图但规划成了聚合：把第一份结果当表格展示，保证用户看得到数据
            if intent == "detail" and table is None and self.results:
                sid, res = next(iter(self.results.items()))
                table = await self._detail_table(steps.get(sid) or {"title": "查询结果"}, {**res, "bound_sql": ""})
            d.update({"charts": [{"id": c["id"], "type": c["type"], "title": c["title"], "points": len(c["categories"])} for c in chart_list],
                      "kpis": kpis, "table": {"rows": table["shown"], "total": table["total"], "csv": bool(table.get("csv"))} if table else None})
            return {"charts": chart_list, "kpis": kpis, "table": table, "kpi_meta": {"name": name, "unit": unit, "additive": additive}}

    # ------------------------------------------------------------------ ⑨ 分析建议与话术

    def _filters_view(self) -> list[dict]:
        out = []
        for f in self.plan.get("applied_filters") or []:
            label = f.get("label") or f"{f.get('column')} {f.get('op') or '='} {f.get('value')}"
            out.append({"table": f.get("table") or "", "column": f.get("column"), "op": f.get("op") or "=", "value": f.get("value"),
                        "label": label, "source": f.get("source") if f.get("source") in ("user", "memory", "default") else "user"})
        for a in dict.fromkeys(self.applied):
            if a.startswith("行级过滤"):
                out.append({"table": "", "column": "", "op": "", "value": "", "label": a, "source": "harness"})
        return out

    async def _write_insight(self, user: str, stream: bool = True) -> tuple[str, str, list[str]]:
        """调主 Agent 的模型写回答、分析建议和猜你想问。stream=False 时不把文字实时发给前端（等回答审核有了结论再给）"""
        async def emit_delta(block: str, text: str):
            await self.emit({"type": "delta", "block": "answer" if block == "answer" else "insight", "text": text})

        ts = TagStream(emit_delta) if stream else None
        res = await llm.complete(self.models, prompts.INSIGHT_SYSTEM, [{"role": "user", "content": user}], on_text=ts.feed if ts else None,
                                 effort=self.effort("insight"), max_tokens=3000, cancel=self.cancel, timeout=240)
        await self.emit(self.usage.add(res, "insight"))
        text = res.text or ""
        m = re.search(r"<answer>(.*?)</answer>", text, re.S)
        answer = (m.group(1) if m else re.split(r"<insights>", text)[0]).strip()
        m = re.search(r"<insights>(.*?)(?:</insights>|<guess>|$)", text, re.S)
        insights = m.group(1).strip() if m else ""
        guess: list[str] = []
        m = re.search(r"<guess>(.*?)(?:</guess>|$)", text, re.S)
        if m:
            try:
                guess = [str(x).strip() for x in llm.extract_json(m.group(1)) if str(x).strip()][:3]
            except Exception:
                guess = [x.strip(" -\"'，,[]") for x in m.group(1).splitlines() if x.strip(" -\"'，,[]")][:3]
        return answer, insights, guess

    async def _insight(self, view: dict) -> dict:
        s, tr = self.slots, self.time_range
        answer = insights = ""
        guess: list[str] = []
        reviewers = self._reviewers("answer_review")
        written = False
        async with self.step("insight", "生成分析建议与话术") as d:
            parts = []
            steps = {st["id"]: st for st in self.plan["steps"]}
            for sid, res in self.results.items():
                st = steps.get(sid) or {}
                rows = 12 if st.get("purpose") == "detail" else 40
                parts.append(charts.digest(f"{st.get('title') or sid}（{st.get('purpose')}）", res, rows))
            kpi_text = "；".join(f"{k['label']} {charts.fmt_num(k['value']) if not isinstance(k['value'], str) else k['value']}{k.get('unit') or ''}"
                                + (f"（{k['sub']}）" if k.get("sub") else "") for k in view["kpis"]) or "无"
            metric_text = "\n".join(f"- {m['name']}（{'AI 生成的口径' if m.get('is_new') else '指标库口径'}）：{m.get('caliber') or '无'}" for m in self.metrics) or "无"
            table = view.get("table")
            table_text = f"明细共 {table['total']} 行，页面展示前 {table['shown']} 行" + ("，已提供完整 CSV 下载" if table.get("csv") else "") if table else "无"
            skills = "\n\n".join(f"#### {k['name']}\n{(k.get('content') or '')[:1500]}" for k in self.skills) or "（无）"
            # facts：回答审核 Agent 看到的数据（和主 Agent 写回答时依据的一样，不带知识库片段和 Skill）
            facts = (f"【用户问题】{s['rewritten']}\n【意图】{INTENT_CN[s['intent']]}\n"
                     f"【时间范围】{(tr['start'] + ' ~ ' + tr['end'] + '（' + tr['label'] + '）') if tr else '未限定'}\n"
                     f"【生效的筛选】{'；'.join(f['label'] for f in self._filters_view()) or '无'}\n【指标口径】\n{metric_text}\n"
                     f"【关键数字】{kpi_text}\n【明细】{table_text}\n【需要告知用户的说明】{'；'.join(dict.fromkeys(self.notes)) or '无'}\n\n"
                     f"【查询结果】\n" + "\n\n".join(parts))
            user = f"【上文】\n{self._history_text()}\n\n" + facts + f"\n\n【知识库片段】\n{self._memory_text()}\n\n【分析方法（Skill）】\n{skills}"
            fallback = kpi_text if kpi_text != "无" else table_text
            try:
                # 有回答审核 Agent 时先不流式：等审核有了结论再把文字给用户
                answer, insights, guess = await self._write_insight(user, stream=not reviewers)
                written = True
            except llm.LLMError as e:
                # 数据已经查出来了：分析建议失败不应该让整轮白跑
                self.notes.append(f"分析建议生成失败：{e}")
                answer = f"已完成查询。{fallback}"
            d.update({"answer_chars": len(answer), "insight_chars": len(insights), "guess": guess})

        if reviewers and written:
            answer, insights, guess = await self._answer_review(reviewers, user, facts, fallback, answer, insights, guess)

        return {"version": 1, "intent": s["intent"], "question": self.question, "rewritten": s["rewritten"], "answer": answer,
                "time_range": tr, "filters": self._filters_view(), "metrics": self.metrics, "kpis": view["kpis"], "charts": view["charts"],
                "sql_steps": self.sql_steps, "combine": self.combine_info, "kpi_meta": view.get("kpi_meta"), "table": view["table"],
                "insight": {"text": insights}, "guess": guess,
                "skills_used": [k["name"] for k in self.skills], "memory_used": self._memory_used(), "notes": list(dict.fromkeys(self.notes)),
                "reviews": self.reviews}
