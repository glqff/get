"""
消息通道（可插拔适配器）。每个适配器是一个模块，提供：
    DESCRIPTOR  : {type, name, description, inbound, fields:[{key,label,secret,required,placeholder,help,target}]}
    test(channel) -> {ok, bot_name?, error?, note?}      只校验凭据，不发消息
    send(channel, chat_id, title, text, link) -> {ok, message_id?, error?}
    send_card(channel, chat_id, card) -> {ok, error?}   推送卡片（摘要 + 表格 + 图表），渲染见 cards.py
新增通道 = 新增一个模块并登记到 ADAPTERS。前端表单按 DESCRIPTOR.fields 动态渲染：
target 为 appId / appSecret 的字段写到通道顶层，其余写到 settings[key]。

channel 的形状（后端 ChannelService.executorChannel）：
    {channel_id, space_id, type, name, app_id, app_secret, settings:{defaultChatId, webhook_url, sign_secret, inbound, requireMention, ...}}
"""
from __future__ import annotations

from . import dingtalk, feishu, webhook, wecom

ADAPTERS = {"feishu": feishu, "wecom": wecom, "dingtalk": dingtalk, "webhook": webhook}
# 默认通道类型排在第一位
ORDER = ["feishu", "wecom", "dingtalk", "webhook"]


def types() -> list[dict]:
    return [ADAPTERS[t].DESCRIPTOR for t in ORDER]


def adapter(channel: dict):
    a = ADAPTERS.get((channel or {}).get("type") or "")
    if a is None:
        raise ValueError(f"不支持的通道类型：{(channel or {}).get('type')}")
    return a


def test(channel: dict) -> dict:
    try:
        return adapter(channel).test(channel)
    except Exception as e:
        return {"ok": False, "error": str(e)[:500]}


def send(channel: dict, chat_id: str | None, title: str | None, text: str, link: str | None) -> dict:
    try:
        return adapter(channel).send(channel, chat_id or "", title or "", text or "", link or "")
    except Exception as e:
        return {"ok": False, "error": str(e)[:500]}


def send_card(channel: dict, chat_id: str | None, card: dict) -> dict:
    """推送卡片（摘要 + 表格 + 图表），各通道按自己的消息格式渲染，见 cards.py"""
    try:
        return adapter(channel).send_card(channel, chat_id or "", card or {})
    except Exception as e:
        return {"ok": False, "error": f"{type(e).__name__}: {str(e)[:500]}"}


def render_card(channel_type: str, card: dict) -> dict:
    """不发送，只返回各通道实际会发出的消息体（界面预览用）；企业微信 / 钉钉的图表图片以 data URL 返回"""
    import base64

    from . import cards

    card = card or {}
    ch = card.get("chart") or {}
    png = None
    if channel_type in ("wecom", "dingtalk", "webhook") and ch.get("categories") and ch.get("series"):
        png = cards.render_png(ch)
    out: dict = {"type": channel_type}
    if channel_type == "feishu":
        out["payload"] = {"msg_type": "interactive", "card": cards.feishu_card(card)}
    elif channel_type == "wecom":
        msgs = cards.wecom_messages(card, png)
        for m in msgs:
            if m["msgtype"] == "image":
                m["image"] = {"bytes": len(png or b""), "md5": m["image"]["md5"]}
        out["payload"] = msgs
    elif channel_type == "dingtalk":
        out["payload"] = cards.dingtalk_message(card)
        out["image_note"] = "" if card.get("image_url") else "GET 的对外地址不是公网地址，钉钉拉不到图片：卡片里用字符迷你走势代替图表"
    else:
        out["payload"] = cards.webhook_body(card)
    if png:
        out["image"] = "data:image/png;base64," + base64.b64encode(png).decode("ascii")
    return out
