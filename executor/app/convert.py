"""把 Excel / CSV 转成 Markdown 表格文本，供知识库上传使用。"""
from __future__ import annotations

import csv
from pathlib import Path

MAX_ROWS = 2000


def _md_table(rows: list[list]) -> str:
    rows = [r for r in rows if any(c not in (None, "") for c in r)]
    if not rows:
        return ""
    width = max(len(r) for r in rows)

    def cell(v) -> str:
        return "" if v is None else str(v).replace("|", "\\|").replace("\n", " ").strip()[:200]

    def line(r) -> str:
        return "| " + " | ".join(cell(r[i]) if i < len(r) else "" for i in range(width)) + " |"

    out = [line(rows[0]), "| " + " | ".join("---" for _ in range(width)) + " |"]
    out += [line(r) for r in rows[1:MAX_ROWS]]
    if len(rows) > MAX_ROWS:
        out.append(f"\n> 仅保留前 {MAX_ROWS} 行，原表共 {len(rows)} 行。")
    return "\n".join(out)


def to_markdown(file_path: str) -> str:
    p = Path(file_path)
    ext = p.suffix.lower()
    if ext == ".csv":
        raw = p.read_bytes()
        for enc in ("utf-8-sig", "utf-8", "gb18030"):
            try:
                text = raw.decode(enc)
                break
            except UnicodeDecodeError:
                continue
        else:
            text = raw.decode("utf-8", errors="replace")
        return _md_table(list(csv.reader(text.splitlines())))
    if ext in (".xlsx", ".xlsm"):
        import openpyxl
        wb = openpyxl.load_workbook(p, read_only=True, data_only=True)
        parts = []
        for ws in wb.worksheets:
            rows = [list(r) for r in ws.iter_rows(values_only=True, max_row=MAX_ROWS + 5)]
            md = _md_table(rows)
            if md:
                parts.append(f"## {ws.title}\n\n{md}")
        return "\n\n".join(parts)
    if ext == ".xls":
        import xlrd
        wb = xlrd.open_workbook(str(p))
        parts = []
        for sh in wb.sheets():
            rows = [sh.row_values(i) for i in range(min(sh.nrows, MAX_ROWS + 5))]
            md = _md_table(rows)
            if md:
                parts.append(f"## {sh.name}\n\n{md}")
        return "\n\n".join(parts)
    return p.read_text("utf-8", errors="replace")
