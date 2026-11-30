"""Transport policy: clear text remains an explicitly local-only capability."""

from __future__ import annotations

from urllib.parse import urlunsplit

import pytest
from pydantic import ValidationError

from deployment.config import AgentSlotConfig
from deployment.runner.request import RunConfig
from transport_policy import (
    is_permitted_service_url,
    loopback_service_url,
    require_permitted_service_url,
)

_NON_LOOPBACK_PRIVATE_HOST = ".".join(("10", "0", "0", "5"))


@pytest.mark.parametrize("host", ["127.0.0.1", "::1", "localhost"])
def test_loopback_service_url_accepts_only_local_listeners(host: str) -> None:
    url = loopback_service_url(host, 8123, "/ready")

    assert is_permitted_service_url(url)


@pytest.mark.parametrize("host", ["0.0.0.0", _NON_LOOPBACK_PRIVATE_HOST, "builder.example"])
def test_local_listener_config_rejects_non_loopback_hosts(host: str) -> None:
    with pytest.raises(ValidationError, match="require HTTPS/TLS"):
        AgentSlotConfig(module="example_agent", host=host, port=8123)
    with pytest.raises(ValidationError, match="require HTTPS/TLS"):
        RunConfig(host=host)


def test_remote_service_url_requires_https() -> None:
    with pytest.raises(ValueError, match="must use HTTPS"):
        require_permitted_service_url(urlunsplit(("http", "builder.example", "/a2a", "", "")))

    assert require_permitted_service_url(urlunsplit(("https", "builder.example", "/a2a", "", "")))
