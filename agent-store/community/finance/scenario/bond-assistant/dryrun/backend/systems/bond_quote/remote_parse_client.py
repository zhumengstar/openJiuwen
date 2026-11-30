"""兼容旧模块名：请使用 parse_client。"""

from systems.bond_quote.parse_client import (  # noqa: F401
    parse_batch,
    parse_service_ready,
    parse_upstream_url,
    remote_health,
    remote_parse_batch,
)
