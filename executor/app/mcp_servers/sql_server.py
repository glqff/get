"""
GET 内置 SQL MCP Server —— 把一个 SQL 数据源以 MCP 工具的形式暴露出来。

支持的数据源（GET_DS_DIALECT）：doris / starrocks / mysql（MySQL 协议）、clickhouse（HTTP）、hive（HiveServer2）、
jdbc（PostgreSQL / Oracle / SQL Server / 达梦等任何有 JDBC 驱动的库：由 GET 后端用 JDBC 驱动执行，这里只做转发）。
连接信息全部来自环境变量，因此可以像任何 MCP Server 一样配置：

    {"mcpServers": {"doris-ecom": {
        "command": "python", "args": ["-m", "app.mcp_servers.sql_server"],
        "env": {"GET_DS_DIALECT": "doris", "GET_DS_HOST": "127.0.0.1", "GET_DS_PORT": "9030",
                "GET_DS_USER": "root", "GET_DS_PASSWORD": "", "GET_DS_DATABASE": "ecom_dw"}}}}

也可以独立以 HTTP 方式运行，给其他 MCP 客户端使用：
    python -m app.mcp_servers.sql_server --transport streamable-http --port 8700

工具：list_databases / list_tables / describe_table / run_query / export_csv / sample_values；
Doris / StarRocks 另有 manage_mv（指标加速：只能管理名字以 get_mv_ 开头的物化视图）。
默认只读：只允许 SELECT / WITH / SHOW / DESCRIBE / EXPLAIN（GET_DS_READONLY=0 可关闭，不建议）。
"""
from __future__ import annotations

import argparse
import csv
import datetime as dt
import decimal
import json
import math
import os
import re
import sys
import time
from pathlib import Path

try:
    from app.masking import mask_value
except Exception:  # 独立拷贝运行时的兜底
    def mask_value(v):
        if v is None:
            return None
        s = str(v)
        return "*" * len(s) if len(s) <= 5 else s[:3] + "*" * min(6, len(s) - 5) + s[-2:]

DIALECT = os.getenv("GET_DS_DIALECT", "doris").lower()
HOST = os.getenv("GET_DS_HOST", "127.0.0.1")
DEFAULT_PORTS = {"doris": 9030, "starrocks": 9030, "mysql": 3306, "clickhouse": 8123, "hive": 10000}
PORT = int(os.getenv("GET_DS_PORT") or DEFAULT_PORTS.get(DIALECT, 3306))
USER = os.getenv("GET_DS_USER", "")
PASSWORD = os.getenv("GET_DS_PASSWORD", "")
DATABASE = os.getenv("GET_DS_DATABASE", "")
READONLY = os.getenv("GET_DS_READONLY", "1") != "0"
TIMEOUT = int(os.getenv("GET_DS_TIMEOUT", "120"))
EXPORT_ROOT = os.getenv("GET_EXPORT_ROOT", "")
try:
    PARAMS = json.loads(os.getenv("GET_DS_PARAMS", "") or "{}")
except Exception:
    PARAMS = {}

MYSQL_FAMILY = ("doris", "starrocks", "mysql")
TIME_NAMES = ("pt", "dt", "ds", "biz_date", "stat_date", "date", "day", "data_date", "event_date", "created_at", "create_time")


def log(*a):
    print(*a, file=sys.stderr, flush=True)


# ------------------------------------------------------------------ JDBC（GET_DS_DIALECT=jdbc）
# 连接串、密码、驱动都在 GET 后端：这里只把查数、列表、表结构、取值分布、导出转给后端的 /api/internal/jdbc/*，
# 后端用 JDBC 驱动在只读事务里执行（只读校验在后端再做一遍，而且更严）。只能由 GET 执行器拉起（需要回调地址和内部令牌）。

JDBC = DIALECT == "jdbc"
JDBC_ID = os.getenv("GET_DS_JDBC_ID", "")
JDBC_KIND = os.getenv("GET_DS_JDBC_KIND", "")
SQL_DIALECT = os.getenv("GET_DS_SQL_DIALECT", "")
BACKEND_URL = os.getenv("GET_BACKEND_URL", "")
INTERNAL_TOKEN = os.getenv("GET_INTERNAL_TOKEN", "")


def _jdbc(path: str, body: dict, timeout: float | None = None) -> dict:
    import urllib.error
    import urllib.request
    if not (BACKEND_URL and INTERNAL_TOKEN and JDBC_ID):
        raise ValueError("JDBC 数据源只能由 GET 执行器拉起（缺少回调地址、内部令牌或数据源 id）")
    data = json.dumps({"plugin_id": int(JDBC_ID), **body}, ensure_ascii=False, default=str).encode("utf-8")
    req = urllib.request.Request(f"{BACKEND_URL.rstrip('/')}/api/internal/jdbc/{path}", data=data, method="POST",
                                 headers={"Content-Type": "application/json", "X-Internal-Token": INTERNAL_TOKEN})
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))  # 回调后端不走代理
    try:
        with opener.open(req, timeout=timeout or TIMEOUT + 60) as r:
            res = json.loads(r.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        try:
            res = json.loads(e.read().decode("utf-8"))
        except Exception:
            raise ValueError(f"GET 后端返回 HTTP {e.code}") from None
    except urllib.error.URLError as e:
        raise ValueError(f"连不上 GET 后端：{e.reason}") from None
    if not isinstance(res, dict):
        raise ValueError("GET 后端返回的不是 JSON 对象")
    if res.get("code") not in (0, None):
        raise ValueError(res.get("message") or "JDBC 执行失败")
    return res.get("data") or {}


# ------------------------------------------------------------------ 安全：只读校验

def check_readonly(sql: str):
    if not READONLY:
        return
    s = re.sub(r"/\*.*?\*/", " ", sql, flags=re.S)
    s = re.sub(r"--[^\n]*", " ", s).strip().rstrip(";").strip()
    if not s:
        raise ValueError("SQL 为空")
    if ";" in re.sub(r"'(?:[^'\\]|\\.|'')*'", "''", s):
        raise ValueError("只读模式不允许多条语句")
    head = s.split(None, 1)[0].lower().strip("(")
    if head not in ("select", "with", "show", "desc", "describe", "explain"):
        raise ValueError(f"只读模式只允许 SELECT / WITH / SHOW / DESCRIBE / EXPLAIN，收到：{head.upper()}")
    if re.search(r"\binto\s+(outfile|dumpfile)\b", s, flags=re.I):
        raise ValueError("只读模式不允许 INTO OUTFILE")


# ------------------------------------------------------------------ 物化视图管理（指标加速）
# 只读模式之外唯一放开的写操作：建 / 删 / 刷新 / 暂停 / 恢复 GET 自己管理的物化视图（名字必须以 get_mv_ 开头），
# 只支持有异步物化视图且能自动改写查询的 OLAP 引擎（Doris / StarRocks）。不碰任何用户自己的表和视图。

MV_DIALECTS = ("doris", "starrocks")
_MV_NAME = r"(?:`?[A-Za-z0-9_\-$]+`?\.)?`?get_mv_[A-Za-z0-9_]+`?"
_MV_PATTERNS = [
    re.compile(rf"^create\s+materialized\s+view\s+(?:if\s+not\s+exists\s+)?{_MV_NAME}\s+.+\bas\s+select\s.+$", re.I | re.S),
    re.compile(rf"^drop\s+materialized\s+view\s+(?:if\s+exists\s+)?{_MV_NAME}$", re.I),
    re.compile(rf"^refresh\s+materialized\s+view\s+{_MV_NAME}(?:\s+(?:auto|complete))?$", re.I),
    re.compile(rf"^(?:pause|resume)\s+materialized\s+view\s+job\s+on\s+{_MV_NAME}$", re.I),
]


def check_mv_statement(sql: str) -> str:
    if DIALECT not in MV_DIALECTS:
        raise ValueError(f"{DIALECT} 不支持 GET 管理的物化视图（只支持 Doris / StarRocks 的异步物化视图）")
    s = re.sub(r"/\*.*?\*/", " ", sql, flags=re.S)
    s = re.sub(r"--[^\n]*", " ", s).strip().rstrip(";").strip()
    if ";" in re.sub(r"'(?:[^'\\]|\\.|'')*'", "''", s):
        raise ValueError("一次只能执行一条语句")
    if not any(p.match(s) for p in _MV_PATTERNS):
        raise ValueError("只允许建 / 删 / 刷新 / 暂停 / 恢复名字以 get_mv_ 开头的物化视图")
    return s


def t_manage_mv(sql: str, database: str = "") -> dict:
    s = check_mv_statement(sql)
    t0 = time.time()
    conn = _mysql_conn(database or None)
    try:
        with conn.cursor() as cur:
            cur.execute(s)
    finally:
        conn.close()
    return {"ok": True, "elapsed_ms": int((time.time() - t0) * 1000)}


def ident(name: str) -> str:
    """库名/表名/字段名只允许安全字符，防止拼接注入"""
    if not re.fullmatch(r"[A-Za-z0-9_\-一-龥$.]+", name or ""):
        raise ValueError(f"非法标识符：{name!r}")
    return name


# ------------------------------------------------------------------ 值序列化

def cell(v):
    if v is None or isinstance(v, (bool, int, str)):
        return v
    if isinstance(v, float):
        return None if math.isnan(v) or math.isinf(v) else v
    if isinstance(v, decimal.Decimal):
        return int(v) if v == v.to_integral_value() and abs(v) < 2 ** 53 else float(v)
    if isinstance(v, dt.datetime):
        return v.strftime("%Y-%m-%d %H:%M:%S")
    if isinstance(v, (dt.date, dt.time)):
        return v.isoformat()
    if isinstance(v, dt.timedelta):
        return str(v)
    if isinstance(v, (bytes, bytearray)):
        try:
            return bytes(v).decode("utf-8")
        except Exception:
            return bytes(v).hex()
    if isinstance(v, (list, tuple, dict, set)):
        try:
            return json.dumps(v if not isinstance(v, set) else list(v), ensure_ascii=False, default=str)
        except Exception:
            return str(v)
    return str(v)


# ------------------------------------------------------------------ 驱动

def _mysql_types():
    from pymysql.constants import FIELD_TYPE
    return {v: k.lower() for k, v in vars(FIELD_TYPE).items() if isinstance(v, int)}


def _mysql_conn(database: str | None = None, stream: bool = False):
    import pymysql
    import pymysql.cursors
    return pymysql.connect(host=HOST, port=PORT, user=USER, password=PASSWORD, database=(database or DATABASE or None),
                           charset="utf8mb4", connect_timeout=10, read_timeout=TIMEOUT, write_timeout=TIMEOUT, autocommit=True,
                           cursorclass=pymysql.cursors.SSCursor if stream else pymysql.cursors.Cursor)


def _ch_client(database: str | None = None):
    import clickhouse_connect
    return clickhouse_connect.get_client(host=HOST, port=PORT, username=USER or "default", password=PASSWORD,
                                         database=database or DATABASE or "default", secure=bool(PARAMS.get("secure")),
                                         connect_timeout=10, send_receive_timeout=TIMEOUT)


def _hive_conn(database: str | None = None):
    from pyhive import hive
    auth = PARAMS.get("auth") or ("LDAP" if PASSWORD else "NONE")
    kw = {"host": HOST, "port": PORT, "username": USER or None, "database": database or DATABASE or "default", "auth": auth}
    if auth in ("LDAP", "CUSTOM"):
        kw["password"] = PASSWORD
    if auth == "KERBEROS":
        kw["kerberos_service_name"] = PARAMS.get("kerberos_service_name", "hive")
    return hive.connect(**kw)


def fetch(sql: str, max_rows: int | None = None, database: str | None = None, params: tuple | None = None):
    """执行查询，返回 (columns[{name,type}], rows[list], truncated)"""
    if DIALECT in MYSQL_FAMILY:
        types = _mysql_types()
        conn = _mysql_conn(database)
        try:
            with conn.cursor() as cur:
                cur.execute(sql, params)
                desc = cur.description or []
                cols = [{"name": d[0], "type": types.get(d[1], str(d[1]))} for d in desc]
                rows = cur.fetchmany(max_rows + 1) if max_rows else cur.fetchall()
        finally:
            conn.close()
    elif DIALECT == "clickhouse":
        client = _ch_client(database)
        try:
            settings = {"max_result_rows": max_rows + 1, "result_overflow_mode": "break"} if max_rows else {}
            res = client.query(sql, parameters=params, settings=settings) if params else client.query(sql, settings=settings)
            cols = [{"name": n, "type": getattr(t, "name", str(t))} for n, t in zip(res.column_names, res.column_types)]
            rows = res.result_rows
        finally:
            client.close()
    elif DIALECT == "hive":
        conn = _hive_conn(database)
        try:
            cur = conn.cursor()
            cur.execute(sql, params)
            desc = cur.description or []
            cols = [{"name": d[0].split(".")[-1], "type": str(d[1]).replace("_TYPE", "").lower()} for d in desc]
            rows = cur.fetchmany(max_rows + 1) if max_rows else cur.fetchall()
        finally:
            conn.close()
    else:
        raise ValueError(f"不支持的数据源类型：{DIALECT}")
    truncated = bool(max_rows) and len(rows) > max_rows
    if truncated:
        rows = rows[:max_rows]
    return cols, [[cell(v) for v in r] for r in rows], truncated


def guess_time_column(columns: list[dict]) -> str | None:
    """猜测时间/分区字段：优先常见分区字段名且类型为日期，其次任何日期类型的主键列"""
    by_name = {c["name"].lower(): c for c in columns}
    for n in TIME_NAMES:
        c = by_name.get(n)
        if c and re.search(r"date|time", c.get("type", ""), re.I):
            return c["name"]
    for c in columns:
        if c.get("key") and re.search(r"^date|datetime", c.get("type", ""), re.I):
            return c["name"]
    for n in TIME_NAMES[:5]:
        if n in by_name:
            return by_name[n]["name"]
    return None


# ------------------------------------------------------------------ 工具实现（与传输层解耦，便于直接调用与测试）

def t_list_databases() -> dict:
    if JDBC:
        return {"databases": _jdbc("meta", {"op": "databases"}).get("databases") or []}
    _, rows, _ = fetch("SHOW DATABASES")
    hidden = {"information_schema", "__internal_schema", "mysql", "sys", "performance_schema", "_statistics_", "INFORMATION_SCHEMA", "system"}
    return {"databases": [r[0] for r in rows if r[0] not in hidden]}


def t_list_tables(database: str = "") -> dict:
    if JDBC:
        db = database or DATABASE
        if db:
            ident(db)
        return {"tables": _jdbc("meta", {"op": "tables", "database": db}).get("tables") or []}
    db = ident(database or DATABASE)
    if DIALECT in MYSQL_FAMILY:
        _, rows, _ = fetch("SELECT table_name, table_comment, table_rows, table_type FROM information_schema.tables "
                           "WHERE table_schema = %s ORDER BY table_name", params=(db,))
        tables = [{"database": db, "name": r[0], "comment": r[1] or "", "row_count": r[2], "type": r[3]} for r in rows]
    elif DIALECT == "clickhouse":
        _, rows, _ = fetch("SELECT name, comment, total_rows, engine FROM system.tables WHERE database = %(db)s ORDER BY name", params={"db": db})
        tables = [{"database": db, "name": r[0], "comment": r[1] or "", "row_count": r[2], "type": r[3]} for r in rows]
    else:
        _, rows, _ = fetch(f"SHOW TABLES IN {db}")
        tables = [{"database": db, "name": r[-1] if len(r) > 1 else r[0], "comment": "", "row_count": None, "type": "TABLE"} for r in rows]
    return {"tables": tables}


def t_describe_table(table: str, database: str = "") -> dict:
    if "." in table and not database:
        database, table = table.split(".", 1)
    if JDBC:
        r = _jdbc("meta", {"op": "describe", "database": database or DATABASE, "table": ident(table)})
        r["time_column"] = guess_time_column(r.get("columns") or [])
        return r
    db, tb = ident(database or DATABASE), ident(table)
    comment = ""
    if DIALECT in MYSQL_FAMILY:
        _, rows, _ = fetch("SELECT column_name, column_type, column_comment, column_key FROM information_schema.columns "
                           "WHERE table_schema = %s AND table_name = %s ORDER BY ordinal_position", params=(db, tb))
        cols = [{"name": r[0], "type": r[1], "comment": r[2] or "", "key": bool(r[3])} for r in rows]
        _, trows, _ = fetch("SELECT table_comment, table_rows FROM information_schema.tables WHERE table_schema = %s AND table_name = %s", params=(db, tb))
        comment = (trows[0][0] if trows else "") or ""
        row_count = trows[0][1] if trows else None
    elif DIALECT == "clickhouse":
        _, rows, _ = fetch("SELECT name, type, comment, is_in_partition_key OR is_in_sorting_key FROM system.columns "
                           "WHERE database = %(db)s AND table = %(tb)s ORDER BY position", params={"db": db, "tb": tb})
        cols = [{"name": r[0], "type": r[1], "comment": r[2] or "", "key": bool(r[3])} for r in rows]
        _, trows, _ = fetch("SELECT comment, total_rows FROM system.tables WHERE database = %(db)s AND name = %(tb)s", params={"db": db, "tb": tb})
        comment = (trows[0][0] if trows else "") or ""
        row_count = trows[0][1] if trows else None
    else:
        _, rows, _ = fetch(f"DESCRIBE {db}.{tb}")
        cols, part, seen = [], False, set()
        for r in rows:
            name = (r[0] or "").strip()
            if name.startswith("#"):
                part = "partition" in name.lower() or part
                continue
            if not name:
                continue
            if name in seen:
                for c in cols:
                    if c["name"] == name:
                        c["key"] = True
                continue
            seen.add(name)
            cols.append({"name": name, "type": (r[1] or "").strip(), "comment": (r[2] or "").strip() if len(r) > 2 else "", "key": part})
        row_count = None
    if not cols:
        raise ValueError(f"表不存在或没有权限：{db}.{tb}")
    return {"database": db, "table": tb, "comment": comment, "columns": cols, "time_column": guess_time_column(cols), "row_count": row_count}


def t_run_query(sql: str, max_rows: int = 200, database: str = "") -> dict:
    check_readonly(sql)
    max_rows = max(1, min(int(max_rows or 200), 100000))
    if JDBC:
        return _jdbc("query", {"sql": sql, "max_rows": max_rows, "database": database or ""})
    t0 = time.time()
    cols, rows, truncated = fetch(sql.strip().rstrip(";"), max_rows, database or None)
    return {"columns": cols, "rows": rows, "row_count": len(rows), "truncated": truncated, "elapsed_ms": int((time.time() - t0) * 1000)}


def t_export_csv(sql: str, path: str, max_rows: int = 100000, mask: list[str] | None = None, headers: list[str] | None = None, database: str = "") -> dict:
    """把查询结果流式写成 CSV（UTF-8 BOM，Excel 可直接打开）。mask 为需要打码的结果列名。"""
    check_readonly(sql)
    if not EXPORT_ROOT:
        raise ValueError("未配置 GET_EXPORT_ROOT，不能导出文件")
    root = Path(EXPORT_ROOT).resolve()
    target = Path(path).resolve()
    if root not in target.parents:
        raise ValueError("导出路径必须位于 GET_EXPORT_ROOT 之下")
    target.parent.mkdir(parents=True, exist_ok=True)
    max_rows = max(1, min(int(max_rows or 100000), 2_000_000))
    if JDBC:
        r = _jdbc("export", {"sql": sql, "path": str(target), "max_rows": max_rows, "mask": list(mask or []), "headers": list(headers or []) or None,
                             "database": database or ""}, timeout=max(TIMEOUT, 600) + 120)
        return {"path": r.get("path") or str(target), "rows": r.get("rows") or 0, "truncated": bool(r.get("truncated"))}
    mask_set = {m.lower() for m in (mask or [])}
    n, truncated = 0, False
    with open(target, "w", newline="", encoding="utf-8-sig") as f:
        w = csv.writer(f)
        if DIALECT in MYSQL_FAMILY:
            conn = _mysql_conn(database or None, stream=True)
            try:
                with conn.cursor() as cur:
                    cur.execute(sql.strip().rstrip(";"))
                    names = [d[0] for d in cur.description or []]
                    idx = [i for i, c in enumerate(names) if c.lower() in mask_set]
                    w.writerow(headers if headers and len(headers) == len(names) else names)
                    for row in cur:
                        if n >= max_rows:
                            truncated = True
                            break
                        vals = [cell(v) for v in row]
                        for i in idx:
                            vals[i] = mask_value(vals[i])
                        w.writerow(["" if v is None else v for v in vals])
                        n += 1
            finally:
                conn.close()
        else:
            cols, rows, truncated = fetch(sql.strip().rstrip(";"), max_rows, database or None)
            names = [c["name"] for c in cols]
            idx = [i for i, c in enumerate(names) if c.lower() in mask_set]
            w.writerow(headers if headers and len(headers) == len(names) else names)
            for vals in rows:
                for i in idx:
                    vals[i] = mask_value(vals[i])
                w.writerow(["" if v is None else v for v in vals])
            n = len(rows)
    return {"path": str(target), "rows": n, "truncated": truncated}


def t_sample_values(table: str, column: str, database: str = "", limit: int = 20) -> dict:
    """某个字段出现最多的取值（用于把用户说的业务词对到枚举值）"""
    if JDBC:
        r = _jdbc("meta", {"op": "sample", "database": database or DATABASE, "table": ident(table), "column": ident(column),
                           "limit": max(1, min(int(limit or 20), 200))})
        return {"values": r.get("values") or []}
    db, tb, col = ident(database or DATABASE), ident(table), ident(column)
    limit = max(1, min(int(limit or 20), 200))
    q = "`" if DIALECT != "clickhouse" else '"'
    sql = f"SELECT {q}{col}{q} AS v, COUNT(*) AS c FROM {db}.{tb} GROUP BY {q}{col}{q} ORDER BY c DESC LIMIT {limit}"
    _, rows, _ = fetch(sql)
    return {"values": [{"value": r[0], "count": r[1]} for r in rows]}


# ------------------------------------------------------------------ MCP 传输层

def build_server():
    import functools

    try:
        from mcp.server.mcpserver import MCPServer as _Server      # MCP SDK 2.x
        from mcp.server.mcpserver.exceptions import ToolError
    except ImportError:                                           # MCP SDK 1.x
        from mcp.server.fastmcp import FastMCP as _Server
        from mcp.server.fastmcp.exceptions import ToolError

    where = (f"JDBC · {JDBC_KIND or '数据库'} · SQL 方言 {SQL_DIALECT or '通用'}" + (f" · 默认 {DATABASE}" if DATABASE else "")) if JDBC \
        else f"{DIALECT} @ {HOST}:{PORT}/{DATABASE}"
    server = _Server("get-sql", instructions=f"GET 内置 SQL MCP Server（{where}），只读查询。")

    def dump(o) -> str:
        return json.dumps(o, ensure_ascii=False, default=str)

    def safe(f):
        """把数据源报错作为工具的预期失败返回给客户端（is_error + 原始报错信息），而不是只留在服务端日志里"""
        @functools.wraps(f)
        def w(*a, **k):
            try:
                return f(*a, **k)
            except ToolError:
                raise
            except Exception as e:
                msg = str(e) if isinstance(e, ValueError) else f"{type(e).__name__}: {e}"
                raise ToolError(msg[:1500]) from e
        return w

    @server.tool(description="列出可见的数据库")
    @safe
    def list_databases() -> str:
        return dump(t_list_databases())

    @server.tool(description="列出某个库下的表：名称、注释、行数")
    @safe
    def list_tables(database: str = "") -> str:
        return dump(t_list_tables(database))

    @server.tool(description="查看表结构：字段名、类型、注释、是否主键/分区键，以及推断出的时间字段")
    @safe
    def describe_table(table: str, database: str = "") -> str:
        return dump(t_describe_table(table, database))

    @server.tool(description="执行只读 SQL，返回 {columns, rows, row_count, truncated}；max_rows 为返回行数上限")
    @safe
    def run_query(sql: str, max_rows: int = 200, database: str = "") -> str:
        return dump(t_run_query(sql, max_rows, database))

    @server.tool(description="执行只读 SQL 并把完整结果流式导出为 CSV 文件（路径必须在导出根目录下）；mask 为需要打码的列名，headers 为表头显示名")
    @safe
    def export_csv(sql: str, path: str, max_rows: int = 100000, mask: list[str] | None = None, headers: list[str] | None = None, database: str = "") -> str:
        return dump(t_export_csv(sql, path, max_rows, mask, headers, database))

    @server.tool(description="查看某个字段出现最多的取值及次数")
    @safe
    def sample_values(table: str, column: str, database: str = "", limit: int = 20) -> str:
        return dump(t_sample_values(table, column, database, limit))

    if DIALECT in MV_DIALECTS:
        @server.tool(description="管理 GET 指标加速用的物化视图：只接受建 / 删 / 刷新 / 暂停 / 恢复名字以 get_mv_ 开头的物化视图的一条语句")
        @safe
        def manage_mv(sql: str, database: str = "") -> str:
            return dump(t_manage_mv(sql, database))

    return server


def main():
    ap = argparse.ArgumentParser(description="GET 内置 SQL MCP Server")
    ap.add_argument("--transport", default="stdio", choices=["stdio", "streamable-http", "sse"])
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=8700)
    args = ap.parse_args()
    server = build_server()
    if args.transport == "stdio":
        server.run()
        return
    try:
        server.run(transport=args.transport, host=args.host, port=args.port)      # MCP SDK 2.x
    except TypeError:                                                             # MCP SDK 1.x：通过 settings 指定监听地址
        server.settings.host = args.host
        server.settings.port = args.port
        server.run(transport=args.transport)


if __name__ == "__main__":
    main()
