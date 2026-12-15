"""
模型调用（可插拔，按模型 spec 的 api_type 分发）：
- anthropic           ：官方 Anthropic SDK（支持自定义 base_url 的 Anthropic 协议网关），流式，自适应思考 + effort；
- openai-completions  ：POST {base_url}/chat/completions（其他厂商的 OpenAI 兼容模型）；
- openai-responses    ：POST {base_url}/responses。

模型 spec（由后端 ModelService.toExecutorSpec 给出）：
  {ref, provider, model, base_url, api_key, api_type, max_tokens, level, extra}
extra 可选项：structuredOutput（用 output_config.format 约束 JSON，默认关，很多网关不支持）、
            fallbacks（拒答时服务端回退，仅官方接口）、noEffort（不发送 effort）。
"""
from __future__ import annotations

import asyncio
import json
import re
import time
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable

import httpx

EFFORTS = ("low", "medium", "high", "xhigh", "max")
# 不接受 effort 的 provider+model（运行中探测到 400 后记住，避免每次都重试）
_no_effort: set[str] = set()


@dataclass
class LLMResult:
    text: str = ""
    input_tokens: int = 0
    output_tokens: int = 0
    cache_read: int = 0
    cache_write: int = 0
    stop_reason: str = ""
    model_ref: str = ""
    duration_ms: int = 0


@dataclass
class Usage:
    """一次执行内的用量累计"""
    input_tokens: int = 0
    output_tokens: int = 0
    cache_read: int = 0
    cache_write: int = 0
    model_calls: int = 0
    tool_calls: int = 0
    events: list[dict] = field(default_factory=list)

    def add(self, r: LLMResult, purpose: str = "") -> dict:
        self.input_tokens += r.input_tokens
        self.output_tokens += r.output_tokens
        self.cache_read += r.cache_read
        self.cache_write += r.cache_write
        self.model_calls += 1
        ev = {"type": "model", "name": r.model_ref, "purpose": purpose, "input_tokens": r.input_tokens,
              "output_tokens": r.output_tokens, "cache_read": r.cache_read, "cache_write": r.cache_write, "duration_ms": r.duration_ms}
        self.events.append(ev)
        return ev

    def dict(self) -> dict:
        return {"input_tokens": self.input_tokens, "output_tokens": self.output_tokens, "cache_read": self.cache_read,
                "cache_write": self.cache_write, "model_calls": self.model_calls, "tool_calls": self.tool_calls}


class LLMError(Exception):
    def __init__(self, message: str, retryable: bool = True):
        super().__init__(message)
        self.retryable = retryable


OnText = Callable[[str], Awaitable[None]]


# ---------------------------------------------------------------- anthropic（官方 SDK）

def _anthropic_base(url: str) -> str:
    """SDK 会自己拼 /v1/messages，这里把用户填的 .../v1 去掉"""
    u = (url or "").strip().rstrip("/")
    return u[:-3] if u.endswith("/v1") else u


async def _anthropic(spec: dict, system: str, messages: list[dict], max_tokens: int, effort: str | None,
                     on_text: OnText | None, json_schema: dict | None, timeout: float) -> LLMResult:
    import anthropic

    extra = spec.get("extra") or {}
    base = _anthropic_base(spec.get("base_url") or "")
    # 重试统一由 complete() 负责（SDK 自带的重试会让一次挂起的调用等上好几倍的超时时间）
    client = anthropic.AsyncAnthropic(api_key=spec.get("api_key") or "", base_url=base or None,
                                      timeout=anthropic.Timeout(timeout, connect=15.0), max_retries=0)
    key = f"{base}|{spec.get('model')}"
    kwargs: dict[str, Any] = {"model": spec["model"], "max_tokens": max_tokens, "messages": messages}
    if system:
        # 系统提示词是稳定前缀，开启提示缓存
        kwargs["system"] = [{"type": "text", "text": system, "cache_control": {"type": "ephemeral"}}]
    output_config: dict[str, Any] = {}
    if effort in EFFORTS and not extra.get("noEffort") and key not in _no_effort:
        output_config["effort"] = effort
    if json_schema and extra.get("structuredOutput"):
        output_config["format"] = {"type": "json_schema", "schema": json_schema}
    if output_config:
        kwargs["output_config"] = output_config
    # 拒答时由服务端回退到其他模型：只有官方接口支持，第三方网关默认不带
    use_fallbacks = extra.get("fallbacks", "api.anthropic.com" in base or not base)

    async def run(kw: dict) -> LLMResult:
        if use_fallbacks:
            cm = client.beta.messages.stream(betas=["server-side-fallback-2026-07-01"], fallbacks="default", **kw)
        else:
            cm = client.messages.stream(**kw)
        text = ""
        async with cm as stream:
            async for delta in stream.text_stream:
                text += delta
                if on_text:
                    await on_text(delta)
            msg = await stream.get_final_message()
        if msg.stop_reason == "refusal":
            raise LLMError("模型拒绝了这个请求（安全策略）", retryable=False)
        if not text:
            text = "".join(getattr(b, "text", "") for b in msg.content if getattr(b, "type", "") == "text")
        u = msg.usage
        cr = int(getattr(u, "cache_read_input_tokens", 0) or 0)
        cw = int(getattr(u, "cache_creation_input_tokens", 0) or 0)
        return LLMResult(text=text, input_tokens=int(u.input_tokens or 0) + cr + cw, output_tokens=int(u.output_tokens or 0),
                         cache_read=cr, cache_write=cw, stop_reason=msg.stop_reason or "")

    try:
        try:
            return await run(kwargs)
        except anthropic.BadRequestError as e:
            # 有的模型/网关不认 effort 或 output_config：去掉后重试一次并记住
            msg = str(getattr(e, "message", e)).lower()
            if "output_config" in kwargs and ("effort" in msg or "output_config" in msg or "format" in msg):
                _no_effort.add(key)
                kw = {k: v for k, v in kwargs.items() if k != "output_config"}
                return await run(kw)
            raise
    except LLMError:
        raise
    except anthropic.AuthenticationError as e:
        raise LLMError(f"模型接口鉴权失败，请检查 API Key：{getattr(e, 'message', e)}", retryable=False)
    except anthropic.PermissionDeniedError as e:
        raise LLMError(f"API Key 没有访问该模型的权限：{getattr(e, 'message', e)}", retryable=False)
    except anthropic.NotFoundError as e:
        raise LLMError(f"模型或接口地址不存在（{spec.get('model')} @ {base}）：{getattr(e, 'message', e)}", retryable=False)
    except anthropic.BadRequestError as e:
        raise LLMError(f"模型接口拒绝了请求：{getattr(e, 'message', e)}", retryable=False)
    except anthropic.RateLimitError as e:
        raise LLMError(f"模型接口限流：{getattr(e, 'message', e)}")
    except anthropic.APITimeoutError:
        raise LLMError(f"模型接口超时（{int(timeout)} 秒）")
    except anthropic.APIStatusError as e:
        raise LLMError(f"模型接口返回 {e.status_code}：{getattr(e, 'message', e)}", retryable=e.status_code >= 500)
    except anthropic.APIConnectionError as e:
        raise LLMError(f"无法连接模型接口 {base}：{e}")
    finally:
        await client.close()


# ---------------------------------------------------------------- OpenAI 兼容（其他厂商的模型）

def _openai_base(url: str) -> str:
    u = (url or "").strip().rstrip("/")
    return u if re.search(r"/v\d+[a-z]*$", u) else u + "/v1"


def _check(r: httpx.Response) -> dict:
    if r.status_code >= 400:
        raise LLMError(f"模型接口返回 {r.status_code}: {r.text[:600]}", retryable=r.status_code in (408, 409, 425, 429) or r.status_code >= 500)
    try:
        return r.json()
    except Exception:
        raise LLMError(f"模型接口返回非 JSON: {r.text[:300]}")


async def _openai_chat(spec: dict, system: str, messages: list[dict], max_tokens: int, on_text: OnText | None, timeout: float) -> LLMResult:
    msgs = ([{"role": "system", "content": system}] if system else []) + messages
    body = {"model": spec["model"], "messages": msgs, "max_tokens": max_tokens}
    headers = {"Authorization": f"Bearer {spec.get('api_key') or ''}", "Content-Type": "application/json"}
    async with httpx.AsyncClient(timeout=httpx.Timeout(timeout, connect=15)) as client:
        data = _check(await client.post(_openai_base(spec["base_url"]) + "/chat/completions", json=body, headers=headers))
    choice = (data.get("choices") or [{}])[0]
    text = (choice.get("message") or {}).get("content") or ""
    if on_text and text:
        await on_text(text)
    u = data.get("usage") or {}
    return LLMResult(text=text, input_tokens=int(u.get("prompt_tokens") or 0), output_tokens=int(u.get("completion_tokens") or 0),
                     cache_read=int(((u.get("prompt_tokens_details") or {}).get("cached_tokens")) or 0), stop_reason=choice.get("finish_reason") or "")


async def _openai_responses(spec: dict, system: str, messages: list[dict], max_tokens: int, on_text: OnText | None, timeout: float) -> LLMResult:
    body: dict[str, Any] = {"model": spec["model"], "input": messages, "max_output_tokens": max_tokens}
    if system:
        body["instructions"] = system
    headers = {"Authorization": f"Bearer {spec.get('api_key') or ''}", "Content-Type": "application/json"}
    async with httpx.AsyncClient(timeout=httpx.Timeout(timeout, connect=15)) as client:
        data = _check(await client.post(_openai_base(spec["base_url"]) + "/responses", json=body, headers=headers))
    texts = []
    for it in data.get("output") or []:
        if it.get("type") == "message":
            texts += [c.get("text") or "" for c in it.get("content") or [] if c.get("type") in ("output_text", "text")]
    text = "".join(texts) or data.get("output_text") or ""
    if on_text and text:
        await on_text(text)
    u = data.get("usage") or {}
    return LLMResult(text=text, input_tokens=int(u.get("input_tokens") or 0), output_tokens=int(u.get("output_tokens") or 0),
                     cache_read=int(((u.get("input_tokens_details") or {}).get("cached_tokens")) or 0), stop_reason=data.get("status") or "")


# ---------------------------------------------------------------- 统一入口

_ZERO_WIDTH_RUN = re.compile("[\u200b\u200c\u200d\u2060\ufeff]{3,}")


async def complete_once(spec: dict, system: str, messages: list[dict], *, max_tokens: int | None = None, effort: str | None = None,
                        on_text: OnText | None = None, json_schema: dict | None = None, timeout: float = 240) -> LLMResult:
    api_type = spec.get("api_type") or "anthropic"
    mt = int(max_tokens or spec.get("max_tokens") or 16000)
    t0 = time.time()
    try:
        if api_type == "anthropic":
            res = await _anthropic(spec, system, messages, mt, effort or spec.get("level"), on_text, json_schema, timeout)
        elif api_type == "openai-completions":
            res = await _openai_chat(spec, system, messages, mt, on_text, timeout)
        elif api_type == "openai-responses":
            res = await _openai_responses(spec, system, messages, mt, on_text, timeout)
        else:
            raise LLMError(f"不支持的 API 类型: {api_type}", retryable=False)
    except httpx.TimeoutException:
        raise LLMError(f"模型接口超时（{int(timeout)} 秒）")
    except httpx.HTTPError as e:
        raise LLMError(f"模型接口网络错误: {e}")
    res.model_ref = spec.get("ref") or f"{spec.get('provider', '')}/{spec.get('model')}"
    res.duration_ms = int((time.time() - t0) * 1000)
    # 有的模型 / 网关偶尔会在正文里夹一长串零宽字符：看不见，但会被存进总结、推到群里。成串（3 个以上）的才清，单个的留着（表情组合要用）
    if res.text:
        res.text = _ZERO_WIDTH_RUN.sub("", res.text)
    return res


async def _guarded(coro, cancel: asyncio.Event | None):
    """让一次模型调用能被 cancel 事件立即打断：网关挂起时，用户点「停止」或整轮超时不必等到 HTTP 超时。"""
    if cancel is None:
        return await coro
    task = asyncio.ensure_future(coro)
    waiter = asyncio.ensure_future(cancel.wait())
    try:
        done, _ = await asyncio.wait({task, waiter}, return_when=asyncio.FIRST_COMPLETED)
        if task in done:
            return task.result()
        task.cancel()
        try:
            await task
        except BaseException:
            pass
        raise asyncio.CancelledError()
    finally:
        waiter.cancel()


async def complete(models: list[dict], system: str, messages: list[dict], *, retries: int = 1, cancel: asyncio.Event | None = None, **kw) -> LLMResult:
    """按顺序尝试 models（主模型 + 备用模型），可重试的错误退避后重试"""
    if not models:
        raise LLMError("没有可用模型，请先在「空间配置 → 模型管理」添加模型", retryable=False)
    last: Exception | None = None
    for spec in models:
        for attempt in range(retries + 1):
            if cancel is not None and cancel.is_set():
                raise asyncio.CancelledError()
            try:
                return await _guarded(complete_once(spec, system, messages, **kw), cancel)
            except LLMError as e:
                last = e
                if not e.retryable or attempt >= retries:
                    break
                delay = min(20, 3 * (2 ** attempt))
                if cancel is None:
                    await asyncio.sleep(delay)
                else:
                    try:
                        await asyncio.wait_for(cancel.wait(), timeout=delay)
                        raise asyncio.CancelledError()
                    except asyncio.TimeoutError:
                        pass
    raise LLMError(str(last) if last else "没有可用模型", retryable=False)


# ---------------------------------------------------------------- JSON 输出

def extract_json(text: str) -> Any:
    """从模型输出里取出 JSON：容忍 Markdown 代码块、前后说明文字"""
    s = (text or "").strip()
    m = re.search(r"```(?:json)?\s*(.*?)```", s, flags=re.S | re.I)
    if m:
        s = m.group(1).strip()
    try:
        return json.loads(s)
    except Exception:
        pass
    for open_, close in (("{", "}"), ("[", "]")):
        i = s.find(open_)
        if i < 0:
            continue
        depth, in_str, esc = 0, False, False
        for j in range(i, len(s)):
            ch = s[j]
            if in_str:
                if esc:
                    esc = False
                elif ch == "\\":
                    esc = True
                elif ch == '"':
                    in_str = False
                continue
            if ch == '"':
                in_str = True
            elif ch == open_:
                depth += 1
            elif ch == close:
                depth -= 1
                if depth == 0:
                    try:
                        return json.loads(s[i:j + 1])
                    except Exception:
                        break
    raise ValueError("模型输出不是合法 JSON")


async def complete_json(models: list[dict], system: str, user: str, *, parse: Callable[[Any], Any] | None = None,
                        json_schema: dict | None = None, usage: Usage | None = None, purpose: str = "",
                        on_model: Callable[[dict], Awaitable[None]] | None = None, **kw) -> Any:
    """
    要求模型输出 JSON 并解析。parse 负责校验/规整（抛异常表示不合格）；
    不合格时把错误原因告诉模型再试一次。
    """
    messages: list[dict] = [{"role": "user", "content": user}]
    last_err: Exception | None = None
    for attempt in range(2):
        res = await complete(models, system, messages, json_schema=json_schema, **kw)
        if usage is not None:
            ev = usage.add(res, purpose)
            if on_model:
                await on_model(ev)
        try:
            data = extract_json(res.text)
            return parse(data) if parse else data
        except Exception as e:
            last_err = e
            messages = [{"role": "user", "content": user}, {"role": "assistant", "content": res.text or "（空）"},
                        {"role": "user", "content": f"上面的输出无法使用：{str(e)[:500]}\n请只输出一个符合要求的 JSON 对象，不要输出任何其他内容，不要使用 Markdown 代码块。"}]
    raise LLMError(f"模型没有按要求输出 JSON：{last_err}", retryable=False)
