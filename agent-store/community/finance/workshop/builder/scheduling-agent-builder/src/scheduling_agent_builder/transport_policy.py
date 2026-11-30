"""Transport policy for Scheduling Builder local development services."""

from __future__ import annotations

from ipaddress import ip_address
from urllib.parse import urlsplit, urlunsplit


def is_loopback_host(host: str) -> bool:
    """Return whether ``host`` names a local-only listener."""
    normalized = host.strip().strip("[]")
    if normalized.lower() == "localhost":
        return True
    try:
        return ip_address(normalized).is_loopback
    except ValueError:
        return False


def require_loopback_host(host: str) -> str:
    """Reject a clear-text listener that would be reachable off-host."""
    if not is_loopback_host(host):
        raise ValueError("non-loopback hosts require HTTPS/TLS termination")
    return host


def loopback_service_url(host: str, port: int, path: str = "") -> str:
    """Build a local-only HTTP URL after validating the bound host."""
    require_loopback_host(host)
    normalized = host.strip().strip("[]")
    authority = f"[{normalized}]" if ":" in normalized else normalized
    return urlunsplit(("http", f"{authority}:{port}", path, "", ""))


def is_permitted_service_url(value: str) -> bool:
    """Allow HTTPS anywhere and HTTP only for a loopback service."""
    parsed = urlsplit(value)
    if parsed.scheme == "https":
        return True
    return parsed.scheme == "http" and bool(parsed.hostname) and is_loopback_host(parsed.hostname)


def require_permitted_service_url(value: str) -> str:
    """Validate a configured service URL at its trust boundary."""
    if not is_permitted_service_url(value):
        raise ValueError("service URLs must use HTTPS unless the host is loopback")
    return value


def websocket_service_url(value: str, path: str) -> str:
    """Convert a permitted HTTP-family service URL into its WebSocket endpoint."""
    require_permitted_service_url(value)
    parsed = urlsplit(value)
    scheme = "wss" if parsed.scheme == "https" else "ws"
    return urlunsplit((scheme, parsed.netloc, path, "", ""))
