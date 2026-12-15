"""
问数评测：评测模型按维度给一次问数打分。
有标准 SQL 时先由程序执行标准 SQL 与主 Agent 的 SQL，比对结果是否一致（result_match），把这个硬证据交给评测模型。
"""
from __future__ import annotations

import json
import time

from .. import harness, llm, mcp_client, prompts

DIMS = [("intent", "意图识别", 15), ("caliber", "指标与口径", 20), ("sql", "SQL 正确性", 30), ("data", "数据准确性", 20), ("answer", "话术与建议", 15)]


def _norm(v):
    if v is None:
        return ""
    if isinstance(v, bool):
        return "1" if v else "0"
    if isinstance(v, (int, float)):
        return f"{round(float(v), 4):.4f}".rstrip("0").rstrip(".")
    s = str(v).strip()
    try:
        return f"{round(float(s), 4):.4f}".rstrip("0").rstrip(".")
    except Exception:
        return s


def _rowset(res: dict) -> set:
    """行集合：忽略列名、列顺序与行顺序"""
    return {tuple(sorted(_norm(v) for v in r)) for r in res.get("rows") or []}


def compare(expected: dict, actuals: list[dict]) -> str:
    """标准 SQL 的结果与主 Agent 任意一步的结果一致即视为一致；标量结果只要数值出现在实际结果里即可"""
    exp_rows = expected.get("rows") or []
    if not exp_rows:
        return "match" if any(not (a.get("rows") or []) for a in actuals) else "mismatch"
    if len(exp_rows) == 1 and len(exp_rows[0]) == 1:
        target = _norm(exp_rows[0][0])
        return "match" if any(target in {_norm(v) for r in (a.get("rows") or []) for v in r} for a in actuals) else "mismatch"
    es = _rowset(expected)
    for a in actuals:
        rs = _rowset(a)
        if rs == es:
            return "match"
        # 实际结果多带了列（如中文名称列）：标准结果的每一行都是实际某一行的子集也算一致
        if len(es) == len(rs) and all(any(set(e) <= set(r) for r in rs) for e in es):
            return "match"
    return "mismatch"


async def _result_match(body: dict) -> tuple[str, str]:
    expected, server = body.get("expected") or {}, body.get("server")
    exp_sql = (expected.get("sql") or "").strip()
    if not exp_sql or not server:
        return "unknown", ""
    rules = harness.build_rules(body.get("harness"), body.get("user"))
    try:
        g = harness.guard_sql(exp_sql, server.get("ds_type"), rules, default_db=server.get("database") or "", limit=5000)
        if not g.ok:
            return "unknown", "标准 SQL 没有通过校验：" + "；".join(g.violations)
        exp = await mcp_client.query(server, g.sql, 5000)
    except Exception as e:
        return "unknown", f"标准 SQL 执行失败：{str(e)[:300]}"
    actuals = []
    for s in (body.get("turn") or {}).get("sql_steps") or []:
        sql = (s.get("sql") or "").strip()
        if not sql:
            continue
        try:
            actuals.append(await mcp_client.query(server, sql, 5000))
        except Exception:
            continue
    if not actuals:
        return "mismatch", "主 Agent 没有可执行的 SQL 结果"
    m = compare(exp, actuals)
    note = f"标准 SQL 返回 {exp['row_count']} 行；主 Agent 各步返回 {[a['row_count'] for a in actuals]} 行"
    return m, note


def _parse(pass_score: int):
    def parse(data):
        if not isinstance(data, dict):
            raise ValueError("需要一个 JSON 对象")
        got = {str(d.get("key")): d for d in data.get("dimensions") or [] if isinstance(d, dict)}
        dims = []
        for key, name, _ in DIMS:
            d = got.get(key) or {}
            try:
                sc = max(0.0, min(100.0, float(d.get("score"))))
            except Exception:
                raise ValueError(f"dimensions 里缺少 {key} 的分数")
            dims.append({"key": key, "name": name, "score": round(sc, 1), "comment": str(d.get("comment") or "")[:500]})
        # 综合分以各维度加权为准，不直接采信模型自己算的总分
        score = round(sum(d["score"] * w for d, (_, _, w) in zip(dims, DIMS)) / 100, 1)
        issues = [{"severity": i.get("severity") if i.get("severity") in ("high", "medium", "low") else "medium",
                   "step": str(i.get("step") or "")[:20], "description": str(i.get("description") or "")[:600]}
                  for i in data.get("issues") or [] if isinstance(i, dict) and i.get("description")]
        return {"score": score, "passed": score >= pass_score, "dimensions": dims, "summary": str(data.get("summary") or "")[:1500],
                "issues": issues, "suggestions": [str(s)[:500] for s in data.get("suggestions") or [] if s][:8],
                "improved_reply": str(data.get("improved_reply") or "")[:4000]}
    return parse


async def judge(body: dict) -> dict:
    t0 = time.time()
    turn = body.get("turn") or {}
    expected = body.get("expected") or {}
    pass_score = int(body.get("pass_score") or 60)
    match, note = await _result_match(body)
    exp_text = "（没有提供期望答案，按业务常识与问题本身评判）"
    if expected.get("intent") or expected.get("sql") or expected.get("notes"):
        exp_text = (f"期望意图：{expected.get('intent') or '未指定'}\n标准 SQL：\n{(expected.get('sql') or '（无）')[:3000]}\n"
                    f"答案要点：{expected.get('notes') or '（无）'}")
    match_text = {"match": "一致", "mismatch": "不一致", "unknown": "未比对"}[match] + (f"（{note}）" if note else "")
    user = (f"【及格分】{pass_score}\n\n【被评测的问数回合】\n{json.dumps(turn, ensure_ascii=False, indent=1)[:14000]}\n\n"
            f"【期望】\n{exp_text}\n\n【程序比对：实际结果与标准 SQL 结果】{match_text}\n\n"
            f"【补充的评测标准】\n{(body.get('criteria') or '（无）')[:3000]}")
    usage = llm.Usage()
    model = body.get("model")
    out = await llm.complete_json([model] if model else [], prompts.JUDGE_SYSTEM, user, parse=_parse(pass_score), usage=usage,
                                  purpose="judge", effort="medium", max_tokens=4000, timeout=240)
    if match == "mismatch":
        # 程序比对不一致是硬证据：数据准确性维度封顶，综合分重算
        for d in out["dimensions"]:
            if d["key"] == "data":
                d["score"] = min(d["score"], 40.0)
        out["score"] = round(sum(d["score"] * w for d, (_, _, w) in zip(out["dimensions"], DIMS)) / 100, 1)
        out["passed"] = out["score"] >= pass_score
    return {**out, "result_match": match, "match_note": note, "usage": usage.dict(), "duration_ms": int((time.time() - t0) * 1000)}
