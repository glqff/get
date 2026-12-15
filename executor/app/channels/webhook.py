"""通用 Webhook：向任意地址 POST JSON，可选 HMAC-SHA256 签名。用于接入没有专门适配器的系统。"""
from __future__ import annotations

import hashlib
import hmac
import json
import time

import httpx

DESCRIPTOR = {
    "type": "webhook", "name": "Webhook", "inbound": False,
    "description": "通用 Webhook：把消息以 JSON（title / text / link / timestamp）POST 到你的系统。",
    "fields": [
        {"key": "webhookUrl", "label": "Webhook 地址", "secret": True, "required": True, "placeholder": "https://example.com/hooks/get", "help": "只支持 http(s)；地址加密保存"},
        {"key": "signSecret", "label": "签名密钥", "secret": True, "required": False, "placeholder": "",
         "help": "可选。填写后请求头带 X-GET-Timestamp 与 X-GET-Signature（对「时间戳.请求体」做 HMAC-SHA256，十六进制）"},
    ],
}


def _cfg(channel: dict) -> tuple[str, str]:
    s = channel.get("settings") or {}
    return (s.get("webhook_url") or "").strip(), (s.get("sign_secret") or "").strip()


def test(channel: dict) -> dict:
    url, _ = _cfg(channel)
    if not url.startswith(("http://", "https://")):
        return {"ok": False, "error": "请填写 http(s) 开头的 Webhook 地址"}
    return {"ok": True, "bot_name": "Webhook", "note": "只检查了地址格式；可用「发送测试消息」确认对端能收到。"}


def send(channel: dict, chat_id: str, title: str, text: str, link: str) -> dict:
    url, secret = _cfg(channel)
    if not url.startswith(("http://", "https://")):
        return {"ok": False, "error": "没有配置 Webhook 地址"}
    ts = str(int(time.time()))
    body = json.dumps({"title": title, "text": text, "link": link, "chat_id": chat_id, "timestamp": int(ts), "source": "GET"}, ensure_ascii=False)
    headers = {"Content-Type": "application/json; charset=utf-8", "X-GET-Timestamp": ts}
    if secret:
        headers["X-GET-Signature"] = hmac.new(secret.encode("utf-8"), f"{ts}.{body}".encode("utf-8"), hashlib.sha256).hexdigest()
    r = httpx.post(url, content=body.encode("utf-8"), headers=headers, timeout=20)
    if r.status_code >= 400:
        return {"ok": False, "error": f"对端返回 {r.status_code}: {r.text[:200]}"}
    return {"ok": True}


def send_card(channel: dict, chat_id: str, card: dict) -> dict:
    """结构化卡片：{title, text(Markdown 兜底), link, card, chat_id, timestamp, source}"""
    from .cards import webhook_body

    url, secret = _cfg(channel)
    if not url.startswith(("http://", "https://")):
        return {"ok": False, "error": "没有配置 Webhook 地址"}
    ts = str(int(time.time()))
    body = json.dumps({**webhook_body(card), "chat_id": chat_id, "timestamp": int(ts)}, ensure_ascii=False)
    headers = {"Content-Type": "application/json; charset=utf-8", "X-GET-Timestamp": ts}
    if secret:
        headers["X-GET-Signature"] = hmac.new(secret.encode("utf-8"), f"{ts}.{body}".encode("utf-8"), hashlib.sha256).hexdigest()
    r = httpx.post(url, content=body.encode("utf-8"), headers=headers, timeout=20)
    if r.status_code >= 400:
        return {"ok": False, "error": f"对端返回 {r.status_code}: {r.text[:200]}"}
    return {"ok": True}
