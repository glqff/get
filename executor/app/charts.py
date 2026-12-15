"""把查询结果整理成前端可直接渲染的图表描述、KPI 与数据摘要（纯计算，不调用模型）。"""
from __future__ import annotations

import re


def to_num(v):
    if v is None or isinstance(v, bool):
        return None
    if isinstance(v, (int, float)):
        return v
    try:
        f = float(str(v).replace(",", ""))
        return int(f) if f.is_integer() and abs(f) < 2 ** 53 else f
    except Exception:
        return None


def numeric_cols(columns: list[dict], rows: list[list]) -> list[int]:
    out = []
    for i, _ in enumerate(columns):
        vals = [r[i] for r in rows[:50] if i < len(r) and r[i] is not None]
        if vals and all(isinstance(v, (int, float)) and not isinstance(v, bool) for v in vals):
            out.append(i)
    return out


def _is_date(s: str) -> bool:
    return bool(re.match(r"^\d{4}-\d{2}-\d{2}", s or ""))


def _short_dates(cats: list[str]) -> list[str]:
    """同一年内的日期只显示 MM-DD"""
    if cats and all(_is_date(c) for c in cats) and len({c[:4] for c in cats}) == 1:
        return [c[5:10] for c in cats]
    return cats


def build_chart(cid: str, step: dict, result: dict, kind: str, pref: str | None = None) -> dict | None:
    """
    kind: trend（时间趋势，默认折线）/ breakdown（维度分布，默认柱状，可切饼图、帕累托）
    step 里的 x / y / y_labels / x_label / unit 来自查询规划；缺失时按列类型推断。
    """
    cols = [c["name"] for c in result.get("columns") or []]
    rows = result.get("rows") or []
    if not cols or not rows:
        return None
    nums = numeric_cols(result["columns"], rows)
    low = {c.lower(): i for i, c in enumerate(cols)}
    xi = low.get((step.get("x") or "").lower())
    if xi is None:
        xi = next((i for i in range(len(cols)) if i not in nums), 0)
    yis = [low[y.lower()] for y in step.get("y") or [] if y.lower() in low and low[y.lower()] != xi]
    if not yis:
        yis = [i for i in nums if i != xi]
    if not yis:
        return None
    yis = yis[:8]
    labels = step.get("y_labels") or []
    data = list(rows)
    if kind == "trend":
        data.sort(key=lambda r: str(r[xi]))
    else:
        data.sort(key=lambda r: -(to_num(r[yis[0]]) or 0))
    cats = ["（空）" if r[xi] is None or r[xi] == "" else str(r[xi]) for r in data]
    series = [{"name": (labels[k] if k < len(labels) and labels[k] else cols[yi]), "data": [to_num(r[yi]) for r in data]}
              for k, yi in enumerate(yis)]
    series, extra = _plot_series(series, [cols[yi] for yi in yis])
    if kind == "trend":
        alt = ["line", "bar"]
        cats = _short_dates(cats)
    else:
        single_pos = len(series) == 1 and all((v or 0) >= 0 for v in series[0]["data"]) and sum(v or 0 for v in series[0]["data"]) > 0
        alt = ["bar", "pie", "pareto"] if single_pos and len(cats) > 1 else ["bar"]
    ctype = pref if pref in alt else alt[0]
    return {"id": cid, "type": ctype, "alt_types": alt, "title": step.get("title") or "", "x_label": step.get("x_label") or cols[xi],
            "unit": step.get("unit") or "", "categories": cats, "series": series, "extra_series": extra, "source_step": step.get("id")}


_PCT = re.compile(r"pct|percent|rate|ratio|占比|比例|比率|贡献|%|％", re.I)


def _plot_series(series: list[dict], col_names: list[str]) -> tuple[list[dict], list[dict]]:
    """
    一张图只画同一种量纲、确实有信息量的系列，最多 4 个；其余的放进 extra_series，只在表格视图里出现：
    - 百分比类（占比、贡献度、环比%）与数量混在一起时，百分比不画——不同量纲共用一条轴会误导；
    - 整列都是 0 / 空的系列（例如上一周期没有数据）；
    - 与前面某个系列数值完全相同的系列（例如上期为 0 时的「变化量」）。
    """
    pct = [bool(_PCT.search(f"{s['name']} {c}")) for s, c in zip(series, col_names)]
    if all(pct) or not any(pct):
        pct = [False] * len(series)
    zero = [not any(v for v in s["data"]) for s in series]
    has_real = any(not p and not z for p, z in zip(pct, zero))
    main, extra = [], []
    for s, p, z in zip(series, pct, zero):
        if p or (z and has_real) or any(m["data"] == s["data"] for m in main) or len(main) >= 4:
            extra.append(s)
        else:
            main.append(s)
    if not main:
        main, extra = series[:1], series[1:]
    return main, extra


def first_number(result: dict | None):
    """单行结果里的第一个数值（合计、上一周期合计）"""
    if not result or not result.get("rows"):
        return None
    for v in result["rows"][0]:
        n = to_num(v) if not isinstance(v, str) or re.fullmatch(r"-?[\d,]+(\.\d+)?", v.strip() or "x") else None
        if n is not None:
            return n
    return None


def fmt_num(v) -> str:
    if v is None:
        return "-"
    if isinstance(v, float):
        return f"{v:,.2f}".rstrip("0").rstrip(".")
    return f"{v:,}"


def build_kpis(name: str, unit: str, total, prev, trend_chart: dict | None, additive: bool, days: int | None, range_label: str) -> list[dict]:
    """每个关键数字带一个稳定的 key（total / compare / peak / trough）：报表里的指标卡按 key 挑选，数据刷新后某一项没有了也不会错位"""
    kpis: list[dict] = []
    if total is None and additive and trend_chart and trend_chart.get("series"):
        vals = [v for v in trend_chart["series"][0]["data"] if v is not None]
        total = sum(vals) if vals else None
        if isinstance(total, float):
            total = round(total, 4)
    if total is not None:
        k = {"key": "total", "label": f"{name}（{range_label}）" if range_label else name, "value": total, "unit": unit}
        if additive and days and days > 1:
            k["sub"] = f"日均 {fmt_num(round(total / days, 2))}"
        kpis.append(k)
    if total is not None and prev is not None:
        if prev == 0:
            kpis.append({"key": "compare", "label": "环比上一周期", "value": "—", "unit": "", "sub": "上一周期为 0", "trend": "flat"})
        else:
            pct = (total - prev) / abs(prev) * 100
            kpis.append({"key": "compare", "label": "环比上一周期", "value": f"{pct:+.1f}%", "unit": "", "sub": f"上一周期 {fmt_num(prev)}",
                         "trend": "up" if pct > 0.05 else "down" if pct < -0.05 else "flat"})
    if trend_chart and trend_chart.get("series"):
        s = trend_chart["series"][0]["data"]
        pairs = [(v, c) for v, c in zip(s, trend_chart["categories"]) if v is not None]
        if len(pairs) > 1:
            hi, lo = max(pairs, key=lambda p: p[0]), min(pairs, key=lambda p: p[0])
            kpis.append({"key": "peak", "label": "峰值", "value": hi[0], "unit": unit, "sub": hi[1]})
            kpis.append({"key": "trough", "label": "谷值", "value": lo[0], "unit": unit, "sub": lo[1]})
    return kpis


def build_view(steps: list[dict], results: dict[str, dict], intent: str, pref: str | None, name: str, unit: str,
               additive: bool, time_range: dict | None, combine: dict | None = None) -> dict:
    """
    把各步查询结果整理成图表与关键数字。问数链路（_render）和收藏的「重新取数」共用这一份逻辑，
    保证刷新后的图表、指标卡和第一次问出来的口径一致。
    返回 {"charts": [...], "kpis": [...], "detail": (step, result) | None}；明细表由调用方生成（它要统计总行数、导出 CSV）。
    """
    by_id = {s["id"]: s for s in steps}
    chart_list: list[dict] = []
    kpis: list[dict] = []
    detail = None
    trend_chart = None
    total = prev = None
    for sid, res in results.items():
        st = by_id.get(sid)
        if st is None:
            continue
        # 分段查询合并之后，参与合并的两步明细不再单独展示
        if combine and sid in (combine.get("left"), combine.get("right")) and "combined" in results and st.get("purpose") == "detail":
            continue
        st = {**st, "unit": st.get("unit") or unit}
        purpose = st.get("purpose") or "custom"
        if purpose == "detail":
            if detail is None:
                detail = (st, res)
            continue
        rows = res.get("rows") or []
        single = res.get("row_count", len(rows)) == 1 and len(rows) == 1
        nums = [(c["name"], v) for c, v in zip(res["columns"], rows[0])
                if isinstance(v, (int, float)) and not isinstance(v, bool)] if single else []
        # 合计 / 上一周期：单行单值才当作标量；多列的单行结果（如 本期、上期、变化量、环比）逐列展示成关键数字
        if purpose in ("total", "compare") and single and (intent == "metric" or len(nums) == 1):
            if purpose == "total":
                total = first_number(res)
            else:
                prev = first_number(res)
            continue
        kind = "trend" if purpose == "trend" else "breakdown"
        if single and purpose != "trend":
            ylabels = {str(y).lower(): lb for y, lb in zip(st.get("y") or [], st.get("y_labels") or []) if lb}
            for cname, v in nums:
                low = cname.lower()
                pct = any(k in low for k in ("pct", "percent", "rate", "ratio"))
                kpis.append({"key": f"{sid}:{low}", "label": ylabels.get(low) or (st.get("title") or cname if len(nums) == 1 else cname),
                             "value": f"{v:+.2f}%" if pct and "pct" in low else v,
                             "unit": "" if pct else (st.get("unit") or "")})
            continue
        ch = build_chart(f"c{len(chart_list) + 1}", st, res, kind, pref if kind == "breakdown" or pref in ("line", "bar") else None)
        if ch:
            if kind == "trend" and trend_chart is None:
                trend_chart = ch
            chart_list.append(ch)
    tr = time_range or {}
    if intent == "metric":
        kpis = build_kpis(name or "合计", unit, total, prev, trend_chart, additive, tr.get("days"), tr.get("label") or "") + kpis
    elif total is not None:
        kpis = build_kpis(name or "合计", unit, total, prev, None, additive, tr.get("days"), tr.get("label") or "") + kpis
    return {"charts": chart_list, "kpis": kpis, "detail": detail}


def digest(title: str, result: dict, max_rows: int = 30, max_chars: int = 2500) -> str:
    """给模型看的结果摘要：列名 + 前若干行（紧凑的竖线分隔文本）"""
    cols = [c["name"] for c in result.get("columns") or []]
    rows = result.get("rows") or []
    lines = [f"### {title}（{len(rows)} 行）" if title else f"（{len(rows)} 行）", " | ".join(cols)]
    for r in rows[:max_rows]:
        lines.append(" | ".join("" if v is None else str(v)[:60] for v in r))
        if sum(len(x) for x in lines) > max_chars:
            lines.append("……（已截断）")
            break
    if len(rows) > max_rows:
        lines.append(f"……（其余 {len(rows) - max_rows} 行省略）")
    return "\n".join(lines)


def join_results(left: dict, right: dict, on: list[list[str]], how: str = "left") -> dict:
    """分段查询的内存合并：按键把右表的列拼到左表（右表同键多行时取第一行）"""
    lc = [c["name"] for c in left["columns"]]
    rc = [c["name"] for c in right["columns"]]
    ll = {c.lower(): i for i, c in enumerate(lc)}
    rl = {c.lower(): i for i, c in enumerate(rc)}
    pairs = [(ll.get(str(a).lower()), rl.get(str(b).lower())) for a, b in on if len([a, b]) == 2]
    pairs = [(a, b) for a, b in pairs if a is not None and b is not None]
    if not pairs:
        raise ValueError("combine.on 里的键在两步结果中找不到")
    rkeys = {b for _, b in pairs}
    extra = [i for i in range(len(rc)) if i not in rkeys]
    index: dict[tuple, list] = {}
    for r in right["rows"]:
        index.setdefault(tuple(str(r[b]) for _, b in pairs), r)
    names = set(c.lower() for c in lc)
    cols = list(left["columns"])
    for i in extra:
        n = rc[i] if rc[i].lower() not in names else rc[i] + "_2"
        names.add(n.lower())
        cols.append({"name": n, "type": right["columns"][i].get("type", "")})
    rows = []
    for r in left["rows"]:
        m = index.get(tuple(str(r[a]) for a, _ in pairs))
        if m is None and how == "inner":
            continue
        rows.append(list(r) + ([m[i] for i in extra] if m is not None else [None] * len(extra)))
    return {"columns": cols, "rows": rows, "row_count": len(rows), "truncated": bool(left.get("truncated"))}
