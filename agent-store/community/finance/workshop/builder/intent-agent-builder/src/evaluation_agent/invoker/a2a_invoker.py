"""A2ASampleInvoker：base ``SampleInvoker`` SPI 的 A2A 异步实现。

通道契约（与场景无关，可复用于其他 Builder 评测）：

- 每样本独立 ``contextId``（``{run_id}::{testset_id}::{sample_id}``）与 ``taskId``——
  防会话污染；sample_id 仅保证测试集内唯一，contextId 必须纳入 testset_id，
  否则同 Run 内复用同一 sample_id 的不同测试集会共享目标 Agent 会话。
  各分量先经 percent-encoding（``urllib.parse.quote(component, safe="")``）
  再以 ``::`` 连接：可逆、确定、无歧义——分量自身含 ``::`` 也不会碰撞；
  常规 ID（字母数字与 ``-_.~``）编码后保持不变，contextId 仍可直接阅读；
  多轮 Context 作为消息内容传入，不依赖目标 Agent 的会话记忆；
- 逐样本以 ``message/send`` 非流式调用（v0.3 兼容路由不允许为新 Task 预指派
  ``taskId``，标识从响应中取）；
- 活动中调用经 ``tasks/cancel`` 尽力停止；``taskId`` 未知时先按 ``contextId``
  经 ``tasks/list`` 定位再取消；
- 执行前以 ``/.well-known/agent-card.json`` 探活，入口未就绪不开始执行。

客户端形状已按 site-packages 源码核验（``openjiuwen==0.1.16``
``openjiuwen/extensions/a2a/a2a_client.py`` 的 ``invoke``/``stream``、
``a2a-sdk==1.0.0`` 的 ``ClientFactory``/``BaseClient``/``JsonRpcTransport``）：
请求构造复用 ``A2ATransformer.to_a2a_request``（``sessionId`` → ``contextId``，
其余键入消息 metadata）；为控制逐样本超时与 Data Part 的完整解析，底层客户端以
``ClientConfig(streaming=False, httpx_client=...)`` 直接装配，与 openjiuwen
``A2AClient`` 的非流式路径等价。
"""

from __future__ import annotations

import json
from contextlib import aclosing
from typing import Any
from urllib.parse import quote, urlparse

import httpx
from finance_builder_base.contracts import ContractModel, sanitize_public_text
from finance_builder_base.evaluation.models import EvaluationCase
from google.protobuf import json_format
from pydantic import Field

from evaluation_agent.contracts import (
    IntentPrediction,
    PayloadContractError,
    parse_prediction,
)

_TERMINAL_STATES = frozenset(
    {"TASK_STATE_COMPLETED", "TASK_STATE_FAILED", "TASK_STATE_CANCELED", "TASK_STATE_REJECTED"}
)
_FAILED_STATES = frozenset({"TASK_STATE_FAILED", "TASK_STATE_REJECTED"})
_TRANSIENT_STATUS_CODES = frozenset({429, 500, 502, 503, 504})
_AGENT_CARD_PATH = "/.well-known/agent-card.json"


class EntryNotReadyError(RuntimeError):
    """转交入口未就绪（探活失败）；携带公共安全的脱敏原因。"""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = sanitize_public_text(reason)


class TransientInvokerError(RuntimeError):
    """限流/网络类瞬时失败（HTTP 429/5xx、网络错误）；可重试一次。"""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = sanitize_public_text(reason)


class TargetBusinessError(RuntimeError):
    """目标 Agent 业务级失败：Task 失败/拒绝，或预测输出违反载荷契约。"""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = sanitize_public_text(reason)


class TechnicalInvokerError(RuntimeError):
    """其它技术性失败（协议错误、客户端超时等）。"""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = sanitize_public_text(reason)


class A2AProtocolNotSupportedError(TechnicalInvokerError):
    """A2A AgentCard 可用但消息方法方言不兼容；允许受控降级。"""


class TargetResponse(ContractModel):
    """一次成功的样本调用结果（标识 + 预测 + 脱敏响应摘要）。"""

    context_id: str = Field(min_length=1)
    task_id: str | None = None
    prediction: IntentPrediction
    response_excerpt: str = ""


def agent_card_url(endpoint_url: str) -> str:
    """由 JSONRPC 入口推导 agent-card 探活地址。"""
    parsed = urlparse(endpoint_url)
    return f"{parsed.scheme}://{parsed.netloc}{_AGENT_CARD_PATH}"


def build_message_content(case_input: Any) -> str:
    """把 Query 与可选多轮 Context 组装为消息文本内容。

    无 Context 时保留原始 Query，避免评测通道私有标记改变待测 Agent 输入；
    有 Context 时以消息内容传入（``[Context]`` 段在前），不依赖目标 Agent
    的会话记忆。
    """
    if isinstance(case_input, dict):
        query = str(case_input.get("query") or "")
        context = case_input.get("context") or ()
    else:
        query, context = str(case_input or ""), ()
    if not context:
        return query
    lines: list[str] = []
    if context:
        lines.append("[Context]")
        for turn in context:
            role = turn.get("role") if isinstance(turn, dict) else getattr(turn, "role", "user")
            content = turn.get("content") if isinstance(turn, dict) else getattr(turn, "content", "")
            lines.append(f"[{role}] {content}")
    lines.append("[Query]")
    lines.append(query)
    return "\n".join(lines)


def _raise_classified(exc: BaseException) -> None:
    """把 a2a-sdk/httpx 异常映射为瞬时/技术失败并抛出；无法分类时返回。"""
    from a2a.client.errors import A2AClientError, A2AClientTimeoutError

    if isinstance(exc, A2AClientTimeoutError):
        raise TechnicalInvokerError("a2a client request timed out") from exc
    cause = exc.__cause__
    if isinstance(exc, A2AClientError) and isinstance(cause, httpx.HTTPStatusError):
        status = cause.response.status_code
        if status in _TRANSIENT_STATUS_CODES:
            raise TransientInvokerError(f"target endpoint returned http {status}") from exc
        raise TechnicalInvokerError(f"target endpoint returned http {status}") from exc
    if isinstance(exc, A2AClientError) and isinstance(cause, httpx.RequestError):
        raise TransientInvokerError("network error while calling target endpoint") from exc
    if isinstance(exc, httpx.TransportError):
        raise TransientInvokerError("network error while calling target endpoint") from exc


def _is_a2a_method_not_found(exc: BaseException) -> bool:
    """只识别 JSON-RPC 明确的方法缺失，不把任意调用失败当作可降级。"""
    rendered = str(exc).casefold()
    return "method not found" in rendered or "code=-32601" in rendered


class A2ASampleInvoker:
    """逐样本 A2A 调用器（base ``SampleInvoker`` SPI 的异步实现）。

    ``invoke(case)`` 对应 SPI 的 ``invoke(case: EvaluationCase)``；A2A 调用
    本质为异步 IO，故为 ``async def``——这是 SPI 在异步通道上的实现形态，
    输入模型（``EvaluationCase``）与"逐样本调用"语义与 SPI 一致。
    """

    def __init__(
        self,
        *,
        endpoint_url: str,
        run_id: str,
        request_timeout_seconds: float = 65.0,
    ) -> None:
        self._endpoint_url = endpoint_url
        self._run_id = run_id
        self._request_timeout = request_timeout_seconds
        self._client: Any | None = None
        self._http: httpx.AsyncClient | None = None

    @property
    def client(self):
        return self._client

    # ------------------------------------------------------------- 探活

    async def probe(self) -> None:
        """经 ``/.well-known/agent-card.json`` 探活并装配客户端；未就绪即失败。"""
        card_url = agent_card_url(self._endpoint_url)
        from a2a.types import a2a_pb2

        try:
            async with httpx.AsyncClient(timeout=10.0) as http:
                response = await http.get(card_url)
                response.raise_for_status()
                card_json = response.json()
        except (httpx.HTTPError, ValueError) as exc:
            raise EntryNotReadyError(f"target endpoint is not ready: {type(exc).__name__}") from exc
        try:
            card = json_format.ParseDict(card_json, a2a_pb2.AgentCard())
        except json_format.ParseError as exc:
            raise EntryNotReadyError("target endpoint agent card is invalid") from exc
        # 强制 message/send 非流式路径（与 openjiuwen A2AClient 非流式行为一致）。
        card.capabilities.streaming = False

        from a2a.client import ClientConfig, ClientFactory

        self._http = httpx.AsyncClient(timeout=httpx.Timeout(self._request_timeout))
        factory = ClientFactory(ClientConfig(streaming=False, httpx_client=self._http))
        self._client = factory.create(card)

    # ---------------------------------------------------------- 逐样本调用

    def context_id_for(self, testset_id: str, sample_id: str) -> str:
        """每样本独立 contextId：``{run_id}::{testset_id}::{sample_id}``。

        sample_id 仅保证测试集内唯一，contextId 必须纳入 testset_id，避免
        同 Run 跨测试集复用 sample_id 时共享目标 Agent 会话。

        编码规则：每个分量先经 ``urllib.parse.quote(component, safe="")``
        percent-encoding 再以 ``::`` 连接——可逆、确定、无歧义；分量自身
        含 ``::`` 时也不会碰撞（如 ``a::b``+``c`` 与 ``a``+``b::c`` 产生
        不同 contextId）。常规 ID（字母数字与 ``-_.~``）编码后保持不变，
        保持 ``{run_id}::{testset_id}::{sample_id}`` 的可读形态。
        """
        return "::".join(quote(component, safe="") for component in (self._run_id, testset_id, sample_id))

    async def invoke(self, case: EvaluationCase, *, context_id: str) -> TargetResponse:
        """以 ``message/send`` 非流式调用目标 Agent 并解析预测载荷。

        ``context_id`` 由调用方（执行引擎）经 ``context_id_for`` 生成并传入，
        保证记录、取消与线上调用使用同一标识。taskId 不预指派（v0.3 兼容路由
        会拒绝），从响应 Task 中取。
        """
        if self._client is None:
            raise TechnicalInvokerError("invoker is not probed yet")
        text = build_message_content(case.input)

        from openjiuwen.extensions.a2a.a2a_transformer import A2ATransformer

        request = A2ATransformer.to_a2a_request({"query": text, "sessionId": context_id})
        try:
            last_event = None
            event_stream = self._client.send_message(request)
            async with aclosing(event_stream):
                async for event in event_stream:
                    last_event = event
        except Exception as exc:  # noqa: BLE001 — 在边界统一分类
            if _is_a2a_method_not_found(exc):
                raise A2AProtocolNotSupportedError(
                    "target endpoint does not support the required a2a message method"
                ) from exc
            _raise_classified(exc)
            raise TechnicalInvokerError(f"a2a invocation failed: {type(exc).__name__}") from exc
        if last_event is None:
            raise TechnicalInvokerError("target endpoint returned no response event")
        return self._parse_event(last_event, context_id=context_id)

    @staticmethod
    def _parse_event(event: Any, *, context_id: str) -> TargetResponse:
        """解析响应事件：Task/Message → taskId、状态、预测 Data Part。"""
        from a2a.types import a2a_pb2

        if event.HasField("task"):
            task = event.task
        elif event.HasField("message"):
            task = None
            message = event.message
        else:
            raise TechnicalInvokerError("response event carries neither task nor message")

        if task is None:
            state_name = "TASK_STATE_COMPLETED"
            task_id = message.task_id or None
            parts = list(message.parts)
        else:
            state_name = a2a_pb2.TaskState.Name(task.status.state)
            task_id = task.id or None
            parts = []
            for artifact in task.artifacts:
                parts.extend(artifact.parts)
        if state_name in _FAILED_STATES:
            raise TargetBusinessError(f"target agent task ended with state {state_name}")
        if state_name == "TASK_STATE_CANCELED":
            raise TechnicalInvokerError("target task was cancelled before completing")

        data_parts = [
            json_format.MessageToDict(part.data)
            for part in parts
            if part.HasField("data") and part.data.HasField("struct_value")
        ]
        if not data_parts:
            raise TargetBusinessError("target agent returned no prediction data part")
        try:
            prediction = parse_prediction(data_parts[0])
        except PayloadContractError as exc:
            raise TargetBusinessError(str(exc)) from exc
        return TargetResponse(
            context_id=context_id,
            task_id=task_id,
            prediction=prediction,
            response_excerpt=sanitize_public_text(str(data_parts[0]))[:200],
        )

    # -------------------------------------------------------------- 取消

    async def cancel_sample(self, *, context_id: str, task_id: str | None = None) -> bool:
        """尽力停止活动中的样本调用：tasks/cancel；taskId 未知时按 contextId 定位。"""
        if self._client is None:
            return False
        from a2a.types import a2a_pb2

        try:
            task_ids = {task_id} if task_id else set()
            if not task_ids:
                response = await self._client.list_tasks(a2a_pb2.ListTasksRequest(context_id=context_id))
                task_ids = {
                    task.id
                    for task in response.tasks
                    if a2a_pb2.TaskState.Name(task.status.state) not in _TERMINAL_STATES
                }
            for found_id in task_ids:
                await self._client.cancel_task(a2a_pb2.CancelTaskRequest(id=found_id))
            return bool(task_ids)
        except Exception:  # noqa: BLE001 — 尽力停止，失败不上抛
            return False

    async def aclose(self) -> None:
        """释放底层 HTTP 客户端。"""
        if self._client is not None:
            try:
                await self._client.close()
            except Exception:  # noqa: BLE001 — 关闭失败不影响 Run 结果
                pass
            self._client = None
        if self._http is not None:
            try:
                await self._http.aclose()
            except Exception:  # noqa: BLE001
                pass
            self._http = None


class AgentAppSampleInvoker:
    """AgentApp ``/query`` 降级通道（仅 A2A 方法方言不兼容时由包装器启用）。"""

    def __init__(
        self,
        *,
        endpoint_url: str,
        run_id: str,
        request_timeout_seconds: float = 65.0,
    ) -> None:
        self._endpoint_url = endpoint_url.rstrip("/")
        self._run_id = run_id
        self._request_timeout = request_timeout_seconds
        self._http: httpx.AsyncClient | None = None

    async def probe(self) -> None:
        try:
            async with httpx.AsyncClient(timeout=10.0) as http:
                response = await http.get(f"{self._endpoint_url}/health")
                response.raise_for_status()
        except httpx.HTTPError as exc:
            raise EntryNotReadyError(f"agent-app fallback endpoint is not ready: {type(exc).__name__}") from exc
        self._http = httpx.AsyncClient(timeout=httpx.Timeout(self._request_timeout))

    def context_id_for(self, testset_id: str, sample_id: str) -> str:
        return "::".join(quote(component, safe="") for component in (self._run_id, testset_id, sample_id))

    async def invoke(self, case: EvaluationCase, *, context_id: str) -> TargetResponse:
        if self._http is None:
            raise TechnicalInvokerError("agent-app fallback invoker is not probed yet")
        case_input = case.input if hasattr(case, "input") else case
        payload = {
            "messages": [{"role": "user", "content": build_message_content(case_input)}],
            "conversation_id": context_id,
            "stream": False,
        }
        try:
            response = await self._http.post(f"{self._endpoint_url}/query", json=payload)
        except httpx.TransportError as exc:
            raise TransientInvokerError("network error while calling agent-app fallback") from exc
        if response.status_code in _TRANSIENT_STATUS_CODES:
            raise TransientInvokerError(f"agent-app fallback returned http {response.status_code}")
        if response.is_error:
            raise TechnicalInvokerError(f"agent-app fallback returned http {response.status_code}")
        try:
            frames = _agent_app_response_frames(response)
        except ValueError as exc:
            raise TargetBusinessError("agent-app fallback returned an invalid response") from exc
        for frame in reversed(frames):
            prediction_payload = _agent_app_prediction_payload(frame)
            if prediction_payload is None:
                continue
            try:
                prediction = parse_prediction(prediction_payload)
            except PayloadContractError as exc:
                raise TargetBusinessError(str(exc)) from exc
            return TargetResponse(
                context_id=context_id,
                prediction=prediction,
                response_excerpt=sanitize_public_text(str(prediction_payload))[:200],
            )
        raise TargetBusinessError("agent-app fallback returned no prediction data")

    @staticmethod
    async def cancel_sample(*, context_id: str, task_id: str | None = None) -> bool:
        del context_id, task_id
        return False

    async def aclose(self) -> None:
        if self._http is not None:
            await self._http.aclose()
            self._http = None


def _agent_app_response_frames(response: httpx.Response) -> list[dict[str, Any]]:
    """解析 AgentApp JSON 或 SSE 响应；仅保留结构化帧。"""
    content_type = response.headers.get("content-type", "").casefold()
    if "text/event-stream" not in content_type:
        payload = response.json()
        return [payload] if isinstance(payload, dict) else []
    frames: list[dict[str, Any]] = []
    for line in response.text.splitlines():
        if not line.startswith("data:"):
            continue
        payload = json.loads(line[5:].strip())
        if isinstance(payload, dict):
            frames.append(payload)
    return frames


def _agent_app_prediction_payload(frame: dict[str, Any]) -> dict[str, Any] | None:
    """仅接受显式 prediction/data 映射，拒绝从自然语言文本猜测标签。"""
    for key in ("prediction", "data"):
        value = frame.get(key)
        if isinstance(value, dict):
            return value
    return None


class A2AWithAgentAppFallbackInvoker:
    """A2A 主通道及受控 AgentApp 降级包装器。"""

    def __init__(
        self,
        *,
        primary: A2ASampleInvoker,
        fallback: AgentAppSampleInvoker | None,
    ) -> None:
        self._primary = primary
        self._fallback = fallback
        self._active: A2ASampleInvoker | AgentAppSampleInvoker = primary

    @property
    def active(self):
        return self._active

    async def probe(self) -> None:
        await self._primary.probe()

    def context_id_for(self, testset_id: str, sample_id: str) -> str:
        return self._active.context_id_for(testset_id, sample_id)

    async def invoke(self, case: EvaluationCase, *, context_id: str) -> TargetResponse:
        try:
            return await self._active.invoke(case, context_id=context_id)
        except A2AProtocolNotSupportedError:
            if self._active is not self._primary or self._fallback is None:
                raise
            await self._primary.aclose()
            await self._fallback.probe()
            self._active = self._fallback
            return await self._active.invoke(case, context_id=context_id)

    async def cancel_sample(self, *, context_id: str, task_id: str | None = None) -> bool:
        return await self._active.cancel_sample(context_id=context_id, task_id=task_id)

    async def aclose(self) -> None:
        await self._primary.aclose()
        if self._fallback is not None:
            await self._fallback.aclose()
