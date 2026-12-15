"""
飞书（默认通道）：
- 出站：用应用的 tenant_access_token 给群发卡片消息；
- 入站：每个通道一个子进程，用 lark-oapi 的 WebSocket 长连接收消息（不需要公网回调地址），
        收到消息后回调后端 /api/internal/channels/{id}/message 执行问数主 Agent，再把话术回复到飞书。
"""
from __future__ import annotations

import json
import multiprocessing as mp
import re
import threading
import time
from typing import Any

import httpx

from .. import config

API = "https://open.feishu.cn/open-apis"
DESCRIPTOR = {
    "type": "feishu", "name": "飞书", "inbound": True,
    "description": "飞书开放平台自建应用机器人：推送问数结果与报表；开启「接收消息」后可在群里 @机器人 提问（长连接，无需公网地址）。",
    "fields": [
        {"key": "appId", "label": "App ID", "target": "appId", "required": True, "placeholder": "cli_xxxxxxxxxxxxxxxx", "help": "飞书开放平台 → 应用 → 凭证与基础信息"},
        {"key": "appSecret", "label": "App Secret", "target": "appSecret", "secret": True, "required": True, "placeholder": "", "help": "加密保存，不会回显"},
        {"key": "defaultChatId", "label": "默认群 chat_id", "required": False, "placeholder": "oc_xxxxxxxxxxxxxxxx", "help": "推送问数结果、报表时默认发到这个群；机器人需要先被拉进群"},
    ],
}
_tokens: dict[str, tuple[str, float]] = {}


def tenant_token(app_id: str, app_secret: str) -> str:
    cached = _tokens.get(app_id)
    if cached and cached[1] > time.time() + 60:
        return cached[0]
    r = httpx.post(f"{API}/auth/v3/tenant_access_token/internal", json={"app_id": app_id, "app_secret": app_secret}, timeout=15)
    j = r.json()
    if j.get("code") != 0:
        raise RuntimeError(f"获取飞书 tenant_access_token 失败：{j.get('msg')}")
    _tokens[app_id] = (j["tenant_access_token"], time.time() + int(j.get("expire", 7200)))
    return j["tenant_access_token"]


def _api(method: str, path: str, app_id: str, app_secret: str, **kw) -> dict:
    h = {"Authorization": f"Bearer {tenant_token(app_id, app_secret)}", "Content-Type": "application/json; charset=utf-8"}
    r = httpx.request(method, API + path, headers=h, timeout=30, **kw)
    try:
        j = r.json()
    except Exception:
        raise RuntimeError(f"飞书接口返回 {r.status_code}: {r.text[:200]}")
    if j.get("code") not in (0, None):
        raise RuntimeError(f"飞书接口错误 {j.get('code')}: {j.get('msg')}")
    return j.get("data") or j


def bot_info(app_id: str, app_secret: str) -> dict:
    data = _api("GET", "/bot/v3/info", app_id, app_secret)
    bot = data.get("bot") or data
    return {"bot_name": bot.get("app_name") or bot.get("bot_name") or "", "open_id": bot.get("open_id")}


def card(text: str, title: str = "", link: str = "", footer: str = "") -> str:
    elements: list[dict[str, Any]] = [{"tag": "markdown", "content": (text or "（空）")[:28000]}]
    if link:
        elements.append({"tag": "action", "actions": [{"tag": "button", "text": {"tag": "plain_text", "content": "在 GET 中查看"}, "type": "primary", "url": link}]})
    if footer:
        elements.append({"tag": "note", "elements": [{"tag": "plain_text", "content": footer}]})
    c: dict[str, Any] = {"config": {"wide_screen_mode": True}, "elements": elements}
    if title:
        c["header"] = {"title": {"tag": "plain_text", "content": title[:100]}, "template": "blue"}
    return json.dumps(c, ensure_ascii=False)


def test(channel: dict) -> dict:
    app_id, secret = channel.get("app_id") or "", channel.get("app_secret") or ""
    if not app_id or not secret:
        return {"ok": False, "error": "请填写 App ID 和 App Secret"}
    info = bot_info(app_id, secret)
    out: dict[str, Any] = {"ok": True, "bot_name": info.get("bot_name") or ""}
    # 配了默认群时顺便看一下机器人在不在群里（只读接口，不发消息）；查不到不算校验失败
    chat_id = (channel.get("settings") or {}).get("defaultChatId") or ""
    if chat_id:
        chat: dict[str, Any] = {"id": chat_id, "name": "", "in_chat": None, "error": None}
        try:
            chat["name"] = _api("GET", f"/im/v1/chats/{chat_id}", app_id, secret).get("name") or ""
            chat["in_chat"] = bool(_api("GET", f"/im/v1/chats/{chat_id}/members/is_in_chat", app_id, secret).get("is_in_chat"))
        except Exception as e:
            chat["error"] = str(e)[:300]
        out["chat"] = chat
    return out


def send(channel: dict, chat_id: str, title: str, text: str, link: str) -> dict:
    app_id, secret = channel.get("app_id") or "", channel.get("app_secret") or ""
    chat_id = chat_id or (channel.get("settings") or {}).get("defaultChatId") or ""
    if not chat_id:
        return {"ok": False, "error": "没有指定群 chat_id，也没有配置默认群"}
    data = _api("POST", "/im/v1/messages?receive_id_type=chat_id", app_id, secret,
                json={"receive_id": chat_id, "msg_type": "interactive", "content": card(text, title, link)})
    return {"ok": True, "message_id": data.get("message_id")}


def reply(app_id: str, app_secret: str, message_id: str, text: str, footer: str | None, in_thread: bool, link: str = "") -> dict:
    return _api("POST", f"/im/v1/messages/{message_id}/reply", app_id, app_secret,
                json={"msg_type": "interactive", "content": card(text, "", link or "", footer or ""), "reply_in_thread": in_thread})


def _reaction(app_id: str, app_secret: str, message_id: str, emoji: str = "Typing") -> str | None:
    try:
        return _api("POST", f"/im/v1/messages/{message_id}/reactions", app_id, app_secret, json={"reaction_type": {"emoji_type": emoji}}).get("reaction_id")
    except Exception:
        return None


def _unreact(app_id: str, app_secret: str, message_id: str, reaction_id: str | None):
    if reaction_id:
        try:
            _api("DELETE", f"/im/v1/messages/{message_id}/reactions/{reaction_id}", app_id, app_secret)
        except Exception:
            pass


# ------------------------------------------------------------------ 入站：子进程里的长连接

def _worker(channel: dict, status_q):
    import lark_oapi as lark
    from lark_oapi.api.im.v1 import P2ImMessageReceiveV1

    cid, app_id, secret = channel["channel_id"], channel["app_id"], channel["app_secret"]
    settings = channel.get("settings") or {}
    seen: dict[str, float] = {}
    try:
        me = bot_info(app_id, secret)
    except Exception as e:
        status_q.put((cid, "error", str(e)))
        return
    bot_open_id = me.get("open_id")
    stats = {"received": 0, "replied": 0, "failed": 0, "last_at": None, "last_error": ""}

    def report():
        status_q.put((cid, "stat", dict(stats)))

    def handle(msg: dict):
        mid = msg["message_id"]
        stats["received"] += 1
        stats["last_at"] = time.time()
        report()
        reaction = _reaction(app_id, secret, mid)
        link = ""
        try:
            r = httpx.post(f"{config.BACKEND_URL}/api/internal/channels/{cid}/message", json=msg,
                           headers={"X-Internal-Token": config.INTERNAL_TOKEN, "X-Space-Id": channel.get("space_id", "")},
                           timeout=httpx.Timeout(900, connect=10))
            body = r.json()
            data = body.get("data") if isinstance(body, dict) and "data" in body else body
            if isinstance(body, dict) and body.get("code") not in (0, None):
                text, footer = f"处理失败：{body.get('message')}", None
            else:
                text, footer = (data or {}).get("reply") or "（无回复）", (data or {}).get("footer")
                link = (data or {}).get("link") or ""
        except Exception as e:
            text, footer = f"处理失败：{e}", None
        try:
            reply(app_id, secret, mid, text, footer, bool(settings.get("replyInThread")), link)
            stats["replied"] += 1
            stats["last_error"] = ""
        except Exception as e:
            stats["failed"] += 1
            stats["last_error"] = f"回复失败：{str(e)[:300]}"
        report()
        _unreact(app_id, secret, mid, reaction)

    def on_message(data: P2ImMessageReceiveV1):
        try:
            ev = data.event
            m = ev.message
            if m.message_id in seen:
                return
            seen[m.message_id] = time.time()
            for k in [k for k, t in seen.items() if t < time.time() - 3600]:
                seen.pop(k, None)
            if m.message_type not in ("text", "post"):
                return
            content = json.loads(m.content or "{}")
            if m.message_type == "text":
                text = content.get("text") or ""
            else:
                text = "\n".join("".join(seg.get("text", "") for seg in line) for line in (content.get("content") or []))
            mentioned = any(getattr(getattr(x, "id", None), "open_id", None) == bot_open_id for x in (m.mentions or []))
            if m.chat_type != "p2p" and settings.get("requireMention", True) and not mentioned:
                return
            text = re.sub(r"@_user_\d+|@_all", "", text).strip()
            if not text:
                return
            sender = ev.sender.sender_id.open_id if ev.sender and ev.sender.sender_id else ""
            msg = {"chat_id": m.chat_id, "chat_type": m.chat_type, "message_id": m.message_id,
                   "thread_id": getattr(m, "thread_id", None) or getattr(m, "root_id", None), "text": text, "sender_id": sender, "sender_name": ""}
            threading.Thread(target=handle, args=(msg,), daemon=True).start()
        except Exception as e:
            status_q.put((cid, "running", f"消息处理异常：{e}"))

    def ignore(_data):
        return None

    builder = lark.EventDispatcherHandler.builder("", "").register_p2_im_message_receive_v1(on_message)
    # 应用可能还订阅了这些事件（机器人自己加 / 撤「正在输入」表情也会触发）：注册空处理器，避免日志里刷 processor not found
    for name in ("register_p2_im_message_reaction_created_v1", "register_p2_im_message_reaction_deleted_v1",
                 "register_p2_im_message_message_read_v1", "register_p2_im_message_recalled_v1",
                 "register_p2_im_chat_member_bot_added_v1", "register_p2_im_chat_member_bot_deleted_v1"):
        reg = getattr(builder, name, None)
        if reg:
            builder = reg(ignore)
    handler = builder.build()
    # INFO 级别：容器日志里能看到长连接的建立与重连。SDK 会把连接地址整条打出来，里面带着 access_key / ticket，先打码再落日志
    import logging

    class _Redact(logging.Filter):
        _pat = re.compile(r"(access_key|ticket|device_id|aid|fpid|service_id)=[^&\s\]]+")

        def filter(self, record: logging.LogRecord) -> bool:
            try:
                msg = record.getMessage()
                if "access_key=" in msg or "ticket=" in msg:
                    record.msg, record.args = self._pat.sub(r"\1=***", msg), ()
            except Exception:
                pass
            return True

    for lg in (logging.getLogger("Lark"), getattr(lark, "logger", None)):
        if isinstance(lg, logging.Logger) and not any(isinstance(f, _Redact) for f in lg.filters):
            lg.addFilter(_Redact())
    client = lark.ws.Client(app_id, secret, event_handler=handler, log_level=lark.LogLevel.INFO)
    status_q.put((cid, "running", ""))
    try:
        client.start()
    except Exception as e:
        status_q.put((cid, "error", f"长连接断开：{e}"))


class ChannelManager:
    """管理入站长连接：每个通道一个独立子进程（lark-oapi 的 ws 客户端占用进程级事件循环）"""

    def __init__(self):
        self.ctx = mp.get_context("spawn")
        self.procs: dict[str, Any] = {}
        self.state: dict[str, dict] = {}
        self.q = self.ctx.Queue()
        threading.Thread(target=self._drain, daemon=True).start()

    def _drain(self):
        while True:
            try:
                cid, state, err = self.q.get()
                prev = self.state.get(cid) or {}
                if state == "stat":      # 收发统计，不改变连接状态
                    self.state[cid] = {**prev, "stats": err} if prev else {"state": "running", "error": "", "at": time.time(), "stats": err}
                else:
                    self.state[cid] = {"state": state, "error": err, "at": time.time(), "stats": prev.get("stats")}
            except Exception:
                time.sleep(1)

    def start(self, channel: dict):
        cid = channel.get("channel_id")
        if (channel.get("type") or "feishu") != "feishu":
            raise RuntimeError("目前只有飞书通道支持长连接接收消息；企业微信 / 钉钉请使用入站 Webhook 地址")
        if not channel.get("app_id") or not channel.get("app_secret"):
            raise RuntimeError("请先填写 App ID 和 App Secret")
        self.stop(cid)
        p = self.ctx.Process(target=_worker, args=(channel, self.q), daemon=True, name=f"feishu-{str(cid)[:8]}")
        p.start()
        self.procs[cid] = p
        self.state[cid] = {"state": "starting", "error": "", "at": time.time()}

    def stop(self, cid: str):
        p = self.procs.pop(cid, None)
        if p and p.is_alive():
            p.terminate()
            p.join(timeout=5)
        if cid in self.state or p:
            self.state[cid] = {"state": "stopped", "error": "", "at": time.time()}

    def status(self) -> dict:
        out = {}
        for cid, st in self.state.items():
            p = self.procs.get(cid)
            s = dict(st)
            if p is not None and not p.is_alive() and s["state"] in ("running", "starting"):
                s = {"state": "error", "error": s.get("error") or f"进程已退出（code {p.exitcode}）", "at": time.time()}
            out[cid] = s
        return out

    def stop_all(self):
        for cid in list(self.procs):
            self.stop(cid)


def send_card(channel: dict, chat_id: str, card: dict) -> dict:
    """推送卡片（表格 + 图表组件）。表格需要飞书 7.4+、图表需要 7.1+，更早的客户端会提示升级。"""
    from .cards import feishu_card

    app_id, secret = channel.get("app_id") or "", channel.get("app_secret") or ""
    chat_id = chat_id or (channel.get("settings") or {}).get("defaultChatId") or ""
    if not chat_id:
        return {"ok": False, "error": "没有指定群 chat_id，也没有配置默认群"}
    data = _api("POST", "/im/v1/messages?receive_id_type=chat_id", app_id, secret,
                json={"receive_id": chat_id, "msg_type": "interactive", "content": json.dumps(feishu_card(card), ensure_ascii=False)})
    return {"ok": True, "message_id": data.get("message_id")}
