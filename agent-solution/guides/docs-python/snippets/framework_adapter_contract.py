from collections.abc import Iterable

from agent_runtime.domain.result import QueryChunk


def to_runtime_chunks(agent_events: Iterable[dict]) -> Iterable[QueryChunk]:
    for event in agent_events:
        kind = event.get("kind", "text")
        yield QueryChunk.of_event(kind, content=event.get("text", ""))
