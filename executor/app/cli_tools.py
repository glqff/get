"""
CLI 工具：把命令行程序包成 AI 可以调用的受控工具。

两类：
- 预置的飞书 CLI（lark-cli）：在执行器里运行，凭据由平台写成它的本地档案。
- 自定义 CLI：在线写的脚本、上传的程序文件，或镜像里已有的程序。用户的代码不可信，
  所以不在执行器里跑，而是交给单独的沙箱容器（app/cli_sandbox.py，compose 的 cli-sandbox 服务）：
  那里没有平台的数据目录和密钥，每个工具用自己的系统用户运行，有进程数 / 内存 / CPU 时间上限。
  部署方可以用 GET_CLI_CUSTOM=off 整体关掉自定义 CLI；GET_CLI_ALLOW 写了程序名时，
  「镜像里已有的程序」只能从这几个里选。

怎么保证「受控」：
- 不经过 shell，按参数数组直接执行；不接标准输入；每个工具有自己的家目录和工作目录，
  子进程的环境变量从零拼起（看不到执行器自己的令牌和密钥）；超时强杀整个进程组；输出截断。
- 每条命令先定风险级别（read / write / high-risk-write），超过这个工具允许的级别就不执行；
  高危写还要调用方带上 confirm（由人确认过）才会放行。
    · 飞书 CLI：级别取自它自己在 --help 里的标注（Risk: …）；原始接口调用 api 按 HTTP 方法判断。
    · 自定义 CLI：按登记的「命令前缀 → 级别」清单判断；清单以外的命令按「其余命令」的设置
      （默认不执行，也可以设成按某个级别执行）。

入参 spec 由后端拼好（含解密后的密钥）：
  {id, space_id, key, name, preset: lark|custom, command, max_risk, config: {...}, secret: {...}}
  自定义 CLI 的 config 里：source = system | upload | script，runner（脚本解释器），script（脚本内容），
  program = {sha256, name, size}（上传的程序文件，存在 data/cli/<空间>/_programs/<sha256>），defaultRisk。
"""
from __future__ import annotations

import asyncio
import hashlib
import json
import logging
import os
import re
import shutil
import signal
import time
from pathlib import Path
from typing import Any

from . import config

log = logging.getLogger("get.cli")

RISKS = ("read", "write", "high-risk-write")
RISK_LABEL = {"read": "只读", "write": "写", "high-risk-write": "高危写", "local": "本地", "group": "命令组"}
MAX_ARGS = 64
MAX_ARG_LEN = 8000
MAX_OUT = 256_000
DEFAULT_TIMEOUT = 60
MAX_TIMEOUT = 300

PRESETS: dict[str, dict[str, Any]] = {
    "lark": {
        "key": "lark",
        "name": "飞书 CLI",
        "command": "lark-cli",
        "description": "飞书官方命令行工具 lark-cli：消息与群、文档、表格、多维表格、日历、任务、知识库等。"
                       "以机器人（应用）身份调用，每条命令自带 只读 / 写 / 高危写 分级。",
        "homepage": "https://github.com/larksuite/cli",
        "examples": [
            {"args": ["im", "+chat-list"], "note": "机器人所在的群"},
            {"args": ["im", "--help"], "note": "消息与群有哪些命令"},
            {"args": ["schema", "im.chats.get"], "note": "某个接口的参数说明"},
            {"args": ["api", "GET", "/open-apis/bot/v3/info"], "note": "机器人信息"},
        ],
    },
}


class Blocked(Exception):
    """命令被策略拦下（不是执行失败）"""

    def __init__(self, message: str, risk: str | None = None):
        super().__init__(message)
        self.risk = risk


class CliError(Exception):
    pass


# ------------------------------------------------------------------ 基础

def custom_enabled() -> bool:
    """部署方可以用 GET_CLI_CUSTOM=off 关掉自定义 CLI（只留预置的飞书 CLI）"""
    return os.getenv("GET_CLI_CUSTOM", "on").strip().lower() not in ("off", "0", "false", "no")


def allow_list() -> set[str] | None:
    """GET_CLI_ALLOW 写了程序名时，「镜像里已有的程序」只能从这几个里选；没写就不限"""
    extra = {x.strip() for x in os.getenv("GET_CLI_ALLOW", "").split(",") if x.strip()}
    return extra or None


def _which(command: str) -> str | None:
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,63}", command or ""):
        return None
    return shutil.which(command)


def _resolve(spec: dict) -> str:
    """预置 CLI 在执行器里的程序路径"""
    preset = PRESETS.get(spec.get("preset") or "")
    if not preset:
        raise CliError("不是预置的 CLI。")
    path = _which(preset["command"])
    if not path:
        raise CliError(f"执行器里没有找到程序「{preset['command']}」。")
    return path


def _home(spec: dict) -> Path:
    safe = lambda v: re.sub(r"[^A-Za-z0-9_.-]", "_", str(v or "x"))[:64]
    home = config.DATA_DIR / "cli" / safe(spec.get("space_id")) / safe(spec.get("id") or spec.get("key"))
    for d in (home, home / "work"):
        d.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(home, 0o700)
    except OSError:
        pass
    return home


_ENV_NAME = re.compile(r"^[A-Z_][A-Z0-9_]{0,63}$")
_ENV_DENY = {"PATH", "HOME", "LD_PRELOAD", "LD_LIBRARY_PATH", "PYTHONPATH", "PYTHONSTARTUP", "NODE_OPTIONS", "BASH_ENV", "ENV", "IFS"}


def _env(spec: dict, home: Path | None) -> dict[str, str]:
    """子进程的环境变量从零拼起：执行器自己的内部令牌、模型密钥不会带进去。
    home 为 None 时是交给沙箱的自定义 CLI：PATH、HOME 由沙箱按工具设定"""
    env = {"LANG": "C.UTF-8", "TZ": os.environ.get("TZ", "Asia/Shanghai")}
    if home is not None:
        env.update({"PATH": os.environ.get("PATH", "/usr/local/bin:/usr/bin:/bin"), "HOME": str(home)})
    for k in ("HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY", "http_proxy", "https_proxy", "no_proxy"):
        if os.environ.get(k):
            env[k] = os.environ[k]
    if (spec.get("preset") or "") == "lark":
        env.update({
            "LARKSUITE_CLI_CONFIG_DIR": str(home / "config"),
            "LARKSUITE_CLI_DATA_DIR": str(home / "data"),
            "LARKSUITE_CLI_NO_UPDATE_NOTIFIER": "1",
        })
    else:
        for src in ((spec.get("config") or {}).get("env"), (spec.get("secret") or {}).get("env")):
            for k, v in (src or {}).items():
                if _ENV_NAME.match(str(k)) and k not in _ENV_DENY and v is not None:
                    env[str(k)] = str(v)
    return env


async def _drain(stream: asyncio.StreamReader, cap: int) -> tuple[bytes, bool]:
    """读到 cap 为止，后面的丢掉（不让一条输出特别多的命令把内存吃光）"""
    buf = bytearray()
    cut = False
    while True:
        chunk = await stream.read(65536)
        if not chunk:
            break
        room = cap - len(buf)
        if room > 0:
            buf += chunk[:room]
        if len(chunk) > room:
            cut = True
    return bytes(buf), cut


async def _exec(argv: list[str], env: dict[str, str], cwd: Path, timeout: float, stdin: bytes | None = None) -> dict:
    proc = await asyncio.create_subprocess_exec(
        *argv, stdin=asyncio.subprocess.PIPE if stdin is not None else asyncio.subprocess.DEVNULL,
        stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE, env=env, cwd=str(cwd), start_new_session=True)
    if stdin is not None and proc.stdin:
        proc.stdin.write(stdin)
        try:
            await proc.stdin.drain()
        except (BrokenPipeError, ConnectionResetError):
            pass
        proc.stdin.close()
    readers = asyncio.gather(_drain(proc.stdout, MAX_OUT), _drain(proc.stderr, MAX_OUT))
    timed_out = False
    try:
        await asyncio.wait_for(proc.wait(), timeout)
    except asyncio.TimeoutError:
        timed_out = True
        try:
            os.killpg(proc.pid, signal.SIGKILL)
        except (ProcessLookupError, PermissionError):
            pass
        await proc.wait()
    try:
        (out, cut1), (err, cut2) = await asyncio.wait_for(readers, 5)
    except asyncio.TimeoutError:
        out, cut1, err, cut2 = b"", False, b"", False
    return {"code": proc.returncode, "out": out.decode("utf-8", "replace"), "err": err.decode("utf-8", "replace"),
            "timed_out": timed_out, "truncated": cut1 or cut2}


def _clean(argv: Any) -> list[str]:
    if isinstance(argv, str):
        raise Blocked("参数要按数组传，每个参数一项，例如 [\"im\", \"+chat-list\", \"--page-size\", \"5\"]。")
    if not isinstance(argv, list):
        raise Blocked("参数必须是字符串数组。")
    if len(argv) > MAX_ARGS:
        raise Blocked(f"参数太多（最多 {MAX_ARGS} 个）。")
    out = []
    for a in argv:
        if not isinstance(a, (str, int, float)) or isinstance(a, bool):
            raise Blocked("参数必须是字符串。")
        a = str(a)
        if "\x00" in a or len(a) > MAX_ARG_LEN:
            raise Blocked("参数里有非法字符或太长。")
        out.append(a)
    return out


def _head(argv: list[str]) -> list[str]:
    """第一个选项（以 - 开头）之前的部分：命令路径 + 位置参数"""
    head = []
    for a in argv:
        if a.startswith("-"):
            break
        head.append(a)
    return head


def _check_level(risk: str, max_risk: str, confirm: bool):
    if risk not in RISKS:
        return
    limit = max_risk if max_risk in RISKS else "read"
    if RISKS.index(risk) > RISKS.index(limit):
        raise Blocked(f"这条命令是「{RISK_LABEL[risk]}」操作，这个 CLI 目前只允许到「{RISK_LABEL[limit]}」。"
                      "确实需要的话，请空间管理员在「数据源 · MCP → CLI 工具」里调高允许级别。", risk)
    if risk == "high-risk-write" and not confirm:
        raise Blocked("这是高危写操作（比如删除、撤回），需要使用者明确确认后，带上 confirm=true 再执行。", risk)


def _brief(text: str, n: int = 400) -> str:
    return re.sub(r"\s+", " ", text or "").strip()[:n]


# ------------------------------------------------------------------ 飞书 CLI

_LARK_BLOCKED = {"config", "auth", "profile", "update", "event", "completion"}
_LARK_LOCAL = {"schema", "skills", "whoami", "doctor", "help"}
_LARK_BAD_FLAGS = {"--profile": "凭据由平台管理", "--yes": "高危写的确认由平台加", "-y": "高危写的确认由平台加",
                   "--file": "不允许读取执行器上的文件", "--output": "不允许写文件到指定路径", "-o": "不允许写文件到指定路径"}
_LARK_METHODS = {"GET", "POST", "PUT", "PATCH", "DELETE"}
_risk_cache: dict[tuple, str | None] = {}
_locks: dict[str, asyncio.Lock] = {}


def _lark_args(argv: list[str]) -> list[str]:
    """去掉 / 拦下不该由调用方决定的选项；身份（--as）由平台统一加"""
    out: list[str] = []
    skip = False
    for i, a in enumerate(argv):
        if skip:
            skip = False
            continue
        name, _, val = a.partition("=")
        if name == "--as":
            who = val if "=" in a else (argv[i + 1] if i + 1 < len(argv) else "")
            if who and who != "bot":
                raise Blocked("这个 CLI 只以机器人（应用）身份运行，不能切换成用户身份。")
            skip = "=" not in a
            continue
        if name in _LARK_BAD_FLAGS:
            raise Blocked(f"不能使用选项 {name}：{_LARK_BAD_FLAGS[name]}。")
        v = val if a.startswith("-") and "=" in a else a
        if v == "-" or v.startswith("@"):
            raise Blocked("参数值不能写成 @文件 或 -（从文件 / 标准输入读取），请直接把内容写在参数里。")
        out.append(a)
    return out


async def _lark_help_risk(cmd: str, head: list[str], env: dict, cwd: Path) -> str | None:
    key = tuple(head)
    if key in _risk_cache:
        return _risk_cache[key]
    r = await _exec([cmd, *head, "--help"], env, cwd, 20)
    m = re.search(r"^Risk:\s*(high-risk-write|write|read)\b", r["out"] + "\n" + r["err"], re.M)
    risk = m.group(1) if m else None
    if len(_risk_cache) > 2000:
        _risk_cache.clear()
    _risk_cache[key] = risk
    return risk


async def _lark_risk(cmd: str, argv: list[str], env: dict, cwd: Path) -> tuple[str, list[str]]:
    head = _head(argv)
    if not head:
        return "local", head
    d = head[0]
    if d in _LARK_BLOCKED:
        raise Blocked(f"「{d}」是 lark-cli 的管理命令（配置、登录、升级、事件订阅），只能由平台执行。")
    if d in _LARK_LOCAL:
        return "local", head
    if d == "api":
        if len(head) < 3:
            raise Blocked("用法：api <GET|POST|PUT|PATCH|DELETE> /open-apis/…")
        method, path = head[1].upper(), head[2]
        if method not in _LARK_METHODS:
            raise Blocked(f"不认识的 HTTP 方法：{head[1]}")
        if not path.startswith("/open-apis/"):
            raise Blocked("api 的路径必须以 /open-apis/ 开头。")
        return ("read" if method == "GET" else "high-risk-write" if method == "DELETE" else "write"), head
    risk = await _lark_help_risk(cmd, head, env, cwd)
    return (risk or "group"), head


async def _lark_ensure(spec: dict, cmd: str, home: Path, env: dict):
    """把应用凭据写成 lark-cli 的本地档案（只在凭据变化时重写），并锁定为机器人身份"""
    cfg, sec = spec.get("config") or {}, spec.get("secret") or {}
    app_id = str(cfg.get("appId") or "").strip()
    secret = str(sec.get("appSecret") or "")
    brand = "lark" if cfg.get("brand") == "lark" else "feishu"
    if not app_id or not secret:
        raise CliError("还没有填写飞书应用的 App ID / App Secret。")
    fp = hashlib.sha256(f"{app_id}\n{secret}\n{brand}\n{cmd}".encode()).hexdigest()
    marker = home / ".profile"
    if marker.exists() and marker.read_text().strip() == fp and (home / "config").exists():
        return
    lock = _locks.setdefault(str(home), asyncio.Lock())
    async with lock:
        if marker.exists() and marker.read_text().strip() == fp and (home / "config").exists():
            return
        for d in ("config", "data"):
            shutil.rmtree(home / d, ignore_errors=True)
            (home / d).mkdir(parents=True, exist_ok=True)
        r = await _exec([cmd, "profile", "add", "--name", "get", "--app-id", app_id, "--app-secret-stdin", "--brand", brand, "--use"],
                        env, home / "work", 40, stdin=(secret + "\n").encode())
        if r["code"] != 0 or '"ok": false' in r["out"]:
            raise CliError("写入飞书应用凭据失败：" + _brief(r["err"] or r["out"]))
        # 默认并且只能用机器人身份（比默认更严）
        for extra in (["config", "default-as", "bot"], ["config", "strict-mode", "bot"]):
            x = await _exec([cmd, *extra], env, home / "work", 20)
            if x["code"] != 0:
                log.warning("lark-cli %s failed: %s", " ".join(extra), _brief(x["err"] or x["out"], 200))
        marker.write_text(fp)
        try:
            os.chmod(marker, 0o600)
        except OSError:
            pass


async def _lark_plan(spec: dict, cmd: str, argv: list[str], confirm: bool, home: Path, env: dict) -> tuple[list[str], str]:
    args = _lark_args(argv)
    cwd = home / "work"
    risk, head = await _lark_risk(cmd, args, env, cwd)
    if risk == "group":
        return [*head, "--help"], "local"            # 命令组本身不执行任何事，只给帮助
    if "--help" in args or "-h" in args:
        return args, "local"
    effective = "read" if "--dry-run" in args and risk in RISKS else risk    # 预览请求，不发出去
    _check_level(effective, spec.get("max_risk") or "read", confirm)
    final = list(args)
    if risk in RISKS or head[:1] == ["whoami"]:
        await _lark_ensure(spec, cmd, home, env)
        final += ["--as", "bot"]
    elif head[:1] == ["doctor"]:
        await _lark_ensure(spec, cmd, home, env)
    if risk == "high-risk-write" and confirm and "--dry-run" not in args:
        final.append("--yes")
    return final, effective


# ------------------------------------------------------------------ 自定义 CLI（在沙箱容器里运行）

SANDBOX_SOCK = os.getenv("GET_CLI_SANDBOX_SOCK", "/cli-sandbox/run/cli.sock")
RUNNERS = ("bash", "sh", "python3", "perl")
SUGGEST = ("curl", "python3", "bash", "perl", "jq", "sqlite3", "git", "wget")


def _custom_plan(spec: dict, argv: list[str], confirm: bool) -> tuple[list[str], str]:
    cfg = spec.get("config") or {}
    base = [str(x) for x in (cfg.get("baseArgs") or [])][:16]
    if argv and argv[0] in ("--help", "-h", "--version", "-V") and len(argv) == 1:
        return [*base, *argv], "local"
    head = _head(argv)
    best: tuple[list[str], str] | None = None
    for r in cfg.get("rules") or []:
        toks = str((r or {}).get("prefix") or "").split()
        if toks and head[:len(toks)] == toks and (best is None or len(toks) > len(best[0])):
            best = (toks, (r.get("risk") if r.get("risk") in RISKS else "read"))
    if not best:
        fallback = cfg.get("defaultRisk")
        if fallback not in RISKS:
            raise Blocked("这条命令不在登记的命令清单里。这个 CLI 只执行清单里列出的命令前缀（清单以外的命令设成了不执行）。")
        best = ([], fallback)
    _check_level(best[1], spec.get("max_risk") or "read", confirm)
    return [*base, *argv], best[1]


def _program(spec: dict) -> dict:
    """自定义 CLI 要执行的程序：镜像里已有的程序 / 上传的程序文件 / 在线写的脚本"""
    if not custom_enabled():
        raise CliError("部署方关闭了自定义 CLI（环境变量 GET_CLI_CUSTOM=off），现在只能用预置的飞书 CLI。")
    cfg = spec.get("config") or {}
    source = cfg.get("source") or "system"
    if source == "script":
        runner = cfg.get("runner") or "bash"
        if runner not in RUNNERS:
            raise CliError(f"不支持的脚本类型：{runner}")
        script = str(cfg.get("script") or "")
        if not script.strip():
            raise CliError("还没有写脚本内容。")
        return {"kind": "script", "runner": runner, "content": script}
    if source == "upload":
        p = cfg.get("program") or {}
        sha = str(p.get("sha256") or "")
        if not re.fullmatch(r"[0-9a-f]{64}", sha):
            raise CliError("还没有上传程序文件。")
        runner = cfg.get("runner") or ""
        if runner and runner not in RUNNERS:
            raise CliError(f"不支持的解释器：{runner}")
        return {"kind": "upload", "sha256": sha, "name": str(p.get("name") or "program"), "runner": runner}
    command = (spec.get("command") or "").strip()
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,63}", command):
        raise CliError("程序名只能是不带路径的文件名。")
    allow = allow_list()
    if allow is not None and command not in allow:
        raise CliError(f"程序「{command}」不在部署方放行的清单里（环境变量 GET_CLI_ALLOW：{'、'.join(sorted(allow))}）。")
    return {"kind": "system", "command": command}


async def _sandbox(method: str, path: str, *, body: dict | None = None, content: bytes | None = None,
                   params: dict | None = None, timeout: float = 30) -> tuple[int, dict]:
    if not os.path.exists(SANDBOX_SOCK):
        raise CliError("CLI 沙箱没有启动。自定义 CLI 在单独的沙箱容器里运行（compose 里的 cli-sandbox 服务），请先启动它。")
    import httpx
    try:
        async with httpx.AsyncClient(transport=httpx.AsyncHTTPTransport(uds=SANDBOX_SOCK), base_url="http://cli-sandbox", timeout=timeout) as c:
            r = await c.request(method, path, json=body, content=content, params=params)
    except httpx.TimeoutException:
        raise CliError("CLI 沙箱没有在规定时间内响应。")
    except httpx.TransportError as e:
        raise CliError(f"连不上 CLI 沙箱（cli-sandbox 服务没在运行？）：{type(e).__name__}")
    try:
        data = r.json()
    except Exception:
        data = {"error": _brief(r.text, 300)}
    return r.status_code, data if isinstance(data, dict) else {"data": data}


def _program_file(spec: dict, sha: str) -> Path:
    safe = lambda v: re.sub(r"[^A-Za-z0-9_.-]", "_", str(v or "x"))[:64]
    return config.DATA_DIR / "cli" / safe(spec.get("space_id")) / "_programs" / sha


async def _sandbox_post(spec: dict, path: str, body: dict, timeout: float) -> dict:
    """调沙箱；沙箱里还没有上传的程序文件时先传过去再重试一次"""
    for attempt in range(2):
        code, data = await _sandbox("POST", path, body=body, timeout=timeout)
        if code == 409 and data.get("need_program") and attempt == 0:
            sha = str(data["need_program"])
            f = _program_file(spec, sha)
            if not f.is_file():
                raise CliError("上传的程序文件找不到了，请在 CLI 设置里重新上传。")
            raw = await asyncio.to_thread(f.read_bytes)
            c2, d2 = await _sandbox("POST", "/program", content=raw, params={"sha256": sha}, timeout=120)
            if c2 != 200:
                raise CliError("把程序文件传给沙箱失败：" + str(d2.get("error") or c2))
            continue
        if code != 200:
            raise CliError(str(data.get("error") or f"CLI 沙箱返回 {code}"))
        return data
    raise CliError("CLI 沙箱没有收下程序文件。")


async def _sandbox_exec(spec: dict, program: dict, argv: list[str], env: dict, timeout: float) -> dict:
    body = {"tool_id": spec.get("id"), "program": program, "argv": argv, "env": env, "timeout": timeout}
    r = await _sandbox_post(spec, "/run", body, timeout + 45)
    if r.get("error") and r.get("code") is None:
        raise CliError(str(r["error"]))
    if r.get("killed") and not r.get("err"):
        r["err"] = "进程被强制结束：可能用了太多内存（超过了沙箱的上限）。"
    return r


# ------------------------------------------------------------------ 对外

def _show(name: str, final: list[str]) -> str:
    return " ".join([name, *[a if re.fullmatch(r"[\w@%+=:,./-]+", a) else json.dumps(a, ensure_ascii=False) for a in final]])[:2000]


async def run(spec: dict, argv: Any, confirm: bool = False) -> dict:
    t0 = time.time()
    out: dict[str, Any] = {"ok": False, "blocked": False, "risk": None, "exit_code": None, "command": "", "stdout": "", "stderr": "",
                           "data": None, "timed_out": False, "truncated": False, "error": None}
    try:
        args = _clean(argv)
        timeout = max(5, min(int((spec.get("config") or {}).get("timeout") or DEFAULT_TIMEOUT), MAX_TIMEOUT))
        if (spec.get("preset") or "") == "lark":
            cmd = _resolve(spec)
            home = _home(spec)
            env = _env(spec, home)
            final, risk = await _lark_plan(spec, cmd, args, bool(confirm), home, env)
            out["risk"] = risk
            out["command"] = _show(os.path.basename(cmd), final)
            r = await _exec([cmd, *final], env, home / "work", timeout)
        else:
            program = _program(spec)
            final, risk = _custom_plan(spec, args, bool(confirm))
            out["risk"] = risk
            out["command"] = _show(spec.get("command") or "cli", final)
            r = await _sandbox_exec(spec, program, final, _env(spec, None), timeout)
        out.update({"exit_code": r.get("code"), "stdout": r.get("out") or "", "stderr": r.get("err") or "",
                    "timed_out": bool(r.get("timed_out")), "truncated": bool(r.get("truncated"))})
        text = out["stdout"].strip()
        if text[:1] in ("{", "[") and not out["truncated"]:
            try:
                out["data"] = json.loads(text)
            except Exception:
                pass
        ok = out["exit_code"] == 0 and not out["timed_out"]
        if isinstance(out["data"], dict) and out["data"].get("ok") is False:
            ok = False
            err = out["data"].get("error")
            out["error"] = _brief((err.get("message") if isinstance(err, dict) else str(err or "")) or "命令返回失败")
        if out["timed_out"]:
            out["error"] = f"执行超过 {timeout} 秒，已终止"
        elif not ok and not out["error"]:
            out["error"] = _brief(out["stderr"] or out["stdout"]) or f"退出码 {out['exit_code']}"
        out["ok"] = ok
    except Blocked as e:
        out.update({"blocked": True, "risk": e.risk or out["risk"], "error": str(e)})
    except CliError as e:
        out["error"] = str(e)
    except Exception as e:
        log.exception("cli run failed")
        out["error"] = f"{type(e).__name__}: {str(e)[:400]}"
    out["duration_ms"] = int((time.time() - t0) * 1000)
    return out


async def help_text(spec: dict, argv: Any) -> dict:
    """某条命令（或整个程序）的帮助，连同它的风险级别"""
    try:
        args = _clean(argv or [])
        head = _head(args)
        if (spec.get("preset") or "") == "lark":
            cmd = _resolve(spec)
            home = _home(spec)
            env = _env(spec, home)
            if head and head[0] in _LARK_BLOCKED:
                raise Blocked(f"「{head[0]}」是 lark-cli 的管理命令，只能由平台执行。")
            r = await _exec([cmd, *head, "--help"], env, home / "work", 20)
            name = os.path.basename(cmd)
        else:
            program = _program(spec)
            base = [str(x) for x in ((spec.get("config") or {}).get("baseArgs") or [])][:16]
            r = await _sandbox_exec(spec, program, [*base, *head, "--help"], _env(spec, None), 20)
            name = spec.get("command") or "cli"
        text = ((r.get("out") or "") or (r.get("err") or "")).strip()
        m = re.search(r"^Risk:\s*(high-risk-write|write|read)\b", text, re.M)
        return {"ok": r.get("code") == 0, "text": text[:60000], "risk": m.group(1) if m else None, "command": " ".join([name, *head, "--help"])}
    except (Blocked, CliError) as e:
        return {"ok": False, "text": "", "risk": None, "error": str(e)}


_version_cache: dict[str, str] = {}


async def _version(command: str) -> str | None:
    path = _which(command)
    if not path:
        return None
    if path not in _version_cache:
        tmp = config.DATA_DIR / "cli" / "_probe"
        tmp.mkdir(parents=True, exist_ok=True)
        r = await _exec([path, "--version"], {"PATH": os.environ.get("PATH", ""), "HOME": str(tmp), "LARKSUITE_CLI_NO_UPDATE_NOTIFIER": "1"}, tmp, 15)
        m = re.search(r"\d+\.\d+(?:\.\d+)?", r["out"] + r["err"])
        _version_cache[path] = m.group(0) if m else _brief(r["out"] or r["err"], 40)
    return _version_cache[path]


async def presets() -> dict:
    items = []
    for p in PRESETS.values():
        v = await _version(p["command"])
        items.append({**p, "installed": v is not None, "version": v})
    allow = allow_list()
    custom: dict[str, Any] = {"enabled": custom_enabled(), "sandbox": False, "arch": None, "runners": {},
                              "allow": sorted(allow) if allow else None, "error": None}
    programs: list[dict] = []
    if custom["enabled"]:
        try:
            code, h = await _sandbox("GET", "/health", timeout=5)
            if code == 200:
                custom.update({"sandbox": True, "arch": h.get("arch"), "runners": h.get("runners") or {}})
                names = sorted(allow) if allow else list(SUGGEST)
                code, found = await _sandbox("POST", "/which", body={"commands": names}, timeout=30)
                for c in names:
                    info = found.get(c) if code == 200 and isinstance(found.get(c), dict) else {}
                    if allow or info.get("installed"):
                        programs.append({"command": c, "installed": bool(info.get("installed")), "version": info.get("version")})
            else:
                custom["error"] = str(h.get("error") or f"CLI 沙箱返回 {code}")
        except CliError as e:
            custom["error"] = str(e)
    return {"presets": items, "custom_allowed": programs, "custom": custom}


async def test(spec: dict) -> dict:
    """连通性检查，只做只读的事：程序在不在、版本、（飞书）凭据能不能换到令牌并读到机器人信息"""
    t0 = time.time()
    out: dict[str, Any] = {"ok": False, "installed": False, "version": None, "identity": None, "detail": None, "error": None}
    try:
        if (spec.get("preset") or "") == "lark":
            cmd = _resolve(spec)
            out["installed"] = True
            out["version"] = await _version(os.path.basename(cmd))
            r = await run({**spec, "max_risk": "read"}, ["api", "GET", "/open-apis/bot/v3/info"])
            # lark-cli 的输出是 {ok, identity, data: {app_name, open_id, …}}；兼容接口原样返回的 {bot: {…}}
            data = r.get("data") if isinstance(r.get("data"), dict) else {}
            inner = data.get("data") if isinstance(data.get("data"), dict) else data
            bot = inner.get("bot") if isinstance(inner.get("bot"), dict) else inner
            if r["ok"] and bot.get("app_name"):
                out.update({"ok": True, "identity": "bot", "detail": {"bot_name": bot.get("app_name"), "open_id": bot.get("open_id")}})
            else:
                out["error"] = r.get("error") or _brief(r.get("stderr") or r.get("stdout") or "") or "没有读到机器人信息"
        else:
            program = _program(spec)
            r = await _sandbox_post(spec, "/check", {"tool_id": spec.get("id"), "program": program}, 60)
            out.update({"ok": bool(r.get("ok")), "installed": bool(r.get("installed")), "version": r.get("version"),
                        "detail": {"sandbox": True, "arch": r.get("arch"), **(r.get("detail") or {})}})
    except (Blocked, CliError) as e:
        out["error"] = str(e)
    except Exception as e:
        log.exception("cli test failed")
        out["error"] = f"{type(e).__name__}: {str(e)[:400]}"
    out["duration_ms"] = int((time.time() - t0) * 1000)
    return out


def _forget_home(spec: dict):
    safe = lambda v: re.sub(r"[^A-Za-z0-9_.-]", "_", str(v or "x"))[:64]
    home = config.DATA_DIR / "cli" / safe(spec.get("space_id")) / safe(spec.get("id") or spec.get("key"))
    if home.is_dir() and (config.DATA_DIR / "cli") in home.parents:
        shutil.rmtree(home, ignore_errors=True)


async def forget(spec: dict):
    """工具被删除时清掉它的家目录（执行器里 lark-cli 的本地档案；沙箱里自定义 CLI 的家目录、程序和残留进程）"""
    await asyncio.to_thread(_forget_home, spec)
    if spec.get("id") and os.path.exists(SANDBOX_SOCK):
        try:
            await _sandbox("POST", "/forget", body={"tool_id": spec.get("id")}, timeout=20)
        except Exception as e:
            log.info("cli sandbox forget skipped: %s", e)
