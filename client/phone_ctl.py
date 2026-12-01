#!/usr/bin/env python3
import argparse
import base64
import http.client
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
import uuid
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener

LIMIT = 16 * 1024 * 1024


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class Status(RuntimeError):
    def __init__(self, code, detail):
        super().__init__(f"HTTP {code} {detail}")
        self.code = code


class Relay:
    def __init__(self, server, token):
        u = urlsplit(server)
        local = u.hostname in {"localhost", "127.0.0.1", "::1"}
        if (not u.hostname or u.username is not None or u.query or u.fragment
                or u.port == 0 or any(ord(c) < 33 for c in server) or "\\" in server
                or not (u.scheme == "https" or u.scheme == "http" and local)):
            raise ValueError("请输入 HTTPS 基础地址，本机调试可使用回环 HTTP")
        if not token or token.strip() != token or any(not 32 <= ord(c) <= 126 for c in token):
            raise ValueError("token 不是有效的 HTTP 头值")
        self.server, self.token = server.rstrip("/"), token
        handlers = [NoRedirect()]
        if local:
            handlers.append(ProxyHandler({}))
        self.opener = build_opener(*handlers)

    def request(self, path, timeout, body=None, key=None):
        headers = {"X-Auth-Token": self.token, "Accept": "application/json",
                   "User-Agent": "PhoneRelayClient/1.1"}
        payload = None
        if body is not None:
            payload = json.dumps(body, ensure_ascii=False, allow_nan=False).encode()
            headers["Content-Type"] = "application/json"
        if key:
            headers["Idempotency-Key"] = key

        req = Request(self.server + path, data=payload, headers=headers)
        with self.opener.open(req, timeout=timeout) as response:
            expected = response.headers.get("Content-Length")
            if expected is not None:
                expected = int(expected)
                if not 0 <= expected <= LIMIT:
                    raise ValueError("响应长度超限")
            raw = response.read(LIMIT + 1)
            if len(raw) > LIMIT:
                raise ValueError("响应过大")
            if expected is not None and len(raw) != expected:
                raise http.client.IncompleteRead(raw, expected - len(raw))
            value = json.loads(raw.decode("utf-8"))
        if not isinstance(value, dict):
            raise ValueError("中继返回的 JSON 不是对象")
        return value

    def bounded(self, path, seconds, body=None, key=None):
        # 子进程拥有套接字。总期限也覆盖 DNS、慢响应头和持续滴流的数据。
        data = json.dumps([self.server, self.token, path, seconds, body, key]).encode()
        try:
            proc = subprocess.run(
                [sys.executable, __file__, "--relay-http-child"],
                input=data, stdout=subprocess.PIPE, timeout=seconds, check=True,
            )
        except subprocess.TimeoutExpired:
            raise TimeoutError("HTTP 请求超过期限") from None
        except subprocess.CalledProcessError:
            raise RuntimeError("HTTP 子进程异常退出") from None

        kind, code, value = json.loads(proc.stdout)
        if kind == "ok":
            return value
        if kind == "http":
            raise Status(code, value)
        if kind == "io":
            raise ConnectionError(value)
        raise ValueError(value)

    def execute(self, action, params, request_id=None):
        key = request_id if request_id is not None else uuid.uuid4().hex
        if not re.fullmatch(r"[a-zA-Z0-9_-]{1,80}", key):
            raise ValueError("request-id 格式无效")
        try:
            reply = self.bounded("/agent/cmd", 15, {"cmd": {"action": action, "params": params}}, key)
        except (ConnectionError, TimeoutError, ValueError) as e:
            raise RuntimeError(f"提交状态未知，request-id={key}。请先核实手机状态。{e}") from None

        cid = reply.get("id")
        if not isinstance(cid, str) or not cid:
            raise ValueError(f"提交状态未知，缺少命令 ID，request-id={key}")
        path = "/agent/result/" + quote(cid, safe="")
        end = time.monotonic() + 90
        delay = 0.5
        while (left := end - time.monotonic()) > 0:
            try:
                r = self.bounded(path, min(63, left))
            except Status as e:
                if e.code not in {408, 429, 500, 502, 503, 504}:
                    raise
            except (ConnectionError, TimeoutError):
                pass
            else:
                if r.get("pending") is not True:
                    if type(r.get("ok")) is not bool or "data" not in r:
                        raise ValueError("结果格式无效")
                    if not r["ok"]:
                        raise RuntimeError(json.dumps(r["data"], ensure_ascii=False))
                    return r["data"]
                delay = 0.25
            time.sleep(max(0, min(delay, end - time.monotonic())))
            delay = min(4, delay * 2)
        raise TimeoutError(f"命令 {cid} 的回执超时，执行状态未知，request-id={key}")


def _child():
    try:
        server, token, path, seconds, body, key = json.load(sys.stdin.buffer)
        answer = ["ok", 0, Relay(server, token).request(path, seconds, body, key)]
    except HTTPError as e:
        with e:
            try:
                detail = json.loads(e.read(4096)).get("error", "")
            except (ValueError, OSError, AttributeError, http.client.HTTPException):
                detail = ""
        answer = ["http", e.code, detail]
    except (URLError, OSError, http.client.HTTPException, json.JSONDecodeError, UnicodeDecodeError) as e:
        answer = ["io", 0, type(e).__name__]
    except (ValueError, RecursionError) as e:
        answer = ["invalid", 0, str(e)]
    sys.stdout.buffer.write(json.dumps(answer, ensure_ascii=True, separators=(",", ":")).encode())
    return 0


def main():
    parser = argparse.ArgumentParser(description="Muse 安卓执行器客户端")
    parser.add_argument("--server", default=os.getenv("PHONE_RELAY_SERVER"))
    parser.add_argument("--token", default=os.getenv("PHONE_RELAY_TOKEN"),
                        help="共享令牌，建议使用 PHONE_RELAY_TOKEN 环境变量")
    parser.add_argument("--request-id", help="同一次提交使用相同 ID，新版中继保留 5 分钟")
    sub = parser.add_subparsers(dest="command", required=True)
    for command in ("ping", "tree", "size"):
        sub.add_parser(command)
    tap = sub.add_parser("tap")
    for name in ("x", "y"):
        tap.add_argument(name, type=int)
    swipe = sub.add_parser("swipe")
    for name in ("x1", "y1", "x2", "y2"):
        swipe.add_argument(name, type=int)
    swipe.add_argument("ms", type=int, nargs="?", default=300)
    sub.add_parser("input").add_argument("text")
    sub.add_parser("key").add_argument("name", choices=("back", "home", "recents", "notifications"))
    sub.add_parser("open").add_argument("package")
    sub.add_parser("shot").add_argument("out", nargs="?", default="shot.jpg", type=Path)
    batch = sub.add_parser("batch")
    batch.add_argument("file", help="JSON 文件：步骤数组，或 {stepDelayMs, steps}；步骤用与子命令相同的字段")

    args = parser.parse_args()
    if not args.server or not args.token:
        parser.error("请提供 --server 和 --token，或设置对应环境变量")
    action = {
        "tree": "ui_tree", "size": "screen_size", "input": "input_text",
        "open": "open_app", "shot": "screenshot",
    }.get(args.command, args.command)
    fields = {
        "tap": ("x", "y"), "swipe": ("x1", "y1", "x2", "y2"),
        "input": ("text",), "key": ("name",), "open": ("package",),
    }
    if args.command == "batch":
        raw = json.loads(Path(args.file).read_text(encoding="utf-8"))
        delay = 600
        if isinstance(raw, dict):
            delay = raw.get("stepDelayMs", delay)
            raw = raw["steps"]
        steps = []
        for item in raw:
            item = dict(item)
            name = item.pop("command")
            wire = {
                "tree": "ui_tree", "size": "screen_size", "input": "input_text",
                "open": "open_app", "shot": "screenshot",
            }.get(name, name)
            if wire == "swipe" and "ms" in item:
                item["durationMs"] = item.pop("ms")
            steps.append({"action": wire, "params": item})
        action, params = "batch", {"steps": steps, "stepDelayMs": delay}
    else:
        params = {k: getattr(args, k) for k in fields.get(args.command, ())}
        if args.command == "swipe":
            params["durationMs"] = args.ms

    try:
        data = Relay(args.server, args.token).execute(action, params, args.request_id)
        if args.command != "shot":
            print(json.dumps(data, ensure_ascii=False))
            return 0
        if not isinstance(data, dict):
            raise ValueError("截图结果格式无效")
        image = base64.b64decode(data["image_base64"], validate=True)
        width, height = data["width"], data["height"]
        if type(width) is not int or type(height) is not int or min(width, height) <= 0:
            raise ValueError("截图尺寸无效")
        if not image.startswith(b"\xff\xd8") or not image.endswith(b"\xff\xd9"):
            raise ValueError("截图 JPEG 数据不完整")
        name = None
        try:
            with tempfile.NamedTemporaryFile(dir=args.out.parent, delete=False) as f:
                name = f.name
                f.write(image)
            os.replace(name, args.out)
        finally:
            if name is not None:
                Path(name).unlink(missing_ok=True)
        print(f"{args.out} ({width}×{height})")
    except (OSError, ValueError, RuntimeError, KeyError, TypeError, http.client.HTTPException) as e:
        print(f"执行失败：{e}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(_child() if sys.argv[1:] == ["--relay-http-child"] else main())
