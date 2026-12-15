"""
指标物化加速：给读 OLAP 表的指标建异步物化视图，查询由引擎自动改写到视图上（问数、试跑、定时任务都不用改 SQL）。

适用范围：
- 只对 OLAP 数据源提供。MySQL、Hive 等非 OLAP 数据源不提供；
- Doris / StarRocks 有异步物化视图，查询能自动改写，GET 自动建、自动刷新（StarRocks 按官方语法实现，本机没有实测环境）；
- ClickHouse 也是 OLAP，但它的物化视图不会自动改写查询，GET 暂不自动建，界面上说明原因；
- 只能用 GET 内置 SQL 服务接入的数据源，因为要靠它的 manage_mv 工具执行建视图的语句，而且这个工具只认 get_mv_ 开头的视图名。

视图怎么建（在 Doris 4.1 上实测过）：
- SUM / COUNT / MIN / MAX 这类可累加的聚合：视图里按「时间 + 维度」存聚合值。按天、按维度、整个区间汇总的查询都会被改写；
- COUNT(DISTINCT x)：视图里直接写 COUNT(DISTINCT) 永远不会被改写（「View struct info is invalid」）。
  所以改成按「时间 + 维度 + x」存去重后的键，查询里的去重计数在任何更粗的粒度上都会被改写，结果精确；
- 口径 SQL 里时间以外的过滤条件原样放进视图；{time_filter} 去掉，视图覆盖全部日期；
- 时间字段是底表分区字段时，视图跟随底表分区，按分区增量刷新；底表没变的分区不重算；
- 维度：从指标的维度里挑最近 30 天基数低的（NDV ≤ ndv_limit），每天的组合数不超过 combo_limit，最多 max_dims 个。
  维度没进视图的查询不会被改写，照常查底表，结果不受影响。
"""
from __future__ import annotations

import json
import re
import time
from datetime import date, timedelta
from typing import Any

import sqlglot
from sqlglot import exp

from . import mcp_client
from .metric_ops import TF, _TF_TOKEN, _col_kind, _dialect, _lit, build_series_sql

OLAP = {"doris", "starrocks", "clickhouse"}
MV_ENGINES = {"doris", "starrocks"}
DS_LABEL = {"doris": "Doris", "starrocks": "StarRocks", "clickhouse": "ClickHouse", "mysql": "MySQL", "hive": "Hive", "custom": "自定义 MCP"}
ADDITIVE = (exp.Sum, exp.Count, exp.Min, exp.Max)


class MvError(ValueError):
    pass


def support(spec: dict) -> tuple[bool, str, str]:
    ds = (spec.get("ds_type") or "").lower()
    label = DS_LABEL.get(ds, ds or "这个数据源")
    if spec.get("jdbc"):
        return False, "JDBC 接入的数据源不提供物化加速", ds
    if ds not in OLAP:
        return False, f"{label} 不是 OLAP 数据源，不提供物化加速", ds
    if ds not in MV_ENGINES:
        return False, "ClickHouse 的物化视图不会自动改写查询，指标查询用不上它，GET 暂不自动创建", ds
    if not mcp_client.is_builtin(spec):
        return False, "这个数据源不是通过 GET 内置的 SQL 服务接入的，没法执行建物化视图的语句", ds
    return True, "", ds


def _q(name: str) -> str:
    if not re.fullmatch(r"[A-Za-z0-9_\-$一-龥]+", name or ""):
        raise MvError(f"非法的标识符：{name!r}")
    return f"`{name}`"


def _s(v: str) -> str:
    """拼进 SQL 字符串字面量的值：只留安全字符"""
    return re.sub(r"[^A-Za-z0-9_\-$一-龥]", "", v or "")


def mv_name_of(code: str, metric_id: Any = None) -> str:
    """get_mv_m{指标 id}_{编码}：带 id 保证同库不重名，带编码方便 DBA 认出是哪个指标"""
    tail = re.sub(r"_+", "_", re.sub(r"[^a-z0-9_]", "_", (code or "").lower())).strip("_")
    head = f"get_mv_m{int(metric_id)}" if str(metric_id or "").isdigit() else "get_mv"
    return (f"{head}_{tail}" if tail else head)[:64]


async def _query(spec: dict, sql: str, max_rows: int = 1000) -> dict:
    return await mcp_client.query(spec, sql, max_rows, timeout=300)


async def _manage(spec: dict, sql: str, database: str) -> None:
    ok, text = await mcp_client.call_tool(spec, "manage_mv", {"sql": sql, "database": database}, 600)
    if not ok:
        raise MvError(mcp_client._clean_error(text))
    try:
        data = json.loads(text)
    except Exception:
        data = None
    if isinstance(data, dict) and data.get("error"):
        raise MvError(str(data["error"])[:800])


def _friendly(msg: str) -> str:
    low = (msg or "").lower()
    if "manage_mv" in low and ("unknown tool" in low or "not found" in low):
        return "数据源的 SQL 服务版本太旧，没有建物化视图的工具：重启执行器后再试"
    if "denied" in low or "privilege" in low or "permission" in low:
        return "数据源账号没有建物化视图的权限：给它授予这个库的 CREATE / ALTER / DROP 权限，或者把建视图语句交给 DBA 执行。原始错误：" + msg[:300]
    return (msg or "未知错误")[:800]


# ------------------------------------------------------------------ 分析口径

def _unqualify(node: exp.Expression) -> exp.Expression:
    node = node.copy()
    for col in node.find_all(exp.Column):
        col.set("table", None)
        col.set("db", None)
    return node


def analyze(caliber_sql: str, engine: str, default_db: str) -> dict:
    """拆出：底表、时间以外的过滤条件、可累加聚合、去重计数字段。拆不了的口径抛 MvError（说明原因）"""
    if not (caliber_sql or "").strip():
        raise MvError("指标还没有口径 SQL")
    d = _dialect(engine)
    try:
        tree = sqlglot.parse_one(caliber_sql.replace(TF, f"{_TF_TOKEN} = 1"), read=d)
    except Exception as e:
        raise MvError(f"口径 SQL 解析不了：{str(e)[:200]}")
    if not isinstance(tree, exp.Select):
        raise MvError("口径 SQL 不是单条 SELECT（有 UNION 等），没法自动建物化视图")
    if tree.args.get("with_") or tree.args.get("with"):
        raise MvError("口径 SQL 用了 WITH，暂时只给单表口径建物化视图")
    if tree.args.get("joins"):
        raise MvError("口径 SQL 关联了多张表，暂时只给单表口径建物化视图")
    if tree.args.get("group") or tree.args.get("having") or tree.args.get("distinct"):
        raise MvError("口径 SQL 自带分组，没法再按天汇总")
    src = tree.args.get("from_") or tree.args.get("from")
    table = src.this if src is not None else None
    if not isinstance(table, exp.Table):
        raise MvError("口径 SQL 的 FROM 不是一张表（有子查询）")
    db = table.args.get("db").name if table.args.get("db") else default_db
    if not db:
        raise MvError("口径 SQL 里的表没有写库名，数据源也没配默认库")

    first = tree.expressions[0]
    value = first.this if isinstance(first, exp.Alias) else first
    if value.find(exp.Subquery) or value.find(exp.Window):
        raise MvError("口径的取值里有子查询或窗口函数，没法放进物化视图")
    aggs, distinct_cols = [], []
    for node in value.find_all(exp.AggFunc):
        if isinstance(node, exp.Count) and isinstance(node.this, exp.Distinct):
            cols = node.this.expressions
            if not all(isinstance(c, exp.Column) for c in cols):
                raise MvError("去重计数里有表达式，物化视图只支持对字段去重")
            distinct_cols += [c.name for c in cols]
        elif isinstance(node, exp.Avg):
            inner = _unqualify(node.this).sql(dialect=d)
            aggs += [f"SUM({inner})", f"COUNT({inner})"]
        elif isinstance(node, ADDITIVE):
            aggs.append(_unqualify(node).sql(dialect=d))
        else:
            raise MvError(f"口径里的 {node.key.upper()} 聚合没法从物化视图上卷，暂不加速")
    if not aggs and not distinct_cols:
        raise MvError("口径 SQL 不是聚合查询")

    conds = []
    where = tree.args.get("where")
    if where is not None:
        for c in (where.this.flatten() if isinstance(where.this, exp.And) else [where.this]):
            if _TF_TOKEN in c.sql(dialect=d).lower():
                continue
            if c.find(exp.Subquery) or c.find(exp.Select):
                raise MvError("过滤条件里有子查询，没法放进物化视图")
            conds.append(_unqualify(c).sql(dialect=d))
    return {"db": db, "table": table.name, "conds": conds, "aggs": list(dict.fromkeys(aggs)), "distinct": list(dict.fromkeys(distinct_cols))}


def _table_layout(create_sql: str) -> dict:
    """从 SHOW CREATE TABLE 里取：分区字段、分桶数、副本属性"""
    s = create_sql or ""
    part = None
    m = re.search(r"PARTITION\s+BY\s+(?:RANGE|LIST)?\s*\((.*?)\)\s*\(", s, flags=re.I | re.S)
    if m:
        cols = re.findall(r"`([^`]+)`", m.group(1))
        part = cols[0] if cols else None
    bm = re.search(r"BUCKETS\s+(\d+|AUTO)", s, flags=re.I)
    buckets = bm.group(1).upper() if bm else "AUTO"
    rep = re.search(r'"replication_allocation"\s*=\s*"([^"]+)"', s)
    rnum = re.search(r'"replication_num"\s*=\s*"(\d+)"', s)
    return {"partition_column": part, "buckets": buckets,
            "replication": ("replication_allocation", rep.group(1)) if rep else ("replication_num", rnum.group(1)) if rnum else None}


# ------------------------------------------------------------------ 生成建视图语句

def _refresh_clause(engine: str, refresh: str) -> str:
    """refresh：hourly（每小时增量刷新）/ daily@HH:mm（每天定时）/ manual（只在手动触发时刷新）"""
    r = (refresh or "hourly").strip()
    tomorrow = (date.today() + timedelta(days=1)).isoformat()
    hm = r.split("@", 1)[1] if re.fullmatch(r"daily@\d{2}:\d{2}", r) else None
    if engine == "starrocks":
        if r == "manual":
            return "REFRESH MANUAL"
        if hm:
            return f"REFRESH ASYNC START('{tomorrow} {hm}:00') EVERY (INTERVAL 1 DAY)"
        return "REFRESH ASYNC EVERY (INTERVAL 1 HOUR)"
    if r == "manual":
        return "BUILD IMMEDIATE REFRESH AUTO ON MANUAL"
    if hm:
        return f"BUILD IMMEDIATE REFRESH AUTO ON SCHEDULE EVERY 1 DAY STARTS '{tomorrow} {hm}:00'"
    return "BUILD IMMEDIATE REFRESH AUTO ON SCHEDULE EVERY 1 HOUR"


async def plan(body: dict) -> dict:
    """
    body: {server, metric:{id, code, name, caliber_sql, time_column, dimensions}, options:{dims?, max_dims, ndv_limit, combo_limit, refresh}}
    返回: {supported, reason, engine, mv_name, mv_database, base_table, time_column, time_kind, partitioned, dims:[{name, ndv, comment}],
           candidates:[{name, ndv, comment, picked}], distinct, aggs, definition, ddl, refresh, est_rows_30d, base_rows_30d, notes}
    """
    spec = body.get("server") or {}
    ok, reason, engine = support(spec)
    out: dict[str, Any] = {"supported": ok, "reason": reason, "engine": engine}
    if not ok:
        return out
    m = body.get("metric") or {}
    o = body.get("options") or {}
    try:
        a = analyze(str(m.get("caliber_sql") or ""), engine, spec.get("database") or "")
        tc = str(m.get("time_column") or "").split(".")[-1].strip("`")
        if not tc:
            raise MvError("指标没有填写时间字段，物化视图要按时间汇总")
        d = await mcp_client.describe(spec, a["db"], a["table"])
        cols = {str(c.get("name") or "").lower(): c for c in d.get("columns") or []}
        if tc.lower() not in cols:
            raise MvError(f"时间字段 {tc} 不在表 {a['db']}.{a['table']} 里")
        tc = cols[tc.lower()]["name"]
        kind = _col_kind(str(cols[tc.lower()].get("type") or ""))
        if kind == "datetime":
            raise MvError(f"时间字段 {tc} 是时间戳类型，物化视图按天汇总需要日期型字段（通常是分区字段 pt / dt）")
        for c in a["distinct"]:
            if c.lower() not in cols:
                raise MvError(f"去重字段 {c} 不在表里")
        layout = {"partition_column": None, "buckets": "AUTO", "replication": None}
        try:
            r = await _query(spec, f"SHOW CREATE TABLE {_q(a['db'])}.{_q(a['table'])}", 5)
            layout = _table_layout("\n".join(str(x) for row in r.get("rows") or [] for x in row))
        except Exception:
            pass

        # 维度：指标的维度 ∩ 表字段，去掉时间字段和去重字段；算最近 30 天的基数
        skip = {tc.lower(), *[c.lower() for c in a["distinct"]]}
        raw_dims = m.get("dimensions") or []
        if isinstance(raw_dims, str):
            raw_dims = [x for x in re.split(r"[,，、]", raw_dims) if x.strip()]
        dims_all = [x for x in dict.fromkeys(str(x).split(".")[-1].strip().strip("`") for x in raw_dims)
                    if x.lower() in cols and x.lower() not in skip][:20]
        dims_all = [cols[x.lower()]["name"] for x in dims_all]
        start = (date.today() - timedelta(days=30)).isoformat()
        where30 = " AND ".join([f"{_q(tc)} >= {_lit(start, kind)}", *a["conds"]])
        src = f"{_q(a['db'])}.{_q(a['table'])}"
        ndv: dict[str, int | None] = {x: None for x in dims_all}
        if dims_all:
            sel = ", ".join(f"NDV({_q(x)}) AS n{i}" for i, x in enumerate(dims_all))
            try:
                r = await _query(spec, f"SELECT {sel} FROM {src} WHERE {where30}", 1)
                row = (r.get("rows") or [[]])[0]
                for i, x in enumerate(dims_all):
                    ndv[x] = int(row[i]) if i < len(row) and row[i] is not None else None
            except Exception:
                pass
        max_dims = max(0, min(int(o.get("max_dims") if o.get("max_dims") is not None else 4), 8))
        ndv_limit = max(1, int(o.get("ndv_limit") or 200))
        combo_limit = max(1, int(o.get("combo_limit") or 5000))
        if isinstance(o.get("dims"), list):
            want = {str(x).lower() for x in o["dims"]}
            picked = [x for x in dims_all if x.lower() in want][:8]
        else:
            picked, combo = [], 1
            for x in sorted(dims_all, key=lambda x: (ndv[x] is None, ndv[x] or 0)):
                n = ndv[x]
                if n is None or n > ndv_limit or len(picked) >= max_dims or combo * max(n, 1) > combo_limit:
                    continue
                picked.append(x)
                combo *= max(n, 1)

        group = [tc, *picked, *a["distinct"]]
        # 估一下视图行数：最近 30 天「分组键」的组合数 vs 底表行数
        est, base30 = None, None
        try:
            key = ", ".join(f"CAST({_q(x)} AS STRING)" for x in group)
            r = await _query(spec, f"SELECT COUNT(*), NDV(CONCAT_WS('|', {key})) FROM {src} WHERE {where30}", 1)
            row = (r.get("rows") or [[None, None]])[0]
            base30, est = (int(row[0]) if row[0] is not None else None), (int(row[1]) if row[1] is not None else None)
        except Exception:
            pass

        sel = [_q(x) for x in group] + [f"{agg} AS {_q('m' + str(i + 1))}" for i, agg in enumerate(a["aggs"])]
        definition = (f"SELECT {', '.join(sel)} FROM {src}"
                      + (f" WHERE {' AND '.join(a['conds'])}" if a["conds"] else "")
                      + f" GROUP BY {', '.join(_q(x) for x in group)}")
        name = mv_name_of(str(m.get("code") or ""), m.get("id"))
        partitioned = bool(layout["partition_column"]) and layout["partition_column"].lower() == tc.lower()
        buckets = layout["buckets"]
        if buckets != "AUTO":
            buckets = str(max(1, min(int(buckets), 8)))
        comment = re.sub(r"['\"\\]", "", f"GET 指标「{str(m.get('name') or '')[:40]}」（{m.get('code') or ''}）的物化加速，由 GET 维护")
        refresh = o.get("refresh") or "hourly"
        if engine == "starrocks":
            props = f'PROPERTIES ("{layout["replication"][0]}" = "{layout["replication"][1]}")' if layout["replication"] else ""
            ddl = "\n".join(x for x in [
                f"CREATE MATERIALIZED VIEW IF NOT EXISTS {_q(a['db'])}.{_q(name)}",
                f"COMMENT '{comment}'",
                _refresh_clause(engine, refresh),
                f"PARTITION BY {_q(tc)}" if partitioned else "",
                props, f"AS {definition}"] if x)
        else:
            props = f"PROPERTIES ('{layout['replication'][0]}' = '{layout['replication'][1]}')" if layout["replication"] else ""
            ddl = "\n".join(x for x in [
                f"CREATE MATERIALIZED VIEW IF NOT EXISTS {_q(a['db'])}.{_q(name)}",
                _refresh_clause(engine, refresh),
                f"COMMENT '{comment}'",
                f"PARTITION BY ({_q(tc)})" if partitioned else "",
                f"DISTRIBUTED BY RANDOM BUCKETS {buckets}", props, f"AS {definition}"] if x)
        notes = []
        if a["distinct"]:
            int_cols = [c for c in a["distinct"] if "int" in str(cols[c.lower()].get("type") or "").lower()]
            str_cols = [c for c in a["distinct"] if c not in int_cols]
            if str_cols:
                notes.append(f"去重计数（{'、'.join(str_cols)}）：视图按「时间 + 维度 + 去重字段」存去重后的键，按天、按维度、合计的去重计数都能改写，结果精确")
            if int_cols and engine == "doris":
                notes.append(f"去重字段 {'、'.join(int_cols)} 是整数：Doris 4.1 只会把不分组的合计改写到视图上，按天、按维度拆分的去重计数照常查底表（实测如此，结果不受影响）")
            elif int_cols:
                notes.append(f"去重计数（{'、'.join(int_cols)}）：视图按「时间 + 维度 + 去重字段」存去重后的键，结果精确；哪些查询能改写以「验证」结果为准")
        if est and base30:
            ratio = min(est / max(base30, 1), 1.0)
            if ratio > 0.5:
                notes.append(f"最近 30 天视图行数约为底表的 {ratio:.0%}，压缩不明显，加速有限（去重字段或维度的基数太高）")
        if not partitioned:
            notes.append("时间字段不是底表的分区字段：视图每次整表刷新")
        unpicked = [x for x in dims_all if x not in picked]
        if unpicked:
            notes.append("没放进视图的维度（基数高或组合太多）：" + "、".join(unpicked[:8]) + "；按这些维度拆分的查询照常查底表")
        if engine == "starrocks":
            notes.append("StarRocks 的建视图语句按官方文档生成，GET 没有在 StarRocks 上实测过，建好后请点「验证」确认改写命中")
        out.update({"mv_name": name, "mv_database": a["db"], "base_table": f"{a['db']}.{a['table']}", "time_column": tc, "time_kind": kind,
                    "partitioned": partitioned,
                    "dims": [{"name": x, "ndv": ndv.get(x), "comment": str(cols[x.lower()].get("comment") or "")} for x in picked],
                    "candidates": [{"name": x, "ndv": ndv.get(x), "comment": str(cols[x.lower()].get("comment") or ""), "picked": x in picked} for x in dims_all],
                    "distinct": a["distinct"], "aggs": a["aggs"], "conds": a["conds"], "definition": definition, "ddl": ddl, "refresh": refresh,
                    "est_rows_30d": est, "base_rows_30d": base30, "notes": notes})
    except MvError as e:
        out.update({"supported": False, "reason": str(e)})
    except mcp_client.DataSourceError as e:
        out.update({"supported": False, "reason": f"读取表结构失败：{str(e)[:300]}", "retryable": True})
    return out


# ------------------------------------------------------------------ 建 / 删 / 刷新 / 状态

async def create(body: dict) -> dict:
    """
    先 plan（后端已经拿到方案时直接传 plan，省一次分析）；replace=true 时先删掉同名视图再建（口径变了要重建）；
    drop_first 里是要先删掉的旧视图（换了名字或库）
    """
    given = body.get("plan")
    p = given if isinstance(given, dict) and given.get("supported") and given.get("ddl") and given.get("mv_name") else await plan(body)
    if not p.get("supported"):
        return {**p, "created": False}
    spec = body.get("server") or {}
    try:
        for old in body.get("drop_first") or []:
            if old.get("mv_name") and old.get("mv_database") and (old["mv_name"], old["mv_database"]) != (p["mv_name"], p["mv_database"]):
                await _manage(spec, f"DROP MATERIALIZED VIEW IF EXISTS {_q(old['mv_database'])}.{_q(old['mv_name'])}", old["mv_database"])
        if body.get("replace"):
            await _manage(spec, f"DROP MATERIALIZED VIEW IF EXISTS {_q(p['mv_database'])}.{_q(p['mv_name'])}", p["mv_database"])
        await _manage(spec, p["ddl"], p["mv_database"])
        return {**p, "created": True}
    except Exception as e:
        return {**p, "created": False, "error": _friendly(str(e))}


async def drop(body: dict) -> dict:
    spec = body.get("server") or {}
    db, name = str(body.get("mv_database") or ""), str(body.get("mv_name") or "")
    try:
        await _manage(spec, f"DROP MATERIALIZED VIEW IF EXISTS {_q(db)}.{_q(name)}", db)
        return {"ok": True}
    except Exception as e:
        return {"ok": False, "error": _friendly(str(e))}


async def refresh(body: dict) -> dict:
    spec = body.get("server") or {}
    db, name = str(body.get("mv_database") or ""), str(body.get("mv_name") or "")
    engine = (spec.get("ds_type") or "").lower()
    mode = (" COMPLETE" if body.get("complete") else " AUTO") if engine == "doris" else ""
    try:
        await _manage(spec, f"REFRESH MATERIALIZED VIEW {_q(db)}.{_q(name)}{mode}", db)
        return {"ok": True}
    except Exception as e:
        return {"ok": False, "error": _friendly(str(e))}


def _int(v) -> int | None:
    try:
        return int(float(v))
    except Exception:
        return None


async def status(body: dict) -> dict:
    """{exists, state: building|ready|stale|failed|missing|unknown, refresh_state, last_refresh_ago_s, error, rows, base_rows, schedule}"""
    spec = body.get("server") or {}
    db, name = str(body.get("mv_database") or ""), str(body.get("mv_name") or "")
    base = str(body.get("base_table") or "")
    engine = (spec.get("ds_type") or "").lower()
    out: dict[str, Any] = {"exists": False, "state": "missing"}
    try:
        if engine == "starrocks":
            r = await _query(spec, "SELECT IS_ACTIVE, INACTIVE_REASON, LAST_REFRESH_STATE, TIMESTAMPDIFF(SECOND, LAST_REFRESH_FINISHED_TIME, NOW()), "
                                   f"LAST_REFRESH_ERROR_MESSAGE, REFRESH_TYPE FROM information_schema.materialized_views "
                                   f"WHERE TABLE_SCHEMA = '{_s(db)}' AND TABLE_NAME = '{_s(name)}'", 1)
            rows = r.get("rows") or []
            if not rows:
                return out
            act, why, st, ago, err, rtype = rows[0]
            stu = str(st or "").upper()
            state = "failed" if stu == "FAILED" else "building" if stu in ("PENDING", "RUNNING", "") else "ready"
            if str(act).lower() in ("false", "0"):
                state, err = "failed", why or err
            out.update({"exists": True, "state": state, "refresh_state": st, "last_refresh_ago_s": _int(ago),
                        "error": (err or None) if state == "failed" else None, "schedule": rtype})
        else:
            r = await _query(spec, f"SELECT State, RefreshState, SyncWithBaseTables, RefreshInfo, SchemaChangeDetail "
                                   f"FROM mv_infos('database'='{_s(db)}') WHERE Name = '{_s(name)}'", 1)
            rows = r.get("rows") or []
            if not rows:
                return out
            st, rst, sync, info, sc = rows[0]
            t = await _query(spec, f"SELECT Status, ErrorMsg, RefreshMode FROM tasks('type'='mv') "
                                   f"WHERE MvDatabaseName = '{_s(db)}' AND MvName = '{_s(name)}' ORDER BY CreateTime DESC LIMIT 1", 1)
            task = (t.get("rows") or [[None, None, None]])[0]
            running = str(task[0] or "").upper() in ("PENDING", "RUNNING")
            stu, rstu = str(st or "").upper(), str(rst or "").upper()
            err = None
            if stu == "SCHEMA_CHANGE":
                state, err = "failed", "底表结构变了，视图已失效，需要重建。" + (str(sc or "")[:300])
            elif running or stu == "INIT" or rstu == "INIT":
                state = "building"
            elif rstu == "FAIL":
                state, err = "failed", (task[1] or "刷新失败")
            else:
                state = "ready" if str(sync).lower() in ("1", "true") else "stale"
            # 最近一次刷新成功的时间（底表没变时任务是 NOT_REFRESH，也算一次确认）
            done = await _query(spec, f"SELECT TIMESTAMPDIFF(SECOND, FinishTime, NOW()) FROM tasks('type'='mv') WHERE MvDatabaseName = '{_s(db)}' "
                                      f"AND MvName = '{_s(name)}' AND Status = 'SUCCESS' ORDER BY CreateTime DESC LIMIT 1", 1)
            ago = ((done.get("rows") or [[None]])[0] or [None])[0]
            out.update({"exists": True, "state": state, "refresh_state": rst, "last_refresh_ago_s": _int(ago), "error": err,
                        "schedule": info, "last_task": task[0], "last_mode": task[2]})
        try:
            c = await _query(spec, f"SELECT COUNT(*) FROM {_q(db)}.{_q(name)}", 1)
            out["rows"] = _int((c.get("rows") or [[None]])[0][0])
        except Exception:
            pass
        if "." in base:
            bdb, btb = base.split(".", 1)
            try:
                c = await _query(spec, f"SELECT table_rows FROM information_schema.tables WHERE table_schema = '{_s(bdb)}' AND table_name = '{_s(btb)}'", 1)
                out["base_rows"] = _int((c.get("rows") or [[None]])[0][0])
            except Exception:
                pass
    except Exception as e:
        out.update({"state": "unknown", "error": str(e)[:500]})
    return out


# ------------------------------------------------------------------ 验证加速效果

def _hit(explain_text: str, mv_name: str) -> bool:
    """EXPLAIN 里「MaterializedViewRewriteSuccessAndChose」一节有没有这个视图（Doris）；StarRocks 命中时扫描节点直接是视图"""
    t = explain_text or ""
    pat = rf"(?<![A-Za-z0-9_]){re.escape(mv_name)}(?![A-Za-z0-9_])"
    m = re.search(r"MaterializedViewRewriteSuccessAndChose:(.*?)(MaterializedViewRewriteSuccessButNotChose|MaterializedViewRewriteFail|$)", t, flags=re.S)
    if m:
        return bool(re.search(pat, m.group(1), flags=re.I))
    return bool(re.search(r"TABLE:\s*" + pat, t, flags=re.I))


def _hinted(sql: str, rewrite: bool, no_cache: bool) -> str:
    """
    比耗时用的写法：rewrite=False 时临时关掉物化视图改写（= 查底表）；
    no_cache=True 时关掉 Doris 的结果缓存（enable_sql_cache，Doris 4 默认开着，重复的查询会直接返回缓存，耗时没法比）
    """
    v = (["enable_sql_cache=false"] if no_cache else []) + ([] if rewrite else ["enable_materialized_view_rewrite=false"])
    if not v:
        return sql
    return re.sub(r"^\s*SELECT\b", f"SELECT /*+ SET_VAR({', '.join(v)}) */", sql, count=1, flags=re.I)


async def _timed(spec: dict, sql: str, rewrite: bool) -> tuple[int, list]:
    """跑两次取较快的一次。Doris 上关掉结果缓存；老版本不认这个变量时退回不关缓存"""
    no_cache = (spec.get("ds_type") or "").lower() == "doris"
    best, rows = None, []
    for _ in range(2):
        t0 = time.time()
        try:
            r = await _query(spec, _hinted(sql, rewrite, no_cache), 5000)
        except mcp_client.DataSourceError as e:
            if not no_cache or "enable_sql_cache" not in str(e):
                raise
            no_cache = False
            t0 = time.time()
            r = await _query(spec, _hinted(sql, rewrite, False), 5000)
        ms = r.get("elapsed_ms")
        ms = int(ms) if isinstance(ms, (int, float)) else int((time.time() - t0) * 1000)
        best = ms if best is None else min(best, ms)
        rows = r.get("rows") or []
    return best or 0, rows


def _norm(rows: list) -> list:
    def cell(v):
        try:
            return round(float(v), 6)
        except Exception:
            return str(v)
    return sorted(json.dumps([cell(x) for x in r], ensure_ascii=False) for r in rows)


async def verify(body: dict) -> dict:
    """
    用这个指标的几类典型查询验证：EXPLAIN 看有没有改写到视图上，再开 / 关改写各跑两次比耗时，并核对结果一致。
    body: {server, metric:{caliber_sql, time_column}, mv:{mv_name, time_kind, dims:[...]}}
    """
    spec = body.get("server") or {}
    m, mv = body.get("metric") or {}, body.get("mv") or {}
    name = str(mv.get("mv_name") or "")
    caliber = str(m.get("caliber_sql") or "")
    tc = str(m.get("time_column") or "").split(".")[-1].strip("`")
    kind = mv.get("time_kind") or "date"
    ds = spec.get("ds_type")
    end = date.today()
    start = end - timedelta(days=6)
    cases: list[tuple[str, str]] = []
    if TF in caliber and tc:
        s, e = start.isoformat(), end.isoformat()
        cases.append(("最近 7 天按天", build_series_sql(caliber, tc, s, e, "", kind, ds)))
        cases.append(("最近 7 天合计", caliber.replace(TF, f"({tc} >= {_lit(s, kind)} AND {tc} <= {_lit(e, kind)})")))
        dims = [x.get("name") if isinstance(x, dict) else x for x in (mv.get("dims") or [])]
        if dims:
            cases.append((f"最近 7 天按 {dims[0]} 拆分", build_series_sql(caliber, tc, s, e, f"`{dims[0]}`", kind, ds)))
    elif caliber:
        cases.append(("口径 SQL 原样", caliber))
    out = []
    for label, sql in cases:
        item: dict[str, Any] = {"label": label, "sql": sql}
        try:
            r = await _query(spec, "EXPLAIN " + sql, 5000)
            item["hit"] = _hit("\n".join(str(x) for row in r.get("rows") or [] for x in row), name)
            mv_ms, mv_rows = await _timed(spec, sql, True)
            base_ms, base_rows = await _timed(spec, sql, False)
            item.update({"mv_ms": mv_ms, "base_ms": base_ms, "same": _norm(mv_rows) == _norm(base_rows), "rows": len(mv_rows)})
        except Exception as e:
            item.update({"hit": False, "error": str(e)[:300]})
        out.append(item)
    ok = [x for x in out if "mv_ms" in x]
    return {"hit": any(x.get("hit") for x in out), "all_hit": bool(out) and all(x.get("hit") for x in out),
            "same": all(x.get("same") for x in ok) if ok else None,
            "mv_ms": sum(x["mv_ms"] for x in ok), "base_ms": sum(x["base_ms"] for x in ok), "queries": out,
            "verified_at": int(time.time())}
