from collections.abc import AsyncIterator

from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk, QueryResponse


class FixtureHandler:
    """用于协议和装配验收的确定性 AgentHandler 替身。"""

    agent_id = "deepseek-validation-agent"
    priority = 0

    @staticmethod
    def is_healthy() -> bool:
        return True

    async def query(self, request: ServeRequest) -> QueryResponse:
        return QueryResponse(result="fixture answer", conversation_id=request.conversation_id)

    async def stream_query(self, request: ServeRequest) -> AsyncIterator[QueryChunk]:
        yield QueryChunk.of_event("thought", content="inspect")
        yield QueryChunk.of_event("tool_start", content="fixture")
        yield QueryChunk.of_final_answer("fixture answer")

    async def start(self) -> None:
        return None

    async def stop(self) -> None:
        return None

    async def clear_session(self, conversation_id: str) -> None:
        return None
