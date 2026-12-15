"""敏感值打码（Harness 与内置 SQL MCP Server 的 CSV 导出共用同一套规则）"""
from __future__ import annotations

import fnmatch


def mask_value(v):
    """保留前 3 位和后 2 位，中间打码；短值整体打码。None 原样返回。"""
    if v is None:
        return None
    s = str(v)
    if not s:
        return s
    if len(s) <= 5:
        return "*" * len(s)
    return s[:3] + "*" * min(6, len(s) - 5) + s[-2:]


def matches(name: str, patterns: list[str]) -> bool:
    n = (name or "").lower()
    return any(fnmatch.fnmatchcase(n, (p or "").lower()) for p in patterns or [])
