"""不属于问数主链路的单次模型调用：上下文总结、AI 读取 SQL 登记指标。"""
from __future__ import annotations

import json
import re
import time

from .. import llm, prompts


async def summarize(body: dict) -> dict:
    turns = body.get("turns") or []
    blocks = []
    for i, t in enumerate(turns, 1):
        lines = [f"### 第 {i} 问（{t.get('intent') or ''}）", f"问题：{t.get('rewritten') or t.get('question')}"]
        if t.get("answer"):
            lines.append(f"回答：{str(t['answer'])[:1200]}")
        dg = t.get("result_digest") or {}
        if dg.get("kpis"):
            lines.append("关键数字：" + "；".join(f"{k.get('label')} {k.get('value')}{k.get('unit') or ''}" + (f"（{k.get('sub')}）" if k.get("sub") else "") for k in dg["kpis"]))
        for c in (dg.get("charts") or [])[:3]:
            pts = "，".join(f"{x}={y}" for x, y in list(zip(c.get("categories") or [], ((c.get("series") or [{}])[0].get("data") or [])))[:20])
            lines.append(f"图表「{c.get('title')}」：{pts}")
        if dg.get("table"):
            lines.append(f"明细：共 {dg['table'].get('total')} 行，字段 {('、'.join(dg['table'].get('columns') or []))[:300]}")
        if t.get("insights"):
            lines.append(f"分析建议：{str(t['insights'])[:1000]}")
        if t.get("error"):
            lines.append(f"执行失败：{t['error'][:300]}")
        blocks.append("\n".join(lines))
    report = body.get("kind") == "report"
    user = (f"【报表标题】{body.get('title') or ''}\n\n【报表里的组件】\n" if report
            else f"【会话标题】{body.get('title') or ''}\n\n【问答记录】\n") + "\n\n".join(blocks)
    usage = llm.Usage()
    t0 = time.time()
    res = await llm.complete(body.get("models") or [], prompts.REPORT_SUMMARY_SYSTEM if report else prompts.SUMMARY_SYSTEM,
                             [{"role": "user", "content": user}], effort="medium", max_tokens=2500 if report else 5000, timeout=240)
    usage.add(res, "summary")
    text = (res.text or "").strip()
    text = re.sub(r"^```(?:markdown)?\s*|\s*```$", "", text).strip()
    m = re.search(r"^#\s+(.+)$", text, re.M)
    return {"title": (m.group(1).strip() if m else body.get("title") or "会话总结")[:60], "summary": text,
            "usage": usage.dict(), "duration_ms": int((time.time() - t0) * 1000)}


TYPE_CN = {"atomic": "原子", "derived": "派生", "composite": "复合"}


def link_depends(codes: list[str], deps: list[list[str]], known: set[str]) -> list[list[dict]]:
    """
    把模型给的依赖编码换成引用：已有指标 → {"code": 编码}；本次识别出的其他指标 → {"index": 下标}。
    对不上的、引用自己的丢掉；先认已有指标（编码和已有的撞了时，本次那条登记会因编码重复失败）。
    类型是否符合（派生→原子、复合→派生）由后端按规则再校验。
    """
    pos: dict[str, int] = {}
    for i, c in enumerate(codes):
        if c and c not in pos:
            pos[c] = i
    out = []
    for i, ds in enumerate(deps):
        refs, seen = [], set()
        for c in ds:
            if c in known:
                ref = ("code", c)
            elif c in pos and pos[c] != i:
                ref = ("index", pos[c])
            else:
                continue
            if ref not in seen:
                seen.add(ref)
                refs.append({ref[0]: ref[1]})
        out.append(refs)
    return out


async def extract_metrics(body: dict) -> dict:
    """AI 读取 SQL 自动登记指标：返回指标元数据草稿（不落库，由用户确认后登记）"""
    sql = (body.get("sql") or "").strip()
    if not sql:
        return {"metrics": [], "usage": llm.Usage().dict(), "duration_ms": 0}
    existing = (body.get("existing") or [])[:400]
    tables = body.get("tables") or []
    user = (f"【SQL 方言】{body.get('ds_type') or '未知'}\n【补充说明】{body.get('hint') or '（无）'}\n\n【SQL】\n{sql[:12000]}\n\n"
            f"【已有指标】（编码｜名称｜类型）\n"
            + ("\n".join(f"- {m.get('code')}｜{m.get('name')}｜{TYPE_CN.get(m.get('metric_type'), '未知')}" for m in existing) or "（无）"))
    if tables:
        user += "\n\n【表结构】\n" + json.dumps(tables, ensure_ascii=False)[:6000]
    known = {str(m.get("code")) for m in existing if m.get("code")}

    def parse(data):
        if not isinstance(data, dict) or not isinstance(data.get("metrics"), list):
            raise ValueError("需要 {\"metrics\": [...]}")
        out, raw_codes, raw_deps = [], [], []
        for m in data["metrics"]:
            if not isinstance(m, dict) or not m.get("name"):
                continue
            code = str(m.get("code") or "").strip()
            out.append({"name": str(m["name"])[:120], "code": code if re.fullmatch(r"[A-Za-z][A-Za-z0-9_]{1,62}", code) else "",
                        "metric_type": m.get("metric_type") if m.get("metric_type") in ("atomic", "derived", "composite") else "atomic",
                        "unit": str(m.get("unit") or "")[:30],
                        "period": m.get("period") if m.get("period") in ("day", "week", "month", "quarter", "year", "realtime") else "day",
                        "domain": str(m.get("domain") or "")[:60], "dimensions": [str(x) for x in m.get("dimensions") or [] if x][:30],
                        "source_tables": [str(x) for x in m.get("source_tables") or [] if x][:10], "time_column": str(m.get("time_column") or "")[:120],
                        "caliber": str(m.get("caliber") or "")[:2000], "caliber_sql": str(m.get("caliber_sql") or ""),
                        "synonyms": [str(x) for x in m.get("synonyms") or [] if x][:10]})
            raw_codes.append(code)
            deps = m.get("depends_on")
            raw_deps.append([str(x).strip() for x in deps if isinstance(x, (str, int)) and str(x).strip()][:20] if isinstance(deps, list) else [])
        for i, refs in enumerate(link_depends(raw_codes, raw_deps, known)):
            out[i]["depends_on"] = refs
        return out

    usage = llm.Usage()
    t0 = time.time()
    model = body.get("model")
    metrics = await llm.complete_json([model] if model else body.get("models") or [], prompts.METRIC_EXTRACT_SYSTEM, user, parse=parse,
                                      usage=usage, purpose="metric_register", effort="medium", max_tokens=8000, timeout=280)
    return {"metrics": metrics, "usage": usage.dict(), "duration_ms": int((time.time() - t0) * 1000)}
