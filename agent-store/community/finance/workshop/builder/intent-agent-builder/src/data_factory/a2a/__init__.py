"""A2A adapter package for Data Factory Agent.

FEAT-009: Replaces A2AOperationAdapter / SUPPORTED_OPERATIONS with
AgentMessageReceiver. A2A HTTP serve is lazily imported from runtime_serve.
"""

from data_factory.a2a.adapter import AgentMessageReceiver

__all__ = [
    "AgentMessageReceiver",
    "a2a_serve_available",
    "build_agent_card",
    "create_a2a_server",
    "serve_a2a",
]


def __getattr__(name: str):
    # Lazy: A2A HTTP serve needs optional a2a-sdk extras.
    if name in {
        "a2a_serve_available",
        "build_agent_card",
        "create_a2a_server",
        "serve_a2a",
    }:
        from data_factory.a2a import runtime_serve as _rs

        return getattr(_rs, name)
    raise AttributeError(f"module {__name__!r} has no attribute {name!r}")
