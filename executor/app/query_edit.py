"""
问数结果的二次编辑：把 AI 生成的 SQL 拆成「查询条件」，用户在图表 / 表格上改完后重新生成 SQL，
经数据过滤 Harness 校验后执行，重建图表 / 表格。不经过大模型。

能拆到什么程度（mode）：
- table：最外层是单表查询（FROM 物理表，没有 JOIN / WITH / 窗口函数）。分组、计算、过滤、计算字段筛选、排序、TopN、
  时间范围都能改，还能从表里加新的列（维度或指标）；
- subquery：最外层查的是一个子查询（AI 写明细时常见的 ROW_NUMBER 去重写法）。外层的列、过滤、排序、TopN 能改，
  字段限于子查询输出的列；子查询里的时间范围也能改；
- result：其他写法（多表关联、WITH、外层有窗口函数）。把原 SQL 当成一张结果表，在上面选列、过滤、排序、取前 N 条，
  原 SQL 里的条件保持不变。

安全：源头（表 / 子查询 / 原 SQL）每次都从库里保存的原始 SQL 重新解析，不接受前端传来的 SQL；字段名必须在字段表里，
取值全部转义；「原样保留的条件」和「改不了的复杂计算」只能从原 SQL 里拆出来的那几条里删，不能新增。
生成的 SQL 再经 Harness 校验（只读、行级权限、禁查字段、打码、行数上限），和问数主链路一致。

spec（前后端共用）：
{
  "mode": "table" | "subquery" | "result",
  "dims":     [{"field", "grain"?, "fill"?, "nullif"?, "expr"?, "alias", "label"}],   grain: year/quarter/month/week/day/hour
  "measures": [{"field", "agg", "expr"?, "alias", "label"}],                         agg: sum/avg/count/count_distinct/max/min
  "filters":  [{"field", "op", "values": [...]}],
  "having":   [{"measure": 别名, "op", "values"}],          计算字段筛选（对计算结果过滤）
  "orders":   [{"by": 别名, "dir": "asc" | "desc"}],
  "limit":    N | null,                                     TopN
  "time":     {"field", "start", "end"} | null,
  "fixed":    [{"sql", "kind": "harness" | "logic" | "other", "label"}],   原样保留的条件：数据权限、去重条件不能删，其他的可以删
  "fixed_having": ["..."]
}
"""
from __future__ import annotations

import copy
import re
from datetime import date, timedelta
from typing import Any

import sqlglot
from sqlglot import exp

from . import charts, harness, mcp_client, snapshot

AGG_CN = {"sum": "求和", "avg": "平均值", "count": "计数", "count_distinct": "去重计数", "max": "最大值", "min": "最小值"}
GRAIN_CN = {"year": "年", "quarter": "年-季", "month": "年-月", "week": "年-周", "day": "年-月-日", "hour": "年-月-日 时"}
OPS = {"eq": "等于", "ne": "不等于", "in": "属于", "not_in": "不属于", "contains": "包含", "not_contains": "不包含",
       "gt": "大于", "gte": "大于等于", "lt": "小于", "lte": "小于等于", "between": "介于", "is_null": "为空", "not_null": "不为空"}
NO_VALUE_OPS = {"is_null", "not_null"}
ADDITIVE = {"sum", "count"}
_TF = "{{"


class EditError(ValueError):
    pass


# ================================================================== 字段

def kind_of(type_name: str) -> str:
    t = (type_name or "").lower()
    if "datetime" in t or "timestamp" in t:
        return "datetime"
    if "date" in t:
        return "date"
    if any(x in t for x in ("int", "decimal", "numeric", "float", "double", "real", "number", "long", "short", "byte")):
        return "number"
    return "string"


def short_label(comment: str, name: str) -> str:
    c = re.split(r"[，,；;（(：:\s]", (comment or "").strip(), maxsplit=1)[0].strip()
    return c[:16] if c else name


def _field(name: str, type_name: str = "", comment: str = "") -> dict:
    return {"name": name, "type": type_name or "", "kind": kind_of(type_name), "comment": comment or "", "label": short_label(comment, name)}


# ================================================================== SQL 小工具

def _unq(node: exp.Expression) -> exp.Expression:
    node = node.copy()
    for col in node.find_all(exp.Column):
        col.set("table", None)
        col.set("db", None)
    return node


def _conjuncts(where: exp.Expression | None) -> list[exp.Expression]:
    if where is None:
        return []
    this = where.this if isinstance(where, (exp.Where, exp.Having)) else where
    return list(this.flatten()) if isinstance(this, exp.And) else [this]


def _norm(s: str) -> str:
    return re.sub(r"\s+", " ", s or "").strip().lower()


def _lit_value(e: exp.Expression):
    """字面量 → Python 值（字符串 / 数字）；不是字面量返回 None"""
    if isinstance(e, exp.Neg) and isinstance(e.this, exp.Literal) and not e.this.is_string:
        return "-" + e.this.this
    if isinstance(e, exp.Literal):
        return e.this
    if isinstance(e, exp.Paren):
        return _lit_value(e.this)
    return None


def _iso_day(v) -> str | None:
    s = str(v or "").strip()
    m = re.match(r"^(\d{4})-(\d{2})-(\d{2})", s)
    if m:
        return f"{m.group(1)}-{m.group(2)}-{m.group(3)}"
    m = re.match(r"^(\d{4})(\d{2})(\d{2})$", s)
    if m:
        return f"{m.group(1)}-{m.group(2)}-{m.group(3)}"
    return None


def _shift(day: str, n: int) -> str:
    return (date.fromisoformat(day) + timedelta(days=n)).isoformat()


def _source_of(tree: exp.Select):
    src = tree.args.get("from_") or tree.args.get("from")
    return src.this if src is not None else None


# ================================================================== 拆解

def _measure_of(inner: exp.Expression) -> dict | None:
    if isinstance(inner, exp.Count):
        a = inner.this
        if isinstance(a, exp.Star):
            return {"field": "*", "agg": "count"}
        if isinstance(a, exp.Distinct) and len(a.expressions) == 1 and isinstance(a.expressions[0], exp.Column):
            return {"field": a.expressions[0].name, "agg": "count_distinct"}
        if isinstance(a, exp.Column):
            return {"field": a.name, "agg": "count"}
        return None
    for cls, agg in ((exp.Sum, "sum"), (exp.Avg, "avg"), (exp.Max, "max"), (exp.Min, "min")):
        if isinstance(inner, cls) and isinstance(inner.this, exp.Column):
            return {"field": inner.this.name, "agg": agg}
    return None


_FMT_GRAIN = {"%Y": "year", "%Y-%m": "month", "%Y-%m-%d": "day", "%Y-%m-%d %H": "hour", "%Y-%m-%d %H:00": "hour"}


def _dim_of(inner: exp.Expression) -> dict | None:
    if isinstance(inner, exp.Column):
        return {"field": inner.name}
    if isinstance(inner, exp.Coalesce):
        base, fills, nullif = inner.this, inner.expressions, False
        if isinstance(base, exp.Nullif) and isinstance(base.this, exp.Column) and _lit_value(base.expression) == "":
            base, nullif = base.this, True
        if isinstance(base, exp.Column) and len(fills) == 1 and isinstance(fills[0], exp.Literal) and fills[0].is_string:
            return {"field": base.name, "fill": fills[0].this, "nullif": nullif}
        return None
    if isinstance(inner, exp.TimeToStr) and isinstance(inner.this, exp.Column):
        fmt = inner.args.get("format")
        g = _FMT_GRAIN.get(fmt.this if isinstance(fmt, exp.Literal) else "")
        return {"field": inner.this.name, "grain": g} if g else None
    if isinstance(inner, exp.TsOrDsToDate) and isinstance(inner.this, exp.Column):
        return {"field": inner.this.name, "grain": "day"}
    if isinstance(inner, exp.Cast) and isinstance(inner.this, exp.Column) and inner.to and inner.to.is_type("date"):
        return {"field": inner.this.name, "grain": "day"}
    if isinstance(inner, exp.Year) and isinstance(inner.this, exp.Column):
        return {"field": inner.this.name, "grain": "year"}
    trunc = tuple(c for c in (getattr(exp, "TimestampTrunc", None), getattr(exp, "DateTrunc", None)) if c)
    if trunc and isinstance(inner, trunc) and isinstance(inner.this, exp.Column):
        unit = inner.args.get("unit")
        u = (unit.name if hasattr(unit, "name") else str(unit or "")).lower()
        if u in ("year", "quarter", "month", "week", "day", "hour"):
            return {"field": inner.this.name, "grain": u}
    return None


def _filter_of(c: exp.Expression) -> dict | None:
    def col_lit(e):
        if isinstance(e.this, exp.Column):
            v = _lit_value(e.expression)
            if v is not None:
                return e.this.name, v
        return None

    for cls, op in ((exp.EQ, "eq"), (exp.NEQ, "ne"), (exp.GT, "gt"), (exp.GTE, "gte"), (exp.LT, "lt"), (exp.LTE, "lte")):
        if isinstance(c, cls):
            p = col_lit(c)
            return {"field": p[0], "op": op, "values": [str(p[1])]} if p else None
    if isinstance(c, exp.In) and isinstance(c.this, exp.Column) and c.expressions and not c.args.get("query"):
        vals = [_lit_value(x) for x in c.expressions]
        if all(v is not None for v in vals):
            return {"field": c.this.name, "op": "in", "values": [str(v) for v in vals]}
        return None
    if isinstance(c, exp.Not):
        inner = c.this.this if isinstance(c.this, exp.Paren) else c.this
        if isinstance(inner, exp.In):
            f = _filter_of(inner)
            return {**f, "op": "not_in"} if f else None
        if isinstance(inner, exp.Is) and isinstance(inner.this, exp.Column) and isinstance(inner.expression, exp.Null):
            return {"field": inner.this.name, "op": "not_null", "values": []}
        return None
    if isinstance(c, exp.Like) and isinstance(c.this, exp.Column):
        v = _lit_value(c.expression)
        if isinstance(v, str) and len(v) >= 2 and v.startswith("%") and v.endswith("%") and "%" not in v[1:-1]:
            return {"field": c.this.name, "op": "not_contains" if c.args.get("negate") else "contains", "values": [v[1:-1]]}
        return None
    if isinstance(c, exp.Between) and isinstance(c.this, exp.Column):
        lo, hi = _lit_value(c.args.get("low")), _lit_value(c.args.get("high"))
        if lo is not None and hi is not None:
            return {"field": c.this.name, "op": "between", "values": [str(lo), str(hi)]}
        return None
    if isinstance(c, exp.Is) and isinstance(c.this, exp.Column) and isinstance(c.expression, exp.Null):
        return {"field": c.this.name, "op": "is_null", "values": []}
    return None


def _time_part(c: exp.Expression, tc: str | None) -> dict | None:
    """时间字段上的条件 → {start?, end?, fmt}；不是返回 None"""
    if not tc:
        return None
    def is_tc(e):
        return isinstance(e, exp.Column) and e.name.lower() == tc.lower()
    if isinstance(c, exp.Between) and is_tc(c.this):
        lo, hi = _lit_value(c.args.get("low")), _lit_value(c.args.get("high"))
        a, b = _iso_day(lo), _iso_day(hi)
        if a and b:
            return {"start": a, "end": b, "fmt": _fmt_of(lo)}
        return None
    for cls in (exp.GTE, exp.GT, exp.LTE, exp.LT, exp.EQ):
        if isinstance(c, cls) and is_tc(c.this):
            v = _lit_value(c.expression)
            d = _iso_day(v)
            if not d:
                return None
            fmt = _fmt_of(v)
            if cls is exp.GTE:
                return {"start": d, "fmt": fmt}
            if cls is exp.GT:
                return {"start": _shift(d, 1) if not re.search(r"\d{2}:\d{2}", str(v)) else d, "fmt": fmt}
            if cls is exp.LTE:
                return {"end": d, "fmt": fmt}
            if cls is exp.LT:
                return {"end": _shift(d, -1), "fmt": fmt}
            return {"start": d, "end": d, "fmt": fmt}
    return None


def _fmt_of(v) -> str:
    """日期字面量的写法：compact = 20261130，iso = 2026-11-30"""
    return "compact" if re.match(r"^\d{8}$", str(v or "")) else "iso"


def _step_labels(step: dict) -> dict:
    out = {}
    if step.get("x") and step.get("x_label"):
        out[str(step["x"]).lower()] = step["x_label"]
    for y, lab in zip(step.get("y") or [], step.get("y_labels") or []):
        if y and lab:
            out[str(y).lower()] = lab
    return out


def _dim_label(d: dict, fmap: dict) -> str:
    f = fmap.get((d.get("field") or "").lower())
    base = f["label"] if f else d.get("field") or d.get("alias") or ""
    g = d.get("grain")
    return f"{GRAIN_CN[g]}({base})" if g in GRAIN_CN else base


def _measure_label(m: dict, fmap: dict) -> str:
    if m.get("field") == "*":
        return "记录数"
    f = fmap.get((m.get("field") or "").lower())
    base = f["label"] if f else m.get("field") or ""
    return base + AGG_CN.get(m.get("agg"), "")


# ================================================================== 非 MySQL 语法的数据源（JDBC 接入的 PostgreSQL / Oracle / SQL Server 等）
# 二次编辑按 MySQL 语法拆和拼 SQL：这类数据源先把原始 SQL 转成 MySQL 语法，拼好的查询再转回原方言。

_MYSQL_STYLE = ("", "doris", "starrocks", "mysql", "clickhouse", "hive", "custom")


def _foreign(ds: str | None) -> bool:
    return (ds or "").lower() not in _MYSQL_STYLE


def _plain_name(name: str) -> bool:
    """不加引号也能原样认出来的名字：只有字母数字下划线、全大写或全小写（数据库按自己的规则折叠大小写）"""
    return bool(re.fullmatch(r"[A-Za-z_][A-Za-z0-9_$]*", name or "")) and (name == name.lower() or name == name.upper())


def _from_mysql(sql: str, ds: str | None) -> str:
    """把按 MySQL 语法拼好的查询转回数据源的方言。表名、字段名去掉多余的引号（Oracle 这类库加了引号就区分大小写）；
    ORDER BY 里引用的列别名换成位置序号（列别名保留引号，换成序号后不受大小写影响）"""
    if not _foreign(ds):
        return sql
    d = harness.dialect_of(ds)
    try:
        tree = sqlglot.parse_one(sql, read="mysql")
        for sel in list(tree.find_all(exp.Select)):
            aliases = {p.alias.lower(): i + 1 for i, p in enumerate(sel.expressions) if isinstance(p, exp.Alias)}
            order = sel.args.get("order")
            if order is not None and aliases:
                for o in order.expressions:
                    c = o.this
                    if isinstance(c, exp.Column) and not c.table and c.name.lower() in aliases:
                        o.set("this", exp.Literal.number(aliases[c.name.lower()]))
        for ident in list(tree.find_all(exp.Identifier)):
            if ident.args.get("quoted") and isinstance(ident.parent, (exp.Column, exp.Table)) and _plain_name(ident.name):
                ident.set("quoted", False)
        return tree.sql(dialect=d)
    except Exception as e:
        raise EditError(f"生成的查询转成 {ds} 语法失败：{str(e)[:160]}")


async def _harness_preds(spec_srv: dict, rules, full: str, d: str | None, fields: list[dict]) -> set[str]:
    """Harness 会给这张表加的行级条件（规整后的字符串），拆 SQL 时据此认出「数据权限」条件"""
    if not rules.row_filters:
        return set()
    try:
        g = harness.guard_sql(f"SELECT 1 FROM {full}", spec_srv.get("ds_type"), rules,
                              table_meta={full: {"time_column": None, "columns": [f["name"] for f in fields]}},
                              default_db=spec_srv.get("database") or "")
        if not g.ok:
            return set()
        t = sqlglot.parse_one(g.sql, read=harness.dialect_of(spec_srv.get("ds_type")))
        return {_norm(_unq(c).sql(dialect=d)) for c in _conjuncts(t.args.get("where"))}
    except Exception:
        return set()


async def _analyze(spec_srv: dict, sql: str, step: dict, rules, hints: list[dict] | None, label_chart: dict | None = None) -> dict:
    """
    拆原始 SQL：返回 {mode, source:{kind, full?, alias?, inner_sql?, time_nodes?}, fields, fmap, time_column, spec, exprs}
    source 只在执行器内部用，不回给前端。
    """
    ds = (spec_srv.get("ds_type") or "").lower()
    d = harness.dialect_of(ds)
    if step.get("template") or _TF in (sql or ""):
        raise EditError("这一步引用了上一步的查询结果，不能单独编辑")
    if _foreign(ds):
        try:
            sql = sqlglot.transpile((sql or "").strip().rstrip(";"), read=d, write="mysql")[0]
        except Exception as e:
            raise EditError(f"这条 SQL 解析不了：{str(e)[:160]}")
        d = "mysql"
    try:
        tree = sqlglot.parse_one((sql or "").strip().rstrip(";"), read=d)
    except Exception as e:
        raise EditError(f"这条 SQL 解析不了：{str(e)[:160]}")
    labels = _step_labels(step)
    hint_kind = {str(h.get("name") or "").lower(): kind_of(str(h.get("type") or "")) for h in hints or [] if isinstance(h, dict)}
    # 表格里已有的列名（明细表的中文表头）：拆不出字段注释时用它
    for h in hints or []:
        if isinstance(h, dict) and h.get("label") and str(h.get("label")) != str(h.get("name")):
            labels.setdefault(str(h.get("name") or "").lower(), str(h["label"])[:40])
    for y in step.get("y") or []:
        hint_kind.setdefault(str(y).lower(), "number")

    def outer_ok(t) -> bool:
        if not isinstance(t, exp.Select):
            return False
        if t.args.get("with_") or t.args.get("with") or t.args.get("joins") or t.args.get("distinct"):
            return False
        if any(p.find(exp.Window) for p in t.expressions):
            return False
        for k in ("where", "having", "order"):
            if t.args.get(k) is not None and t.args[k].find(exp.Window):
                return False
        if any(isinstance(p, exp.Star) for p in t.expressions) and t.args.get("group"):
            return False
        return isinstance(_source_of(t), (exp.Table, exp.Subquery))

    mode = "result"
    if outer_ok(tree):
        mode = "table" if isinstance(_source_of(tree), exp.Table) else "subquery"
        if mode == "subquery" and not isinstance(_source_of(tree).this, exp.Select):
            mode = "result"

    fields: list[dict] = []
    tc = None
    source: dict[str, Any] = {}
    window_cols: set[str] = set()
    if mode == "table":
        t = _source_of(tree)
        db = t.args.get("db").name if t.args.get("db") else (spec_srv.get("database") or "")
        full = f"{db}.{t.name}" if db else t.name
        desc = await mcp_client.describe(spec_srv, db or None, t.name)
        fields = [_field(c["name"], c.get("type") or "", c.get("comment") or "") for c in desc.get("columns") or []]
        tc = desc.get("time_column")
        source = {"kind": "table", "full": full, "db": db, "table": t.name, "label": desc.get("comment") or t.name}
    elif mode == "subquery":
        sub = _source_of(tree)
        inner: exp.Select = sub.this
        alias = sub.alias_or_name or "t"
        itab = _source_of(inner)
        icols: dict[str, dict] = {}
        label = alias
        if isinstance(itab, exp.Table) and not inner.args.get("joins"):
            db = itab.args.get("db").name if itab.args.get("db") else (spec_srv.get("database") or "")
            try:
                desc = await mcp_client.describe(spec_srv, db or None, itab.name)
                icols = {c["name"].lower(): c for c in desc.get("columns") or []}
                tc = desc.get("time_column")
                label = desc.get("comment") or itab.name
            except Exception:
                pass
        for p in inner.expressions:
            name = p.alias_or_name
            if not name or isinstance(p, exp.Star):
                continue
            body = p.unalias()
            col = icols.get(body.name.lower()) if isinstance(body, exp.Column) else None
            if body.find(exp.Window):
                window_cols.add(name.lower())
                fields.append(_field(name, "bigint", "去重 / 排名用的辅助列"))
            elif col:
                fields.append(_field(name, col.get("type") or "", col.get("comment") or ""))
            elif body.find(exp.AggFunc):
                fields.append(_field(name, "decimal", ""))
            else:
                fields.append(_field(name, {"number": "decimal", "date": "date", "datetime": "datetime"}.get(hint_kind.get(name.lower()), ""), ""))
        # 子查询里的时间范围（只有一处时才允许改）
        tnodes = []
        tr: dict = {}
        if tc:
            for c in _conjuncts(inner.args.get("where")):
                p = _time_part(_unq(c), tc)
                if p:
                    tnodes.append(c.sql(dialect=d))
                    tr.update({k: v for k, v in p.items() if v})
        source = {"kind": "subquery", "alias": alias, "inner": inner.sql(dialect=d), "label": label,
                  "time_nodes": tnodes if tr.get("start") and tr.get("end") else []}
        if tc and tr.get("start") and tr.get("end"):
            source["time"] = {"field": tc, "start": tr["start"], "end": tr["end"], "fmt": tr.get("fmt", "iso")}
        tc = None  # 外层没有时间条件可改；时间走子查询
        if not fields:
            mode, source, window_cols = "result", {}, set()
    if mode == "result":
        fields = []
        names = []
        try:
            names = list(tree.named_selects) if isinstance(tree, exp.Query) else []
        except Exception:
            names = []
        if not names or "*" in names:
            raise EditError("这条查询的输出列认不出来，不能在结果上编辑")
        for n in names:
            fields.append(_field(n, {"number": "decimal", "date": "date", "datetime": "datetime"}.get(hint_kind.get(n.lower()), ""), ""))
        stripped = tree.copy()
        stripped.set("limit", None)
        source = {"kind": "result", "inner": stripped.sql(dialect=d), "label": "查询结果"}

    fmap = {f["name"].lower(): f for f in fields}
    spec: dict[str, Any] = {"mode": mode, "dims": [], "measures": [], "filters": [], "having": [], "orders": [],
                            "limit": None, "time": None, "fixed": [], "fixed_having": []}
    exprs = {"dims": set(), "measures": set()}

    if mode == "result":
        for f in fields:
            if labels.get(f["name"].lower()):
                f["label"] = labels[f["name"].lower()]
        spec["dims"] = [{"field": f["name"], "alias": f["name"], "label": f["label"]} for f in fields]
        # 原 SQL 最外层的排序和前 N 条：输出列上的排序照搬到外面一层，保证取前 N 条的语义不变
        order = tree.args.get("order") if isinstance(tree, exp.Select) else None
        for o in order.expressions if order is not None else []:
            key = o.this
            if isinstance(key, exp.Column) and key.name.lower() in fmap:
                spec["orders"].append({"by": fmap[key.name.lower()]["name"], "dir": "desc" if o.args.get("desc") else "asc"})
        lim = tree.args.get("limit")
        if lim is not None:
            try:
                n = int(lim.expression.name)
                if 0 < n < rules.preview_rows:
                    spec["limit"] = n
            except Exception:
                pass
        return {"mode": mode, "source": source, "fields": fields, "fmap": fmap, "time_column": None, "spec": spec, "exprs": exprs,
                "dialect": d, "window_cols": window_cols}

    # 投影
    for p in tree.expressions:
        if isinstance(p, exp.Star) or (isinstance(p, exp.Column) and isinstance(p.this, exp.Star)):
            for f in fields:
                if f["name"].lower() not in window_cols:
                    spec["dims"].append({"field": f["name"], "alias": f["name"], "label": f["label"]})
            continue
        alias = p.alias_or_name
        inner = _unq(p.unalias())
        if inner.find(exp.AggFunc):
            m = _measure_of(inner)
            if m and (m["field"] == "*" or m["field"].lower() in fmap):
                spec["measures"].append({**m, "alias": alias, "label": labels.get(alias.lower()) or _measure_label(m, fmap)})
            else:
                e = inner.sql(dialect=d)
                exprs["measures"].add(e)
                spec["measures"].append({"expr": e, "alias": alias, "label": labels.get(alias.lower()) or alias})
        else:
            dd = _dim_of(inner)
            if dd and dd["field"].lower() in fmap:
                spec["dims"].append({**dd, "alias": alias, "label": labels.get(alias.lower()) or _dim_label(dd, fmap)})
            else:
                e = inner.sql(dialect=d)
                exprs["dims"].add(e)
                spec["dims"].append({"expr": e, "alias": alias, "label": labels.get(alias.lower()) or alias})

    # 早期的问数记录没保存类目 / 系列的名称：用 AI 原来那张图上的名称（「日期」「工单量」）
    if label_chart:
        names = [s.get("name") for s in (label_chart.get("series") or []) + (label_chart.get("extra_series") or []) if s.get("name")]
        if spec["dims"] and label_chart.get("x_label") and spec["dims"][0]["alias"].lower() not in labels:
            spec["dims"][0]["label"] = str(label_chart["x_label"])[:40]
        if names and len(names) == len(spec["measures"]):
            for m, n in zip(spec["measures"], names):
                if m["alias"].lower() not in labels:
                    m["label"] = str(n)[:40]

    # WHERE
    hpreds = await _harness_preds(spec_srv, rules, source.get("full") or "", d, fields) if mode == "table" else set()
    time: dict = {}
    for c in _conjuncts(tree.args.get("where")):
        cu = _unq(c)
        s = cu.sql(dialect=d)
        if _norm(s) in hpreds:
            spec["fixed"].append({"sql": s, "kind": "harness", "label": "数据权限：" + s})
            continue
        if any(col.name.lower() in window_cols for col in cu.find_all(exp.Column)):
            spec["fixed"].append({"sql": s, "kind": "logic", "label": "去重条件：" + s})
            continue
        part = _time_part(cu, tc)
        if part is not None and not (time.get("start") and "start" in part) and not (time.get("end") and "end" in part):
            time.update(part)
            continue
        f = _filter_of(cu)
        if f and f["field"].lower() in fmap:
            f["field"] = fmap[f["field"].lower()]["name"]
            spec["filters"].append(f)
            continue
        spec["fixed"].append({"sql": s, "kind": "other", "label": s})
    if mode == "table" and tc and time.get("start") and time.get("end"):
        spec["time"] = {"field": fmap.get(tc.lower(), {}).get("name", tc), "start": time["start"], "end": time["end"], "fmt": time.get("fmt", "iso")}
    elif time:
        # 只有半边的时间条件：原样保留
        for c in _conjuncts(tree.args.get("where")):
            cu = _unq(c)
            if _time_part(cu, tc) is not None:
                spec["fixed"].append({"sql": cu.sql(dialect=d), "kind": "other", "label": cu.sql(dialect=d)})
    if mode == "subquery" and source.get("time"):
        spec["time"] = {k: source["time"][k] for k in ("field", "start", "end", "fmt")}

    # HAVING
    aliases = {x["alias"].lower(): x for x in spec["measures"]}
    for c in _conjuncts(tree.args.get("having")):
        cu = _unq(c)
        done = False
        for cls, op in ((exp.GT, "gt"), (exp.GTE, "gte"), (exp.LT, "lt"), (exp.LTE, "lte"), (exp.EQ, "eq"), (exp.NEQ, "ne")):
            if isinstance(cu, cls):
                left, v = cu.this, _lit_value(cu.expression)
                target = None
                if isinstance(left, exp.Column) and left.name.lower() in aliases:
                    target = aliases[left.name.lower()]
                else:
                    lm = _measure_of(left)
                    target = next((x for x in spec["measures"] if lm and x.get("field") == lm["field"] and x.get("agg") == lm["agg"]), None)
                if target is not None and v is not None:
                    spec["having"].append({"measure": target["alias"], "op": op, "values": [str(v)]})
                    done = True
                break
        if not done:
            spec["fixed_having"].append(cu.sql(dialect=d))

    # ORDER BY
    sel_alias = [x["alias"] for x in spec["dims"] + spec["measures"]]
    proj = list(tree.expressions)
    by_sql = {}
    for x in spec["dims"] + spec["measures"]:
        by_sql[_norm(x.get("expr") or "")] = x["alias"]
    for p in proj:
        if not isinstance(p, exp.Star):
            by_sql[_norm(_unq(p.unalias()).sql(dialect=d))] = p.alias_or_name
    order = tree.args.get("order")
    for o in order.expressions if order is not None else []:
        key = _unq(o.this)
        alias = None
        if isinstance(key, exp.Column) and key.name.lower() in {a.lower() for a in sel_alias}:
            alias = next(a for a in sel_alias if a.lower() == key.name.lower())
        elif isinstance(key, exp.Literal) and not key.is_string and key.this.isdigit() and 0 < int(key.this) <= len(proj):
            alias = proj[int(key.this) - 1].alias_or_name
        else:
            alias = by_sql.get(_norm(key.sql(dialect=d)))
        if alias:
            spec["orders"].append({"by": alias, "dir": "desc" if o.args.get("desc") else "asc"})

    # LIMIT：比页面预览上限小的才算 TopN
    lim = tree.args.get("limit")
    if lim is not None:
        try:
            n = int(lim.expression.name)
            if 0 < n < rules.preview_rows:
                spec["limit"] = n
        except Exception:
            pass
    return {"mode": mode, "source": source, "fields": fields, "fmap": fmap, "time_column": tc if mode == "table" else (spec["time"] or {}).get("field"),
            "spec": spec, "exprs": exprs, "dialect": d, "window_cols": window_cols}


# ================================================================== 生成

def _q(name: str) -> str:
    return "`" + str(name).replace("`", "``") + "`"


def _val(v, kind: str) -> str:
    s = str(v if v is not None else "").strip()
    if kind == "number":
        try:
            f = float(s)
        except Exception:
            raise EditError(f"「{s}」不是数字")
        return str(int(f)) if f.is_integer() and abs(f) < 2 ** 53 else repr(f)
    return "'" + s.replace("\\", "\\\\").replace("'", "''") + "'"


def _like(v: str) -> str:
    s = str(v).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_").replace("'", "''")
    return f"'%{s}%'"


def _grain_expr(col: str, grain: str, ds: str) -> str:
    c = _q(col)
    if _foreign(ds) and grain in ("quarter", "week"):
        # 非 MySQL 语法的库：写成 sqlglot 能转对的形式（年、月、日、小时的 DATE_FORMAT 它能直接转）
        if grain == "quarter":
            m = f"EXTRACT(MONTH FROM {c})"
            q = f"CASE WHEN {m} <= 3 THEN 'Q1' WHEN {m} <= 6 THEN 'Q2' WHEN {m} <= 9 THEN 'Q3' ELSE 'Q4' END"
            return f"CONCAT(CONCAT(DATE_FORMAT({c}, '%Y'), '-'), {q})"
        d = harness.dialect_of(ds)
        if d == "oracle":
            wk = f"TRUNC({c}, 'IW')"
        elif d == "tsql":
            wk = f"DATEADD(DAY, 1 - DATEPART(WEEKDAY, {c}), CAST({c} AS DATE))"
        else:
            wk = f"DATE_TRUNC('week', {c})"
        return f"DATE_FORMAT({wk}, '%Y-%m-%d')"
    if ds == "clickhouse":
        return {"year": f"toString(toYear({c}))", "quarter": f"concat(toString(toYear({c})), '-Q', toString(toQuarter({c})))",
                "month": f"formatDateTime({c}, '%Y-%m')", "week": f"toString(toMonday({c}))", "day": f"toString(toDate({c}))",
                "hour": f"formatDateTime({c}, '%Y-%m-%d %H:00')"}[grain]
    if ds == "hive":
        return {"year": f"date_format({c}, 'yyyy')", "quarter": f"concat(year({c}), '-Q', quarter({c}))",
                "month": f"date_format({c}, 'yyyy-MM')", "week": f"date_format(date_sub({c}, pmod(datediff({c}, '1900-01-01'), 7)), 'yyyy-MM-dd')",
                "day": f"date_format({c}, 'yyyy-MM-dd')", "hour": f"date_format({c}, 'yyyy-MM-dd HH:00')"}[grain]
    return {"year": f"DATE_FORMAT({c}, '%Y')", "quarter": f"CONCAT(YEAR({c}), '-Q', QUARTER({c}))",
            "month": f"DATE_FORMAT({c}, '%Y-%m')", "week": f"DATE_FORMAT(DATE_SUB({c}, INTERVAL WEEKDAY({c}) DAY), '%Y-%m-%d')",
            "day": f"DATE_FORMAT({c}, '%Y-%m-%d')", "hour": f"DATE_FORMAT({c}, '%Y-%m-%d %H:00')"}[grain]


def _dim_expr(dm: dict, fmap: dict, ds: str) -> str:
    if dm.get("expr"):
        return dm["expr"]
    f = fmap[dm["field"].lower()]
    if dm.get("grain"):
        if f["kind"] not in ("date", "datetime"):
            raise EditError(f"「{f['label']}」不是日期字段，不能按{GRAIN_CN.get(dm['grain'], dm['grain'])}汇总")
        return _grain_expr(f["name"], dm["grain"], ds)
    e = _q(f["name"])
    if dm.get("fill") is not None:
        inner = f"NULLIF({e}, '')" if dm.get("nullif") else e
        e = f"COALESCE({inner}, {_val(dm['fill'], 'string')})"
    return e


def _agg_expr(m: dict, fmap: dict) -> str:
    if m.get("expr"):
        return m["expr"]
    agg = m.get("agg")
    if m.get("field") == "*":
        if agg != "count":
            raise EditError("「记录数」只能计数")
        return "COUNT(*)"
    f = fmap[m["field"].lower()]
    if agg in ("sum", "avg") and f["kind"] != "number":
        raise EditError(f"「{f['label']}」不是数值字段，不能{AGG_CN[agg]}")
    col = _q(f["name"])
    return {"sum": f"SUM({col})", "avg": f"AVG({col})", "count": f"COUNT({col})", "count_distinct": f"COUNT(DISTINCT {col})",
            "max": f"MAX({col})", "min": f"MIN({col})"}[agg]


def _cond(col_sql: str, kind: str, op: str, values: list, label: str) -> str:
    vals = [str(v).strip() for v in values or [] if str(v).strip() != ""]
    if op not in OPS:
        raise EditError(f"不认识的条件：{op}")
    if op in NO_VALUE_OPS:
        return f"{col_sql} IS NULL" if op == "is_null" else f"{col_sql} IS NOT NULL"
    if not vals:
        raise EditError(f"「{label}」的条件还没有填取值")
    if op in ("eq", "in"):
        return f"{col_sql} = {_val(vals[0], kind)}" if len(vals) == 1 else f"{col_sql} IN ({', '.join(_val(v, kind) for v in vals[:500])})"
    if op in ("ne", "not_in"):
        return f"{col_sql} <> {_val(vals[0], kind)}" if len(vals) == 1 else f"{col_sql} NOT IN ({', '.join(_val(v, kind) for v in vals[:500])})"
    if op == "contains":
        return "(" + " OR ".join(f"{col_sql} LIKE {_like(v)}" for v in vals[:50]) + ")"
    if op == "not_contains":
        return "(" + " AND ".join(f"{col_sql} NOT LIKE {_like(v)}" for v in vals[:50]) + ")"
    if op == "between":
        if len(vals) < 2:
            raise EditError(f"「{label}」介于要填两个值（用英文逗号隔开）")
        return f"{col_sql} BETWEEN {_val(vals[0], kind)} AND {_val(vals[1], kind)}"
    sym = {"gt": ">", "gte": ">=", "lt": "<", "lte": "<="}[op]
    return f"{col_sql} {sym} {_val(vals[0], kind)}"


def _time_cond(t: dict, fmap: dict) -> str:
    f = fmap.get(str(t.get("field") or "").lower())
    if not f:
        raise EditError("时间字段不在表里")
    s, e = str(t.get("start") or ""), str(t.get("end") or "")
    if not (_iso_day(s) and _iso_day(e)):
        raise EditError("时间范围的格式是 YYYY-MM-DD")
    s, e = _iso_day(s), _iso_day(e)
    col = _q(f["name"])
    if f["kind"] == "datetime":
        return f"{col} >= '{s} 00:00:00' AND {col} < '{_shift(e, 1)} 00:00:00'"
    if f["kind"] == "number":
        return f"{col} BETWEEN {s.replace('-', '')} AND {e.replace('-', '')}"
    if t.get("fmt") == "compact":
        return f"{col} BETWEEN '{s.replace('-', '')}' AND '{e.replace('-', '')}'"
    return f"{col} BETWEEN '{s}' AND '{e}'"


def _replace_inner_time(inner_sql: str, tc: str, start: str, end: str, fmt: str, d: str | None) -> str:
    """把子查询里时间字段上的条件换成新的起止日期（字面量格式保持原样）"""
    tree = sqlglot.parse_one(inner_sql, read=d)

    def lit(day: str, like) -> exp.Expression:
        if fmt == "compact" or re.match(r"^\d{8}$", str(_lit_value(like) or "")):
            v = day.replace("-", "")
            return exp.Literal.number(v) if isinstance(like, exp.Literal) and not like.is_string else exp.Literal.string(v)
        return exp.Literal.string(day)

    def is_tc(e):
        return isinstance(e, exp.Column) and e.name.lower() == tc.lower()

    for node in list(tree.find_all(exp.Between, exp.GTE, exp.GT, exp.LTE, exp.LT)):
        if node.find_ancestor(exp.Select) is not tree:
            continue  # 只改这一层的条件，不碰更里面的子查询
        if isinstance(node, exp.Between) and is_tc(node.this):
            node.set("low", lit(start, node.args.get("low")))
            node.set("high", lit(end, node.args.get("high")))
        elif isinstance(node, (exp.GTE, exp.GT)) and is_tc(node.this):
            node.replace(exp.GTE(this=node.this.copy(), expression=lit(start, node.expression)))
        elif isinstance(node, (exp.LTE, exp.LT)) and is_tc(node.this):
            node.replace(exp.LTE(this=node.this.copy(), expression=lit(end, node.expression)))
    return tree.sql(dialect=d)


def _validate(spec_in: dict, a: dict, rules) -> dict:
    """用原始 SQL 拆出来的信息校验前端改过的 spec：字段要存在，复杂计算和原样条件只能删不能加"""
    fmap, base = a["fmap"], a["spec"]
    mode = a["mode"]
    out: dict[str, Any] = {"mode": mode, "dims": [], "measures": [], "filters": [], "having": [], "orders": [], "limit": None,
                           "time": None, "fixed": [], "fixed_having": []}
    seen: set[str] = set()

    def alias_of(x: dict, default: str) -> str:
        al = str(x.get("alias") or "").strip() or default
        al = re.sub(r"[^A-Za-z0-9_一-龥]", "_", al)[:60] or default
        if not re.match(r"^[A-Za-z_一-龥]", al):
            al = "c_" + al
        k, i = al, 2
        while k.lower() in seen:
            k, i = f"{al}_{i}", i + 1
        seen.add(k.lower())
        return k

    for x in spec_in.get("dims") or []:
        if not isinstance(x, dict):
            continue
        if x.get("expr"):
            if x["expr"] not in a["exprs"]["dims"]:
                raise EditError("不能新增自定义的计算表达式")
            out["dims"].append({"expr": x["expr"], "alias": alias_of(x, "dim"), "label": str(x.get("label") or x.get("alias") or "")[:40]})
            continue
        f = fmap.get(str(x.get("field") or "").lower())
        if not f or f["name"].lower() in a["window_cols"]:
            raise EditError(f"字段「{x.get('field')}」不在{'表' if mode == 'table' else '查询结果'}里")
        g = x.get("grain") if x.get("grain") in GRAIN_CN else None
        if g and mode == "result":
            g = None
        dm = {"field": f["name"], "alias": alias_of(x, f["name"] if not g else f"{f['name']}_{g}"),
              "label": str(x.get("label") or "")[:40] or _dim_label({"field": f["name"], "grain": g}, fmap)}
        if g:
            dm["grain"] = g
        if x.get("fill") is not None and not g:
            dm["fill"], dm["nullif"] = str(x["fill"])[:40], bool(x.get("nullif"))
        out["dims"].append(dm)
    for x in spec_in.get("measures") or []:
        if not isinstance(x, dict):
            continue
        if mode == "result":
            raise EditError("在查询结果上编辑时不能再做汇总计算")
        if x.get("expr"):
            if x["expr"] not in a["exprs"]["measures"]:
                raise EditError("不能新增自定义的计算表达式")
            out["measures"].append({"expr": x["expr"], "alias": alias_of(x, "val"), "label": str(x.get("label") or x.get("alias") or "")[:40]})
            continue
        agg = x.get("agg")
        if agg not in AGG_CN:
            raise EditError("计算方式只能是求和、平均值、计数、去重计数、最大值、最小值")
        fld = str(x.get("field") or "")
        if fld != "*":
            f = fmap.get(fld.lower())
            if not f or f["name"].lower() in a["window_cols"]:
                raise EditError(f"字段「{fld}」不在{'表' if mode == 'table' else '查询结果'}里")
            fld = f["name"]
        m = {"field": fld, "agg": agg}
        out["measures"].append({**m, "alias": alias_of(x, f"{fld if fld != '*' else 'row'}_{agg}"),
                                "label": str(x.get("label") or "")[:40] or _measure_label(m, fmap)})
    if not out["dims"] and not out["measures"]:
        raise EditError("至少要保留一列")
    for x in spec_in.get("filters") or []:
        if not isinstance(x, dict):
            continue
        f = fmap.get(str(x.get("field") or "").lower())
        if not f:
            raise EditError(f"过滤字段「{x.get('field')}」不在{'表' if mode == 'table' else '查询结果'}里")
        op = x.get("op")
        if op not in OPS:
            raise EditError("过滤条件不认识")
        vals = [str(v).strip() for v in (x.get("values") or []) if str(v).strip() != ""][:500]
        out["filters"].append({"field": f["name"], "op": op, "values": vals})
    malias = {m["alias"].lower(): m for m in out["measures"]}
    for x in spec_in.get("having") or []:
        if not isinstance(x, dict):
            continue
        m = malias.get(str(x.get("measure") or "").lower())
        if not m:
            raise EditError("计算字段筛选里选的计算已经不在了")
        if x.get("op") not in ("gt", "gte", "lt", "lte", "eq", "ne", "between"):
            raise EditError("计算字段筛选只支持比较大小")
        out["having"].append({"measure": m["alias"], "op": x["op"], "values": [str(v).strip() for v in x.get("values") or [] if str(v).strip()][:2]})
    allias = {x["alias"].lower(): x["alias"] for x in out["dims"] + out["measures"]}
    for x in spec_in.get("orders") or []:
        if isinstance(x, dict) and str(x.get("by") or "").lower() in allias:
            out["orders"].append({"by": allias[str(x["by"]).lower()], "dir": "asc" if x.get("dir") == "asc" else "desc"})
    lim = spec_in.get("limit")
    if lim not in (None, "", 0):
        try:
            n = int(lim)
        except Exception:
            raise EditError("TopN 要填正整数")
        if n < 1:
            raise EditError("TopN 要填正整数")
        out["limit"] = min(n, rules.preview_rows if not out["measures"] else 2000)
    # 原样保留的条件：只能从原来的里面删；数据权限、去重条件始终保留
    keep = {_norm(x.get("sql") if isinstance(x, dict) else str(x)) for x in spec_in.get("fixed") or []}
    for x in base["fixed"]:
        if x["kind"] in ("harness", "logic") or _norm(x["sql"]) in keep:
            out["fixed"].append(x)
    keep_h = {_norm(str(x)) for x in spec_in.get("fixed_having") or []}
    out["fixed_having"] = [x for x in base["fixed_having"] if _norm(x) in keep_h]
    # 时间范围：沿用原来的时间字段，只改起止日期；不超过 Harness 允许的最长跨度
    t_in, t_base = spec_in.get("time"), base.get("time")
    if t_base:
        s = _iso_day((t_in or {}).get("start")) or t_base["start"]
        e = _iso_day((t_in or {}).get("end")) or t_base["end"]
        if s > e:
            raise EditError("开始日期不能晚于结束日期")
        out["time"] = {**t_base, "start": s, "end": e}
    return out


def _source_sql(a: dict, spec: dict) -> str:
    src, d = a["source"], a["dialect"]
    if src["kind"] == "table":
        return ".".join(_q(x) for x in [src["db"], src["table"]] if x)
    if src["kind"] == "subquery":
        inner = src["inner"]
        t = spec.get("time")
        if t and src.get("time"):
            inner = _replace_inner_time(inner, src["time"]["field"], t["start"], t["end"], src["time"].get("fmt", "iso"), d)
        return f"({inner}) AS {_q(src['alias'])}"
    return f"({src['inner']}) AS {_q('q')}"


def build_sql(a: dict, spec: dict, ds: str) -> str:
    fmap = a["fmap"]
    sel, grp = [], []
    for dm in spec["dims"]:
        e = _dim_expr(dm, fmap, ds)
        sel.append(f"{e} AS {_q(dm['alias'])}")
        grp.append(e)
    for m in spec["measures"]:
        sel.append(f"{_agg_expr(m, fmap)} AS {_q(m['alias'])}")
    where = [x["sql"] for x in spec["fixed"]]
    if spec.get("time") and a["mode"] == "table":
        where.append(_time_cond(spec["time"], fmap))
    for f in spec["filters"]:
        fl = fmap[f["field"].lower()]
        where.append(_cond(_q(fl["name"]), fl["kind"], f["op"], f["values"], fl["label"]))
    malias = {m["alias"]: m for m in spec["measures"]}
    having = []
    for h in spec["having"]:
        m = malias[h["measure"]]
        having.append(_cond(_agg_expr(m, fmap), "number", h["op"], h["values"], m["label"]))
    having += spec.get("fixed_having") or []
    sql = f"SELECT {', '.join(sel)} FROM {_source_sql(a, spec)}"
    if where:
        sql += " WHERE " + " AND ".join(f"({w})" for w in where)
    if spec["measures"] and grp:
        sql += " GROUP BY " + ", ".join(grp)
    if having:
        sql += " HAVING " + " AND ".join(f"({h})" for h in having)
    if spec["orders"]:
        sql += " ORDER BY " + ", ".join(f"{_q(o['by'])} {'DESC' if o['dir'] == 'desc' else 'ASC'}" for o in spec["orders"])
    if spec.get("limit"):
        sql += f" LIMIT {int(spec['limit'])}"
    return sql


def describe_spec(spec: dict, a: dict) -> str:
    """生成的查询的中文说明（写进 SQL 翻译里）"""
    fmap = a["fmap"]
    parts = []
    dims = [d["label"] for d in spec["dims"]]
    if spec["measures"]:
        if dims:
            parts.append("按 " + "、".join(dims) + " 分组")
        parts.append("计算 " + "、".join(m["label"] for m in spec["measures"]))
    else:
        parts.append("列出 " + "、".join(dims[:8]) + (f" 等 {len(dims)} 列" if len(dims) > 8 else ""))
    if spec.get("time"):
        parts.append(f"时间 {spec['time']['start']} ~ {spec['time']['end']}")
    for f in spec["filters"]:
        lab = fmap.get(f["field"].lower(), {}).get("label", f["field"])
        parts.append(f"{lab} {OPS[f['op']]}" + ("" if f["op"] in NO_VALUE_OPS else " " + "、".join(f["values"][:10])))
    lab_of = {m["alias"]: m["label"] for m in spec["measures"]}
    for h in spec["having"]:
        parts.append(f"{lab_of.get(h['measure'], h['measure'])} {OPS[h['op']]} {'、'.join(h['values'])}")
    if spec["orders"]:
        all_lab = {x["alias"]: x["label"] for x in spec["dims"] + spec["measures"]}
        parts.append("按 " + "、".join(f"{all_lab.get(o['by'], o['by'])}{'降序' if o['dir'] == 'desc' else '升序'}" for o in spec["orders"]))
    if spec.get("limit"):
        parts.append(f"取前 {spec['limit']} 条")
    return "用户二次编辑：" + "；".join(parts)


# ================================================================== 图表

def _is_time_dim(dm: dict, fmap: dict, tc: str | None) -> bool:
    if dm.get("grain"):
        return True
    f = fmap.get(str(dm.get("field") or "").lower())
    return bool(f and (f["kind"] in ("date", "datetime") or (tc and f["name"].lower() == tc.lower())))


def build_chart(spec: dict, a: dict, res: dict, old: dict | None) -> dict | None:
    """按编辑后的查询画图：1 个分组照原来的样子画；2 个分组画成分组柱状 / 多条折线；3 个以上只给表格"""
    old = old or {}
    cols = [c["name"] for c in res.get("columns") or []]
    rows = res.get("rows") or []
    idx = {c.lower(): i for i, c in enumerate(cols)}
    dims, ms, fmap = spec["dims"], spec["measures"], a["fmap"]
    labels = {x["alias"].lower(): x["label"] for x in dims + ms}
    raw = {"columns": [labels.get(c.lower(), c) for c in cols], "rows": rows[:2000]}
    base = {"id": old.get("id") or "c1", "title": old.get("title") or "", "source_step": old.get("source_step"),
            "unit": old.get("unit") or "", "raw": raw,
            "measures_meta": [{"label": m["label"], "agg": m.get("agg") or ""} for m in ms]}
    if ms and old.get("series") and ms[0]["label"] != (old.get("series") or [{}])[0].get("name"):
        base["unit"] = ""
    if not ms:
        return {**base, "type": "table", "alt_types": ["table"], "x_label": "", "categories": [], "series": [], "extra_series": []}
    if not rows:
        return {**base, "type": old.get("type") or "bar", "alt_types": old.get("alt_types") or ["bar"], "x_label": dims[0]["label"] if dims else "",
                "categories": [], "series": [{"name": m["label"], "data": []} for m in ms], "extra_series": []}
    mi = [idx.get(m["alias"].lower()) for m in ms]
    if len(dims) == 0:
        return {**base, "type": "bar", "alt_types": ["bar"], "x_label": "计算", "categories": [m["label"] for m in ms],
                "series": [{"name": "数值", "data": [charts.to_num(rows[0][i]) if i is not None else None for i in mi]}], "extra_series": []}
    tc = a.get("time_column")
    if len(dims) == 1:
        x = dims[0]
        xi = idx.get(x["alias"].lower(), 0)
        is_time = _is_time_dim(x, fmap, tc)
        data = list(rows)
        if not spec["orders"]:
            if is_time:
                data.sort(key=lambda r: str(r[xi]))
            elif mi[0] is not None:
                data.sort(key=lambda r: -(charts.to_num(r[mi[0]]) or 0))
        cats = ["（空）" if r[xi] is None or r[xi] == "" else str(r[xi]) for r in data]
        series = [{"name": m["label"], "data": [charts.to_num(r[i]) if i is not None else None for r in data]} for m, i in zip(ms, mi)][:8]
        series, extra = charts._plot_series(series, [m["alias"] for m in ms[:8]])
        if is_time:
            alt = ["line", "bar"]
            cats = charts._short_dates(cats)
        else:
            single_pos = len(series) == 1 and all((v or 0) >= 0 for v in series[0]["data"]) and sum(v or 0 for v in series[0]["data"]) > 0
            alt = ["bar", "pie", "pareto"] if single_pos and len(cats) > 1 else ["bar"]
        ctype = old.get("type") if old.get("type") in alt else alt[0]
        return {**base, "type": ctype, "alt_types": alt, "x_label": x["label"], "categories": cats, "series": series, "extra_series": extra}
    if len(dims) == 2:
        times = [_is_time_dim(dm, fmap, tc) for dm in dims]
        xk = 0 if times[0] or not times[1] else 1
        x, s = dims[xk], dims[1 - xk]
        xi, si, m = idx.get(x["alias"].lower(), 0), idx.get(s["alias"].lower(), 1), ms[0]
        vi = mi[0]
        cells: dict[tuple, float] = {}
        xtot: dict[str, float] = {}
        stot: dict[str, float] = {}
        for r in rows:
            xv = "（空）" if r[xi] is None or r[xi] == "" else str(r[xi])
            sv = "（空）" if r[si] is None or r[si] == "" else str(r[si])
            v = charts.to_num(r[vi]) if vi is not None else None
            cells[(xv, sv)] = (cells.get((xv, sv)) or 0) + (v or 0)
            xtot[xv] = xtot.get(xv, 0) + (v or 0)
            stot[sv] = stot.get(sv, 0) + (v or 0)
        if times[xk]:
            cats = sorted(xtot)
        elif spec["orders"]:
            cats = list(dict.fromkeys("（空）" if r[xi] is None or r[xi] == "" else str(r[xi]) for r in rows))
        else:
            cats = sorted(xtot, key=lambda k: -xtot[k])
        top = sorted(stot, key=lambda k: -stot[k])[:8]
        rest = [k for k in stot if k not in top]
        series = [{"name": sv, "data": [cells.get((xv, sv)) for xv in cats]} for sv in top]
        note = None
        if rest:
            if m.get("agg") in ADDITIVE:
                series.append({"name": "其他", "data": [sum(cells.get((xv, sv)) or 0 for sv in rest) or None for xv in cats]})
            note = f"{s['label']} 有 {len(stot)} 个取值，图上只画了前 8 个" + ("，其余合并为「其他」" if m.get("agg") in ADDITIVE else "") + "；表格视图里是完整数据"
        alt = ["line", "bar"] if times[xk] else ["bar"]
        if times[xk]:
            cats_show = charts._short_dates(cats)
        else:
            cats_show = cats
        ctype = old.get("type") if old.get("type") in alt else alt[0]
        out = {**base, "type": ctype, "alt_types": alt, "x_label": x["label"], "categories": cats_show, "series": series, "extra_series": [],
               "pivot": {"x": x["label"], "by": s["label"], "measure": m["label"], "agg": m.get("agg") or ""}}
        if len(ms) > 1:
            note = (note + "；" if note else "") + f"两个分组时图上只画第一个计算「{m['label']}」"
        if note:
            out["note"] = note
        return out
    return {**base, "type": "table", "alt_types": ["table"], "x_label": "", "categories": [], "series": [], "extra_series": [],
            "note": "分组超过 2 个，只用表格展示"}


# ================================================================== 对外接口

def _public(a: dict, spec: dict, rules) -> dict:
    """回给前端的拆解结果（不含源头 SQL）"""
    fields = [{k: f[k] for k in ("name", "type", "kind", "label", "comment")} for f in a["fields"] if f["name"].lower() not in a["window_cols"]]
    src = a["source"]
    out_spec = copy.deepcopy(spec)
    if out_spec.get("time"):
        out_spec["time"].pop("fmt", None)
    return {"editable": True, "mode": a["mode"], "source_label": src.get("label") or "", "table": src.get("full") or "",
            "fields": fields, "spec": out_spec, "time_column": a.get("time_column"),
            "limits": {"preview_rows": rules.preview_rows, "max_days": rules.time_max_days if rules.require_time else None},
            "aggs": AGG_CN, "grains": GRAIN_CN, "ops": OPS}


async def parse(body: dict) -> dict:
    """
    body: {server, sql（原始 SQL）, step, columns?（结果列的类型提示）, harness, user}
    返回 {editable, reason?, mode, source_label, table, fields, spec, time_column, limits, aggs, grains, ops}
    """
    rules = harness.build_rules(body.get("harness"), body.get("user"))
    try:
        a = await _analyze(body.get("server") or {}, str(body.get("sql") or ""), body.get("step") or {}, rules, body.get("columns"), body.get("label_chart"))
    except EditError as e:
        return {"editable": False, "reason": str(e)}
    except mcp_client.DataSourceError as e:
        return {"editable": False, "reason": f"读取表结构失败：{str(e)[:300]}"}
    return _public(a, a["spec"], rules)


async def run(body: dict) -> dict:
    """
    body: {server, sql（原始 SQL）, spec（改过的）, step, chart?, table?, columns?, harness, user, today}
    返回 {ok, error?, sql, final_sql, applied, masked, columns, rows, row_count, truncated, duration_ms, chart?, table?, step_patch, spec, notes}
    """
    spec_srv = body.get("server") or {}
    rules = harness.build_rules(body.get("harness"), body.get("user"))
    notes: list[str] = []
    try:
        a = await _analyze(spec_srv, str(body.get("sql") or ""), body.get("step") or {}, rules, body.get("columns"), body.get("label_chart"))
        spec = _validate(body.get("spec") or {}, a, rules)
        if spec.get("time") and rules.require_time:
            s, e = date.fromisoformat(spec["time"]["start"]), date.fromisoformat(spec["time"]["end"])
            if (e - s).days + 1 > rules.time_max_days:
                spec["time"]["start"] = (e - timedelta(days=rules.time_max_days - 1)).isoformat()
                notes.append(f"时间范围超过了数据过滤规则允许的 {rules.time_max_days} 天，已收窄为 {spec['time']['start']} ~ {spec['time']['end']}")
        ds = (spec_srv.get("ds_type") or "").lower()
        sql = build_sql(a, spec, ds)
        sql = _from_mysql(sql, ds)
        limit = spec.get("limit") or (2000 if spec["measures"] else rules.preview_rows)
        tr = None
        if spec.get("time"):
            tr = {"start": spec["time"]["start"], "end": spec["time"]["end"]}
        res = await snapshot._run_sql(spec_srv, sql, rules, tr, limit, False, body.get("today"))
    except EditError as e:
        return {"ok": False, "error": str(e)}
    except snapshot.SnapshotError as e:
        return {"ok": False, "error": str(e)}
    except mcp_client.DataSourceError as e:
        return {"ok": False, "error": f"查询失败：{str(e)[:500]}"}

    step = body.get("step") or {}
    chart = None
    table = None
    if body.get("chart") is not None or spec["measures"]:
        chart = build_chart(spec, a, res, body.get("chart"))
        if chart and chart.get("note"):
            notes.append(chart["note"])
    if body.get("table") is not None:
        st = {**step, "title": (body.get("table") or {}).get("title") or step.get("title") or ""}
        labels = {x["alias"]: x["label"] for x in spec["dims"] + spec["measures"]}
        old = copy.deepcopy(body.get("table") or {})
        old["columns"] = [{"name": c["name"], "label": labels.get(c["name"]) or c["name"]} for c in res["columns"]]
        table = await snapshot._rebuild_table(old, st, res, spec_srv, rules, True)
    dims, ms = spec["dims"], spec["measures"]
    step_patch = {"sql": res["sql"], "applied": res.get("applied") or [], "rows": res.get("row_count"), "duration_ms": res.get("duration_ms"),
                  "explain": describe_spec(spec, a), "x": dims[0]["alias"] if dims else None, "x_label": dims[0]["label"] if dims else "",
                  "y": [m["alias"] for m in ms], "y_labels": [m["label"] for m in ms], "edited": True}
    if not ms:
        step_patch.pop("x", None)
    out_spec = copy.deepcopy(spec)
    if out_spec.get("time"):
        out_spec["time"].pop("fmt", None)
    return {"ok": True, "sql": sql, "final_sql": res["sql"], "applied": res.get("applied") or [], "masked": res.get("masked") or [],
            "columns": res["columns"], "rows": res["rows"][:2000], "row_count": res.get("row_count"), "truncated": bool(res.get("truncated")),
            "duration_ms": res.get("duration_ms"), "chart": chart, "table": table, "step_patch": step_patch, "spec": out_spec, "notes": notes}


async def values(body: dict) -> dict:
    """过滤取值的候选：{server, sql, step, field, keyword?, harness, user, today} → {values:[{value, count}]}"""
    spec_srv = body.get("server") or {}
    rules = harness.build_rules(body.get("harness"), body.get("user"))
    try:
        a = await _analyze(spec_srv, str(body.get("sql") or ""), body.get("step") or {}, rules, body.get("columns"), body.get("label_chart"))
        f = a["fmap"].get(str(body.get("field") or "").lower())
        if not f or f["kind"] in ("date", "datetime") or f["name"].lower() in a["window_cols"]:
            return {"values": []}
        base = a["spec"]
        where = [x["sql"] for x in base["fixed"] if x["kind"] in ("harness", "logic")]
        if base.get("time") and a["mode"] == "table":
            where.append(_time_cond(base["time"], a["fmap"]))
        kw = str(body.get("keyword") or "").strip()
        col = _q(f["name"])
        if kw:
            where.append(f"{col} LIKE {_like(kw)}")
        sql = f"SELECT {col} AS v, COUNT(*) AS n FROM {_source_sql(a, base)}"
        if where:
            sql += " WHERE " + " AND ".join(f"({w})" for w in where)
        sql += f" GROUP BY {col} ORDER BY n DESC LIMIT 50"
        sql = _from_mysql(sql, spec_srv.get("ds_type"))
        tr = {"start": base["time"]["start"], "end": base["time"]["end"]} if base.get("time") else None
        res = await snapshot._run_sql(spec_srv, sql, rules, tr, 50, False, body.get("today"))
        if res.get("masked"):
            return {"values": [], "masked": True}
        return {"values": [{"value": r[0], "count": r[1]} for r in res["rows"] if r and r[0] not in (None, "")]}
    except (EditError, snapshot.SnapshotError, mcp_client.DataSourceError) as e:
        return {"values": [], "error": str(e)[:300]}
