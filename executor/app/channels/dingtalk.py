"""钉钉：自定义机器人 Webhook（出站，支持加签）。入站请使用后端提供的入站 Webhook 地址（钉钉 Outgoing 机器人）。"""
from __future__ import annotations

import base64
import hashlib
import hmac
import re
import time
import urllib.parse

import httpx

DESCRIPTOR = {
    "type": "dingtalk", "name": "钉钉", "inbound": False,
    "description": "钉钉群自定义机器人：把问数结果与报表以 Markdown 推送到群，支持「加签」安全设置。",
    "fields": [
        {"key": "webhookUrl", "label": "机器人 Webhook 地址", "secret": True, "required": True,
         "placeholder": "https://oapi.dingtalk.com/robot/send?access_token=...", "help": "群设置 → 机器人 → 自定义机器人；地址里带 token，加密保存"},
        {"key": "signSecret", "label": "加签密钥", "secret": True, "required": False, "placeholder": "SEC...",
         "help": "机器人的安全设置选了「加签」时填写；选的是「自定义关键词」则留空，并确保消息标题里含关键词"},
    ],
}
_URL = re.compile(r"^https://oapi\.dingtalk\.com/robot/send\?access_token=\w+")


def _cfg(channel: dict) -> tuple[str, str]:
    s = channel.get("settings") or {}
    return (s.get("webhook_url") or "").strip(), (s.get("sign_secret") or "").strip()


def _signed(url: str, secret: str) -> str:
    if not secret:
        return url
    ts = str(int(time.time() * 1000))
    digest = hmac.new(secret.encode("utf-8"), f"{ts}\n{secret}".encode("utf-8"), hashlib.sha256).digest()
    return f"{url}&timestamp={ts}&sign={urllib.parse.quote_plus(base64.b64encode(digest))}"


def test(channel: dict) -> dict:
    url, _ = _cfg(channel)
    if not url:
        return {"ok": False, "error": "请填写机器人 Webhook 地址"}
    if not _URL.match(url):
        return {"ok": False, "error": "地址格式不对，应形如 https://oapi.dingtalk.com/robot/send?access_token=..."}
    return {"ok": True, "bot_name": "钉钉自定义机器人", "note": "自定义机器人没有不发消息的校验接口，这里只检查了地址格式；可用「发送测试消息」确认。"}


def send(channel: dict, chat_id: str, title: str, text: str, link: str) -> dict:
    url, secret = _cfg(channel)
    if not url:
        return {"ok": False, "error": "没有配置机器人 Webhook 地址"}
    body = (f"### {title}\n\n" if title else "") + (text or "") + (f"\n\n[在 GET 中查看]({link})" if link else "")
    j = httpx.post(_signed(url, secret), json={"msgtype": "markdown", "markdown": {"title": title or "GET 问数", "text": body[:18000]}}, timeout=20).json()
    if j.get("errcode") not in (0, None):
        return {"ok": False, "error": f"钉钉返回 {j.get('errcode')}: {j.get('errmsg')}"}
    return {"ok": True}


def send_card(channel: dict, chat_id: str, card: dict) -> dict:
    """Markdown：摘要 + 列表形式的表格 + 字符迷你走势；后端给了公网可访问的图片地址时插入图表图片"""
    from .cards import dingtalk_message

    url, secret = _cfg(channel)
    if not url:
        return {"ok": False, "error": "没有配置机器人 Webhook 地址"}
    j = httpx.post(_signed(url, secret), json=dingtalk_message(card), timeout=20).json()
    if j.get("errcode") not in (0, None):
        return {"ok": False, "error": f"钉钉返回 {j.get('errcode')}: {j.get('errmsg')}"}
    return {"ok": True}
