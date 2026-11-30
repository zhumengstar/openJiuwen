"""Orchestrator 受信通道客户端（L2 §7.1：增量提交 + SSE 消费）。

只与 Intent Agent Orchestrator 的 AgentApp 会话式入口交互
（``POST {base_url}/query``，SSE）；不直连专业 Agent。

安全约束：
- 受信凭据（Bearer token）仅存在于后端进程内（L2 §9），绝不进入事件、
  日志或浏览器响应；
- ``space_id`` 携带会话工作区绝对路径，是受信开通字段：仅传输用，接收方
  进程内消费；本客户端不把它写入任何用户可见事件；
- 连接失败/超时抛 ``OrchestratorUnavailableError``（可重试，VER-005：
  保留用户输入、不伪造结果）。
"""

from __future__ import annotations

import json
from collections.abc import AsyncIterator
from typing import Any

import httpx


class OrchestratorUnavailableError(RuntimeError):
    """Orchestrator 不可达/超时/流中断：可重试错误，不伪装业务结果。"""


class OrchestratorClient:
    """AgentApp ``/query``（SSE）客户端；每轮提交即建连，无连接池状态。"""

    def __init__(
        self,
        base_url: str,
        *,
        token: str | None = None,
        timeout: httpx.Timeout | None = None,
        transport: httpx.AsyncBaseTransport | None = None,
    ) -> None:
        """``transport`` 仅供测试注入 MockTransport；生产留空。"""
        self._base_url = base_url.rstrip("/")
        self._token = token
        self._timeout = timeout or httpx.Timeout(30.0, read=None)
        self._transport = transport
        # 活跃流注册表（conversation_id → 响应）：取消转发（FEAT-005）用。
        # 同一会话同时仅一条活跃消费（§5.1.1），键不冲突。
        self._active_streams: dict[str, httpx.Response] = {}

    async def cancel_stream(self, conversation_id: str) -> bool:
        """主动断开该会话当前活跃的 ``/query`` SSE 连接（FEAT-005 §8）。

        AgentApp 无独立取消端点（已核验 openjiuwen_runtime）：``/query``
        检测客户端断连即 ``cancel_event.set()``，触发 Orchestrator 取消级联
        （停止派发 + A2A 原生取消在途 Task + 停止运行实例）。取消意图的
        协议载体即"断开连接"本身。返回是否存在活跃流。
        """
        response = self._active_streams.get(conversation_id)
        if response is None:
            return False
        try:
            await response.aclose()
        except httpx.HTTPError:
            pass  # 连接已失效：断开意图已表达，消费侧按取消收尾
        return True

    def _headers(self) -> dict[str, str]:
        headers = {"Accept": "text/event-stream"}
        if self._token:
            headers["Authorization"] = f"Bearer {self._token}"
        return headers

    async def stream_query(
        self,
        *,
        conversation_id: str,
        text: str,
        workspace_root: str,
    ) -> AsyncIterator[dict[str, Any]]:
        """提交本轮增量并逐块产出 SSE 事件（dict）。

        请求体形状（Orchestrator 契约，orchestrator/assembly.py 已核验）：
        ``messages`` 仅本轮增量（不重传历史）；``conversation_id`` 绑定
        Builder Session；``space_id`` 为受信工作区绝对路径。
        """
        payload = {
            "messages": [{"role": "user", "content": text}],
            "conversation_id": conversation_id,
            "space_id": workspace_root,
            "stream": True,
        }
        client_kwargs: dict[str, Any] = {
            "base_url": self._base_url,
            "timeout": self._timeout,
        }
        if self._transport is not None:
            client_kwargs["transport"] = self._transport
        try:
            async with httpx.AsyncClient(**client_kwargs) as client:
                async with client.stream(
                    "POST",
                    "/query",
                    json=payload,
                    headers=self._headers(),
                ) as response:
                    if response.status_code != 200:
                        # 非成功状态按不可用处理：受信通道异常一律可重试呈现。
                        raise OrchestratorUnavailableError("orchestrator query entry rejected the request")
                    self._active_streams[conversation_id] = response
                    try:
                        async for line in response.aiter_lines():
                            if not line.startswith("data:"):
                                continue
                            raw = line[len("data:"):].strip()
                            if not raw:
                                continue
                            try:
                                chunk: dict[str, Any] = json.loads(raw)
                            except ValueError:
                                continue  # 坏帧丢弃，不中断整条流
                            if isinstance(chunk, dict):
                                yield chunk
                    finally:
                        # 消费结束（终态/异常/被取消断开）即注销注册。
                        self._active_streams.pop(conversation_id, None)
        except OrchestratorUnavailableError:
            raise
        except httpx.HTTPError as exc:
            raise OrchestratorUnavailableError("orchestrator is unreachable; the request can be retried") from exc
