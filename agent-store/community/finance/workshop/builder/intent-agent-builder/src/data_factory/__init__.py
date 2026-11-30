"""Data Factory Agent business package (L1 §5.1, L2 §3.1).

FEAT-009: Replaces RPC operation exports with Agent Message interface.
- DataFactoryAgent: business instance with handle_agent_message(), on_session_cleanup(), on_cancel()
- AgentMessageReceiver: validates and forwards Agent Messages
- create_agent: factory for process entry
"""

__version__ = "0.1.1"

from data_factory.a2a import AgentMessageReceiver
from data_factory.agent import DataFactoryAgent, create_agent

__all__ = [
    "DataFactoryAgent",
    "AgentMessageReceiver",
    "create_agent",
    "__version__",
]
