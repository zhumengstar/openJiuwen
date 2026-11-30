from typing import Any

from agent_runtime.adapters.inbound.rest.channel import RestChannel, SyncOutcome
from agent_runtime.bootstrap.contract_check import require
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk


class ExampleChannel:
    """边界示例；真实业务字段应在此解析，不进入 domain。"""

    name = "example"

    @staticmethod
    def parse_request(
        body: Any,
        *,
        path_params: Any,
        headers: Any = None,
        params: Any = None,
    ) -> Any:
        return {
            "body": body,
            "path_params": path_params,
            "headers": headers or {},
            "params": params or {},
        }

    @staticmethod
    def build_context(parsed: Any) -> ServeRequest:
        body = parsed["body"]
        query = body.get("input", {}).get("query", "")
        return ServeRequest(
            conversation_id=parsed["path_params"]["conversation_id"],
            messages=[{"role": "user", "content": query}],
            stream=bool(body.get("stream", True)),
        )

    @staticmethod
    def format_event(
        result: QueryChunk,
        *,
        agent_id: str,
        conversation_id: str,
        elapsed: float,
    ) -> Any:
        if result.data.get("event_type") == QueryChunk.EVENT_COMPLETED:
            return None
        return {
            "custom_rsp_data": {
                "event": result.data.get("event_type", "chunk"),
                "content": result.data.get("content", ""),
                "agent_id": agent_id,
                "conversation_id": conversation_id,
                "elapsed": elapsed,
            }
        }

    @staticmethod
    def format_error(error: Any, *, stage: str) -> Any:
        return {"success": False, "error": str(error), "stage": stage}

    @staticmethod
    def format_response(outcome: SyncOutcome) -> Any:
        return {
            "success": not outcome.failed,
            "answer": outcome.answer,
            "error": outcome.error_message,
        }

require(ExampleChannel(), RestChannel, param="channel")
