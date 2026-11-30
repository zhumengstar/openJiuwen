"""HTTP 客户端封装：连接复用、超时、重试与请求上下文透传。

约定：
- 仅对幂等方法（GET/HEAD/PUT/DELETE/OPTIONS）默认重试，POST 需显式传 ``retry=True``；
- 每次请求自动带上当前 project_id / workspace_id / operator / trace_id；
- 非 2xx 与非重试类传输异常统一抛 ObserveError(HTTP_REQUEST_FAILED)。
"""

from __future__ import annotations

import time
from typing import Any, Mapping

import httpx

from .context import try_current
from .errors import ErrorCode, ObserveError
from .log import get_logger

logger = get_logger(__name__)

_RETRY_STATUS = frozenset({429, 500, 502, 503, 504})
_IDEMPOTENT = frozenset({"GET", "HEAD", "PUT", "DELETE", "OPTIONS"})
_CONTEXT_HEADERS = (
    ("X-Project-Id", "project_id"),
    ("X-Workspace-Id", "workspace_id"),
    ("X-Operator", "operator"),
    ("X-Trace-Id", "trace_id"),
)
_BODY_LIMIT = 500


class HttpClient:
    """同步 httpx 客户端，适合同步路由与后台任务复用。"""

    def __init__(
        self,
        base_url: str = "",
        *,
        timeout: float = 30.0,
        retries: int = 2,
        backoff: float = 0.5,
        headers: Mapping[str, str] | None = None,
        transport: httpx.BaseTransport | None = None,
    ) -> None:
        if retries < 0:
            raise ObserveError(
                ErrorCode.INVALID_ARGUMENT, f"retries 不能为负: {retries}"
            )
        if backoff < 0:
            raise ObserveError(
                ErrorCode.INVALID_ARGUMENT, f"backoff 不能为负: {backoff}"
            )
        self.base_url = base_url
        self.retries = retries
        self.backoff = backoff
        self._client = httpx.Client(
            base_url=base_url,
            timeout=timeout,
            headers=dict(headers or {}),
            transport=transport,
        )

    def request(
        self,
        method: str,
        url: str,
        *,
        params: Mapping[str, Any] | None = None,
        json: Any = None,
        data: Any = None,
        headers: Mapping[str, str] | None = None,
        retry: bool | None = None,
    ) -> httpx.Response:
        """发起请求；``retry=None`` 时按方法是否幂等决定。"""

        verb = method.upper()
        attempts = 1
        if retry if retry is not None else verb in _IDEMPOTENT:
            attempts = self.retries + 1
        merged = {**self._context_headers(), **dict(headers or {})}

        for attempt in range(1, attempts + 1):
            try:
                response = self._client.request(
                    verb,
                    url,
                    params=params,
                    json=json,
                    data=data,
                    headers=merged,
                )
            except httpx.TransportError as exc:
                if attempt >= attempts:
                    raise _transport_error(verb, url, exc, attempt) from exc
                self._wait(attempt, verb, url, str(exc))
                continue

            if response.status_code in _RETRY_STATUS and attempt < attempts:
                self._wait(attempt, verb, url, f"HTTP {response.status_code}")
                continue
            if not response.is_success:
                raise _status_error(verb, url, response, attempt)
            return response

        # attempts >= 1 且循环内要么返回、要么抛错，逻辑上不可达
        raise ObserveError(ErrorCode.UNKNOWN, f"HTTP 请求未完成: {verb} {url}")

    def get(self, url: str, **kwargs: Any) -> httpx.Response:
        return self.request("GET", url, **kwargs)

    def post(self, url: str, **kwargs: Any) -> httpx.Response:
        return self.request("POST", url, **kwargs)

    def put(self, url: str, **kwargs: Any) -> httpx.Response:
        return self.request("PUT", url, **kwargs)

    def delete(self, url: str, **kwargs: Any) -> httpx.Response:
        return self.request("DELETE", url, **kwargs)

    def close(self) -> None:
        self._client.close()

    def __enter__(self) -> "HttpClient":
        return self

    def __exit__(self, *args: object) -> None:
        self.close()

    @staticmethod
    def _context_headers() -> dict[str, str]:
        ctx = try_current()
        if ctx is None:
            return {}
        headers: dict[str, str] = {}
        for header, field in _CONTEXT_HEADERS:
            value = getattr(ctx, field, None)
            if value:
                headers[header] = str(value)
        return headers

    def _wait(self, attempt: int, method: str, url: str, reason: str) -> None:
        delay = self.backoff * (2 ** (attempt - 1))
        logger.warning(
            "HTTP 请求重试",
            extra={
                "method": method,
                "url": url,
                "attempt": attempt,
                "reason": reason,
                "delay": delay,
            },
        )
        if delay > 0:
            time.sleep(delay)


def _status_error(
    method: str, url: str, response: httpx.Response, attempts: int
) -> ObserveError:
    return ObserveError(
        ErrorCode.HTTP_REQUEST_FAILED,
        f"HTTP {response.status_code}: {method} {url}",
        detail={
            "url": str(response.request.url),
            "status": response.status_code,
            "attempts": attempts,
            "body": response.text[:_BODY_LIMIT],
        },
    )


def _transport_error(
    method: str, url: str, exc: httpx.TransportError, attempts: int
) -> ObserveError:
    return ObserveError(
        ErrorCode.HTTP_REQUEST_FAILED,
        f"HTTP 连接失败: {method} {url}",
        detail={"url": url, "attempts": attempts, "reason": str(exc)},
    )


__all__ = ["HttpClient"]
