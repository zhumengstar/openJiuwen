"""运行控制测试用的最小服务化模板夹具进程（仅测试使用，stdlib 实现）。

与真实服务化模板同一进程入口形状：``python -m <module> --config <yaml>``，
消费 runner 派生的统一夹具 YAML（``listen`` / ``a2a`` / ``agent``），在
A2A 端口上提供：

- ``GET /.well-known/agent-card.json``：AgentCard 探活（``serve_card=false``
  或 ``card_delay_seconds`` 未到时返回 404，用于健康检查超时场景）；
- ``POST /a2a/jsonrpc/``：未知方法返回协议级 ``-32601``；``message/send``
  返回有效结果（``metadata.env_probe`` 声明的变量只回显存在性，不回显值）；
- ``GET /env/<name>``：只报告该环境变量在实例进程内是否存在（白名单隔离探针）；
- ``GET /health``：聚合健康语义探针。

行为旋钮经环境变量 ``FIXTURE_BEHAVIOR``（JSON）传入：``exit_code`` 立即退出
（启动异常场景）、``serve_card``、``card_delay_seconds``。
"""

from __future__ import annotations

import argparse
import json
import logging
import os
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse

import yaml

LOGGER = logging.getLogger(__name__)


def _behavior() -> dict:
    raw = os.environ.get("FIXTURE_BEHAVIOR", "")
    if not raw:
        return {}
    try:
        value = json.loads(raw)
    except json.JSONDecodeError:
        return {}
    return value if isinstance(value, dict) else {}


def main() -> None:
    parser = argparse.ArgumentParser(description="runner test fixture service")
    parser.add_argument("--config", required=True)
    args = parser.parse_args()
    config = yaml.safe_load(Path(args.config).read_text(encoding="utf-8"))
    behavior = _behavior()
    if behavior.get("exit_code"):
        LOGGER.info("fixture exiting immediately with code %s", behavior["exit_code"])
        sys.exit(int(behavior["exit_code"]))

    agent_name = str(config.get("agent", {}).get("name", "fixture-agent"))
    a2a_url = str(config.get("a2a", {}).get("interface_url", ""))
    app_port = int(config.get("listen", {}).get("port", 0))
    a2a_port = int(urlparse(a2a_url).port or app_port)
    serve_card = bool(behavior.get("serve_card", True))
    card_delay = float(behavior.get("card_delay_seconds", 0))
    started = time.monotonic()

    class Handler(BaseHTTPRequestHandler):
        def write_json(self, code: int, payload: dict) -> None:
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    def handle_get(self: BaseHTTPRequestHandler) -> None:
        if self.path == "/.well-known/agent-card.json":
            if not serve_card or time.monotonic() - started < card_delay:
                self.write_json(404, {"error": "card not ready"})
            else:
                self.write_json(200, {"name": agent_name, "url": a2a_url})
        elif self.path == "/health":
            self.write_json(200, {"status": "healthy", "app": agent_name, "agent_loaded": True})
        elif self.path.startswith("/env/"):
            name = self.path[len("/env/"):]
            self.write_json(200, {"name": name, "present": name in os.environ})
        else:
            self.write_json(404, {"error": "not found"})

    def handle_post(self: BaseHTTPRequestHandler) -> None:
        if self.path != "/a2a/jsonrpc/":
            self.write_json(404, {"error": "not found"})
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            body = json.loads(self.rfile.read(length) or b"{}")
        except ValueError:
            body = {}
        request_id = body.get("id")
        method = body.get("method")
        if method != "message/send":
            self.write_json(
                200,
                {
                    "jsonrpc": "2.0",
                    "id": request_id,
                    "error": {"code": -32601, "message": "Method not found"},
                },
            )
            return
        params = body.get("params")
        message = params.get("message") if isinstance(params, dict) else None
        if not isinstance(message, dict):
            self.write_json(
                200,
                {
                    "jsonrpc": "2.0",
                    "id": request_id,
                    "error": {"code": -32602, "message": "Invalid params"},
                },
            )
            return
        text = ""
        for part in message.get("parts", []):
            if isinstance(part, dict) and part.get("kind") == "text":
                text = str(part.get("text", ""))
                break
        metadata = message.get("metadata") if isinstance(message.get("metadata"), dict) else {}
        env_probe = metadata.get("env_probe", []) if isinstance(metadata, dict) else []
        self.write_json(
            200,
            {
                "jsonrpc": "2.0",
                "id": request_id,
                "result": {
                    "id": f"fixture-task-{os.getpid()}",
                    "contextId": message.get("contextId"),
                    "status": {"state": "completed"},
                    "artifacts": [
                        {
                            "artifactId": "result",
                            "parts": [{"kind": "text", "text": f"fixture 已收到：{text[:80]}"}],
                        }
                    ],
                    "metadata": {
                        "instance_token": f"fixture-{os.getpid()}",
                        "env_present": {name: name in os.environ for name in env_probe},
                    },
                },
            },
        )

    setattr(Handler, "do_GET", handle_get)
    setattr(Handler, "do_POST", handle_post)

    # AgentApp 端口与 A2A 端口并列监听（与服务化模板约定一致）。
    servers = [ThreadingHTTPServer(("127.0.0.1", a2a_port), Handler)]
    if app_port and app_port != a2a_port:
        servers.insert(0, ThreadingHTTPServer(("127.0.0.1", app_port), Handler))
    for server in servers[1:]:
        threading.Thread(target=server.serve_forever, daemon=True).start()
    LOGGER.info("fixture service listening on ports %s", [s.server_address[1] for s in servers])
    servers[0].serve_forever()


if __name__ == "__main__":
    main()
