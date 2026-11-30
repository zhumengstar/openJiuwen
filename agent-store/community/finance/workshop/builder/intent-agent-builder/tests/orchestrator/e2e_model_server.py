"""FEAT-005 E2E 确定性模型服务端（tool_calls 脚本驱动真实 Developer 装配链路）。

PR #27 评审修正（Major B）：替代通用 fake model server（只回最终答案文本，
业务技能永不执行），本服务端以标准 OpenAI tools 协议脚本化驱动真实
Developer ReActAgent 走完 configure → assemble 技能链，使候选产物由真实
Developer 业务技能在本轮真实生成（工作区 ``agents/`` 下目录 + Manifest）。

协议形状（实测核验，openjiuwen 0.1.16 ReActAgent）：

- 请求为标准 OpenAI ``/v1/chat/completions``（含 ``tools``）；
- 技能调用经 ``choices[0].message.tool_calls`` 返回（finish_reason=
  ``tool_calls``）；工具结果以 ``role=tool`` 消息回传，``content`` 为
  Python repr（非 JSON，需 ``ast.literal_eval``）；
- 脚本推进按请求中 ``role=tool`` 消息计数：0 → configure_router；
  1 → assemble_artifact（configuration 取 configure 的 SkillResult.output）；
  ≥2 → 最终答案（结果类型 answer，业务调用收口）。

仅服务于测试：确定性脚本，无凭据、无网络；template_root 经环境变量
``E2E_TEMPLATE_ROOT`` 注入（仅服务端进程内使用，不进入对 Orchestrator
可见的任何消息）。
"""

from __future__ import annotations

import ast
import json
import os
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

#: vector_similarity 路由的合法 supplied_config（env 占位形态，
#: 与 tests/intent-agent-developer/test_vector_config.py 的既有合法夹具一致）。
SUPPLIED_CONFIG: dict[str, Any] = {
    "query_rewrite": {
        "model_client": {
            "client_provider": "OpenAI",
            "api_base": "${QUERY_REWRITE_API_BASE}",
            "api_key": "${QUERY_REWRITE_API_KEY}",
            "timeout": 60,
            "verify_ssl": False,
        },
        "model_request": {"model": "${QUERY_REWRITE_MODEL}"},
        "prompt": "{{context}}\n{{query}}",
    },
    "knowledge_service": {
        "headers": {
            "Content-Type": "application/json",
            "Authorization": "${KNOWLEDGE_TOKEN}",
        },
        "retrieval": {
            "endpoint": "https://knowledge.example/retrieve",
            "timeout": 30,
            "routes": [{"name": "semantic", "top_k": 20}],
            "max_candidates": 30,
        },
        "reranker": {
            "enabled": True,
            "endpoint": "https://knowledge.example/rerank",
            "timeout": 30,
            "input_limit": 30,
            "output_limit": 10,
        },
    },
}

#: 标准 Intent 清单（JSONL 单行，确定性）。
STANDARD_INTENTS_JSONL = '{"intent_name": "pay_bill", "intent_description": "Pay a bill"}'

#: 修正标记：第二轮（修正后）装配的标准 Intent 携带该标记——E2E 桥在拉起
#: 候选实例时读取本轮产物内容派生候选判定档位（修正产物 → 判定改善）。
CORRECTED_INTENT_LINE = '{"intent_name": "E2E-CORRECTED", "intent_description": "corrected artifact"}'

#: 评测结果场景（环境变量 E2E_MODEL_SCENARIO）：
#: - ``pass``（缺省）：首轮装配即携带修正标记（候选判定正常，评测达标）；
#: - ``fail-then-pass``：首轮不带标记（评测未达标），修正轮起携带（复评达标）；
#: - ``fail-always``：永不携带（预算耗尽路径）。
SCENARIO_ENV = "E2E_MODEL_SCENARIO"

_build_counter = {"count": 0}


def _intents_for_next_build() -> str:
    """按场景给出下一次构建（configure）的标准 Intent 清单。"""
    _build_counter["count"] += 1
    scenario = os.environ.get(SCENARIO_ENV, "pass")
    corrected = scenario == "pass" or (scenario == "fail-then-pass" and _build_counter["count"] >= 2)
    if corrected:
        return STANDARD_INTENTS_JSONL + "\n" + CORRECTED_INTENT_LINE
    return STANDARD_INTENTS_JSONL


def _configure_args() -> dict[str, Any]:
    return {
        "router_type": "vector_similarity",
        "mode": "gate",
        "standard_intents_jsonl": _intents_for_next_build(),
        "supplied_config": SUPPLIED_CONFIG,
    }


FINAL_ANSWER = "本轮装配完成：产物已生成于受信工作区 agents/ 下新目录。"


def _tool_call_message(call_id: str, name: str, arguments: dict[str, Any]) -> dict:
    return {
        "role": "assistant",
        "content": None,
        "tool_calls": [
            {
                "id": call_id,
                "type": "function",
                "function": {
                    "name": name,
                    "arguments": json.dumps(arguments, ensure_ascii=False),
                },
            }
        ],
    }


def _completion(request: dict[str, Any], message: dict, finish_reason: str) -> dict:
    return {
        "id": "chatcmpl-e2e-model",
        "object": "chat.completion",
        "created": 0,
        "model": request.get("model", "e2e-model"),
        "choices": [{"index": 0, "message": message, "finish_reason": finish_reason}],
        "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2},
    }


class Handler(BaseHTTPRequestHandler):
    server_version = "OrchestratorE2EModel/1.0"

    def log_message(self, format_string: str, *args: object) -> None:
        del format_string, args

    def write_json(self, status: int, payload: dict[str, Any]) -> None:
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def handle_get(self: Handler) -> None:
    if self.path == "/health":
        self.write_json(200, {"status": "healthy"})
        return
    self.write_json(404, {"error": "not_found"})


def handle_post(self: Handler) -> None:
    if self.path != "/v1/chat/completions":
        self.write_json(404, {"error": "not_found"})
        return
    length = int(self.headers.get("Content-Length", "0"))
    request = json.loads(self.rfile.read(length).decode("utf-8"))
    # Data Factory inspection uses the same OpenAI-compatible transport but
    # no tools.  Return the JSON contract required by LlmInspectionClient;
    # Developer requests below remain driven by the tool-call script.
    if not request.get("tools"):
        message = {
            "role": "assistant",
            "content": json.dumps({"passed": True, "reason": ""}),
        }
        self.write_json(200, _completion(request, message, "stop"))
        return
    messages = request.get("messages") or []
    # 同 Session 的后续调用携带历史消息（含上一轮工具消息）：脚本推进只计
    # 最后一个 user 消息之后的 role=tool 消息。
    last_user = max(
        (i for i, m in enumerate(messages) if m.get("role") == "user"),
        default=-1,
    )
    tool_messages = [m for m in messages[last_user + 1:] if m.get("role") == "tool"]
    step = len(tool_messages)
    if step == 0:
        message = _tool_call_message("call-configure", "configure_router", _configure_args())
        self.write_json(200, _completion(request, message, "tool_calls"))
        return
    if step == 1:
        # configure 的 SkillResult（Python repr）→ assemble 的 configuration。
        content = tool_messages[0].get("content")
        parsed = ast.literal_eval(content) if isinstance(content, str) else content
        configuration = (parsed or {}).get("output") or {}
        message = _tool_call_message(
            "call-assemble",
            "assemble_artifact",
            {
                "template_root": os.environ["E2E_TEMPLATE_ROOT"],
                # 工作区相对产物根：Developer 子进程 cwd 即受信工作区。
                "artifact_root": "agents",
                "configuration": configuration,
            },
        )
        self.write_json(200, _completion(request, message, "tool_calls"))
        return
    message = {"role": "assistant", "content": FINAL_ANSWER}
    self.write_json(200, _completion(request, message, "stop"))


setattr(Handler, "do_GET", handle_get)
setattr(Handler, "do_POST", handle_post)


def main() -> None:
    host = os.getenv("E2E_MODEL_HOST", "127.0.0.1")
    port = int(os.environ["E2E_MODEL_PORT"])
    server = ThreadingHTTPServer((host, port), Handler)
    server.serve_forever(poll_interval=0.05)
    server.server_close()


if __name__ == "__main__":
    main()
