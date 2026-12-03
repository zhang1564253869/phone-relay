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
        parsed_url = urlsplit(server)
        is_loopback = parsed_url.hostname in {"localhost", "127.0.0.1", "::1"}
        if (
            not parsed_url.hostname
            or parsed_url.username is not None
            or parsed_url.query
            or parsed_url.fragment
            or parsed_url.port == 0
            or any(ord(c) < 33 for c in server)
            or "\\" in server
            or not (
                parsed_url.scheme == "https"
                or (parsed_url.scheme == "http" and is_loopback)
            )
        ):
            raise ValueError("请输入 HTTPS 基础地址，本机调试可使用回环 HTTP")
        if not token or token.strip() != token or any(not 32 <= ord(c) <= 126 for c in token):
            raise ValueError("token 不是有效的 HTTP 头值")
        self.server, self.token = server.rstrip("/"), token
        handlers = [NoRedirect()]
        if is_loopback:
            handlers.append(ProxyHandler({}))
        self.opener = build_opener(*handlers)

    def request(self, path, timeout, body=None, key=None):
        headers = {
            "X-Auth-Token": self.token,
            "Accept": "application/json",
            "User-Agent": "PhoneRelayClient/1.1",
        }
        payload = None
        if body is not None:
            payload = json.dumps(body, ensure_ascii=False, allow_nan=False).encode()
            headers["Content-Type"] = "application/json"
        if key:
            headers["Idempotency-Key"] = key

        request = Request(self.server + path, data=payload, headers=headers)
        with self.opener.open(request, timeout=timeout) as response:
            expected_length = response.headers.get("Content-Length")
            if expected_length is not None:
                expected_length = int(expected_length)
                if not 0 <= expected_length <= LIMIT:
                    raise ValueError("响应长度超限")
            raw_body = response.read(LIMIT + 1)
            if len(raw_body) > LIMIT:
                raise ValueError("响应过大")
            if expected_length is not None and len(raw_body) != expected_length:
                raise http.client.IncompleteRead(raw_body, expected_length - len(raw_body))
            value = json.loads(raw_body.decode("utf-8"))
        if not isinstance(value, dict):
            raise ValueError("中继返回的 JSON 不是对象")
        return value

    def bounded(self, path, seconds, body=None, key=None):
        # 子进程拥有套接字。总期限也覆盖 DNS、慢响应头和持续滴流的数据。
        child_input = json.dumps([self.server, self.token, path, seconds, body, key]).encode()
        try:
            process = subprocess.run(
                [sys.executable, __file__, "--relay-http-child"],
                input=child_input,
                stdout=subprocess.PIPE,
                timeout=seconds,
                check=True,
            )
        except subprocess.TimeoutExpired:
            raise TimeoutError("HTTP 请求超过期限") from None
        except subprocess.CalledProcessError:
            raise RuntimeError("HTTP 子进程异常退出") from None

        kind, code, value = json.loads(process.stdout)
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
            submission = self.bounded(
                "/agent/cmd",
                15,
                {"cmd": {"action": action, "params": params}},
                key,
            )
        except (ConnectionError, TimeoutError, ValueError) as error:
            raise RuntimeError(
                f"提交状态未知，request-id={key}。请先核实手机状态。{error}"
            ) from None

        command_id = submission.get("id")
        if not isinstance(command_id, str) or not command_id:
            raise ValueError(f"提交状态未知，缺少命令 ID，request-id={key}")
        result_path = "/agent/result/" + quote(command_id, safe="")
        deadline = time.monotonic() + 90
        delay = 0.5
        while (remaining := deadline - time.monotonic()) > 0:
            try:
                result = self.bounded(result_path, min(63, remaining))
            except Status as error:
                if error.code not in {408, 429, 500, 502, 503, 504}:
                    raise
            except (ConnectionError, TimeoutError):
                pass
            else:
                if result.get("pending") is not True:
                    if type(result.get("ok")) is not bool or "data" not in result:
                        raise ValueError("结果格式无效")
                    if not result["ok"]:
                        raise RuntimeError(json.dumps(result["data"], ensure_ascii=False))
                    return result["data"]
                delay = 0.25
            time.sleep(max(0, min(delay, deadline - time.monotonic())))
            delay = min(4, delay * 2)
        raise TimeoutError(f"命令 {command_id} 的回执超时，执行状态未知，request-id={key}")


def _child():
    try:
        server, token, path, seconds, body, key = json.load(sys.stdin.buffer)
        answer = ["ok", 0, Relay(server, token).request(path, seconds, body, key)]
    except HTTPError as error:
        with error:
            try:
                detail = json.loads(error.read(4096)).get("error", "")
            except (ValueError, OSError, AttributeError, http.client.HTTPException):
                detail = ""
        answer = ["http", error.code, detail]
    except (
        URLError,
        OSError,
        http.client.HTTPException,
        json.JSONDecodeError,
        UnicodeDecodeError,
    ) as error:
        answer = ["io", 0, type(error).__name__]
    except (ValueError, RecursionError) as error:
        answer = ["invalid", 0, str(error)]
    sys.stdout.buffer.write(
        json.dumps(answer, ensure_ascii=True, separators=(",", ":")).encode()
    )
    return 0


def main():
    parser = argparse.ArgumentParser(description="Muse 安卓执行器客户端")
    parser.add_argument("--server", default=os.getenv("PHONE_RELAY_SERVER"))
    parser.add_argument(
        "--token",
        default=os.getenv("PHONE_RELAY_TOKEN"),
        help="共享令牌，建议使用 PHONE_RELAY_TOKEN 环境变量",
    )
    parser.add_argument("--request-id", help="同一次提交使用相同 ID，新版中继保留 5 分钟")

    parameter_fields = {
        "tap": ("x", "y"),
        "swipe": ("x1", "y1", "x2", "y2"),
        "input": ("text",),
        "key": ("name",),
        "open": ("package",),
    }
    subparsers = parser.add_subparsers(dest="command", required=True)
    for command in ("ping", "tree", "size"):
        subparsers.add_parser(command)
    tap_parser = subparsers.add_parser("tap")
    for field in parameter_fields["tap"]:
        tap_parser.add_argument(field, type=int)
    swipe_parser = subparsers.add_parser("swipe")
    for field in parameter_fields["swipe"]:
        swipe_parser.add_argument(field, type=int)
    swipe_parser.add_argument("ms", type=int, nargs="?", default=300)
    subparsers.add_parser("input").add_argument("text")
    subparsers.add_parser("key").add_argument(
        "name", choices=("back", "home", "recents", "notifications")
    )
    subparsers.add_parser("open").add_argument("package")
    subparsers.add_parser("shot").add_argument("out", nargs="?", default="shot.jpg", type=Path)
    batch_parser = subparsers.add_parser("batch")
    batch_parser.add_argument(
        "file",
        help="JSON 文件：步骤数组，或 {stepDelayMs, steps}；步骤用与子命令相同的字段",
    )

    args = parser.parse_args()
    if not args.server or not args.token:
        parser.error("请提供 --server 和 --token，或设置对应环境变量")

    command_actions = {
        "tree": "ui_tree",
        "size": "screen_size",
        "input": "input_text",
        "open": "open_app",
        "shot": "screenshot",
    }
    action = command_actions.get(args.command, args.command)
    if args.command == "batch":
        batch_data = json.loads(Path(args.file).read_text(encoding="utf-8"))
        step_delay_ms = 600
        if isinstance(batch_data, dict):
            step_delay_ms = batch_data.get("stepDelayMs", step_delay_ms)
            batch_data = batch_data["steps"]
        steps = []
        for item in batch_data:
            step_params = dict(item)
            step_command = step_params.pop("command")
            step_action = command_actions.get(step_command, step_command)
            if step_action == "swipe" and "ms" in step_params:
                step_params["durationMs"] = step_params.pop("ms")
            steps.append({"action": step_action, "params": step_params})
        action, params = "batch", {"steps": steps, "stepDelayMs": step_delay_ms}
    else:
        params = {
            field: getattr(args, field)
            for field in parameter_fields.get(args.command, ())
        }
        if args.command == "swipe":
            params["durationMs"] = args.ms

    try:
        data = Relay(args.server, args.token).execute(action, params, args.request_id)
        if args.command != "shot":
            print(json.dumps(data, ensure_ascii=False))
            return 0
        if not isinstance(data, dict):
            raise ValueError("截图结果格式无效")
        image_bytes = base64.b64decode(data["image_base64"], validate=True)
        width, height = data["width"], data["height"]
        if type(width) is not int or type(height) is not int or min(width, height) <= 0:
            raise ValueError("截图尺寸无效")
        if not image_bytes.startswith(b"\xff\xd8") or not image_bytes.endswith(b"\xff\xd9"):
            raise ValueError("截图 JPEG 数据不完整")
        temp_name = None
        try:
            with tempfile.NamedTemporaryFile(dir=args.out.parent, delete=False) as temp_file:
                temp_name = temp_file.name
                temp_file.write(image_bytes)
            os.replace(temp_name, args.out)
        finally:
            if temp_name is not None:
                Path(temp_name).unlink(missing_ok=True)
        print(f"{args.out} ({width}×{height})")
    except (OSError, ValueError, RuntimeError, KeyError, TypeError, http.client.HTTPException) as error:
        print(f"执行失败：{error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(_child() if sys.argv[1:] == ["--relay-http-child"] else main())