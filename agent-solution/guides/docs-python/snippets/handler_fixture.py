from collections.abc import AsyncIterator

from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk, QueryResponse
from agent_runtime.ports.interrupt import InterruptReason


class FixtureHandler:
    agent_id = "fixture"
    priority = 0

    @staticmethod
    def is_healthy() -> bool:
        return True

    async def query(self, request: ServeRequest) -> QueryResponse:
        return QueryResponse(result="ok", conversation_id=request.conversation_id)

    async def stream_query(self, request: ServeRequest) -> AsyncIterator[QueryChunk]:
        yield QueryChunk.of_event("thought", content="inspect")
        yield QueryChunk.of_final_answer("ok")

    async def start(self) -> None:
        ...

    async def stop(self) -> None:
        ...

    async def clear_session(self, conversation_id: str) -> None:
        ...

    async def on_interrupt(
        self, conversation_id: str, reason: InterruptReason
    ) -> None:
        """可选契约：收到取消通知时释放底层资源。"""
        return None
