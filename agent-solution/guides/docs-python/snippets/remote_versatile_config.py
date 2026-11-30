from agent_runtime.adapters.outbound.versatile.config import VersatileConfig


VERSATILE_CONFIG = VersatileConfig(
    url_template="http://127.0.0.1:8091/query/{conversation_id}",
    timeout_s=30,
    forward_header_whitelist=frozenset({"x-request-id"}),
    verify_tls=True,
)
