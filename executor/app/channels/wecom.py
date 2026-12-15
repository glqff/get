"""企业微信：群机器人 Webhook（出站）。入站请使用后端提供的入站 Webhook 地址。"""
from __future__ import annotations

import re

import httpx

DESCRIPTOR = {
    "type": "wecom", "name": "企业微信", "inbound": False,
    "description": "企业微信群机器人：把问数结果与报表以 Markdown 推送到群。",
    "fields": [
        {"key": "webhookUrl", "label": "群机器人 Webhook 地址", "secret": True, "required": True,
         "placeholder": "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=...", "help": "群设置 → 群机器人 → 添加机器人后复制；地址里带密钥，加密保存"},
    ],
}
_URL = re.compile(r"^https://qyapi\.weixin\.qq\.com/cgi-bin/webhook/send\?key=[\w-]+")


def _url(channel: dict) -> str:
    return ((channel.get("settings") or {}).get("webhook_url") or "").strip()


def test(channel: dict) -> dict:
    url = _url(channel)
    if not url:
        return {"ok": False, "error": "请填写群机器人 Webhook 地址"}
    if not _URL.match(url):
        return {"ok": False, "error": "地址格式不对，应形如 https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=..."}
    return {"ok": True, "bot_name": "企业微信群机器人", "note": "群机器人没有不发消息的校验接口，这里只检查了地址格式；可用「发送测试消息」确认。"}


def send(channel: dict, chat_id: str, title: str, text: str, link: str) -> dict:
    url = _url(channel)
    if not url:
        return {"ok": False, "error": "没有配置群机器人 Webhook 地址"}
    content = (f"**{title}**\n\n" if title else "") + (text or "") + (f"\n\n[在 GET 中查看]({link})" if link else "")
    # 企业微信 markdown 消息上限 4096 字节
    while len(content.encode("utf-8")) > 4000:
        content = content[: int(len(content) * 0.9)]
    j = httpx.post(url, json={"msgtype": "markdown", "markdown": {"content": content}}, timeout=20).json()
    if j.get("errcode") not in (0, None):
        return {"ok": False, "error": f"企业微信返回 {j.get('errcode')}: {j.get('errmsg')}"}
    return {"ok": True}


def send_card(channel: dict, chat_id: str, card: dict) -> dict:
    """markdown_v2（摘要 + 表格）+ 图片消息（图表 PNG）。群机器人每分钟最多 20 条。"""
    from .cards import render_png, wecom_messages

    url = _url(channel)
    if not url:
        return {"ok": False, "error": "没有配置群机器人 Webhook 地址"}
    ch = card.get("chart") or {}
    png = render_png(ch) if ch.get("categories") and ch.get("series") else None
    for msg in wecom_messages(card, png):
        j = httpx.post(url, json=msg, timeout=20).json()
        if j.get("errcode") not in (0, None):
            return {"ok": False, "error": f"企业微信返回 {j.get('errcode')}: {j.get('errmsg')}"}
    return {"ok": True}
