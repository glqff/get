"""
数据过滤 Harness。

问数链路的顺序是：先过滤（用户筛选条件归一 + 权限/范围规则 + 记忆过滤）→ 再生成 SQL → 校验/改写 → 才查询。
这里实现三件事：
1. build_rules   ：把后端下发的规则集解析成对当前用户生效的约束（行级过滤模板在此处代入用户属性）；
2. guard_sql     ：用 sqlglot 解析模型生成的 SQL，只读校验、跨表策略、禁止字段、注入行级/时间过滤、限制行数；
3. filter_memories / mask_rows：记忆进入提示词前的过滤，以及结果里的敏感字段打码。
"""
from __future__ import annotations

import datetime as dt
import fnmatch
import re
from dataclasses import dataclass, field

import sqlglot
from sqlglot import exp

from .masking import mask_value, matches

# 数据源类型 / SQL 方言 → sqlglot 方言名。后几个是 JDBC 数据源可选的方言；「jdbc」（通用 SQL）不在表里，按 sqlglot 默认方言处理
DIALECTS = {"doris": "doris", "starrocks": "starrocks", "mysql": "mysql", "clickhouse": "clickhouse", "hive": "hive",
            "postgres": "postgres", "oracle": "oracle", "tsql": "tsql", "trino": "trino", "presto": "presto", "snowflake": "snowflake",
            "redshift": "redshift", "spark": "spark", "sqlite": "sqlite", "duckdb": "duckdb"}
_FORBIDDEN = tuple(getattr(exp, n) for n in ("Insert", "Update", "Delete", "Create", "Drop", "Alter", "AlterTable", "Command", "Into",
                                              "Merge", "TruncateTable", "Use", "Set", "Grant", "Transaction", "Commit", "Rollback",
                                              "LoadData", "Copy") if hasattr(exp, n))
_TPL = re.compile(r"\{\{\s*user\.([A-Za-z0-9_.]+)\s*\}\}")


def dialect_of(ds_type: str | None) -> str | None:
    return DIALECTS.get((ds_type or "").lower())


@dataclass
class Rules:
    preview_rows: int = 200
    export_rows: int = 100000
    require_time: bool = False
    time_default_days: int = 30
    time_max_days: int = 366
    time_exempt: list[str] = field(default_factory=lambda: ["dim_*"])     # 维表：不强制按时间过滤
    join_mode: str = "segmented"
    mask: list[tuple[str, list[str]]] = field(default_factory=list)     # [(表匹配, 字段模式)]
    deny: list[tuple[str, list[str]]] = field(default_factory=list)
    row_filters: list[dict] = field(default_factory=list)                # {name, table_pattern, column, op, value}
    blocked: list[dict] = field(default_factory=list)                    # {name, table_pattern, reason}：缺少用户属性而无法确定范围
    memory: dict = field(default_factory=lambda: {"min_score": 0.45, "top_k": 8, "max_chars": 6000, "human_first": True})
    can_export: bool = True
    summary: list[str] = field(default_factory=list)                     # 给用户和模型看的规则摘要


def _lookup(user: dict, path: str):
    cur = user
    for part in path.split("."):
        if not isinstance(cur, dict) or part not in cur:
            return None
        cur = cur[part]
    return cur


def _resolve(value, user: dict):
    """把 {{user.attrs.x}} / {{user.username}} 代入；任何一个取不到返回 (None, 缺失的路径)"""
    if isinstance(value, list):
        out = []
        for v in value:
            r, miss = _resolve(v, user)
            if miss:
                return None, miss
            out.append(r)
        return out, None
    if not isinstance(value, str):
        return value, None
    missing = None

    def sub(m):
        nonlocal missing
        v = _lookup(user, m.group(1))
        if v is None or v == "":
            missing = m.group(1)
            return ""
        return str(v)

    whole = _TPL.fullmatch(value.strip())
    if whole:
        v = _lookup(user, whole.group(1))
        return (v, None) if v not in (None, "") else (None, whole.group(1))
    out = _TPL.sub(sub, value)
    return (None, missing) if missing else (out, None)


def build_rules(harness: dict | None, user: dict | None) -> Rules:
    h, user = harness or {}, user or {}
    r = Rules(can_export=bool(h.get("export", True)))
    sensitive_ok = bool(h.get("sensitive"))
    for rule in sorted(h.get("rules") or [], key=lambda x: x.get("priority") or 100):
        t, cfg = rule.get("rule_type"), rule.get("config") or {}
        pat, name = (rule.get("table_pattern") or "").strip(), rule.get("name") or t
        if t == "row_limit":
            r.preview_rows = max(1, min(int(cfg.get("preview") or 200), 1000))
            r.export_rows = max(1, min(int(cfg.get("export") or 100000), 2_000_000))
            r.summary.append(f"行数上限：页面预览 {r.preview_rows} 行，导出 {r.export_rows} 行")
        elif t == "time_filter":
            r.require_time = True
            r.time_default_days = max(1, int(cfg.get("defaultDays") or 30))
            r.time_max_days = max(1, int(cfg.get("maxDays") or 366))
            ex = cfg.get("exemptTables", ["dim_*"])
            if isinstance(ex, str):
                ex = re.split(r"[,，\s]+", ex)
            r.time_exempt = [str(p).strip() for p in ex or [] if str(p).strip()]
            r.summary.append(f"带时间字段的事实表必须按时间过滤（未指定时默认最近 {r.time_default_days} 天，最长 {r.time_max_days} 天）")
            if r.time_exempt:
                r.summary.append(f"维表（{'、'.join(r.time_exempt)}）不按问题的时间范围过滤：同一主键有多条记录时取时间字段最新的一条")
        elif t == "join_policy":
            r.join_mode = "allow" if cfg.get("mode") == "allow" else "segmented"
            if r.join_mode == "segmented":
                r.summary.append("跨表问题不做 JOIN：分段查询后在内存中合并")
        elif t == "column_mask":
            if not sensitive_ok:
                pats = [p for p in cfg.get("patterns") or [] if p]
                if pats:
                    r.mask.append((pat, pats))
                    r.summary.append(f"敏感字段脱敏：{'、'.join(pats)}")
        elif t == "column_deny":
            pats = [p for p in cfg.get("patterns") or [] if p]
            if pats:
                r.deny.append((pat, pats))
                r.summary.append(f"禁止查询的字段：{'、'.join(pats)}" + (f"（{pat}）" if pat else ""))
        elif t == "row_filter":
            col, op = (cfg.get("column") or "").strip(), (cfg.get("op") or "=").strip().lower()
            if not col:
                continue
            val, missing = _resolve(cfg.get("value"), user)
            if missing:
                if (cfg.get("onMissing") or "deny") == "deny":
                    r.blocked.append({"name": name, "table_pattern": pat, "reason": f"规则「{name}」需要用户属性 {missing}，当前用户没有配置"})
                continue
            if op == "in" and isinstance(val, str):
                val = [x.strip() for x in re.split(r"[,，]", val) if x.strip()]
            r.row_filters.append({"name": name, "table_pattern": pat, "column": col, "op": op, "value": val})
            r.summary.append(f"行级过滤「{name}」：{pat or '全部表'} 的 {col} {op} {val}")
        elif t == "memory_filter":
            r.memory = {"min_score": float(cfg.get("minScore", 0.45)), "top_k": int(cfg.get("topK", 8)),
                        "max_chars": int(cfg.get("maxChars", 6000)), "human_first": bool(cfg.get("humanFirst", True))}
    return r


def table_matches(full_name: str, pattern: str) -> bool:
    """表匹配：空 = 全部；支持 * 通配；不带库名的模式只比表名"""
    if not pattern:
        return True
    full = full_name.lower()
    for p in re.split(r"[,，\s]+", pattern.lower()):
        if not p:
            continue
        if fnmatch.fnmatchcase(full, p) or ("." not in p and fnmatch.fnmatchcase(full.split(".")[-1], p)):
            return True
    return False


def time_exempt(full_name: str, rules: "Rules") -> bool:
    """维表 / 快照表：不强制时间过滤"""
    return any(table_matches(full_name, p) for p in rules.time_exempt)


def _patterns_for(table: str, items: list[tuple[str, list[str]]]) -> list[str]:
    out: list[str] = []
    for pat, cols in items:
        if table_matches(table, pat):
            out += cols
    return out


# ------------------------------------------------------------------ SQL 校验 / 改写

@dataclass
class GuardResult:
    ok: bool
    sql: str
    applied: list[str] = field(default_factory=list)
    violations: list[str] = field(default_factory=list)
    tables: list[str] = field(default_factory=list)
    mask_columns: list[str] = field(default_factory=list)
    limit: int | None = None
    cross_table: bool = False

    def dict(self) -> dict:
        return {"ok": self.ok, "final_sql": self.sql, "applied": self.applied, "violations": self.violations,
                "tables": self.tables, "mask_columns": self.mask_columns, "limit": self.limit}


def _lit(v):
    if isinstance(v, bool):
        return exp.Literal.number(1 if v else 0)
    if isinstance(v, (int, float)):
        return exp.Literal.number(v)
    return exp.Literal.string(str(v))


def _predicate(col: exp.Expression, op: str, value) -> exp.Expression:
    op = (op or "=").lower()
    if op == "in":
        vals = value if isinstance(value, list) else [value]
        return exp.In(this=col, expressions=[_lit(v) for v in vals])
    if op == "between" and isinstance(value, (list, tuple)) and len(value) == 2:
        return exp.Between(this=col, low=_lit(value[0]), high=_lit(value[1]))
    cls = {"=": exp.EQ, "!=": exp.NEQ, "<>": exp.NEQ, ">": exp.GT, ">=": exp.GTE, "<": exp.LT, "<=": exp.LTE, "like": exp.Like}.get(op, exp.EQ)
    return cls(this=col, expression=_lit(value))


def _direct_sources(tree: exp.Expression, cte_names: set[str]):
    """产出 (select, table)：table 是该 select 直接 FROM / JOIN 的物理表"""
    for t in tree.find_all(exp.Table):
        if not t.name or (not t.db and t.name.lower() in cte_names):
            continue
        if not isinstance(t.parent, (exp.From, exp.Join)):
            continue
        sel = t.find_ancestor(exp.Select)
        if sel is not None:
            yield sel, t


def _where_has_column(select: exp.Select, column: str, alias: str) -> bool:
    where = select.args.get("where")
    if where is None:
        return False
    for c in where.find_all(exp.Column):
        if c.name.lower() == column.lower() and (not c.table or c.table.lower() == alias.lower()):
            return True
    return False


def _where_has_predicate(select: exp.Select, pred: exp.Expression) -> bool:
    """WHERE 的顶层 AND 条件里是否已经有一条一模一样的谓词"""
    w = select.args.get("where")
    if w is None:
        return False
    target = pred.sql()
    conds = list(w.this.flatten()) if isinstance(w.this, exp.And) else [w.this]
    return any(c.sql() == target for c in conds)


def default_time_range(rules: Rules, today: str | None) -> dict:
    end = dt.date.fromisoformat(today) if today else dt.date.today()
    start = end - dt.timedelta(days=rules.time_default_days - 1)
    return {"label": f"最近{rules.time_default_days}天", "start": start.isoformat(), "end": end.isoformat(), "grain": "day",
            "days": rules.time_default_days, "default": True}


def guard_sql(sql: str, ds_type: str | None, rules: Rules, *, table_meta: dict[str, dict] | None = None,
              time_range: dict | None = None, default_db: str = "", limit: int | None = None, today: str | None = None,
              allowed_tables: set[str] | None = None, lookup: bool = False) -> GuardResult:
    """
    table_meta: {"库.表": {"time_column": "pt", "columns": ["a", "b"]}}（小写键）
    limit: 最外层查询的行数上限（None = 不强加）
    lookup: 这条 SQL 是分段查询里「拿上一步的键去关联」的步骤。被关联的记录可能产生得比问题的时间范围更早，
            所以缺少时间过滤时不套问题的时间范围，而是放宽到规则允许的最长跨度（仍然能做分区裁剪）。
    """
    dialect = dialect_of(ds_type)
    res = GuardResult(ok=False, sql=sql)
    table_meta = {k.lower(): v for k, v in (table_meta or {}).items()}
    try:
        stmts = [s for s in sqlglot.parse(sql.strip().rstrip(";"), read=dialect) if s is not None]
    except Exception as e:
        res.violations.append(f"SQL 语法错误：{str(e)[:300]}")
        return res
    if len(stmts) != 1:
        res.violations.append("只允许一条查询语句")
        return res
    tree = stmts[0]
    if not isinstance(tree, exp.Query) or tree.find(*_FORBIDDEN) is not None:
        res.violations.append("只允许只读的 SELECT 查询")
        return res

    cte_names = {c.alias_or_name.lower() for c in tree.find_all(exp.CTE)}
    physical: list[str] = []
    for t in tree.find_all(exp.Table):
        if not t.name or (not t.db and t.name.lower() in cte_names):
            continue
        full = f"{t.db or default_db}.{t.name}".strip(".").lower()
        if full not in physical:
            physical.append(full)
    res.tables = physical
    if not physical:
        res.violations.append("查询里没有数据表")
        return res
    for full in physical:
        if full.split(".")[0] in ("information_schema", "mysql", "__internal_schema", "system", "sys", "performance_schema"):
            res.violations.append(f"不允许查询系统库：{full}")
        elif allowed_tables is not None and full not in allowed_tables:
            res.violations.append(f"表 {full} 不在允许问数的范围内")
        for b in rules.blocked:
            if table_matches(full, b["table_pattern"]):
                res.violations.append(b["reason"])
    if len(physical) > 1 and rules.join_mode == "segmented":
        res.cross_table = True
        res.violations.append("跨表查询需要分段执行：一条 SQL 只查一张表，后一步用 {{上一步.字段}} 引用前一步的结果")

    # 禁止字段
    for full in physical:
        deny = _patterns_for(full, rules.deny)
        if not deny:
            continue
        for c in tree.find_all(exp.Column):
            if matches(c.name, deny):
                res.violations.append(f"字段 {c.name} 被 Harness 规则禁止查询")
        if tree.find(exp.Star) is not None and any(matches(c, deny) for c in (table_meta.get(full) or {}).get("columns") or []):
            res.violations.append(f"表 {full} 含有禁止查询的字段，不能使用 SELECT *，请列出需要的字段")
    if res.violations:
        res.violations = list(dict.fromkeys(res.violations))
        return res

    # 注入行级过滤与时间过滤（对每个直接读物理表的 SELECT）
    for select, t in list(_direct_sources(tree, cte_names)):
        full = f"{t.db or default_db}.{t.name}".strip(".").lower()
        alias = t.alias_or_name
        for rf in rules.row_filters:
            if not table_matches(full, rf["table_pattern"]):
                continue
            cols = (table_meta.get(full) or {}).get("columns")
            if cols and rf["column"].lower() not in [c.lower() for c in cols]:
                continue  # 这张表没有该字段，规则不适用
            pred = _predicate(exp.column(rf["column"], table=alias), rf["op"], rf["value"])
            if not _where_has_predicate(select, pred):
                select.where(pred, copy=False)
            res.applied.append(f"行级过滤「{rf['name']}」：{full}.{rf['column']} {rf['op']} {rf['value']}")
        tc = (table_meta.get(full) or {}).get("time_column")
        if rules.require_time and tc and not time_exempt(full, rules) and not _where_has_column(select, tc, alias):
            tr = time_range if time_range and time_range.get("start") and time_range.get("end") else default_time_range(rules, today)
            if lookup:
                end = dt.date.fromisoformat(str(tr["end"])[:10])
                start = end - dt.timedelta(days=rules.time_max_days - 1)
                select.where(exp.Between(this=exp.column(tc, table=alias), low=_lit(start.isoformat()), high=_lit(end.isoformat())), copy=False)
                res.applied.append(f"时间过滤（按键关联，放宽到最长 {rules.time_max_days} 天）：{full}.{tc} 在 {start} ~ {end}")
            else:
                select.where(exp.Between(this=exp.column(tc, table=alias), low=_lit(tr["start"]), high=_lit(tr["end"])), copy=False)
                res.applied.append(f"时间过滤：{full}.{tc} 在 {tr['start']} ~ {tr['end']}")

    # 结果里需要打码的列（按最外层第一个 SELECT 的投影判断，别名也能追溯到底层字段）
    outer = tree if isinstance(tree, exp.Select) else tree.find(exp.Select)
    mask_all = [p for full in physical for p in _patterns_for(full, rules.mask)]
    if outer is not None and mask_all:
        for p in outer.expressions:
            inner = p.unalias() if hasattr(p, "unalias") else p
            if isinstance(inner, exp.Count):
                continue
            if any(matches(c.name, mask_all) for c in p.find_all(exp.Column)) or matches(p.alias_or_name, mask_all):
                if p.alias_or_name and p.alias_or_name != "*":
                    res.mask_columns.append(p.alias_or_name.lower())
        res.mask_columns = list(dict.fromkeys(res.mask_columns))

    # 行数上限
    if limit:
        cur = tree.args.get("limit")
        cur_n = None
        if cur is not None:
            try:
                cur_n = int(cur.expression.name)
            except Exception:
                cur_n = None
        if cur is None or cur_n is None or cur_n > limit:
            tree = tree.limit(limit, copy=False)
            res.applied.append(f"行数上限：LIMIT {limit}")
            res.limit = limit
        else:
            res.limit = cur_n
    res.sql = tree.sql(dialect=dialect, pretty=True)
    res.ok = True
    res.applied = list(dict.fromkeys(res.applied))
    return res


def count_sql(sql: str, ds_type: str | None) -> str | None:
    """把一条查询包成 SELECT COUNT(*)，用于统计明细总行数"""
    dialect = dialect_of(ds_type)
    try:
        tree = sqlglot.parse_one(sql.strip().rstrip(";"), read=dialect)
        if isinstance(tree, exp.Select):
            tree.set("order", None)
        return exp.select(exp.alias_(exp.Count(this=exp.Star()), "cnt")).from_(tree.subquery("t")).sql(dialect=dialect)
    except Exception:
        return None


def is_sensitive_name(name: str, rules: Rules, tables: list[str]) -> bool:
    pats = [p for full in tables for p in _patterns_for(full, rules.mask)]
    return bool(pats) and matches(name, pats)


def mask_rows(columns: list[dict], rows: list[list], rules: Rules, tables: list[str], extra: list[str] | None = None) -> tuple[list[list], list[str]]:
    """按列名（或 guard 追溯出的别名）打码，返回 (rows, 被打码的列名)"""
    pats = [p for full in tables for p in _patterns_for(full, rules.mask)]
    extra_set = {e.lower() for e in extra or []}
    idx = [i for i, c in enumerate(columns) if (pats and matches(c["name"], pats)) or c["name"].lower() in extra_set]
    if not idx:
        return rows, []
    for r in rows:
        for i in idx:
            if i < len(r):
                r[i] = mask_value(r[i])
    return rows, [columns[i]["name"] for i in idx]


# ------------------------------------------------------------------ 记忆过滤

def filter_memories(user_hits: list[dict], llm_hits: list[dict], rules: Rules, user_id) -> list[dict]:
    """
    记忆进入提示词前的过滤：相似度阈值 → 个人偏好只对本人生效 → 同一条目只留最相关的一块
    → 大模型库里未改动的拷贝与人工条目去重 → 人工优先排序 → 条数与总长度上限。
    """
    cfg = rules.memory
    try:
        uid = int(user_id or 0)
    except Exception:
        uid = 0
    best: dict[tuple, dict] = {}
    for h in list(user_hits) + list(llm_hits):
        if h.get("score", 0) < cfg["min_score"]:
            continue
        meta = h.get("meta") or {}
        scope = meta.get("scope_user_id")
        if scope not in (None, "", 0) and int(scope) != uid:
            continue
        key = (h.get("owner"), h.get("ref_id"))
        if key not in best or h["score"] > best[key]["score"]:
            best[key] = h
    human_ids = {str(h["ref_id"]) for (owner, _), h in best.items() if owner == "user"}
    out = []
    for (owner, _), h in best.items():
        meta = h.get("meta") or {}
        if owner == "llm" and meta.get("source") == "copied" and str(meta.get("origin_doc_id")) in human_ids:
            continue
        out.append(h)
    out.sort(key=lambda h: ((0 if h.get("owner") == "user" else 1) if cfg["human_first"] else 0, -h["score"]))
    kept, total = [], 0
    for h in out[: cfg["top_k"]]:
        text = (h.get("text") or "")[:900]
        if total + len(text) > cfg["max_chars"] and kept:
            break
        total += len(text)
        kept.append({**h, "text": text})
    return kept
