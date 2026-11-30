"""Deterministic OpenAI-compatible model server for deployment E2E tests."""

from __future__ import annotations

import json
import os
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any


def _mode() -> str:
    mode_file = Path(os.environ["INTENT_E2E_MODEL_MODE_FILE"])
    return mode_file.read_text(encoding="utf-8").strip() or "normal"


def _assistant_payload(prompt: str) -> dict[str, Any]:
    if "候选冲突发现器" in prompt:
        if "证券账户销户" in prompt and "股票账户销户" in prompt:
            return {
                "candidates": [
                    {
                        "intent_paths": [
                            "证券服务.证券账户.证券账户销户",
                            "证券服务.证券账户.股票账户销户",
                        ],
                        "conflict_type": "synonym_or_duplicate",
                        "evidence": ["两项 Intent 都描述关闭证券交易账户"],
                    }
                ]
            }
        return {"candidates": []}
    if "严格冲突复核器" in prompt:
        return {
            "reviews": [
                {
                    "intent_paths": [
                        "证券服务.证券账户.证券账户销户",
                        "证券服务.证券账户.股票账户销户",
                    ],
                    "status": "conflict",
                    "conflict_type": "synonym_or_duplicate",
                    "evidence": ["名称不同，但描述和处理目标相同"],
                    "reason": "两项 Intent 缺少稳定且可验证的业务边界",
                }
            ]
        }
    return {"operation": "query"}


class Handler(BaseHTTPRequestHandler):
    server_version = "IntentIngestionFakeModel/1.0"

    def log_message(self, format_string: str, *args: object) -> None:
        del format_string, args

    def _json(self, status: int, payload: dict[str, Any]) -> None:
        content = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(content)))
        self.end_headers()
        self.wfile.write(content)

    def do_get(self) -> None:
        if self.path == "/health":
            self._json(200, {"status": "healthy"})
            return
        self._json(404, {"error": "not_found"})

    def do_post(self) -> None:
        if self.path == "/__e2e__/shutdown":
            self._json(200, {"status": "stopping"})
            threading.Thread(target=self.server.shutdown, daemon=True).start()
            return
        if self.path != "/v1/chat/completions":
            self._json(404, {"error": "not_found"})
            return

        mode = _mode()
        if mode == "http_500":
            self._json(
                500,
                {"error": {"message": "model failed; api_key=must-not-leak"}},
            )
            return

        length = int(self.headers.get("Content-Length", "0"))
        request = json.loads(self.rfile.read(length).decode("utf-8"))
        messages = request.get("messages") or []
        prompt = str(messages[-1].get("content", "")) if messages else ""
        content = (
            "this is not JSON" if mode == "invalid_json" else json.dumps(_assistant_payload(prompt), ensure_ascii=False)
        )
        self._json(
            200,
            {
                "id": "chatcmpl-intent-e2e",
                "object": "chat.completion",
                "created": 0,
                "model": request.get("model", "fake-model"),
                "choices": [
                    {
                        "index": 0,
                        "message": {"role": "assistant", "content": content},
                        "finish_reason": "stop",
                    }
                ],
                "usage": {
                    "prompt_tokens": 1,
                    "completion_tokens": 1,
                    "total_tokens": 2,
                },
            },
        )


setattr(Handler, "do_GET", Handler.do_get)
setattr(Handler, "do_POST", Handler.do_post)


def main() -> None:
    host = os.getenv("INTENT_E2E_MODEL_HOST", "127.0.0.1")
    port = int(os.environ["INTENT_E2E_MODEL_PORT"])
    server = ThreadingHTTPServer((host, port), Handler)
    server.serve_forever(poll_interval=0.05)
    server.server_close()


if __name__ == "__main__":
    main()
