"""
推送卡片：一份与通道无关的卡片内容，按通道渲染成各自的消息格式。

卡片（后端组装）：
    {title, level: alert|warn|info|ok, summary: Markdown,
     tables: [{title, columns: [{key, label, type: text|number|tag, precision, unit}], rows: [{key: value}]}],
     chart: {type: line|bar, title, unit, categories, series: [{name, data}], threshold, threshold_label},
     link, footer, image_url?}
    tag 类型单元格的值是 {text, color: red|orange|green|blue|grey}。

渲染：
- 飞书：消息卡片（JSON 1.0）——Markdown 摘要 + 表格组件 + 图表组件（VChart；阈值画成一条虚线系列），不需要图片；
- 企业微信：markdown_v2（摘要 + 管道表格）+ 一条图片消息（图表渲染成 PNG，base64 发送，不需要公网地址）；
- 钉钉：Markdown（摘要 + 列表形式的表格 + 字符迷你走势）；后端给了公网可访问的图片地址时再插入图表图片；
- 通用 Webhook：结构化 JSON（含完整卡片）+ Markdown 兜底文本。
"""
from __future__ import annotations

import base64
import hashlib
import io
import threading
from typing import Any

_COLORS = ["#3B6FE0", "#16A394", "#F08C2E", "#8E5BD8", "#D6455D", "#5B8C2A", "#2F9FD0", "#B5651D"]
_THRESHOLD = "#D6455D"
_SPARK = "▁▂▃▄▅▆▇█"
_plot_lock = threading.Lock()


# ------------------------------------------------------------------ 数字与文本

def fmt_num(v: Any, precision: int | None = None, unit: str = "") -> str:
    if v is None or v == "":
        return "—"
    if isinstance(v, bool) or not isinstance(v, (int, float)):
        try:
            v = float(str(v).replace(",", ""))
        except Exception:
            return str(v)
    if precision is None:
        precision = 0 if float(v).is_integer() else 2
    s = f"{v:,.{precision}f}"
    return s + (unit or "")


def cell_text(col: dict, v: Any) -> str:
    t = col.get("type") or "text"
    if t == "tag":
        return str((v or {}).get("text") or "") if isinstance(v, dict) else str(v or "")
    if t == "number":
        return fmt_num(v, col.get("precision"), col.get("unit") or "")
    return "—" if v is None or v == "" else str(v)


def sparkline(values: list) -> str:
    nums = [float(v) for v in values if isinstance(v, (int, float)) and not isinstance(v, bool)]
    if len(nums) < 2:
        return ""
    lo, hi = min(nums), max(nums)
    span = hi - lo or 1.0
    return "".join(_SPARK[0] if not isinstance(v, (int, float)) else _SPARK[min(7, int((float(v) - lo) / span * 7.999))] for v in values)


def _md_escape_cell(s: str) -> str:
    return s.replace("|", "／").replace("\n", " ")


# ------------------------------------------------------------------ 图表 PNG（企业微信 / 钉钉用）

def render_png(chart: dict, width: int = 960, height: int = 440) -> bytes:
    """matplotlib 画折线 / 柱状图，阈值画成红色虚线；中文用文泉驿微米黑"""
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    from matplotlib import font_manager

    with _plot_lock:
        families = [f.name for f in font_manager.fontManager.ttflist]
        cjk = next((n for n in ("WenQuanYi Micro Hei", "WenQuanYi Zen Hei", "Noto Sans CJK SC", "Source Han Sans SC") if n in families), None)
        plt.rcParams["font.sans-serif"] = [cjk] if cjk else ["DejaVu Sans"]
        plt.rcParams["axes.unicode_minus"] = False
        dpi = 160
        fig, ax = plt.subplots(figsize=(width / dpi, height / dpi), dpi=dpi)
        try:
            cats = [str(c) for c in chart.get("categories") or []]
            series = [s for s in chart.get("series") or [] if s.get("data")][:6]
            x = list(range(len(cats)))
            kind = chart.get("type") or "line"
            if kind == "bar":
                n = max(1, len(series))
                w = 0.8 / n
                for i, s in enumerate(series):
                    ys = [v if isinstance(v, (int, float)) else 0 for v in s["data"]]
                    ax.bar([xi - 0.4 + w * (i + 0.5) for xi in x], ys, width=w * 0.92, color=_COLORS[i % len(_COLORS)], label=s.get("name") or "")
            else:
                for i, s in enumerate(series):
                    ys = [v if isinstance(v, (int, float)) else None for v in s["data"]]
                    ax.plot(x, ys, color=_COLORS[i % len(_COLORS)], linewidth=2, marker="o" if len(x) <= 31 else None,
                            markersize=4, label=s.get("name") or "")
            th = chart.get("threshold")
            if isinstance(th, (int, float)):
                ax.axhline(th, color=_THRESHOLD, linestyle="--", linewidth=1.3, label=chart.get("threshold_label") or f"阈值 {fmt_num(th)}")
            ax.set_xticks(x)
            step = max(1, len(cats) // 12)
            ax.set_xticklabels([c if i % step == 0 else "" for i, c in enumerate(cats)], rotation=30 if len(cats) > 8 else 0,
                               ha="right" if len(cats) > 8 else "center", fontsize=8)
            ax.tick_params(axis="y", labelsize=8)
            ax.yaxis.set_major_formatter(matplotlib.ticker.FuncFormatter(lambda v, _p: fmt_num(v)))
            ax.grid(axis="y", color="#E6E8EC", linewidth=0.8)
            ax.set_axisbelow(True)
            for side in ("top", "right", "left"):
                ax.spines[side].set_visible(False)
            ax.spines["bottom"].set_color("#C9CDD4")
            title = chart.get("title") or ""
            unit = chart.get("unit") or ""
            if title or unit:
                ax.set_title(title + (f"（{unit}）" if unit else ""), fontsize=10, loc="left", color="#1F2329")
            if len(series) > 1 or isinstance(th, (int, float)):
                ax.legend(fontsize=8, frameon=False, loc="upper left", bbox_to_anchor=(0, -0.18 if len(cats) > 8 else -0.1), ncol=4)
            fig.tight_layout()
            buf = io.BytesIO()
            fig.savefig(buf, format="png", facecolor="white")
            return buf.getvalue()
        finally:
            plt.close(fig)


# ------------------------------------------------------------------ 飞书：消息卡片 JSON 1.0

_FEISHU_TEMPLATE = {"alert": "red", "warn": "orange", "ok": "green", "info": "blue"}


def _feishu_table(t: dict) -> dict:
    cols, rows = t.get("columns") or [], (t.get("rows") or [])[:50]
    fcols, frows = [], [dict() for _ in rows]
    for c in cols[:20]:
        key, typ = str(c.get("key")), c.get("type") or "text"
        vals = [r.get(key) for r in rows]
        if typ == "number" and all(isinstance(v, (int, float)) and not isinstance(v, bool) for v in vals) and not c.get("unit"):
            fc = {"name": key, "display_name": c.get("label") or key, "data_type": "number", "width": "auto",
                  "format": {"precision": int(c.get("precision") if c.get("precision") is not None else 2), "separator": True}}
            for fr, v in zip(frows, vals):
                fr[key] = v
        elif typ == "tag":
            fc = {"name": key, "display_name": c.get("label") or key, "data_type": "options", "width": "auto"}
            for fr, v in zip(frows, vals):
                v = v if isinstance(v, dict) else {"text": str(v or "")}
                fr[key] = [{"text": str(v.get("text") or "—"), "color": v.get("color") or "neutral"}] if v.get("text") else []
        else:
            fc = {"name": key, "display_name": c.get("label") or key, "data_type": "text", "width": "auto"}
            for fr, v in zip(frows, vals):
                fr[key] = cell_text(c, v)
        fcols.append(fc)
    return {"tag": "table", "page_size": max(1, min(10, len(frows))), "row_height": "low", "freeze_first_column": False,
            "header_style": {"text_align": "left", "text_size": "normal", "background_style": "grey", "text_color": "default", "bold": True, "lines": 1},
            "columns": fcols, "rows": frows}


def vchart_spec(chart: dict) -> dict:
    """VChart 组合图：指标系列（折线 / 柱）+ 阈值虚线系列"""
    cats = [str(c) for c in chart.get("categories") or []]
    series = [s for s in chart.get("series") or [] if s.get("data")][:6]
    kind = "bar" if chart.get("type") == "bar" else "line"
    values = [{"x": c, "y": v, "s": s.get("name") or "数值"} for s in series for c, v in zip(cats, s["data"]) if isinstance(v, (int, float))]
    main: dict[str, Any] = {"type": kind, "dataIndex": 0, "xField": ["x", "s"] if kind == "bar" and len(series) > 1 else "x",
                            "yField": "y", "seriesField": "s"}
    if kind == "line":
        main["point"] = {"visible": len(cats) <= 31}
    spec: dict[str, Any] = {"type": "common", "data": [{"id": "metric", "values": values}], "series": [main],
                            "axes": [{"orient": "left", "type": "linear"}, {"orient": "bottom", "type": "band"}],
                            "legends": {"visible": True, "orient": "bottom"}, "color": _COLORS}
    if chart.get("title"):
        spec["title"] = {"visible": True, "text": chart["title"] + (f"（{chart['unit']}）" if chart.get("unit") else "")}
    th = chart.get("threshold")
    if isinstance(th, (int, float)) and cats:
        label = chart.get("threshold_label") or f"阈值 {fmt_num(th)}"
        spec["data"].append({"id": "threshold", "values": [{"x": c, "y": th, "s": label} for c in cats]})
        spec["series"].append({"type": "line", "dataIndex": 1, "xField": "x", "yField": "y", "seriesField": "s",
                               "point": {"visible": False},
                               "line": {"style": {"stroke": _THRESHOLD, "lineDash": [4, 4], "lineWidth": 1.5}}})
    return spec


def feishu_card(card: dict) -> dict:
    elements: list[dict[str, Any]] = []
    if card.get("summary"):
        elements.append({"tag": "markdown", "content": str(card["summary"])[:20000]})
    for t in (card.get("tables") or [])[:4]:
        if not (t.get("rows") or []):
            continue
        if t.get("title"):
            elements.append({"tag": "markdown", "content": f"**{t['title']}**"})
        elements.append(_feishu_table(t))
    ch = card.get("chart")
    if ch and ch.get("categories") and ch.get("series"):
        elements.append({"tag": "chart", "aspect_ratio": "16:9", "chart_spec": vchart_spec(ch)})
    if card.get("link"):
        elements.append({"tag": "action", "actions": [{"tag": "button", "text": {"tag": "plain_text", "content": "在 GET 中查看"},
                                                       "type": "primary", "url": card["link"]}]})
    if card.get("footer"):
        elements.append({"tag": "note", "elements": [{"tag": "plain_text", "content": str(card["footer"])[:200]}]})
    return {"config": {"wide_screen_mode": True},
            "header": {"title": {"tag": "plain_text", "content": str(card.get("title") or "GET")[:100]},
                       "template": _FEISHU_TEMPLATE.get(card.get("level") or "info", "blue")},
            "elements": elements}


# ------------------------------------------------------------------ 企业微信：markdown_v2 + 图片

def _pipe_table(t: dict, max_rows: int) -> str:
    cols = (t.get("columns") or [])[:8]
    if not cols:
        return ""
    head = "| " + " | ".join(_md_escape_cell(str(c.get("label") or c.get("key"))) for c in cols) + " |"
    align = "| " + " | ".join("-------:" if c.get("type") == "number" else ":-----" for c in cols) + " |"
    lines = [head, align]
    for r in (t.get("rows") or [])[:max_rows]:
        lines.append("| " + " | ".join(_md_escape_cell(cell_text(c, r.get(c.get("key")))) for c in cols) + " |")
    more = len(t.get("rows") or []) - max_rows
    return "\n".join(lines) + (f"\n\n（另有 {more} 行，在 GET 中查看）" if more > 0 else "")


def wecom_markdown(card: dict, limit: int = 4000) -> str:
    for max_rows in (30, 20, 12, 8, 5, 3, 0):
        parts = [f"## {card.get('title') or 'GET'}"]
        if card.get("summary"):
            parts.append(str(card["summary"]))
        for t in (card.get("tables") or [])[:3]:
            if t.get("rows") and max_rows:
                parts.append((f"**{t['title']}**\n\n" if t.get("title") else "") + _pipe_table(t, max_rows))
        if card.get("link"):
            parts.append(f"[在 GET 中查看]({card['link']})")
        if card.get("footer"):
            parts.append(f"> {card['footer']}")
        text = "\n\n".join(parts)
        if len(text.encode("utf-8")) <= limit:
            return text
    text = text.encode("utf-8")[:limit].decode("utf-8", "ignore")
    return text


def wecom_messages(card: dict, png: bytes | None) -> list[dict]:
    msgs: list[dict] = [{"msgtype": "markdown_v2", "markdown_v2": {"content": wecom_markdown(card)}}]
    if png and len(png) <= 2 * 1024 * 1024:
        msgs.append({"msgtype": "image", "image": {"base64": base64.b64encode(png).decode("ascii"), "md5": hashlib.md5(png).hexdigest()}})
    return msgs


# ------------------------------------------------------------------ 钉钉：Markdown

def _list_table(t: dict, max_rows: int) -> str:
    cols = (t.get("columns") or [])[:6]
    lines = []
    for r in (t.get("rows") or [])[:max_rows]:
        cells = [cell_text(c, r.get(c.get("key"))) for c in cols]
        lines.append("- " + (f"**{cells[0]}**：" if cells else "") + "，".join(f"{c.get('label')} {v}" for c, v in zip(cols[1:], cells[1:])))
    more = len(t.get("rows") or []) - max_rows
    if more > 0:
        lines.append(f"- ……另有 {more} 行")
    return "\n".join(lines)


def markdown_text(card: dict, image_url: str | None = None, max_rows: int = 20) -> str:
    """钉钉 / Webhook 兜底用的 Markdown：列表形式的表格（钉钉不支持 Markdown 表格）+ 字符迷你走势 + 可选图表图片"""
    parts = []
    if card.get("summary"):
        parts.append(str(card["summary"]))
    ch = card.get("chart") or {}
    if ch.get("series") and ch.get("type") != "bar":
        first = ch["series"][0]
        sl = sparkline(first.get("data") or [])
        if sl:
            parts.append(f"**{first.get('name') or '走势'}**：{sl}")
    for t in (card.get("tables") or [])[:3]:
        if t.get("rows"):
            parts.append((f"**{t['title']}**\n\n" if t.get("title") else "") + _list_table(t, max_rows))
    if image_url:
        parts.append(f"![{ch.get('title') or '图表'}]({image_url})")
    if card.get("link"):
        parts.append(f"[在 GET 中查看]({card['link']})")
    if card.get("footer"):
        parts.append(f"> {card['footer']}")
    return "\n\n".join(parts)


def dingtalk_message(card: dict) -> dict:
    title = str(card.get("title") or "GET")
    text = f"### {title}\n\n" + markdown_text(card, card.get("image_url"))
    return {"msgtype": "markdown", "markdown": {"title": title[:60], "text": text[:18000]}}


def webhook_body(card: dict) -> dict:
    return {"title": card.get("title") or "", "text": markdown_text(card, card.get("image_url")), "link": card.get("link") or "",
            "card": card, "source": "GET"}
