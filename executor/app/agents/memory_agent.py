"""
记忆 Agent（第二类 Agent）——唯一会给出「大模型记忆库」改动的地方，与问数主 Agent 完全分开：
独立的接口（/memory/reflect、/memory/merge、/memory/propose）、独立的提示词、独立的用量记录。
它只产出改动建议（ops），真正落库、留版本、建索引由后端的 MemoryAgentService 完成。

- reflect：读最近的问数回合，沉淀可复用的经验（术语映射、口径、SQL 范式、纠错、偏好）；
- merge  ：用户更新了某条记忆，而大模型库里对应条目已经迭代过，合并两者（以人工为准）；
- propose：RSI 中依据评测失败用例提出候选记忆。
"""
from __future__ import annotations

import asyncio
import json
import time

from .. import embedding, knowledge, llm, prompts

CATEGORIES = ("term", "caliber", "sql_pattern", "filter_rule", "correction", "preference", "schema_note", "note")


def _parse_ops(data) -> list[dict]:
    if not isinstance(data, dict) or not isinstance(data.get("ops"), list):
        raise ValueError("需要 {\"ops\": [...]}")
    ops = []
    for o in data["ops"]:
        if not isinstance(o, dict):
            continue
        op = str(o.get("op") or "noop").lower()
        if op not in ("add", "update", "merge"):
            continue
        title, content = str(o.get("title") or "").strip(), str(o.get("content") or "").strip()
        if not title or not content:
            continue
        try:
            conf = max(0.0, min(1.0, float(o.get("confidence", 0.7))))
        except Exception:
            conf = 0.7
        tid = o.get("target_id")
        try:
            tid = int(tid) if tid not in (None, "", "null") else None
        except Exception:
            tid = None
        ops.append({"op": op if tid or op == "add" else "add", "target_id": tid, "title": title[:200], "content": content[:6000],
                    "category": o.get("category") if o.get("category") in CATEGORIES else "note",
                    "tags": [str(t)[:30] for t in o.get("tags") or [] if t][:8], "confidence": conf, "reason": str(o.get("reason") or "")[:500]})
    return ops


def _related(space_id: str, queries: list[str], user_stores: list[str], llm_stores: list[str]) -> str:
    """已有的相关条目：让记忆 Agent 知道哪些已经记过、哪些是人工的权威说法"""
    seen: dict[tuple, dict] = {}
    for q in queries[:6]:
        if not q:
            continue
        vec = embedding.embed_query(q)
        for stores in (user_stores, llm_stores):
            if not stores:
                continue
            for h in knowledge.search_vec(space_id, vec, ["memory"], stores, ["active"], 5):
                if h["score"] < 0.3:
                    continue
                key = (h["owner"], h["ref_id"])
                if key not in seen or h["score"] > seen[key]["score"]:
                    seen[key] = h
    if not seen:
        return "（没有相关条目）"
    lines = []
    for h in sorted(seen.values(), key=lambda x: (0 if x["owner"] == "user" else 1, -x["score"]))[:14]:
        tag = "【人工】" if h["owner"] == "user" else "【大模型】"
        meta = h.get("meta") or {}
        lines.append(f"{tag} id={h['ref_id']}《{h['title']}》（分类 {meta.get('category') or 'note'}）：{(h['text'] or '')[:700]}")
    return "\n".join(lines)


def _turn_text(t: dict) -> str:
    parts = [f"### 回合 {t.get('id')}（意图：{t.get('intent')}；状态：{t.get('status')}）", f"问题：{t.get('question')}"]
    if t.get("rewritten") and t.get("rewritten") != t.get("question"):
        parts.append(f"改写后的问题：{t['rewritten']}")
    if t.get("metrics"):
        parts.append("指标：" + "；".join(f"{m.get('name')}（口径：{(m.get('caliber') or '无')[:200]}，来源：{m.get('source') or ''}）" for m in t["metrics"]))
    if t.get("time_range"):
        parts.append(f"时间范围：{t['time_range'].get('start')} ~ {t['time_range'].get('end')}")
    if t.get("filters"):
        parts.append("筛选：" + "；".join(str(f.get("label") or f) for f in t["filters"]))
    for s in t.get("sql_steps") or []:
        parts.append(f"SQL（{s.get('purpose')}，返回 {s.get('rows')} 行）：\n{(s.get('sql') or '')[:1500]}")
    if t.get("error"):
        parts.append(f"错误：{t['error'][:500]}")
    if t.get("answer"):
        parts.append(f"回答：{t['answer'][:600]}")
    if t.get("rating") is not None or t.get("feedback"):
        parts.append(f"用户反馈：{'赞' if t.get('rating') == 1 else '踩' if t.get('rating') == -1 else '无评分'}" + (f"；{t['feedback']}" if t.get("feedback") else ""))
    return "\n".join(parts)


async def _ask(models: list[dict], system: str, user: str, parse, purpose: str, extra: str = "", max_tokens: int = 4000) -> tuple:
    usage = llm.Usage()
    t0 = time.time()
    if extra:
        user += f"\n\n【空间管理员的补充要求】\n{extra[:2000]}"
    data = await llm.complete_json(models, system, user, parse=parse, usage=usage, purpose=purpose, effort="medium", max_tokens=max_tokens, timeout=240)
    return data, usage.dict(), int((time.time() - t0) * 1000)


async def reflect(body: dict) -> dict:
    turns = body.get("turns") or []
    if not turns:
        return {"ops": [], "usage": llm.Usage().dict(), "duration_ms": 0}
    cfg = body.get("agent_config") or {}
    related = await asyncio.to_thread(_related, body.get("space_id") or "", [t.get("rewritten") or t.get("question") or "" for t in turns],
                                      body.get("user_store_ids") or [], body.get("llm_store_ids") or [])
    user = "【最近的问数回合】\n" + "\n\n".join(_turn_text(t) for t in turns) + f"\n\n【知识库里已有的相关条目】\n{related}"
    ops, usage, dur = await _ask(body.get("models") or [], prompts.MEMORY_REFLECT_SYSTEM, user, _parse_ops, "reflect", cfg.get("extraPrompt") or "")
    return {"ops": ops, "usage": usage, "duration_ms": dur}


async def merge(body: dict) -> dict:
    human, cur = body.get("human") or {}, body.get("llm") or {}

    def parse(data):
        if not isinstance(data, dict) or not str(data.get("content") or "").strip():
            raise ValueError("需要 {\"title\": \"\", \"content\": \"\", \"reason\": \"\"}")
        return {"title": str(data.get("title") or human.get("title") or "")[:200], "content": str(data["content"])[:8000], "reason": str(data.get("reason") or "")[:500]}

    user = f"【人工】《{human.get('title')}》\n{human.get('content') or ''}\n\n【大模型】《{cur.get('title')}》\n{cur.get('content') or ''}"
    out, usage, dur = await _ask(body.get("models") or [], prompts.MEMORY_MERGE_SYSTEM, user, parse, "merge")
    return {**out, "usage": usage, "duration_ms": dur}


async def propose(body: dict) -> dict:
    failures = body.get("failures") or []
    if not failures:
        return {"ops": [], "usage": llm.Usage().dict(), "duration_ms": 0}
    cfg = body.get("agent_config") or {}
    related = await asyncio.to_thread(_related, body.get("space_id") or "", [str(f.get("question") or "") for f in failures],
                                      body.get("user_store_ids") or [], body.get("llm_store_ids") or [])
    blocks = []
    for i, f in enumerate(failures[:8], 1):
        act, jd = f.get("actual") or {}, f.get("judge") or {}
        blocks.append(
            f"### 失败用例 {i}（case_id={f.get('case_id')}）\n问题：{f.get('question')}\n期望意图：{f.get('expected_intent') or '未指定'}\n"
            f"标准 SQL：\n{(f.get('expected_sql') or '（无）')[:1800]}\n答案要点：{f.get('expected_notes') or '（无）'}\n"
            f"实际意图：{act.get('intent')}\n实际 SQL：\n{str(act.get('sql') or '（无）')[:1800]}\n实际回答：{str(act.get('answer') or '')[:500]}\n"
            f"评测得分：{jd.get('score')}；结论：{jd.get('summary')}\n问题：{json.dumps(jd.get('issues') or [], ensure_ascii=False)[:800]}\n"
            f"改进意见：{json.dumps(jd.get('suggestions') or [], ensure_ascii=False)[:600]}")
    user = "【评测失败的用例】\n" + "\n\n".join(blocks) + f"\n\n【知识库里已有的相关条目】\n{related}"
    ops, usage, dur = await _ask(body.get("models") or [], prompts.MEMORY_PROPOSE_SYSTEM, user, _parse_ops, "propose", cfg.get("extraPrompt") or "", 5000)
    return {"ops": [{**o, "op": "add", "target_id": None} for o in ops][:5], "usage": usage, "duration_ms": dur}
