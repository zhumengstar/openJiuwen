# coding: utf-8

"""A2A 入口的请求体整体大小预检（FEAT-036 协议层校验，HTTP 413）。

权威 Func-036（A2A Part 文件与数据传输功能详设）§2.2 步骤 1：读取请求体前先按
`Content-Length` 预检，缺失或大于 `max-message-bytes` 直接返回 HTTP 413，先于 JSON 解析；
同节异常响应表写明 413 **无 JSON-RPC 信封**；§4.2 限定预检由 `/a2a` 入口执行、不做全局过滤。

判定式照上游 Java 核心 `A2aJsonRpcController.handleJsonRpc`：上限不小于 0，且长度未知
（Servlet `getContentLengthLong` 返回 -1）或大于上限，即回 413 空体。于是：
- 头缺失（chunked 请求）、取值不是整数，都按长度未知处理；
- 上限取负值即关闭预检（权威 §6.1 的应急开关写作 `-1`）。

## 为什么是根应用上的纯 ASGI 中间件

Python 侧在协议库之前读报文的不止一处：准入中间件先于路由读整份请求体并 `json.loads`
（准入判定要读 `method`），Part 守卫再 `request.json()` 一次。预检若放进守卫，就晚于准入
那次读取，「先于 JSON 解析拒绝」落空。故挂在根应用的中间件链上、排在准入之外，
只读 `scope` 里的请求头，**不调用 `receive`**。

路径谓词与准入中间件同一口径：`POST` 且路径去掉尾斜杠后等于挂载前缀。承载 JSON-RPC 的
两条路径（带、不带尾斜杠）都覆盖，卡片发现与推送回调入口不受影响。

托管模式（Feat-Func-037b §4.4.2）下，承载 JSON-RPC 的路径除挂载点外还有实例路径
`/a2a/agents/{名}`：预检件构造时可传一个 `path_matches` 谓词，把「等于挂载点」扩为
「等于 `/a2a`、`/a2a/` 或匹配 `/a2a/agents/{名}`」。不传则保持单实例行为逐字不变。
"""

from __future__ import annotations

from typing import Callable, Optional

from starlette.requests import HTTPConnection
from starlette.responses import Response
from starlette.types import ASGIApp, Receive, Scope, Send

from agent_runtime.adapters.inbound.asgi_paths import route_path
from agent_runtime.domain.part_limits import MAX_REQUEST_BODY_BYTES

#: Servlet `getContentLengthLong` 对「长度未知」的返回值，判定式照它取。
_UNKNOWN_LENGTH = -1


class MessageSizePrecheck:
    """`/a2a` JSON-RPC 入口的 `Content-Length` 预检中间件。"""

    def __init__(
        self,
        app: ASGIApp,
        *,
        mount_path: str,
        max_message_bytes: int = MAX_REQUEST_BODY_BYTES,
        path_matches: Optional[Callable[[str], bool]] = None,
    ) -> None:
        self._app = app
        self._mount = mount_path.rstrip("/")
        self._limit = max_message_bytes
        self._path_matches = path_matches

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope.get("type") == "http" and self._rejects(HTTPConnection(scope)):
            await Response(status_code=413)(scope, receive, send)
            return
        await self._app(scope, receive, send)

    def _rejects(self, connection: HTTPConnection) -> bool:
        if connection.scope.get("method") != "POST":
            return False
        # **读 ASGI 作用域的 `path`，不读 `url.path`**（C29）：路由按作用域的解码后路径匹配，
        # 而 `url.path` 是重新拼装再解析的结果——`/a2a/agents/%3Fa` 解码出的 `?` 会把它截成
        # `/a2a/agents/`，预检据此放行，超限或无长度的正文随后被完整读取并解析。
        # 部署前缀先去掉（`route_path`）：路由按去前缀的路径匹配，按含前缀的比，带前缀部署下
        # 预检永远比不上、大小上限整段失效。
        path = route_path(connection.scope) or connection.url.path
        if self._path_matches is not None:
            if not self._path_matches(path):
                return False
        elif path.rstrip("/") != self._mount:
            return False
        length = _declared_length(connection.headers.get("content-length"))
        return self._limit >= 0 and (length < 0 or length > self._limit)


def _declared_length(value: Optional[str]) -> int:
    if value is None:
        return _UNKNOWN_LENGTH
    try:
        return int(value)
    except ValueError:
        return _UNKNOWN_LENGTH
