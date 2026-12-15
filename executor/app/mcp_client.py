"""
MCP 客户端：GET 读取任何数据源都走 MCP。

- 数据源 spec（后端 McpService.executorSpec）里 transport 可以是：
    builtin          由执行器用自身 Python 以 stdio 拉起内置 SQL MCP Server（app.mcp_servers.sql_server）
    stdio            拉起外部命令
    streamable-http  连接远端 MCP Server
    sse              旧版 SSE 传输
- 每个数据源一条长连接（连接池按 spec 指纹复用，空闲 10 分钟回收）。MCP SDK 的连接上下文必须在同一个任务里
  进入和退出，所以每条连接由一个专属任务持有，请求通过队列交给它执行。
- tool_map 把「查询 / 列表 / 表结构 / 导出」映射到具体的工具名与参数名，外部 MCP Server 靠它适配。
"""
from __future__ import annotations

import asyncio
import hashlib
import json
import os
import re
import sys
import time
from typing import Any

from . import config
from .mcp_servers.sql_server import guess_time_column

DEFAULT_TOOL_MAP = {
    "query": {"tool": "run_query", "sql_arg": "sql", "max_rows_arg": "max_rows", "db_arg": "database", "args": {}},
    "list_tables": {"tool": "list_tables", "db_arg": "database", "args": {}},
    "describe_table": {"tool": "describe_table", "db_arg": "database", "table_arg": "table", "args": {}},
    "export_csv": {"tool": "export_csv"},
    "sample_values": {"tool": "sample_values"},
}
SAFE_ENV = ("PATH", "HOME", "LANG", "LC_ALL", "TZ", "TMPDIR", "USER", "PYTHONPATH", "NODE_PATH", "SSL_CERT_FILE", "REQUESTS_CA_BUNDLE",
            "HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY", "http_proxy", "https_proxy", "no_proxy")


class DataSourceError(Exception):
    pass


def is_builtin(spec: dict) -> bool:
    return (spec.get("transport") or "builtin") == "builtin"


def tool_map(spec: dict) -> dict:
    if is_builtin(spec):
        return DEFAULT_TOOL_MAP
    tm = spec.get("tool_map") or {}
    out = {}
    for k, v in tm.items():
        if isinstance(v, str):
            v = {"tool": v}
        if isinstance(v, dict) and v.get("tool"):
            out[k] = {**DEFAULT_TOOL_MAP.get(k, {}), **v}
    return out


def _fingerprint(spec: dict) -> str:
    core = {k: spec.get(k) for k in ("transport", "endpoint", "headers", "command", "args", "env")}
    return hashlib.sha1(json.dumps(core, sort_keys=True, ensure_ascii=False, default=str).encode()).hexdigest()


def _target(spec: dict):
    """按 transport 构造 mcp.Client 的连接目标"""
    from mcp import StdioServerParameters
    transport = spec.get("transport") or "builtin"
    env = {str(k): str(v) for k, v in (spec.get("env") or {}).items() if v is not None}
    if transport == "builtin":
        full_env = {k: v for k, v in os.environ.items() if k in SAFE_ENV}
        full_env.update(env)
        full_env.update({"GET_EXPORT_ROOT": str(config.EXPORT_ROOT), "PYTHONUNBUFFERED": "1", "PYTHONPATH": str(config.APP_ROOT)})
        if env.get("GET_DS_DIALECT") == "jdbc":
            # JDBC 数据源由后端用 JDBC 驱动执行，内置 Server 回调后端（只给内置 Server，不给外部 MCP Server）
            full_env.update({"GET_BACKEND_URL": config.BACKEND_URL, "GET_INTERNAL_TOKEN": config.INTERNAL_TOKEN})
        return StdioServerParameters(command=sys.executable, args=["-m", "app.mcp_servers.sql_server"], env=full_env, cwd=str(config.APP_ROOT))
    if transport == "stdio":
        if not spec.get("command"):
            raise DataSourceError("stdio 方式需要配置 command")
        full_env = {k: v for k, v in os.environ.items() if k in SAFE_ENV}
        full_env.update(env)
        return StdioServerParameters(command=spec["command"], args=[str(a) for a in spec.get("args") or []], env=full_env)
    url = spec.get("endpoint")
    if not url:
        raise DataSourceError(f"{transport} 方式需要配置 endpoint")
    headers = {str(k): str(v) for k, v in (spec.get("headers") or {}).items()}
    if transport == "sse":
        from mcp.client.sse import sse_client
        return sse_client(url, headers=headers or None)
    from mcp.client.streamable_http import create_mcp_http_client, streamable_http_client
    if not headers:
        return streamable_http_client(url)
    return streamable_http_client(url, http_client=create_mcp_http_client(headers=headers))


class _Conn:
    def __init__(self, spec: dict):
        self.spec = spec
        self.key = _fingerprint(spec)
        self.timeout = float(spec.get("timeout") or 120)
        self.queue: asyncio.Queue = asyncio.Queue()
        self.ready: asyncio.Future = asyncio.get_running_loop().create_future()
        self.task: asyncio.Task | None = None
        self.server_info: dict = {}
        self.closed = False
        self.last_used = time.time()

    async def start(self):
        self.task = asyncio.create_task(self._serve(), name=f"mcp-{self.spec.get('key') or self.key[:8]}")
        try:
            await asyncio.wait_for(asyncio.shield(self.ready), timeout=45)
        except asyncio.TimeoutError:
            await self.close()
            raise DataSourceError("连接 MCP Server 超时（45 秒）")

    async def _serve(self):
        from mcp import Client
        try:
            async with Client(_target(self.spec), read_timeout_seconds=self.timeout) as client:
                info = client.server_info
                self.server_info = {"name": getattr(info, "name", None), "version": getattr(info, "version", None),
                                    "protocol_version": getattr(client, "protocol_version", None)} if info else {}
                if not self.ready.done():
                    self.ready.set_result(True)
                while True:
                    item = await self.queue.get()
                    if item is None:
                        break
                    fn, fut = item
                    if fut.cancelled():
                        continue
                    try:
                        r = await fn(client)
                        if not fut.done():
                            fut.set_result(r)
                    except Exception as e:  # 单次调用失败不影响连接
                        if not fut.done():
                            fut.set_exception(e)
        except BaseException as e:
            msg = _flatten(e)
            if not self.ready.done():
                self.ready.set_exception(DataSourceError(f"连接 MCP Server 失败：{msg}"))
            if isinstance(e, asyncio.CancelledError):
                raise
        finally:
            self.closed = True
            while not self.queue.empty():
                item = self.queue.get_nowait()
                if item and not item[1].done():
                    item[1].set_exception(DataSourceError("MCP 连接已断开"))

    async def run(self, fn, timeout: float | None = None):
        if self.closed:
            raise DataSourceError("MCP 连接已断开")
        self.last_used = time.time()
        fut = asyncio.get_running_loop().create_future()
        await self.queue.put((fn, fut))
        try:
            return await asyncio.wait_for(fut, timeout=timeout or self.timeout + 10)
        except asyncio.TimeoutError:
            # 调用卡住：这条连接不再可信，关掉让下次重建
            asyncio.create_task(self.close())
            raise DataSourceError(f"MCP 工具调用超时（{int(timeout or self.timeout)} 秒）")

    async def close(self):
        self.closed = True
        if self.task and not self.task.done():
            await self.queue.put(None)
            try:
                await asyncio.wait_for(asyncio.shield(self.task), timeout=3)
            except Exception:
                self.task.cancel()


def _flatten(e: BaseException) -> str:
    """ExceptionGroup（anyio 任务组）里取出最有用的那条信息"""
    subs = getattr(e, "exceptions", None)
    if subs:
        return "; ".join(_flatten(s) for s in subs)[:600]
    return f"{type(e).__name__}: {e}"[:600]


_pool: dict[str, _Conn] = {}
_pool_lock = asyncio.Lock()
_reaper: asyncio.Task | None = None


async def _conn(spec: dict) -> _Conn:
    global _reaper
    key = _fingerprint(spec)
    async with _pool_lock:
        c = _pool.get(key)
        if c is None or c.closed:
            c = _Conn(spec)
            await c.start()
            _pool[key] = c
        if _reaper is None or _reaper.done():
            _reaper = asyncio.create_task(_reap())
        return c


async def _reap():
    while True:
        await asyncio.sleep(60)
        now = time.time()
        for key, c in list(_pool.items()):
            if c.closed or now - c.last_used > 600:
                _pool.pop(key, None)
                await c.close()


async def close_all():
    for key, c in list(_pool.items()):
        _pool.pop(key, None)
        await c.close()


# ------------------------------------------------------------------ 原始工具接口

def _text_of(result) -> str:
    parts = []
    for c in getattr(result, "content", None) or []:
        t = getattr(c, "text", None)
        if t is not None:
            parts.append(t)
        elif getattr(c, "type", "") == "resource":
            res = getattr(c, "resource", None)
            parts.append(getattr(res, "text", None) or str(res))
        else:
            parts.append(f"[{getattr(c, 'type', 'content')}]")
    if not parts:
        sc = getattr(result, "structured_content", None) or getattr(result, "structuredContent", None)
        if sc is not None:
            parts.append(json.dumps(sc, ensure_ascii=False, default=str))
    return "\n".join(parts)


async def list_tools(spec: dict) -> tuple[dict, list[dict]]:
    c = await _conn(spec)

    async def fn(client):
        out, cursor = [], None
        for _ in range(20):
            res = await client.list_tools(cursor=cursor) if cursor else await client.list_tools()
            for t in res.tools:
                out.append({"name": t.name, "description": t.description or "",
                            "input_schema": getattr(t, "input_schema", None) or getattr(t, "inputSchema", None) or {"type": "object", "properties": {}}})
            cursor = getattr(res, "next_cursor", None) or getattr(res, "nextCursor", None)
            if not cursor:
                break
        return out

    return c.server_info, await c.run(fn, 60)


async def call_tool(spec: dict, name: str, args: dict | None = None, timeout: float | None = None) -> tuple[bool, str]:
    """返回 (是否成功, 文本结果)"""
    c = await _conn(spec)

    async def fn(client):
        res = await client.call_tool(name, args or {}, read_timeout_seconds=timeout or c.timeout)
        is_err = bool(getattr(res, "is_error", None) or getattr(res, "isError", None))
        return (not is_err), _text_of(res)

    return await c.run(fn, (timeout or c.timeout) + 10)


# ------------------------------------------------------------------ 数据源语义接口

def normalize_rows(data: Any) -> dict:
    """把各种 MCP Server 的查询返回规整成 {columns:[{name,type}], rows:[[...]], row_count, truncated}"""
    if isinstance(data, str):
        try:
            data = json.loads(data)
        except Exception:
            raise DataSourceError("无法解析 MCP 查询工具的返回（不是 JSON）。请在数据源的工具映射（toolMap）里确认查询工具；Doris / MySQL 这类数据库也可以改用「直连数据库」。")
    if isinstance(data, dict):
        if data.get("error") and not data.get("rows") and not data.get("data"):
            raise DataSourceError(str(data.get("error"))[:800])
        for k in ("result", "results", "data"):
            if k in data and isinstance(data[k], (list, dict)) and "rows" not in data and "columns" not in data:
                return normalize_rows(data[k])
        if "rows" in data:
            rows = data.get("rows") or []
            cols = data.get("columns") or data.get("column_names") or data.get("fields") or []
            if rows and isinstance(rows[0], dict):
                names = [c["name"] if isinstance(c, dict) else str(c) for c in cols] or list(rows[0].keys())
                rows = [[r.get(n) for n in names] for r in rows]
                cols = names
            columns = [c if isinstance(c, dict) else {"name": str(c), "type": ""} for c in cols]
            columns = [{"name": c.get("name") or c.get("column_name") or "", "type": c.get("type") or c.get("data_type") or ""} for c in columns]
            return {"columns": columns, "rows": [list(r) for r in rows], "row_count": len(rows), "truncated": bool(data.get("truncated")),
                    "elapsed_ms": data.get("elapsed_ms")}
    if isinstance(data, list):
        if not data:
            return {"columns": [], "rows": [], "row_count": 0, "truncated": False}
        if isinstance(data[0], dict):
            names = list(data[0].keys())
            return {"columns": [{"name": n, "type": ""} for n in names], "rows": [[r.get(n) for n in names] for r in data],
                    "row_count": len(data), "truncated": False}
        if isinstance(data[0], (list, tuple)):
            return {"columns": [{"name": f"col{i + 1}", "type": ""} for i in range(len(data[0]))], "rows": [list(r) for r in data],
                    "row_count": len(data), "truncated": False}
    raise DataSourceError("无法解析 MCP 查询工具的返回结构")


async def query(spec: dict, sql: str, max_rows: int = 200, database: str | None = None, timeout: float | None = None) -> dict:
    tm = tool_map(spec).get("query")
    if not tm:
        raise DataSourceError(f"数据源「{spec.get('name')}」没有配置查询工具（toolMap.query）")
    args = dict(tm.get("args") or {})
    args[tm.get("sql_arg") or "sql"] = sql
    if tm.get("max_rows_arg"):
        args[tm["max_rows_arg"]] = max_rows
    db = database or spec.get("database")
    if db and tm.get("db_arg") and not is_builtin(spec):
        args[tm["db_arg"]] = db
    ok, text = await call_tool(spec, tm["tool"], args, timeout)
    if not ok:
        raise DataSourceError(_clean_error(text))
    out = normalize_rows(text)
    if len(out["rows"]) > max_rows:
        out["rows"], out["truncated"] = out["rows"][:max_rows], True
        out["row_count"] = len(out["rows"])
    return out


def _clean_error(text: str) -> str:
    t = re.sub(r"^Error executing tool \w+:\s*", "", (text or "").strip())
    return t[:1200] or "查询失败"


async def list_tables(spec: dict, database: str | None = None) -> list[dict]:
    db = database or spec.get("database") or ""
    tm = tool_map(spec).get("list_tables")
    if tm:
        args = dict(tm.get("args") or {})
        if db and tm.get("db_arg"):
            args[tm["db_arg"]] = db
        ok, text = await call_tool(spec, tm["tool"], args, 60)
        if not ok:
            raise DataSourceError(_clean_error(text))
        try:
            data = json.loads(text)
        except Exception:
            data = None
        tables = data.get("tables") if isinstance(data, dict) else data
        if isinstance(tables, list):
            out = []
            for t in tables:
                if isinstance(t, str):
                    out.append({"database": db, "name": t, "comment": "", "row_count": None})
                elif isinstance(t, dict):
                    out.append({"database": t.get("database") or db, "name": t.get("name") or t.get("table_name") or t.get("table") or "",
                                "comment": t.get("comment") or t.get("table_comment") or "", "row_count": t.get("row_count") or t.get("table_rows")})
            return [t for t in out if t["name"]]
    # 没有映射或返回不认识：退回用 SQL 查元数据
    ds = (spec.get("ds_type") or "").lower()
    if not db:
        raise DataSourceError("请先为数据源配置默认数据库（database）")
    if ds == "clickhouse":
        r = await query(spec, f"SELECT name, comment, total_rows FROM system.tables WHERE database = '{_safe(db)}' ORDER BY name", 2000)
    elif ds == "hive":
        r = await query(spec, f"SHOW TABLES IN {_safe(db)}", 2000)
        return [{"database": db, "name": row[-1], "comment": "", "row_count": None} for row in r["rows"]]
    else:
        r = await query(spec, "SELECT table_name, table_comment, table_rows FROM information_schema.tables "
                              f"WHERE table_schema = '{_safe(db)}' ORDER BY table_name", 2000)
    return [{"database": db, "name": row[0], "comment": row[1] or "", "row_count": row[2]} for row in r["rows"]]


async def describe(spec: dict, database: str | None, table: str) -> dict:
    db = database or spec.get("database") or ""
    if "." in table and not database:
        db, table = table.split(".", 1)
    tm = tool_map(spec).get("describe_table")
    if tm:
        args = dict(tm.get("args") or {})
        args[tm.get("table_arg") or "table"] = table
        if db and tm.get("db_arg"):
            args[tm["db_arg"]] = db
        ok, text = await call_tool(spec, tm["tool"], args, 60)
        if not ok:
            raise DataSourceError(_clean_error(text))
        try:
            data = json.loads(text)
        except Exception:
            data = None
        if isinstance(data, dict):
            cols = data.get("columns") or data.get("schema") or (data.get("data") if isinstance(data.get("data"), list) else None)
            if isinstance(cols, list) and cols:
                columns = [{"name": c.get("name") or c.get("column_name") or c.get("Field") or "",
                            "type": c.get("type") or c.get("data_type") or c.get("column_type") or c.get("Type") or "",
                            "comment": c.get("comment") or c.get("column_comment") or c.get("Comment") or "",
                            "key": bool(c.get("key") or c.get("column_key") or c.get("Key") in ("YES", "true", True))} for c in cols if isinstance(c, dict)]
                columns = [c for c in columns if c["name"]]
                if columns:
                    return {"database": db, "table": table, "comment": data.get("comment") or data.get("table_comment") or "",
                            "columns": columns, "time_column": data.get("time_column") or guess_time_column(columns), "row_count": data.get("row_count")}
    ds = (spec.get("ds_type") or "").lower()
    if ds == "clickhouse":
        r = await query(spec, f"SELECT name, type, comment, is_in_partition_key FROM system.columns WHERE database = '{_safe(db)}' AND table = '{_safe(table)}' ORDER BY position", 2000)
    elif ds == "hive":
        r = await query(spec, f"DESCRIBE {_safe(db)}.{_safe(table)}", 2000)
        r["rows"] = [[row[0], row[1], row[2] if len(row) > 2 else "", False] for row in r["rows"] if row and row[0] and not str(row[0]).startswith("#")]
    else:
        r = await query(spec, "SELECT column_name, column_type, column_comment, column_key FROM information_schema.columns "
                              f"WHERE table_schema = '{_safe(db)}' AND table_name = '{_safe(table)}' ORDER BY ordinal_position", 2000)
    columns = [{"name": row[0], "type": row[1] or "", "comment": row[2] or "", "key": bool(row[3])} for row in r["rows"]]
    if not columns:
        raise DataSourceError(f"表不存在或没有权限：{db}.{table}")
    return {"database": db, "table": table, "comment": "", "columns": columns, "time_column": guess_time_column(columns), "row_count": None}


async def table_meta(spec: dict, tables: list[str]) -> dict:
    """Harness 注入时间过滤要用到的表信息：{"库.表": {"time_column": ..., "columns": [...]}}（最多看前 4 张表）"""
    meta = {}
    for full in tables[:4]:
        try:
            db, tb = full.split(".", 1) if "." in full else (spec.get("database") or "", full)
            d = await describe(spec, db, tb)
            meta[full] = {"time_column": d.get("time_column"), "columns": [c["name"] for c in d["columns"]]}
        except Exception:
            continue
    return meta


async def export_csv(spec: dict, sql: str, path: str, max_rows: int, mask: list[str] | None = None, headers: list[str] | None = None) -> dict | None:
    """用数据源的导出工具把完整结果写成 CSV；数据源不支持时返回 None（调用方退回用 query 分批写）"""
    tm = tool_map(spec).get("export_csv")
    if not tm or not is_builtin(spec):
        return None
    ok, text = await call_tool(spec, tm["tool"], {"sql": sql, "path": path, "max_rows": max_rows, "mask": mask or [], "headers": headers or []}, 600)
    if not ok:
        raise DataSourceError(_clean_error(text))
    return json.loads(text)


def _safe(name: str) -> str:
    if not re.fullmatch(r"[A-Za-z0-9_\-一-龥$.]+", name or ""):
        raise DataSourceError(f"非法的库名/表名：{name!r}")
    return name
