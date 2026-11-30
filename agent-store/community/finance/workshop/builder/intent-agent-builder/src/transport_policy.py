"""Transport policy shared by Builder-managed local service endpoints."""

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
    """Reject clear-text listeners that would be reachable off the host."""
    if not is_loopback_host(host):
        raise ValueError("non-loopback hosts require HTTPS/TLS termination")
    return host


def loopback_service_url(host: str, port: int, path: str = "") -> str:
    """Build a clear-text URL only after proving its listener is local-only."""
    require_loopback_host(host)
    normalized = host.strip().strip("[]")
    authority = f"[{normalized}]" if ":" in normalized else normalized
    return urlunsplit(("http", f"{authority}:{port}", path, "", ""))


def has_web_scheme(value: str) -> bool:
    """Return whether a value is an HTTP-family URL rather than a file path."""
    return urlsplit(value).scheme in {"http", "https"}


def is_permitted_service_url(value: str) -> bool:
    """Accept HTTPS anywhere, and clear-text only for an explicit loopback host."""
    parsed = urlsplit(value)
    if parsed.scheme == "https":
        return True
    return parsed.scheme == "http" and bool(parsed.hostname) and is_loopback_host(parsed.hostname)


def require_permitted_service_url(value: str) -> str:
    """Validate a service URL at a configuration or handover boundary."""
    if not is_permitted_service_url(value):
        raise ValueError("service URLs must use HTTPS unless the host is loopback")
    return value
