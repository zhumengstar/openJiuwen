"""Direct local HTTP transport for managed Candidate processes."""

from __future__ import annotations

import urllib.request
from urllib.parse import urlsplit


class _RejectRedirects(urllib.request.HTTPRedirectHandler):
    """Prevent a managed Candidate from redirecting requests to another service."""

    @staticmethod
    def redirect_request(req, fp, code, msg, headers, newurl):
        return None


def open_managed_endpoint(request: str | urllib.request.Request, *, timeout: float | None):
    """Connect only to the local managed runtime, without proxies or redirects."""
    url = request.full_url if isinstance(request, urllib.request.Request) else request
    endpoint = urlsplit(url)
    if endpoint.scheme != "http" or endpoint.hostname != "127.0.0.1":
        raise ValueError("candidate.runtime.invalid_endpoint")
    if endpoint.port is None or endpoint.port == 0:
        raise ValueError("candidate.runtime.invalid_endpoint")
    if endpoint.username is not None or endpoint.password is not None:
        raise ValueError("candidate.runtime.invalid_endpoint")
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), _RejectRedirects())
    return opener.open(request, timeout=timeout)
