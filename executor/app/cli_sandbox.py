"""
CLI 沙箱：运行用户自定义的 CLI（在线写的脚本、上传的程序文件、镜像里已有的程序）。

用户的代码不可信，所以不在执行器里跑，而是放在单独的容器里（compose 的 cli-sandbox 服务，镜像和执行器相同）：
- 这个容器不挂平台的 data 目录，环境变量里没有平台的任何密钥，也不和后端、数据库在同一个网络里；
- 只通过一个 Unix 套接字接收执行器的请求，套接字所在目录只有 root 能进，用户代码连不上；
- 每个工具用自己的系统用户运行（uid = 100000 + 工具 id），家目录 0700，工具之间互相看不到；
  程序文件放在 root 所有、只有这个工具的组能读的目录里，工具自己改不了；
- 每个进程都有资源上限（进程数、内存、CPU 时间、单个文件大小、打开文件数），超时强杀整个进程组，
  结束后把这个工具残留的进程一并清掉；输出截断。
命令能不能执行、风险级别够不够，由执行器（app/cli_tools.py）先判断好；这里只负责隔离地执行。

只用标准库，常驻内存很小。接口：
  GET  /health                     状态、CPU 架构、可用的脚本解释器
  POST /which   {commands}         镜像里有没有这些程序、版本
  POST /program?sha256=…  (原始字节)  存一个上传的程序文件（按内容哈希去重）
  POST /check   {tool_id, program} 装好程序并检查能不能运行
  POST /run     {tool_id, program, argv, env, timeout}
  POST /forget  {tool_id}          结束这个工具的进程，删掉它的家目录和程序
"""
from __future__ import annotations

import hashlib
import http.server
import json
import logging
import os
import platform
import re
import selectors
import shutil
import signal
import socketserver
import stat
import subprocess
import threading
import time
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

ROOT = Path(os.getenv("GET_SANDBOX_ROOT", "/sandbox"))
SOCK = ROOT / "run" / "cli.sock"
UID_BASE = 100000
PROBE_UID = 65534                     # nobody：探测程序版本用
SAFE_PATH = "/usr/local/bin:/usr/bin:/bin"
MAX_OUT = 256_000
MAX_PROGRAM = 32 * 1024 * 1024
MAX_SCRIPT = 256 * 1024
MAX_JSON = 2 * 1024 * 1024
MAX_ARGS, MAX_ARG_LEN = 80, 8000
PARALLEL = max(1, int(os.getenv("GET_CLI_SANDBOX_PARALLEL", "4") or 4))
PROC_MEM_MB = max(64, int(os.getenv("GET_CLI_SANDBOX_PROC_MEM_MB", "2048") or 2048))
LIMITS = ["--nproc=64", f"--as={PROC_MEM_MB * 1024 * 1024}", "--fsize=104857600", "--nofile=256", "--core=0"]
RUNNERS = ("bash", "sh", "python3", "perl")
SCRIPT_FILE = {"bash": "main.sh", "sh": "main.sh", "python3": "main.py", "perl": "main.pl"}
NAME = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
SHA = re.compile(r"^[0-9a-f]{64}$")
ENV_NAME = re.compile(r"^[A-Za-z_][A-Za-z0-9_]{0,63}$")
ENV_DENY = {"PATH", "HOME", "TMPDIR", "USER", "LOGNAME", "LD_PRELOAD", "LD_LIBRARY_PATH", "LD_AUDIT", "BASH_ENV", "ENV", "IFS"}
ELF_ARCH = {0x3E: "x86_64", 0xB7: "aarch64", 0x03: "i386", 0x28: "arm"}

log = logging.getLogger("get.cli-sandbox")
_slots = threading.BoundedSemaphore(PARALLEL)
_active: dict[int, int] = {}
_active_lock = threading.Lock()
_install_locks: dict[int, threading.Lock] = {}
_versions: dict[str, str | None] = {}


class Bad(Exception):
    """请求本身有问题（400）"""


class NeedProgram(Exception):
    """沙箱里还没有这个上传的程序文件，执行器要先把它传过来（409）"""

    def __init__(self, sha: str):
        super().__init__(sha)
        self.sha = sha


# ------------------------------------------------------------------ 用户、目录、程序

def _uid(tool_id) -> int:
    try:
        n = int(str(tool_id))
    except (TypeError, ValueError):
        raise Bad("工具 id 不对")
    if not 0 < n < 900000:
        raise Bad("工具 id 超出范围")
    return UID_BASE + n


def _dirs(uid: int) -> tuple[Path, Path]:
    n = uid - UID_BASE
    return ROOT / "home" / f"t{n}", ROOT / "bin" / f"t{n}"


def _own(path: Path, uid: int, gid: int, mode: int):
    """只用于 root 控制的目录里的条目（工具改不了它们，不会被换成符号链接）"""
    os.chown(path, uid, gid, follow_symlinks=False)
    os.chmod(path, mode)


def _prepare(uid: int) -> tuple[Path, Path]:
    home, bindir = _dirs(uid)
    for d, owner, mode in ((home, uid, 0o700), (bindir, 0, 0o750)):
        try:
            d.mkdir()
        except FileExistsError:
            pass
        st = d.lstat()
        if not stat.S_ISDIR(st.st_mode):
            raise Bad("沙箱目录异常")
        if st.st_uid != owner or st.st_gid != uid or stat.S_IMODE(st.st_mode) != mode:
            _own(d, owner, uid, mode)
    # 家目录里的子目录：家目录归工具所有，里面的东西只新建、不改属主，免得被符号链接骗去改别处
    for sub in ("work", "tmp"):
        p = home / sub
        try:
            os.mkdir(p, 0o700)
            os.chown(p, uid, uid, follow_symlinks=False)
        except FileExistsError:
            pass
    return home, bindir


def _place(bindir: Path, name: str, data: bytes | None, src: Path | None, gid: int, mode: int, digest: str) -> Path:
    """把程序放进工具的程序目录（root 所有、只有这个工具的组能读）；内容没变就不重写"""
    target = bindir / name
    marker = bindir / ".installed"
    want = f"{name}\n{digest}\n{mode:o}"
    try:
        if marker.read_text() == want and target.is_file() and not target.is_symlink():
            return target
    except OSError:
        pass
    for old in bindir.iterdir():
        if old.name not in (name,):
            try:
                old.unlink()
            except IsADirectoryError:
                shutil.rmtree(old, ignore_errors=True)
            except OSError:
                pass
    tmp = bindir / f".tmp-{os.getpid()}-{threading.get_ident()}"
    if data is not None:
        tmp.write_bytes(data)
    else:
        shutil.copyfile(src, tmp)
    _own(tmp, 0, gid, mode)
    os.replace(tmp, target)
    marker.write_text(want)
    os.chmod(marker, 0o600)
    return target


def _runner(name: str) -> str:
    if name not in RUNNERS:
        raise Bad(f"不支持的解释器：{name}")
    path = shutil.which(name, path=SAFE_PATH)
    if not path:
        raise Bad(f"沙箱里没有 {name}")
    return path


def _elf_arch(path: Path) -> str | None:
    try:
        with open(path, "rb") as f:
            head = f.read(20)
    except OSError:
        return None
    if head[:4] != b"\x7fELF" or len(head) < 20:
        return None
    machine = int.from_bytes(head[18:20], "little" if head[5] == 1 else "big")
    return ELF_ARCH.get(machine, f"0x{machine:x}")


def _install(uid: int, program: dict) -> tuple[list[str], dict]:
    """准备好要执行的程序，返回 (argv 前缀, 说明)"""
    kind = (program or {}).get("kind") or ""
    lock = _install_locks.setdefault(uid, threading.Lock())
    with lock:
        home, bindir = _prepare(uid)
        if kind == "system":
            cmd = str(program.get("command") or "")
            if not NAME.match(cmd):
                raise Bad("程序名只能是不带路径的文件名")
            path = shutil.which(cmd, path=SAFE_PATH)
            if not path:
                raise Bad(f"沙箱里没有找到程序「{cmd}」。镜像里没装的程序，可以改用「上传程序文件」或「在线写脚本」。")
            return [path], {"kind": "system", "path": path}
        if kind == "script":
            runner = str(program.get("runner") or "bash")
            rpath = _runner(runner)
            data = str(program.get("content") or "").replace("\r\n", "\n").encode("utf-8")
            if not data.strip():
                raise Bad("脚本是空的")
            if len(data) > MAX_SCRIPT:
                raise Bad("脚本太长（最多 256 KB）")
            target = _place(bindir, SCRIPT_FILE[runner], data, None, uid, 0o640, hashlib.sha256(data).hexdigest())
            return [rpath, str(target)], {"kind": "script", "runner": runner}
        if kind == "upload":
            sha = str(program.get("sha256") or "")
            if not SHA.match(sha):
                raise Bad("程序文件的哈希不对")
            name = str(program.get("name") or "program")
            if not NAME.match(name) or name.startswith(".") or name in SCRIPT_FILE.values():
                name = "program"
            src = ROOT / "programs" / sha
            if not src.is_file():
                raise NeedProgram(sha)
            runner = str(program.get("runner") or "")
            target = _place(bindir, name, None, src, uid, 0o640 if runner else 0o750, sha)
            info = {"kind": "upload", "size": target.stat().st_size, "arch": _elf_arch(target)}
            if runner:
                return [_runner(runner), str(target)], {**info, "runner": runner}
            if info["arch"] is None:
                with open(target, "rb") as f:
                    if f.read(2) != b"#!":
                        raise Bad("上传的文件既不是 Linux 可执行程序，也没有 #! 开头的解释器声明。脚本文件请在设置里选上对应的解释器。")
            elif info["arch"] != platform.machine():
                raise Bad(f"上传的是 {info['arch']} 架构的程序，沙箱运行在 {platform.machine()} 上，不能直接运行。请换成对应架构的版本。")
            return [str(target)], info
        raise Bad("不认识的程序来源")


def _store_program(sha: str, data: bytes) -> dict:
    if not SHA.match(sha or ""):
        raise Bad("哈希不对")
    if hashlib.sha256(data).hexdigest() != sha:
        raise Bad("文件内容和哈希对不上")
    d = ROOT / "programs"
    target = d / sha
    if not target.is_file():
        tmp = d / f".tmp-{sha}-{threading.get_ident()}"
        tmp.write_bytes(data)
        os.chmod(tmp, 0o600)
        os.replace(tmp, target)
    return {"ok": True, "size": len(data)}


# ------------------------------------------------------------------ 执行

def _env(uid: int, home: Path, extra: dict | None) -> dict[str, str]:
    env = {"LANG": "C.UTF-8", "TZ": os.environ.get("TZ", "Asia/Shanghai")}
    for k, v in (extra or {}).items():
        k = str(k)
        if ENV_NAME.match(k) and k not in ENV_DENY and v is not None and "\x00" not in str(v):
            env[k] = str(v)[:8000]
    user = f"t{uid - UID_BASE}"
    env.update({"PATH": SAFE_PATH, "HOME": str(home), "TMPDIR": str(home / "tmp"), "USER": user, "LOGNAME": user,
                "PYTHONDONTWRITEBYTECODE": "1", "PYTHONUNBUFFERED": "1"})
    return env


def _args(argv) -> list[str]:
    if not isinstance(argv, list) or len(argv) > MAX_ARGS:
        raise Bad("参数必须是字符串数组，且不能太多")
    out = []
    for a in argv:
        a = str(a)
        if "\x00" in a or len(a) > MAX_ARG_LEN:
            raise Bad("参数里有非法字符或太长")
        out.append(a)
    return out


def _oom_first(pid: int):
    """内存不够时让系统先杀用户的进程，不杀沙箱服务本身"""
    try:
        with open(f"/proc/{pid}/oom_score_adj", "w") as f:
            f.write("1000")
    except OSError:
        pass


def _killpg(pid: int):
    try:
        os.killpg(pid, signal.SIGKILL)
    except (ProcessLookupError, PermissionError):
        pass


def _kill_uid(uid: int):
    """清掉这个工具残留的所有进程（脱离了进程组的后台进程也算）"""
    for _ in range(3):
        found = False
        for p in Path("/proc").iterdir():
            if not p.name.isdigit():
                continue
            try:
                for line in (p / "status").read_text().splitlines():
                    if line.startswith("Uid:"):
                        if str(uid) in line.split()[1:3]:
                            os.kill(int(p.name), signal.SIGKILL)
                            found = True
                        break
            except (OSError, ValueError):
                continue
        if not found:
            return
        time.sleep(0.05)


def _execute(argv: list[str], env: dict, cwd: Path, uid: int, timeout: float) -> dict:
    t0 = time.monotonic()
    try:
        p = subprocess.Popen(argv, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=env, cwd=str(cwd),
                             user=uid, group=uid, extra_groups=[], umask=0o077, start_new_session=True, close_fds=True)
    except OSError as e:
        return {"code": None, "out": "", "err": "", "timed_out": False, "truncated": False, "error": f"启动失败：{e.strerror or e}"}
    _oom_first(p.pid)
    sel = selectors.DefaultSelector()
    sel.register(p.stdout, selectors.EVENT_READ, "out")
    sel.register(p.stderr, selectors.EVENT_READ, "err")
    bufs = {"out": bytearray(), "err": bytearray()}
    cut = timed_out = False
    deadline = t0 + timeout
    exited_at = None
    try:
        while sel.get_map():
            now = time.monotonic()
            if exited_at is None and p.poll() is not None:
                exited_at = now
            # 主进程退出后，留 1 秒把输出读完；后台进程还占着输出管道也不再等
            end = deadline if exited_at is None else min(deadline, exited_at + 1.0)
            if now >= end:
                timed_out = exited_at is None
                break
            for key, _ in sel.select(min(end - now, 0.5)):
                chunk = os.read(key.fd, 65536)
                if not chunk:
                    sel.unregister(key.fileobj)
                    continue
                b = bufs[key.data]
                room = MAX_OUT - len(b)
                if room > 0:
                    b += chunk[:room]
                if len(chunk) > room:
                    cut = True
        if not timed_out:
            try:
                p.wait(max(0.1, deadline - time.monotonic()))
            except subprocess.TimeoutExpired:
                timed_out = True
    finally:
        _killpg(p.pid)
        try:
            p.wait(5)
        except subprocess.TimeoutExpired:
            pass
        sel.close()
        p.stdout.close()
        p.stderr.close()
    code = p.returncode
    return {"code": code, "out": bufs["out"].decode("utf-8", "replace"), "err": bufs["err"].decode("utf-8", "replace"),
            "timed_out": timed_out, "truncated": cut, "killed": bool(code is not None and code < 0 and not timed_out),
            "duration_ms": int((time.monotonic() - t0) * 1000)}


def run(body: dict) -> dict:
    uid = _uid(body.get("tool_id"))
    prefix, _ = _install(uid, body.get("program") or {})
    args = _args(body.get("argv") or [])
    timeout = max(1.0, min(float(body.get("timeout") or 60), 300.0))
    home, _ = _dirs(uid)
    argv = ["prlimit", *LIMITS, f"--cpu={int(timeout) + 5}", "--", *prefix, *args]
    argv[0] = shutil.which("prlimit", path=SAFE_PATH) or "/usr/bin/prlimit"
    if not _slots.acquire(timeout=30):
        raise Bad(f"沙箱正忙（同时最多运行 {PARALLEL} 条命令），请稍后再试")
    with _active_lock:
        _active[uid] = _active.get(uid, 0) + 1
    try:
        return _execute(argv, _env(uid, home, body.get("env")), home / "work", uid, timeout)
    finally:
        with _active_lock:
            _active[uid] -= 1
            last = _active[uid] <= 0
            if last:
                _active.pop(uid, None)
        if last:
            _kill_uid(uid)
        _slots.release()


def _version_of(path: str, flag: str = "--version") -> str | None:
    key = f"{path} {flag}"
    if key in _versions:
        return _versions[key]
    probe = Path("/tmp/probe")
    probe.mkdir(exist_ok=True)
    os.chmod(probe, 0o1777)
    r = _execute(["prlimit", *LIMITS, "--cpu=10", "--", path, flag], {"PATH": SAFE_PATH, "HOME": str(probe), "LANG": "C.UTF-8"},
                 probe, PROBE_UID, 10)
    text = (r.get("out") or "") + "\n" + (r.get("err") or "")
    m = re.search(r"\d+\.\d+(?:\.\d+)?", text)
    v = m.group(0) if m else (re.sub(r"\s+", " ", text).strip()[:40] or None)
    _versions[key] = v
    return v


def check(body: dict) -> dict:
    uid = _uid(body.get("tool_id"))
    program = body.get("program") or {}
    prefix, info = _install(uid, program)
    out = {"ok": True, "installed": True, "version": None, "detail": info, "arch": platform.machine()}
    if info["kind"] == "system":
        out["version"] = _version_of(prefix[0])
    elif info.get("runner"):
        r = info["runner"]
        out["version"] = f"{r} {_version_of(prefix[0], '-v' if r == 'perl' else '--version') or ''}".strip() if r != "sh" else "sh"
    return out


def which(body: dict) -> dict:
    out = {}
    for c in (body.get("commands") or [])[:40]:
        c = str(c)
        path = shutil.which(c, path=SAFE_PATH) if NAME.match(c) else None
        out[c] = {"installed": bool(path), "version": _version_of(path) if path else None}
    return out


def forget(body: dict) -> dict:
    uid = _uid(body.get("tool_id"))
    _kill_uid(uid)
    for d in _dirs(uid):
        shutil.rmtree(d, ignore_errors=True)
    _install_locks.pop(uid, None)
    return {"ok": True}


def health() -> dict:
    runners = {}
    for r in RUNNERS:
        path = shutil.which(r, path=SAFE_PATH)
        runners[r] = bool(path)
    return {"ok": True, "arch": platform.machine(), "runners": runners, "parallel": PARALLEL, "proc_mem_mb": PROC_MEM_MB}


# ------------------------------------------------------------------ HTTP（Unix 套接字）

class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "get-cli-sandbox"

    def address_string(self):
        return "executor"

    def log_message(self, fmt, *args):
        log.debug(fmt, *args)

    def _send(self, code: int, obj: dict):
        data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _read(self, cap: int) -> bytes:
        n = int(self.headers.get("Content-Length") or 0)
        if n > cap:
            raise Bad("请求太大")
        return self.rfile.read(n) if n > 0 else b""

    def _dispatch(self, fn):
        try:
            self._send(200, fn())
        except NeedProgram as e:
            self._send(409, {"need_program": e.sha})
        except Bad as e:
            self._send(400, {"error": str(e)})
        except Exception as e:
            log.exception("sandbox request failed")
            self._send(500, {"error": f"{type(e).__name__}: {str(e)[:300]}"})

    def do_GET(self):
        path = urlsplit(self.path).path
        if path == "/health":
            self._dispatch(health)
        else:
            self._send(404, {"error": "not found"})

    def do_POST(self):
        u = urlsplit(self.path)
        if u.path == "/program":
            sha = (parse_qs(u.query).get("sha256") or [""])[0]
            self._dispatch(lambda: _store_program(sha, self._read(MAX_PROGRAM)))
            return
        routes = {"/run": run, "/check": check, "/which": which, "/forget": forget}
        fn = routes.get(u.path)
        if not fn:
            self._send(404, {"error": "not found"})
            return

        def go():
            body = json.loads(self._read(MAX_JSON) or b"{}")
            if not isinstance(body, dict):
                raise Bad("请求体必须是 JSON 对象")
            return fn(body)
        self._dispatch(go)


class Server(socketserver.ThreadingMixIn, socketserver.UnixStreamServer):
    daemon_threads = True
    allow_reuse_address = True


def main():
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    if os.geteuid() != 0:
        raise SystemExit("CLI 沙箱要以 root 启动（它要切换成每个工具自己的用户来运行命令）")
    for d, mode in ((ROOT, 0o711), (ROOT / "home", 0o711), (ROOT / "bin", 0o711), (ROOT / "programs", 0o700), (ROOT / "run", 0o700)):
        d.mkdir(parents=True, exist_ok=True)
        _own(d, 0, 0, mode)
    try:
        SOCK.unlink()
    except FileNotFoundError:
        pass
    srv = Server(str(SOCK), Handler)
    os.chmod(SOCK, 0o600)
    signal.signal(signal.SIGTERM, lambda *_: threading.Thread(target=srv.shutdown, daemon=True).start())
    log.info("cli sandbox listening on %s (arch=%s, parallel=%d)", SOCK, platform.machine(), PARALLEL)
    try:
        srv.serve_forever(poll_interval=0.5)
    finally:
        srv.server_close()
        try:
            SOCK.unlink()
        except OSError:
            pass


if __name__ == "__main__":
    main()
