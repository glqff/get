"""
指标治理（执行器侧，纯计算 + 一次模型调用）：

1. auto_parse：按提问频次自动解析指标。
   后端把某一天（T）问数记录里「指标库没有、由 AI 临时给出口径」的指标出现记录发过来，这里：
   - 把口径 SQL 规整成「口径指纹」（去注释 / 别名 / 大小写，AND 条件排序），同指纹 = 同口径，据此归并；
   - 统计每个口径的提问人数（UV）、提问次数、同一人最多问了几次，按阈值判定是否达标；
   - 已有指标里有同指纹的 → 同口径已存在，不再解析；
   - 达标且没有同口径的 → 连同「名字相近 / 同表同聚合」的已有指标一起交给模型：
     模型再判断一次是否其实同口径（写法不同），不同口径时给出能区分的名字与口径说明（如「GMV」与「风控GMV」）；
   - 最后用程序兜底：名字不与已有指标、本批次其他新指标重名，改写后的口径如果撞上已有指标的指纹，按同口径处理。
. breakdown：报表里的指标图表取数——同一份数据（同一数据源、同一来源表）的几个指标，各自的口径 SQL 改写成「按若干维度汇总」，
   经 Harness 校验后执行，再按维度值合并成一张表；交叉表的小计 / 总计按更粗的维度组合另外查（去重计数、比率不能直接相加）。
"""
from __future__ import annotations

import asyncio
import hashlib
import json
import re
import time
from collections import Counter
from datetime import date, timedelta
from typing import Any

import sqlglot
from sqlglot import exp

from . import harness, llm, mcp_client, prompts

TF = "{time_filter}"
_TF_TOKEN = "get_time_filter_"


def _dialect(ds_type: str | None) -> str | None:
    t = (ds_type or "").lower()
    if t == "jdbc":
        return None  # JDBC 数据源没配方言：通用 SQL
    return harness.DIALECTS.get(t, "mysql")


# ------------------------------------------------------------------ 口径指纹

def _loose(sql: str) -> str:
    s = re.sub(r"--[^\n]*|/\*.*?\*/", " ", sql or "", flags=re.S)
    s = s.replace("`", "").replace('"', "'")
    s = re.sub(r"\s+", " ", s).strip().rstrip(";").lower()
    return re.sub(r"\s+as\s+[a-z_][a-z0-9_]*", "", s)


def canonical(sql: str, ds_type: str | None = None) -> str:
    """规整后的口径 SQL：只差写法（别名、大小写、空白、条件顺序、单表时的表别名）的两条 SQL 规整后相同"""
    raw = (sql or "").strip().rstrip(";")
    if not raw:
        return ""
    try:
        tree = sqlglot.parse_one(raw.replace(TF, f"{_TF_TOKEN} = 1"), read=_dialect(ds_type))
    except Exception:
        return _loose(raw)
    if isinstance(tree, exp.Select):
        tree.set("expressions", [e.this if isinstance(e, exp.Alias) else e for e in tree.expressions])
        tables = list(tree.find_all(exp.Table))
        if len(tables) == 1 and not tree.args.get("joins"):
            tables[0].set("alias", None)
            for c in tree.find_all(exp.Column):
                c.set("table", None)
        where = tree.args.get("where")
        if where is not None:
            conds = list(where.this.flatten()) if isinstance(where.this, exp.And) else [where.this]
            conds.sort(key=lambda c: c.sql(dialect="mysql").lower())
            tree.set("where", exp.Where(this=exp.and_(*[c.copy() for c in conds])) if len(conds) > 1 else exp.Where(this=conds[0].copy()))
    for ident in tree.find_all(exp.Identifier):
        ident.set("this", str(ident.this).lower())
        ident.set("quoted", False)
    try:
        return tree.sql(dialect="mysql", comments=False)
    except Exception:
        return _loose(raw)


def fingerprint(sql: str, ds_type: str | None = None) -> str:
    c = canonical(sql, ds_type)
    return hashlib.sha1(c.encode("utf-8")).hexdigest() if c else ""


def _signature(sql: str, ds_type: str | None = None) -> tuple[str, str]:
    """(主表, 第一个聚合表达式)：用来找「同一张表、同样的聚合」的近似口径"""
    try:
        tree = sqlglot.parse_one((sql or "").replace(TF, f"{_TF_TOKEN} = 1"), read=_dialect(ds_type))
    except Exception:
        return "", ""
    t = tree.find(exp.Table)
    table = ".".join(p for p in [t.args.get("db") and t.args["db"].name, t.name] if p).lower() if t else ""
    agg = tree.find(exp.AggFunc)
    if agg is not None:
        agg = agg.copy()
        for c in agg.find_all(exp.Column):
            c.set("table", None)
    return table, agg.sql(dialect="mysql").lower() if agg is not None else ""


# ------------------------------------------------------------------ 名字相似度

def norm_name(s: str | None) -> str:
    return re.sub(r"[\s_\-·•（）()【】\[\]、，,。.:：/]+", "", (s or "").lower())


def _bigrams(s: str) -> set[str]:
    s = norm_name(s)
    return {s[i:i + 2] for i in range(len(s) - 1)} or ({s} if s else set())


def name_sim(a: str, b: str) -> float:
    A, B = _bigrams(a), _bigrams(b)
    if not A or not B:
        return 0.0
    j = len(A & B) / len(A | B)
    na, nb = norm_name(a), norm_name(b)
    if na and nb and (na in nb or nb in na):
        j = max(j, 0.6)
    return j


# ------------------------------------------------------------------ 自动解析

def _as_list(v) -> list:
    if isinstance(v, list):
        return v
    if isinstance(v, str) and v.strip():
        return [x.strip() for x in re.split(r"[,，、]", v) if x.strip()]
    return []


def _clean_metric(m: dict) -> dict:
    code = str(m.get("code") or "")
    return {
        "name": str(m.get("name") or "")[:120], "code": code if re.fullmatch(r"[A-Za-z][A-Za-z0-9_]{1,62}", code) else "",
        "metric_type": m.get("metric_type") if m.get("metric_type") in ("atomic", "derived", "composite") else "atomic",
        "unit": str(m.get("unit") or "")[:30],
        "period": m.get("period") if m.get("period") in ("day", "week", "month", "quarter", "year", "realtime") else "day",
        "domain": str(m.get("domain") or "")[:60],
        "dimensions": [str(x) for x in _as_list(m.get("dimensions")) if x][:30],
        "source_tables": [str(x) for x in _as_list(m.get("source_tables")) if x][:10],
        "time_column": str(m.get("time_column") or "")[:120],
        "caliber": str(m.get("caliber") or "")[:2000], "caliber_sql": str(m.get("caliber_sql") or ""),
        "synonyms": [str(x) for x in _as_list(m.get("synonyms")) if x][:10],
        "plugin_id": m.get("plugin_id") if isinstance(m.get("plugin_id"), int) else None,
        # 模型给的依赖：已有指标的编码，或本批次其他候选的 key；auto_parse 最后换成引用
        "depends_on": [str(x).strip() for x in (m.get("depends_on") if isinstance(m.get("depends_on"), list) else [])
                       if isinstance(x, (str, int)) and str(x).strip()][:20],
    }


def group_occurrences(occurrences: list[dict], th: dict, ds_type: str | None) -> tuple[list[dict], int]:
    """按口径指纹归并出现记录，统计 UV / 次数 / 单人最多次数，判定是否达标。返回 (候选列表, 没有口径 SQL 的记录数)"""
    uv_gt, count_gt, single_gt = int(th.get("uv_gt", 2)), int(th.get("count_gt", 2)), int(th.get("single_gt", 3))
    groups: dict[str, dict] = {}
    no_sql = 0
    for o in occurrences:
        m = o.get("metric") or {}
        sql = str(m.get("caliber_sql") or "").strip()
        if not sql or not m.get("name"):
            no_sql += 1
            continue
        fp = fingerprint(sql, ds_type)
        g = groups.setdefault(fp, {"fingerprint": fp, "occ": []})
        g["occ"].append(o)
    out = []
    for g in groups.values():
        occ = sorted(g["occ"], key=lambda o: str(o.get("created_at") or ""))
        askers = Counter(str(o.get("asker") or f"turn:{o.get('turn_id')}") for o in occ)
        names = Counter(str((o.get("metric") or {}).get("name") or "").strip() for o in occ)
        name = names.most_common(1)[0][0]
        rep = next(o for o in reversed(occ) if str(o["metric"].get("name") or "").strip() == name)
        uv, cnt, top = len(askers), len(occ), max(askers.values())
        qualified = (uv > uv_gt and cnt > count_gt) or top > single_gt
        reason = (f"{uv} 人问了 {cnt} 次" + (f"，同一人最多问了 {top} 次" if top > 1 else "")
                  + ("，达到自动解析条件" if qualified else
                     f"，未达到条件（多人：超过 {uv_gt} 人且超过 {count_gt} 次；或单人超过 {single_gt} 次）"))
        seen_q, samples = set(), []
        for o in reversed(occ):
            q = str(o.get("question") or "").strip()
            if q and q not in seen_q:
                seen_q.add(q)
                samples.append({"turnId": o.get("turn_id"), "question": q[:200], "asker": o.get("asker_label") or ""})
            if len(samples) >= 5:
                break
        out.append({"fingerprint": g["fingerprint"], "name": name, "name_variants": [n for n, _ in names.most_common(8) if n],
                    "uv": uv, "ask_count": cnt, "max_user_count": top, "qualified": qualified, "reason": reason,
                    "definition": _clean_metric(rep.get("metric") or {}), "samples": samples})
    out.sort(key=lambda c: (-int(c["qualified"]), -c["uv"], -c["ask_count"]))
    return out, no_sql


def _similar(cand: dict, existing: list[dict], ds_type: str | None, k: int = 5) -> list[dict]:
    """名字相近、或者同一张表同样聚合的已有指标（口径不同的那些才需要区分命名）"""
    table, agg = _signature(cand["definition"]["caliber_sql"], ds_type)
    names = [cand["name"], *cand.get("name_variants", [])]
    scored = []
    for m in existing:
        s = max((name_sim(n, m.get("name") or "") for n in names), default=0.0)
        for syn in _as_list(m.get("synonyms")):
            s = max(s, max((name_sim(n, syn) for n in names), default=0.0) * 0.9)
        if m.get("caliber_sql"):
            t2, a2 = _signature(m["caliber_sql"], ds_type)
            if table and t2 == table:
                s += 0.25 + (0.25 if agg and a2 == agg else 0.0)
        if s >= 0.35:
            scored.append((s, m))
    scored.sort(key=lambda x: -x[0])
    return [m for _, m in scored[:k]]


def _unique_name(name: str, taken: set[str], qualifiers: list[str]) -> str:
    base = name.strip() or "未命名指标"
    if norm_name(base) not in taken:
        return base
    for q in qualifiers:
        q = (q or "").strip()
        if q and q not in base:
            cand = f"{base}（{q}）"
            if norm_name(cand) not in taken:
                return cand
    i = 2
    while norm_name(f"{base}（{i}）") in taken:
        i += 1
    return f"{base}（{i}）"


def _brief(m: dict) -> dict:
    return {"code": m.get("code"), "name": m.get("name"), "domain": m.get("domain") or "", "caliber": (m.get("caliber") or "")[:300],
            "caliber_sql": (m.get("caliber_sql") or "")[:1500], "synonyms": _as_list(m.get("synonyms"))[:8]}


_TYPE_CN = {"atomic": "原子", "derived": "派生", "composite": "复合"}


def _dep_pool(existing: list[dict], limit: int = 300) -> str:
    """可以被依赖的已有指标：原子（派生指标基于它）和派生（复合指标用到它）"""
    lines = [f"- {m.get('code')}｜{m.get('name')}｜{_TYPE_CN[m.get('metric_type')]}｜口径：{(m.get('caliber') or '无')[:80]}"
             for m in existing if m.get("code") and m.get("metric_type") in ("atomic", "derived")]
    return "\n".join(lines[:limit]) or "（无）"


async def _decide(model_specs: list[dict], batch: list[dict], domains: list[str], usage: llm.Usage, dep_pool: str = "（无）") -> dict[str, dict]:
    """交给模型：同口径判断 + 区分命名 + 标准定义 + 依赖。返回 {key: result}"""
    blocks = []
    for c in batch:
        blocks.append({
            "key": c["key"], "问数时的叫法": c["name_variants"], "提问人数": c["uv"], "提问次数": c["ask_count"],
            "提问样例": [s["question"] for s in c["samples"][:3]],
            "问数时 AI 给出的定义": {k: v for k, v in c["definition"].items() if k != "code"},
            "相似的已有指标": [_brief(m) for m in c["similar"]],
            "本批次名字相近的其他新指标": c.get("peers", []),
        })
    user = ("【已有的域】" + ("、".join(domains[:60]) or "（无）") + "\n\n【可作为依赖的已有指标】（编码｜名称｜类型｜口径）\n" + dep_pool
            + "\n\n【待解析的指标】\n" + json.dumps(blocks, ensure_ascii=False, indent=1)[:60000])
    keys = {c["key"] for c in batch}

    def parse(data):
        if not isinstance(data, dict) or not isinstance(data.get("results"), list):
            raise ValueError('需要 {"results": [...]}')
        out = {}
        for r in data["results"]:
            if not isinstance(r, dict) or r.get("key") not in keys:
                continue
            decision = "same" if r.get("decision") == "same" else "new"
            if decision == "new" and not isinstance(r.get("metric"), dict):
                raise ValueError(f"{r.get('key')} 的 decision 为 new 时必须给出 metric")
            out[r["key"]] = {"decision": decision, "same_as": str(r.get("same_as") or ""),
                             "metric": _clean_metric(r.get("metric") or {}),
                             "distinguish": [{"code": str(d.get("code") or ""), "diff": str(d.get("diff") or "")[:300]}
                                             for d in r.get("distinguish") or [] if isinstance(d, dict)],
                             "reason": str(r.get("reason") or "")[:500]}
        missing = keys - set(out)
        if missing:
            raise ValueError("缺少这些指标的结论：" + "、".join(sorted(missing)))
        return out

    return await llm.complete_json(model_specs, prompts.METRIC_AUTO_PARSE_SYSTEM, user, parse=parse, usage=usage,
                                   purpose="metric_auto_parse", effort="medium", max_tokens=12000, timeout=280)


def link_candidate_depends(pending: list[dict], codes: dict) -> None:
    """
    把新登记指标的依赖换成引用：已有指标 → {"code": 编码}；本批次其他候选 → 它也新登记了就是 {"fp": 口径指纹}
    （后端按指纹找到刚登记的指标），它最后判成已有同口径的就指向那个已有指标；对不上的丢掉。
    类型是否符合（派生→原子、复合→派生）由后端按规则再校验。
    """
    by_key = {c["key"]: c for c in pending if c.get("key")}
    for c in pending:
        if c.get("decision") != "created" or not isinstance(c.get("metric"), dict):
            continue
        refs, seen = [], set()
        for d in c["metric"].get("depends_on") or []:
            if isinstance(d, dict):  # 已经是引用：原样保留
                ref = next(((k, d[k]) for k in ("code", "fp") if isinstance(d.get(k), str) and d[k]), None)
                if ref is None or ref == ("fp", c.get("fingerprint")):
                    continue
            elif not isinstance(d, str):
                continue
            elif d in codes:
                ref = ("code", d)
            elif (o := by_key.get(d)) is not None and o is not c and o.get("decision") == "created":
                ref = ("fp", o["fingerprint"])
            elif o is not None and o is not c and o.get("decision") == "same_exists" and o.get("matched_code"):
                ref = ("code", o["matched_code"])
            else:
                continue
            if ref not in seen:
                seen.add(ref)
                refs.append({ref[0]: ref[1]})
        c["metric"]["depends_on"] = refs


async def auto_parse(body: dict) -> dict:
    """
    body: {model, ds_type, thresholds:{uv_gt,count_gt,single_gt}, occurrences:[{turn_id, asker, asker_label, question, created_at, metric}],
           existing:[{id, code, name, domain, caliber, caliber_sql, synonyms, source_tables}], domains:[...]}
    返回: {candidates:[{fingerprint, name, name_variants, uv, ask_count, max_user_count, qualified, decision, matched_code,
                         metric, similar:[{code,name,diff}], add_synonyms, reason, definition, samples}], stats, usage, errors}
    decision: created（新登记）/ same_exists（已有同口径）/ below（未达阈值）/ failed（解析失败）
    """
    t0 = time.time()
    ds_type = body.get("ds_type")
    existing = [m for m in body.get("existing") or [] if m.get("name")]
    cands, no_sql = group_occurrences(body.get("occurrences") or [], body.get("thresholds") or {}, ds_type)
    by_fp: dict[str, dict] = {}
    for m in existing:
        fp = fingerprint(m.get("caliber_sql") or "", ds_type) if m.get("caliber_sql") else ""
        if fp and fp not in by_fp:
            by_fp[fp] = m

    usage, errors = llm.Usage(), []
    pending = []
    for c in cands:
        c.update({"decision": "below", "matched_code": None, "metric": None, "similar": [], "add_synonyms": []})
        hit = by_fp.get(c["fingerprint"])
        if hit:
            c["decision"], c["matched_code"] = "same_exists", hit.get("code")
            known = {norm_name(hit.get("name"))} | {norm_name(s) for s in _as_list(hit.get("synonyms"))}
            if c["qualified"]:
                c["add_synonyms"] = [n for n in c["name_variants"] if norm_name(n) and norm_name(n) not in known][:5]
            c["reason"] += f"；已有同口径指标「{hit.get('name')}」（{hit.get('code')}），不再解析"
        elif c["qualified"]:
            pending.append(c)

    # 交给模型之前先给每个候选找相似指标；本批次里名字相近的新指标互相也要能区分开
    for i, c in enumerate(pending):
        c["key"] = f"c{i + 1}"
        c["similar"] = _similar(c, existing, ds_type)
    for c in pending:
        c["peers"] = [{"key": o["key"], "name": o["name"], "caliber_sql": o["definition"]["caliber_sql"][:600]}
                      for o in pending if o is not c and name_sim(o["name"], c["name"]) >= 0.35]

    decided: dict[str, dict] = {}
    model = body.get("model")
    pool = _dep_pool(existing)
    for start in range(0, len(pending), 6):
        batch = pending[start:start + 6]
        try:
            decided.update(await _decide([model] if model else body.get("models") or [], batch, body.get("domains") or [], usage, pool))
        except Exception as e:
            msg = f"{type(e).__name__}: {str(e)[:300]}"
            errors.append(msg)
            for c in batch:
                c["decision"], c["reason"] = "failed", c["reason"] + f"；模型解析失败：{msg}"

    codes = {m.get("code"): m for m in existing}
    taken = {norm_name(m.get("name")) for m in existing} | {norm_name(s) for m in existing for s in _as_list(m.get("synonyms"))}
    for c in pending:
        r = decided.get(c.get("key", ""))
        if not r:
            continue
        sim_codes = {m.get("code"): m for m in c["similar"]}
        if r["decision"] == "same" and r["same_as"] in codes:
            hit = codes[r["same_as"]]
            c["decision"], c["matched_code"] = "same_exists", hit.get("code")
            known = {norm_name(hit.get("name"))} | {norm_name(s) for s in _as_list(hit.get("synonyms"))}
            c["add_synonyms"] = [n for n in c["name_variants"] if norm_name(n) and norm_name(n) not in known][:5]
            c["reason"] += f"；与已有指标「{hit.get('name')}」口径相同（{r['reason'] or '写法不同'}），不再解析"
            continue
        m = r["metric"]
        if not m["caliber_sql"].strip():
            m["caliber_sql"] = c["definition"]["caliber_sql"]
        for k in ("unit", "time_column", "domain"):
            if not m[k]:
                m[k] = c["definition"][k]
        for k in ("dimensions", "source_tables"):
            if not m[k]:
                m[k] = c["definition"][k]
        # 模型规整后的口径撞上了已有指标：按同口径处理
        hit = by_fp.get(fingerprint(m["caliber_sql"], ds_type))
        if hit:
            c["decision"], c["matched_code"] = "same_exists", hit.get("code")
            c["reason"] += f"；规整后与已有指标「{hit.get('name')}」口径相同，不再解析"
            continue
        table = (m["source_tables"] or [""])[0].split(".")[-1]
        m["name"] = _unique_name(m["name"] or c["name"], taken, [m["domain"], table])
        taken.add(norm_name(m["name"]))
        variants = [n for n in c["name_variants"] if norm_name(n) not in taken and norm_name(n) != norm_name(m["name"])]
        m["synonyms"] = list(dict.fromkeys([*m["synonyms"], *variants]))[:10]
        c["decision"], c["metric"] = "created", m
        c["similar"] = [{"code": d["code"], "name": (sim_codes.get(d["code"]) or {}).get("name") or "", "diff": d["diff"]}
                        for d in r["distinguish"] if d["code"] in sim_codes]
        c["reason"] += "；" + (r["reason"] or "新口径，自动登记")

    link_candidate_depends(pending, codes)

    for c in cands:
        if isinstance(c.get("similar"), list) and c["decision"] != "created":
            c["similar"] = [{"code": m.get("code"), "name": m.get("name"), "diff": ""} for m in c["similar"] if isinstance(m, dict) and "caliber_sql" in m]
        c.pop("key", None)
        c.pop("peers", None)
    stats = {"occurrences": len(body.get("occurrences") or []), "noSql": no_sql, "candidates": len(cands),
             "qualified": sum(1 for c in cands if c["qualified"]), "created": sum(1 for c in cands if c["decision"] == "created"),
             "sameExists": sum(1 for c in cands if c["decision"] == "same_exists" and c["qualified"]),
             "distinguished": sum(1 for c in cands if c["decision"] == "created" and c["similar"]),
             "failed": sum(1 for c in cands if c["decision"] == "failed")}
    return {"candidates": cands, "stats": stats, "usage": usage.dict(), "errors": errors, "duration_ms": int((time.time() - t0) * 1000)}


# ------------------------------------------------------------------ 按天取数（阈值定时任务）

def _col_kind(type_name: str) -> str:
    t = (type_name or "").lower()
    if "datetime" in t or "timestamp" in t:
        return "datetime"
    if "date" in t:
        return "date"
    if any(x in t for x in ("int", "decimal", "numeric", "bigint")):
        return "int"
    return "string"


def _lit(day: str, kind: str) -> str:
    return day.replace("-", "") if kind == "int" else f"'{day}'"


def build_series_sql(caliber_sql: str, time_column: str, start: str, end: str, dimension: str = "", kind: str = "date",
                     ds_type: str | None = None) -> str:
    """把「SELECT 聚合 FROM … WHERE {time_filter} …」改写成按天（再按一个维度）汇总：输出列 dt、[dim]、value"""
    tc = (time_column or "").strip()
    if not tc:
        raise ValueError("指标没有填写时间字段，没法按天取数；请先在指标里补上时间字段，或在任务里填写自定义取数 SQL")
    if TF not in (caliber_sql or ""):
        raise ValueError("口径 SQL 里没有 {time_filter} 占位符，没法套用日期区间；请在任务里填写自定义取数 SQL")
    if kind == "datetime":
        end_next = (date.fromisoformat(end) + timedelta(days=1)).isoformat()
        cond = f"{tc} >= '{start}' AND {tc} < '{end_next}'"
        dt_sql = f"DATE({tc})"
    else:
        cond = f"{tc} >= {_lit(start, kind)} AND {tc} <= {_lit(end, kind)}"
        dt_sql = tc
    d = _dialect(ds_type)
    tree = sqlglot.parse_one(caliber_sql.replace(TF, f"({cond})"), read=d)
    if not isinstance(tree, exp.Select):
        raise ValueError("口径 SQL 不是单条 SELECT，没法自动改写；请在任务里填写自定义取数 SQL")
    if tree.args.get("group") or tree.args.get("having"):
        raise ValueError("口径 SQL 自带分组，没法自动改写成按天汇总；请在任务里填写自定义取数 SQL")
    first = tree.expressions[0]
    value = first.this if isinstance(first, exp.Alias) else first
    dt_expr = sqlglot.parse_one(dt_sql, read=d)
    proj = [exp.alias_(dt_expr.copy(), "dt")]
    groups = [dt_expr.copy()]
    if dimension:
        dim_expr = sqlglot.parse_one(dimension, read=d)
        proj.append(exp.alias_(dim_expr.copy(), "dim"))
        groups.append(dim_expr.copy())
    proj.append(exp.alias_(value.copy(), "value"))
    tree.set("expressions", proj)
    tree.set("limit", None)
    tree.set("order", None)
    tree = tree.group_by(*groups).order_by("dt")
    return tree.sql(dialect=d)


async def series(body: dict) -> dict:
    """
    body: {server, metric:{caliber_sql, time_column, source_tables}, start, end, dimension?, custom_sql?, harness, user, max_rows?}
    返回: {ok, columns, rows, final_sql, error}
    """
    spec = body.get("server") or {}
    ds_type = spec.get("ds_type")
    m = body.get("metric") or {}
    start, end = str(body.get("start") or ""), str(body.get("end") or "")
    out: dict[str, Any] = {"ok": False, "columns": [], "rows": [], "final_sql": "", "error": None}
    t0 = time.time()
    try:
        custom = str(body.get("custom_sql") or "").strip()
        if custom:
            sql = custom.replace("{start}", start).replace("{end}", end)
        else:
            kind, found_tc = "date", False
            tc = str(m.get("time_column") or "").split(".")[-1].lower()
            dim = str(body.get("dimension") or "").split(".")[-1].lower()
            for full in (m.get("source_tables") or [])[:2]:
                try:
                    db, tb = full.split(".", 1) if "." in full else (spec.get("database") or "", full)
                    cols = (await mcp_client.describe(spec, db, tb)).get("columns") or []
                except Exception:
                    continue
                col = next((c for c in cols if str(c.get("name") or "").lower() == tc), None)
                if col and not found_tc:
                    kind, found_tc = _col_kind(str(col.get("type") or col.get("data_type") or "")), True
                dc = next((c for c in cols if dim and str(c.get("name") or "").lower() == dim), None)
                if dc and dc.get("comment") and not out.get("dim_label"):
                    # 维度在卡片里显示字段注释（如「收货省份」），没有注释时显示字段名
                    out["dim_label"] = str(dc["comment"]).strip()[:30]
                if found_tc and (not dim or out.get("dim_label")):
                    break
            sql = build_series_sql(str(m.get("caliber_sql") or ""), str(m.get("time_column") or ""), start, end,
                                   str(body.get("dimension") or ""), kind, ds_type)
        rules = harness.build_rules(body.get("harness"), body.get("user"))
        max_rows = max(1, min(int(body.get("max_rows") or 3000), 5000))
        first = harness.guard_sql(sql, ds_type, rules, default_db=spec.get("database") or "", limit=None)
        meta = await mcp_client.table_meta(spec, first.tables) if first.tables else {}
        g = harness.guard_sql(sql, ds_type, rules, table_meta=meta, default_db=spec.get("database") or "", limit=max_rows)
        out["final_sql"] = g.sql or sql
        if not g.ok:
            out["error"] = "没有通过数据过滤 Harness 的校验：" + "；".join(g.violations)
        else:
            r = await mcp_client.query(spec, g.sql, max_rows)
            out.update({"ok": True, "columns": r["columns"], "rows": r["rows"], "truncated": r.get("truncated", False)})
    except Exception as e:
        out["error"] = str(e)[:1200]
    out["duration_ms"] = int((time.time() - t0) * 1000)
    return out


# ------------------------------------------------------------------ 按维度汇总（报表里的指标图表）

DATE_DIM = "__date"
_IDENT = re.compile(r"^[A-Za-z_][A-Za-z0-9_]{0,127}$")
_NUM = re.compile(r"^-?\d+(\.\d+)?$")


def _time_cond(tc: str, start: str, end: str, kind: str) -> tuple[str, str]:
    """日期区间条件，以及按天的日期表达式"""
    if kind == "datetime":
        end_next = (date.fromisoformat(end) + timedelta(days=1)).isoformat()
        return f"{tc} >= '{start}' AND {tc} < '{end_next}'", f"DATE({tc})"
    return f"{tc} >= {_lit(start, kind)} AND {tc} <= {_lit(end, kind)}", tc


def _esc_like(v: str) -> str:
    return v.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")


def _filter_expr(f: dict, dt_sql: str, d: str):
    """一条维度筛选 → SQL 条件（值都当字面量，不拼接原文）；不认识的条件忽略"""
    field = str(f.get("field") or "")
    if field != DATE_DIM and not _IDENT.match(field):
        return None
    col = sqlglot.parse_one(dt_sql, read=d) if field == DATE_DIM else exp.column(field)
    op = str(f.get("op") or "")
    vals = [str(v) for v in (f.get("values") or []) if v is not None and str(v) != ""][:200]
    lit = exp.Literal.string
    if op in ("in", "=") and vals:
        return exp.In(this=col, expressions=[lit(v) for v in vals])
    if op in ("notin", "!=") and vals:
        return exp.Not(this=exp.In(this=col, expressions=[lit(v) for v in vals]))
    if op == "contains" and vals:
        return exp.Like(this=col, expression=lit(f"%{_esc_like(vals[0])}%"))
    if op == "notcontains" and vals:
        return exp.Not(this=exp.Like(this=col, expression=lit(f"%{_esc_like(vals[0])}%")))
    if op == "null":
        return exp.Is(this=col, expression=exp.Null())
    if op == "notnull":
        return exp.Not(this=exp.Is(this=col, expression=exp.Null()))
    if op in (">", ">=", "<", "<=") and vals:
        cls = {">": exp.GT, ">=": exp.GTE, "<": exp.LT, "<=": exp.LTE}[op]
        v = vals[0]
        return cls(this=col, expression=exp.Literal.number(v) if _NUM.match(v) else lit(v))
    return None


def build_breakdown_sql(caliber_sql: str, time_column: str, start: str, end: str, dims: list[str], filters: list[dict] | None = None,
                        kind: str = "date", ds_type: str | None = None) -> str:
    """
    把「SELECT 聚合 FROM … WHERE {time_filter} …」改写成按 dims 汇总：输出列 = 各维度（按顺序；日期维度叫 stat_date）、metric_value。
    dims 里的 __date 表示按天；filters 是维度筛选（in / notin / contains / null / 比较），放进 WHERE。
    """
    tc = (time_column or "").strip()
    if not tc:
        raise ValueError("指标没有填写时间字段，没法按时间范围取数；请先在指标管理里补上时间字段")
    if TF not in (caliber_sql or ""):
        raise ValueError("口径 SQL 里没有 {time_filter} 占位符，没法套用时间范围；请在指标管理里把时间条件写成 {time_filter}")
    cond, dt_sql = _time_cond(tc, start, end, kind)
    d = _dialect(ds_type)
    tree = sqlglot.parse_one(caliber_sql.replace(TF, f"({cond})"), read=d)
    if not isinstance(tree, exp.Select):
        raise ValueError("口径 SQL 不是单条 SELECT，没法按维度改写")
    if tree.args.get("group") or tree.args.get("having"):
        raise ValueError("口径 SQL 自带分组，没法按维度改写")
    first = tree.expressions[0]
    value = first.this if isinstance(first, exp.Alias) else first
    proj, groups = [], []
    for name in dims:
        if name == DATE_DIM:
            e, alias = sqlglot.parse_one(dt_sql, read=d), "stat_date"
        elif _IDENT.match(name):
            e, alias = exp.column(name), name
        else:
            raise ValueError(f"维度只能是字段名：{name}")
        proj.append(exp.alias_(e.copy(), alias))
        groups.append(e.copy())
    proj.append(exp.alias_(value.copy(), "metric_value"))
    tree.set("expressions", proj)
    tree.set("limit", None)
    tree.set("order", None)
    for f in filters or []:
        c = _filter_expr(f, dt_sql, d)
        if c is not None:
            tree = tree.where(c)
    if groups:
        tree = tree.group_by(*groups)
        # 超过行数上限时留下最重要的：按天的按日期，其余按数值从大到小
        tree = tree.order_by("stat_date" if dims[0] == DATE_DIM else "metric_value DESC", dialect=d)
    return tree.sql(dialect=d)


def _norm_dim(v, is_date: bool, kind: str):
    if v is None:
        return None
    if is_date:
        s = str(v)
        if kind == "int" and re.fullmatch(r"\d{8}", s):
            return f"{s[:4]}-{s[4:6]}-{s[6:]}"
        return s[:10]
    return v


def _num(v):
    if isinstance(v, bool) or v is None:
        return None if v is None else int(v)
    if isinstance(v, (int, float)):
        return v
    s = str(v).strip()
    if _NUM.match(s):
        f = float(s)
        return int(f) if f.is_integer() and "." not in s else f
    return None


async def _time_kind(spec: dict, m: dict) -> str:
    tc = str(m.get("time_column") or "").split(".")[-1].lower()
    for full in (m.get("source_tables") or [])[:2]:
        try:
            db, tb = full.split(".", 1) if "." in full else (spec.get("database") or "", full)
            cols = (await mcp_client.describe(spec, db, tb)).get("columns") or []
        except Exception:
            continue
        col = next((c for c in cols if str(c.get("name") or "").lower() == tc), None)
        if col:
            return _col_kind(str(col.get("type") or col.get("data_type") or ""))
    return "date"


async def breakdown(body: dict) -> dict:
    """
    body: {server, metrics:[{key, name, caliber_sql, time_column, source_tables}], dims:[字段名或 __date], filters:[{field, op, values}],
           start, end, time_kind?, levels?:[[dims 的下标...]]（第一项是明细，后面是小计 / 总计；默认只有明细）, harness, user, max_rows?}
    返回: {ok, levels:[{dims:[下标], rows:[[维度值..., 各指标的值...]], truncated}], sqls, errors:[{metric, error}], notes, masked, error, duration_ms}
    """
    spec = body.get("server") or {}
    ds_type = spec.get("ds_type")
    metrics = [m for m in (body.get("metrics") or []) if isinstance(m, dict)][:8]
    dims = [str(x) for x in (body.get("dims") or [])][:4]
    start, end = str(body.get("start") or ""), str(body.get("end") or "")
    filters = [f for f in (body.get("filters") or []) if isinstance(f, dict)][:20]
    max_rows = max(1, min(int(body.get("max_rows") or 2000), 5000))
    levels = [[int(i) for i in lv if 0 <= int(i) < len(dims)] for lv in (body.get("levels") or []) if isinstance(lv, list)][:8]
    if not levels:
        levels = [list(range(len(dims)))]
    out: dict[str, Any] = {"ok": False, "levels": [], "sqls": [], "errors": [], "notes": [], "masked": [], "error": None}
    t0 = time.time()
    try:
        if not metrics:
            raise ValueError("没有要取数的指标")
        date.fromisoformat(start)
        date.fromisoformat(end)
        rules = harness.build_rules(body.get("harness"), body.get("user"))
        kind = str(body.get("time_kind") or "") or await _time_kind(spec, metrics[0])
        default_db = spec.get("database") or ""
        metas: dict[tuple, dict] = {}
        sem = asyncio.Semaphore(3)  # 同时最多 3 条查询，别把数据源压垮

        async def run(m: dict, lv: list[int]):
            sql = build_breakdown_sql(str(m.get("caliber_sql") or ""), str(m.get("time_column") or ""), start, end,
                                      [dims[i] for i in lv], filters, kind, ds_type)
            first = harness.guard_sql(sql, ds_type, rules, default_db=default_db, limit=None)
            key = tuple(first.tables)
            if key not in metas:
                metas[key] = await mcp_client.table_meta(spec, first.tables) if first.tables else {}
            g = harness.guard_sql(sql, ds_type, rules, table_meta=metas[key], default_db=default_db, limit=max_rows)
            if not g.ok:
                raise ValueError("没有通过数据过滤 Harness 的校验：" + "；".join(g.violations))
            async with sem:
                r = await mcp_client.query(spec, g.sql, max_rows)
            rows, masked = harness.mask_rows(r["columns"], r["rows"], rules, g.tables, g.mask_columns)
            return g.sql, rows, bool(r.get("truncated")), masked

        jobs = [(li, mi) for li in range(len(levels)) for mi in range(len(metrics))]
        results = await asyncio.gather(*[run(metrics[mi], levels[li]) for li, mi in jobs], return_exceptions=True)
        res = dict(zip(jobs, results))
        n = len(metrics)
        masked_all: set[str] = set()
        for li, lv in enumerate(levels):
            k = len(lv)
            is_date = [dims[i] == DATE_DIM for i in lv]
            merged: dict[tuple, list] = {}
            trunc = False
            for mi in range(n):
                r = res[(li, mi)]
                if isinstance(r, Exception):
                    msg = str(r)[:600] or type(r).__name__
                    if li == 0:
                        out["errors"].append({"metric": metrics[mi].get("name") or metrics[mi].get("key"), "error": msg})
                    elif not out["notes"]:
                        out["notes"].append("部分小计 / 总计没有算出来：" + msg[:200])
                    continue
                sql, rows, t, masked = r
                if li == 0:
                    out["sqls"].append(sql)
                trunc = trunc or t
                masked_all.update(masked)
                for row in rows:
                    key = tuple(_norm_dim(row[i] if i < len(row) else None, is_date[i], kind) for i in range(k))
                    if key not in merged:
                        merged[key] = list(key) + [None] * n
                    merged[key][k + mi] = _num(row[k]) if k < len(row) else None
            rows = list(merged.values())
            if k and is_date[0]:
                rows.sort(key=lambda x: (x[0] is None, str(x[0])))
            elif k:
                rows.sort(key=lambda x: (x[k] is None, -(x[k] or 0)))
            out["levels"].append({"dims": lv, "rows": rows, "truncated": trunc})
        out["masked"] = sorted(masked_all)
        out["ok"] = len(out["errors"]) < n
        if not out["ok"]:
            out["error"] = "；".join(f"{e['metric']}：{e['error']}" for e in out["errors"])[:1200]
    except Exception as e:
        out["error"] = str(e)[:1200]
    out["duration_ms"] = int((time.time() - t0) * 1000)
    return out
