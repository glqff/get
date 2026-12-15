"""
收藏快照的「重新取数」。

收藏里保存着产生它的那几步 SQL（run_steps；老收藏只有 sql_steps）。这里把它们按原顺序重跑一遍——仍然经过 Harness——
再用问数链路的同一套代码（charts.build_view / build_chart）重建图表、明细表和关键数字，所以刷新前后口径一致。

两件问数链路里没有的事：
- 时间平移：shift_days ≠ 0 时，把 SQL 里的日期字面量整体平移这么多天（报表的「时间范围」控件用它把周报滚动到新的周期）。
  只动落在原时间范围附近的日期，'1970-01-01'、'9999-12-31' 这类哨兵值不会被改。
- 重新绑定：按键关联的步骤（template 里带 {{s1.col}}）会用这次重跑出来的上一步结果重新代入，而不是沿用当时的键。
"""
from __future__ import annotations

import copy
import datetime as dt
import re
import time

import sqlglot
from sqlglot import exp

from . import charts, harness, mcp_client
from .mcp_client import DataSourceError

BIND = re.compile(r"\{\{\s*([A-Za-z0-9_]+)\.([A-Za-z0-9_]+)\s*\}\}")
_DATE = re.compile(r"^\d{4}-\d{2}-\d{2}$")
_DATETIME = re.compile(r"^(\d{4}-\d{2}-\d{2})([ T]\d{2}:\d{2}(?::\d{2}(?:\.\d+)?)?)$")
_COMPACT = re.compile(r"^\d{8}$")
_SLASH = re.compile(r"^\d{4}/\d{2}/\d{2}$")


class SnapshotError(Exception):
    """可以直接展示给用户的失败原因"""


# ------------------------------------------------------------------ 日期平移

def _parse_date(s: str) -> dt.date | None:
    try:
        return dt.date.fromisoformat(str(s)[:10])
    except Exception:
        return None


_DATE_COL = re.compile(r"(^|_)(pt|dt|ds|ymd|partition)(_|$)|date|day", re.I)
_COMPARE = (exp.EQ, exp.NEQ, exp.GT, exp.GTE, exp.LT, exp.LTE, exp.Between, exp.In)


def _compared_to_date_column(lit: exp.Expression) -> bool:
    """20261130 这种 8 位数字只有在和日期分区字段（pt / dt / ds / xxx_date…）比较时才当日期，避免把编号当日期改掉"""
    node = lit.parent
    for _ in range(4):
        if node is None:
            return False
        if isinstance(node, _COMPARE):
            return any(_DATE_COL.search(c.name or "") for c in node.find_all(exp.Column))
        node = node.parent
    return False


def _shift_text(s: str, is_string: bool, days: int, lo: dt.date, hi: dt.date, compact_ok: bool = True) -> str | None:
    """字面量如果是窗口内的日期，返回平移后的写法；否则返回 None（不动）"""
    try:
        if is_string and _DATE.match(s):
            d = dt.date.fromisoformat(s)
            return (d + dt.timedelta(days=days)).isoformat() if lo <= d <= hi else None
        if is_string:
            m = _DATETIME.match(s)
            if m:
                d = dt.date.fromisoformat(m.group(1))
                return (d + dt.timedelta(days=days)).isoformat() + m.group(2) if lo <= d <= hi else None
            if _SLASH.match(s):
                d = dt.datetime.strptime(s, "%Y/%m/%d").date()
                return (d + dt.timedelta(days=days)).strftime("%Y/%m/%d") if lo <= d <= hi else None
        if compact_ok and _COMPACT.match(s):      # 20261130：字符串或整数形式的日期分区
            d = dt.datetime.strptime(s, "%Y%m%d").date()
            return (d + dt.timedelta(days=days)).strftime("%Y%m%d") if lo <= d <= hi else None
    except ValueError:
        return None
    return None


def shift_dates(sql: str, ds_type: str | None, days: int, window: tuple[dt.date, dt.date]) -> tuple[str, int]:
    """把 SQL 里落在 window 内的日期字面量整体平移 days 天，返回（新 SQL，改了几处）。解析失败时原样返回。"""
    if not days or not (sql or "").strip():
        return sql, 0
    dialect = harness.dialect_of(ds_type)
    # 模板里的 {{s1.col}} 不是合法 SQL：先换成占位字面量，平移完再换回来
    holders: dict[str, str] = {}

    def hold(m):
        key = f"__get_bind_{len(holders)}__"
        holders[key] = m.group(0)
        return f"'{key}'"

    text = BIND.sub(hold, sql.strip().rstrip(";"))
    try:
        tree = sqlglot.parse_one(text, read=dialect)
    except Exception:
        return sql, 0
    lo, hi = window
    n = 0
    for lit in list(tree.find_all(exp.Literal)):
        text_ = str(lit.this)
        new = _shift_text(text_, bool(lit.is_string), days, lo, hi, compact_ok=bool(_COMPACT.match(text_)) and _compared_to_date_column(lit))
        if new is not None and new != lit.this:
            lit.set("this", new)
            n += 1
    if not n:
        return sql, 0
    out = tree.sql(dialect=dialect, pretty=True)
    for key, raw in holders.items():
        out = out.replace(f"'{key}'", raw)
    return out, n


_TITLE_DATE = re.compile(r"(?<!\d)(\d{4})([-/])(\d{2})\2(\d{2})(?!\d)")


def shift_title(text, days: int):
    """标题里写着的日期（按天统计工单量（2026-11-24 ~ 2026-11-30））跟着时间范围一起平移，否则标题就过时了"""
    if not days or not isinstance(text, str) or not text:
        return text

    def rep(m):
        try:
            d = dt.date(int(m.group(1)), int(m.group(3)), int(m.group(4))) + dt.timedelta(days=days)
        except ValueError:
            return m.group(0)
        return d.strftime(f"%Y{m.group(2)}%m{m.group(2)}%d")

    return _TITLE_DATE.sub(rep, text)


def shift_range(tr: dict | None, days: int, today: str | None = None) -> dict | None:
    if not tr or not days:
        return tr
    s, e = _parse_date(tr.get("start")), _parse_date(tr.get("end"))
    if not s or not e:
        return tr
    s, e = s + dt.timedelta(days=days), e + dt.timedelta(days=days)
    year = (_parse_date(today) or dt.date.today()).year
    label = f"{s:%m-%d} ~ {e:%m-%d}" if s.year == e.year == year else f"{s.isoformat()} ~ {e.isoformat()}"
    out = {**tr, "start": s.isoformat(), "end": e.isoformat(), "label": label, "days": (e - s).days + 1, "shifted": True}
    out.pop("default", None)
    return out


# ------------------------------------------------------------------ 重跑

def _sql_lit(v) -> str:
    if isinstance(v, bool):
        return "1" if v else "0"
    if isinstance(v, (int, float)):
        return str(v)
    return "'" + str(v).replace("\\", "\\\\").replace("'", "''") + "'"


def _bind(sql: str, results: dict[str, dict]) -> str:
    def rep(m):
        sid, col = m.group(1), m.group(2)
        r = results.get(sid)
        if r is None:
            raise SnapshotError(f"步骤引用了没有保存的上一步结果 {sid}，无法重新取数")
        idx = {c["name"].lower(): i for i, c in enumerate(r["columns"])}.get(col.lower())
        if idx is None:
            raise SnapshotError(f"步骤 {sid} 的结果里没有字段 {col}，无法重新取数")
        vals = list(dict.fromkeys(row[idx] for row in r["rows"] if row[idx] is not None))[:500]
        return ", ".join(_sql_lit(v) for v in vals) if vals else "NULL"

    return BIND.sub(rep, sql)


async def _run_sql(spec: dict, sql: str, rules: harness.Rules, time_range: dict | None, limit: int, lookup: bool, today: str | None) -> dict:
    first = harness.guard_sql(sql, spec.get("ds_type"), rules, default_db=spec.get("database") or "", limit=None, today=today, lookup=lookup)
    meta = await mcp_client.table_meta(spec, first.tables) if first.tables else {}
    g = harness.guard_sql(sql, spec.get("ds_type"), rules, table_meta=meta, time_range=time_range, default_db=spec.get("database") or "",
                          limit=limit, today=today, lookup=lookup)
    if not g.ok:
        raise SnapshotError("没有通过数据过滤 Harness 的校验：" + "；".join(g.violations))
    t0 = time.time()
    r = await mcp_client.query(spec, g.sql, limit)
    rows, masked = harness.mask_rows(r["columns"], r["rows"], rules, g.tables, g.mask_columns)
    return {"columns": r["columns"], "rows": rows, "row_count": r["row_count"], "truncated": bool(r.get("truncated")), "masked": masked,
            "sql": g.sql, "applied": g.applied, "tables": g.tables, "duration_ms": int((time.time() - t0) * 1000), "server": spec}


def _legacy_meta(payload: dict) -> dict:
    """老收藏没有 kpi_meta：从原来的关键数字里推断指标名、单位，以及数量能不能相加"""
    kpis = payload.get("kpis") or []
    first = kpis[0] if kpis and isinstance(kpis[0], dict) else {}
    name = re.sub(r"（[^（）]*）$", "", str(first.get("label") or "")).strip()
    metrics = payload.get("metrics") or []
    if metrics and isinstance(metrics[0], dict) and metrics[0].get("name"):
        name = str(metrics[0]["name"])
    return {"name": name, "unit": str(first.get("unit") or ""), "additive": str(first.get("sub") or "").startswith("日均"), "legacy": True}


def _empty_chart(old: dict) -> dict:
    return {**old, "categories": [], "series": [{"name": s.get("name") or "", "data": []} for s in old.get("series") or []], "extra_series": []}


def _rebuild_chart(old: dict, step: dict, res: dict) -> dict:
    kind = "trend" if step.get("purpose") == "trend" or (old.get("alt_types") or [old.get("type")])[0] == "line" else "breakdown"
    st = {**step, "id": old.get("source_step") or step.get("id"), "title": old.get("title") or step.get("title") or "",
          "unit": step.get("unit") or old.get("unit") or "", "x_label": step.get("x_label") or old.get("x_label") or ""}
    if not st.get("y_labels"):
        # 老收藏没有保存系列名：数值列个数对得上时沿用原来的名称
        names = [s.get("name") or "" for s in old.get("series") or []]
        nums = [i for i in charts.numeric_cols(res["columns"], res["rows"]) if i != 0]
        if not old.get("extra_series") and len(names) == len(nums):
            st["y"] = [res["columns"][i]["name"] for i in nums]
            st["y_labels"] = names
    ch = charts.build_chart(old.get("id") or "c1", st, res, kind, None)
    if not ch:
        return _empty_chart(old)
    if old.get("type") in ch["alt_types"]:
        ch["type"] = old["type"]
    return {**old, **ch}


async def _rebuild_table(old: dict | None, step: dict, res: dict, spec: dict | None, rules: harness.Rules, shifted: bool) -> dict:
    old = old or {}
    labels = {str(c.get("name")): str(c.get("label") or "") for c in old.get("columns") or [] if isinstance(c, dict)}
    table = {**old, "title": old.get("title") or step.get("title") or "",
             "columns": [{"name": c["name"], "label": labels.get(c["name"]) or c["name"], "type": c.get("type") or ""} for c in res["columns"]],
             "rows": res["rows"], "total": res["row_count"], "shown": res["row_count"], "truncated": bool(res.get("truncated")),
             "masked": res.get("masked") or []}
    if res.get("truncated") and spec and res.get("sql"):
        # 被行数上限截断了：单独数一下总行数（去掉 LIMIT 再包一层 COUNT）
        try:
            tree = sqlglot.parse_one(res["sql"], read=harness.dialect_of(spec.get("ds_type")))
            tree.set("limit", None)
            csql = harness.count_sql(tree.sql(dialect=harness.dialect_of(spec.get("ds_type"))), spec.get("ds_type"))
            n = charts.first_number(await mcp_client.query(spec, csql, 1)) if csql else None
            if n is not None:
                table["total"] = int(n)
        except Exception:
            pass
    if shifted:
        table.pop("csv", None)      # 原来导出的 CSV 是旧时间范围的数据
    return table


async def refresh(body: dict) -> dict:
    """
    body: {payload, item_type, servers: {数据源键: spec, "": 默认数据源}, harness, user, shift_days, today}
    返回 {ok, payload, shift_days, notes} 或 {ok: False, error}
    """
    payload = copy.deepcopy(body.get("payload") or {})
    item_type = str(body.get("item_type") or payload.get("itemType") or "")
    servers: dict = body.get("servers") or {}
    rules = harness.build_rules(body.get("harness"), body.get("user"))
    today = body.get("today")
    shift = int(body.get("shift_days") or 0)
    notes: list[str] = []

    display = payload.get("sql_steps") if isinstance(payload.get("sql_steps"), list) else []
    steps = payload.get("run_steps") if isinstance(payload.get("run_steps"), list) and payload.get("run_steps") else display
    steps = [s for s in steps if isinstance(s, dict) and (str(s.get("sql") or "").strip() or str(s.get("template") or "").strip())]
    if not steps:
        return {"ok": False, "error": "这条收藏没有保存 SQL，无法重新取数"}
    full = bool(payload.get("run_steps"))     # 保存了整轮的全部步骤：关键数字可以完整重算

    tr = payload.get("time_range") if isinstance(payload.get("time_range"), dict) and payload["time_range"].get("start") else None
    s0, e0 = (_parse_date(tr.get("start")), _parse_date(tr.get("end"))) if tr else (None, None)
    base = _parse_date(today) or dt.date.today()
    window = ((s0 or base) - dt.timedelta(days=1100), (e0 or base) + dt.timedelta(days=370))
    new_tr = shift_range(tr, shift, today) if shift else tr

    results: dict[str, dict] = {}
    shifted_literals = 0
    try:
        for i, st in enumerate(steps, 1):
            sid = str(st.get("id") or f"s{i}")
            st["id"] = sid
            spec = servers.get(str(st.get("server") or "")) or servers.get(str(payload.get("server_key") or "")) or servers.get("")
            if not spec:
                raise SnapshotError("没有可用的数据源，无法重新取数")
            template = str(st.get("template") or "").strip()
            lookup = bool(template)
            if template and shift:
                template, n = shift_dates(template, spec.get("ds_type"), shift, window)
                shifted_literals += n
                st["template"] = template
            sql = _bind(template, results) if template else str(st.get("sql") or "")
            if not template and shift:
                sql, n = shift_dates(sql, spec.get("ds_type"), shift, window)
                shifted_literals += n
            limit = rules.preview_rows if st.get("purpose") == "detail" else 2000
            try:
                res = await _run_sql(spec, sql, rules, new_tr, limit, lookup, today)
            except DataSourceError as e:
                raise SnapshotError(f"步骤「{st.get('title') or sid}」执行失败：{e}")
            except SnapshotError as e:
                raise SnapshotError(f"步骤「{st.get('title') or sid}」{e}")
            results[sid] = res
            st.update({"sql": res["sql"], "rows": res["row_count"], "duration_ms": res["duration_ms"], "applied": res["applied"]})
    except SnapshotError as e:
        return {"ok": False, "error": str(e)}

    if shift and not shifted_literals:
        # SQL 里没有可以平移的日期（例如只查维表）：数据照常刷新，但时间范围不变
        notes.append("这条收藏的 SQL 里没有日期条件，时间范围没有变化")
        new_tr, shift = tr, 0

    # 分段查询的内存合并
    cb = payload.get("combine") if isinstance(payload.get("combine"), dict) else None
    view_steps = list(steps)
    if cb and cb.get("left") in results and cb.get("right") in results:
        try:
            left, right = results[cb["left"]], results[cb["right"]]
            joined = charts.join_results(left, right, cb.get("on") or [], cb.get("how") or "left")
            joined.update({"masked": list(dict.fromkeys((left.get("masked") or []) + (right.get("masked") or []))),
                           "sql": "", "applied": [], "tables": left["tables"], "duration_ms": 0, "server": left["server"], "truncated": False})
            results["combined"] = joined
            view_steps.append({"id": "combined", "purpose": cb.get("purpose") or "detail", "title": cb.get("title") or "合并结果",
                               "x": cb.get("x"), "y": cb.get("y") or [], "y_labels": cb.get("y_labels") or [],
                               "x_label": cb.get("x_label") or "", "unit": ""})
            cb["rows"] = joined["row_count"]
        except Exception as e:
            notes.append(f"分段结果合并失败（{e}）")

    meta = payload.get("kpi_meta") if isinstance(payload.get("kpi_meta"), dict) else _legacy_meta(payload)
    intent = str(payload.get("turn_intent") or "")
    view = charts.build_view(view_steps, results, intent, None, str(meta.get("name") or ""), str(meta.get("unit") or ""),
                             bool(meta.get("additive", True)), new_tr, cb)
    by_id = {s["id"]: s for s in view_steps}

    # 图表
    if item_type == "chart" and isinstance(payload.get("chart"), dict):
        old = payload["chart"]
        src = str(old.get("source_step") or "")
        if src not in results and len(results) == 1:
            src = next(iter(results))
        payload["chart"] = _rebuild_chart(old, by_id.get(src) or {}, results[src]) if src in results else old
        if src not in results:
            notes.append("没有找到这张图对应的查询步骤，图表保持原样")

    # 明细表
    if item_type == "table":
        target = view["detail"]
        if target is None:
            sid = next((s["id"] for s in reversed(view_steps) if s["id"] in results), None)
            target = (by_id[sid], results[sid]) if sid else None
        if target:
            st, res = target
            payload["table"] = await _rebuild_table(payload.get("table"), st, res, res.get("server") if res.get("sql") else None, rules, bool(shift))

    # 关键数字
    old_kpis = payload.get("kpis") if isinstance(payload.get("kpis"), list) else []
    if full:
        payload["kpis"] = view["kpis"]
    elif old_kpis:
        if view["kpis"]:
            # 老收藏只保存了自己那一步：能从这一步算出来的（合计、峰值、谷值）更新，算不出来的环比去掉，避免和新数据对不上
            payload["kpis"] = view["kpis"]
            if len(view["kpis"]) < len(old_kpis):
                notes.append("这条收藏是旧版本保存的，只能更新一部分关键数字；重新收藏一次即可完整刷新")
        elif shift:
            payload["kpis"] = []
            notes.append("这条收藏是旧版本保存的，时间范围变了以后关键数字无法重算，已清空；重新收藏一次即可")

    # 展示用的 SQL 列表与执行用的保持一致
    run_by_id = {s["id"]: s for s in steps}
    for s in display:
        r = run_by_id.get(str(s.get("id") or "")) if isinstance(s, dict) else None
        if r is not None and r is not s:
            s.update({k: r[k] for k in ("sql", "rows", "duration_ms", "applied", "template") if k in r})
    if new_tr is not None:
        payload["time_range"] = new_tr
    title = body.get("title")
    if shift:
        # 标题里写着日期的一起平移。老收藏的 display 和 steps 是同一批对象，按对象去重，避免平移两次
        done: set[int] = set()
        holders = list(steps) + [x for x in display if isinstance(x, dict)] + [payload.get("chart"), payload.get("table"), cb]
        for h in holders:
            if isinstance(h, dict) and h.get("title") and id(h) not in done:
                done.add(id(h))
                h["title"] = shift_title(h["title"], shift)
        title = shift_title(title, shift)
    payload["refresh_notes"] = notes
    return {"ok": True, "payload": payload, "title": title, "shift_days": shift, "notes": notes}
