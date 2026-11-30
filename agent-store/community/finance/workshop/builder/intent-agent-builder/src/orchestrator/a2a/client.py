"""A2A 客户端封装（FEAT-003 / T001，VER-001/005 前段）。

语义（L1 §3.4 + 本 Feature 规格）：

- 对四个专业 Agent 的 A2A 点对点调用：静态服务地址来自部署配置
  （``config.downstream_agents``，不做动态服务发现）；
- 每次调用携带明确工作目标（``query``）、材料的工作区相对引用
  （``metadata.material_refs``）、会话关联（``contextId`` = Builder Session）
  与独立 ``taskId``——新调用不预指派 taskId（v0.3 兼容路由拒绝为新 Task
  预指派），由服务端为新 Task 生成独立标识；续答（反问答轮）经
  ``message.task_id`` 回到原 Task；
- 返回结构化结果引用（File/Data Part/相对路径/URL，见 ``artifacts.py``），
  不解析自然语言回复；
- 五态如实映射：工作中/等待输入/完成/失败/取消；技术失败不伪装为业务成功；
- 材料不完整（目标为空、引用非法）在派发前明确拒绝；下游未就绪（未部署/
  探活失败/网络不可达）是明确错误，不视为成功结果。

信任边界（FEAT-001 决策 2 复用）：调用方认证使用部署级共享 provisioning
token（``trusted_channel.token_env`` 声明的环境变量，Bearer 头）+ 静态地址
的 loopback 强制（配置校验期）。token 值绝不进入日志与公共消息。

客户端形状已按 site-packages 源码核验（``openjiuwen==0.1.16``
``extensions/a2a/a2a_client.py``/``a2a_transformer.py``、``a2a-sdk==1.0.0``
``ClientFactory``/``BaseClient``/``DefaultRequestHandler``）：

- ``A2ATransformer.to_a2a_request``：``sessionId``→``contextId``，``query``→
  text Part，其余非 None 键入消息 metadata；续答需在请求上显式设置
  ``message.task_id``（transformer 不映射该键）；
- ``message.task_id`` 指向 INPUT_REQUIRED 的存量 Task 时服务端接受续答
  （TERMINAL 集合不含 INPUT_REQUIRED），指向不存在 Task 时报 TaskNotFound；
- 在途下游 Task 取消经 ``client.cancel_task(CancelTaskRequest(id=...))``，
  服务端按 producer task 取消语义终止执行（FEAT-001 已核验）。
"""

from __future__ import annotations

import os
from collections.abc import AsyncIterator
from contextlib import aclosing
from enum import Enum
from types import SimpleNamespace
from typing import Any
from urllib.parse import urlparse

import httpx
from finance_builder_base.contracts import (
    ContractModel,
    ErrorDetail,
    ResourceKind,
    ResourceRef,
    sanitize_public_text,
)
from pydantic import Field

from orchestrator.a2a.artifacts import HandoverBundle, extract_handover
from orchestrator.config import DownstreamAgentsSection, OrchestratorDeploymentConfig
from orchestrator.session.state import (
    AGENT_ID_DATA_FACTORY,
    AGENT_ID_EVALUATION,
    AGENT_ID_INTENT_AGENT_DEVELOPER,
    AGENT_ID_INTENT_INGESTION,
)
from transport_policy import has_web_scheme, require_permitted_service_url

#: 下游 Agent 标识 → 部署配置段属性名（兼作 Session State 结果引用槽位名）。
SPECIALIST_AGENT_ATTRS = {
    AGENT_ID_INTENT_INGESTION: "intent_ingestion",
    AGENT_ID_DATA_FACTORY: "data_factory",
    AGENT_ID_INTENT_AGENT_DEVELOPER: "intent_agent_developer",
    AGENT_ID_EVALUATION: "evaluation",
}

_AGENT_CARD_PATH = "/.well-known/agent-card.json"


class DownstreamState(str, Enum):
    """下游 A2A 调用的五态映射（工作中/等待输入/完成/失败/取消）。"""

    WORKING = "working"
    WAITING_INPUT = "waiting-input"
    COMPLETED = "completed"
    FAILED = "failed"
    CANCELLED = "cancelled"


#: a2a protobuf 状态名 → 五态（如实映射；SUBMITTED 属工作中）。
_STATE_MAP = {
    "TASK_STATE_SUBMITTED": DownstreamState.WORKING,
    "TASK_STATE_WORKING": DownstreamState.WORKING,
    "TASK_STATE_INPUT_REQUIRED": DownstreamState.WAITING_INPUT,
    "TASK_STATE_AUTH_REQUIRED": DownstreamState.WAITING_INPUT,
    "TASK_STATE_COMPLETED": DownstreamState.COMPLETED,
    "TASK_STATE_FAILED": DownstreamState.FAILED,
    "TASK_STATE_REJECTED": DownstreamState.FAILED,
    "TASK_STATE_CANCELED": DownstreamState.CANCELLED,
}

_TERMINAL_STATES = frozenset({DownstreamState.COMPLETED, DownstreamState.FAILED, DownstreamState.CANCELLED})


class DownstreamError(RuntimeError):
    """下游调用失败的公共安全错误（不含凭据与宿主绝对路径）。"""

    def __init__(self, detail: ErrorDetail) -> None:
        super().__init__(detail.message)
        self.detail = detail

    @property
    def code(self) -> str:
        return self.detail.code


class IncompleteMaterialsError(DownstreamError):
    """材料不完整（目标为空、材料引用非法）：派发前明确拒绝。"""


class DownstreamNotReadyError(DownstreamError):
    """下游未就绪（未部署、探活失败、网络不可达）：明确错误，不视为成功。"""


class DownstreamCallFailedError(DownstreamError):
    """下游 Task 业务级失败/拒绝：如实上抛，不伪装为业务成功。"""


class DownstreamTechnicalError(DownstreamError):
    """其它技术性失败（协议错误、超时、未知状态等）。"""


class IncompleteResultError(DownstreamError):
    """输出不完整：COMPLETED 但未携带结构化结果（无 refs/Data Part）。

    与业务失败（``DownstreamCallFailedError``）和技术失败
    （``DownstreamTechnicalError``）明确区分：仅文本的自然语言回复不得视为
    成功结果（VER-001/VER-005）。
    """


def _error(cls: type[DownstreamError], code: str, message: str, field: str | None = None):
    try:
        detail = ErrorDetail(code=code, message=message, field=field)
    except ValueError:
        detail = ErrorDetail(code=code, message="downstream call failed (details redacted)")
    return cls(detail)


class DownstreamEvent(ContractModel):
    """一次下游流式事件的结构化呈现（状态 + 结构化交接 + 用户可读摘录）。"""

    agent_id: str = Field(min_length=1)
    task_id: str = ""
    context_id: str = ""
    state: DownstreamState
    handover: HandoverBundle = Field(default_factory=HandoverBundle)
    text: str = ""
    final: bool = False


def map_task_state(state_name: str) -> DownstreamState:
    """a2a protobuf 状态名 → 五态；未知状态是技术性失败（不如实映射即报错）。"""
    state = _STATE_MAP.get(state_name)
    if state is None:
        raise _error(
            DownstreamTechnicalError,
            "orchestrator.a2a_unknown_state",
            "downstream task reported an unrecognized state",
            "state",
        )
    return state


def require_structured_result(event: DownstreamEvent) -> DownstreamEvent:
    """终态完成门禁：COMPLETED 必须携带结构化结果引用或 Data Part。

    仅文本回复（``HandoverBundle.has_structured_result`` 为假）一律拒绝，
    抛出 ``IncompleteResultError``——不解析自然语言衔接正式输入
    （VER-001/VER-005）。
    """
    if event.state is DownstreamState.COMPLETED and not event.handover.has_structured_result:
        raise _error(
            IncompleteResultError,
            "orchestrator.a2a_result_incomplete",
            "downstream task completed without structured results "
            "(no artifact references or data parts); a text-only reply "
            "is not a successful result",
            "artifacts",
        )
    return event


def validate_material_refs(material_refs: Any) -> list[ResourceRef]:
    """材料引用校验：只接受工作区相对路径或 http(s) URL（base 模型期校验）。

    非法引用（绝对路径、``..`` 逃逸、非 http(s) URL、非字符串）一律
    ``IncompleteMaterialsError``——材料不完整在派发前明确拒绝。
    """
    refs: list[ResourceRef] = []
    for item in material_refs or ():
        try:
            if isinstance(item, ResourceRef):
                refs.append(item)
            elif isinstance(item, dict):
                refs.append(ResourceRef.model_validate(item))
            elif isinstance(item, str):
                if has_web_scheme(item):
                    require_permitted_service_url(item)
                    refs.append(ResourceRef.model_validate({"kind": "http", "locator": item}))
                else:
                    refs.append(ResourceRef.model_validate({"kind": "workspace-path", "locator": item}))
            else:
                raise ValueError("unsupported material reference shape")
        except ValueError:
            raise _error(
                IncompleteMaterialsError,
                "orchestrator.a2a_material_invalid",
                "material reference is not a safe workspace-relative path or http(s) URL",
                "material_refs",
            ) from None
    return refs


class SpecialistA2AClient:
    """四个专业 Agent 的 A2A 客户端封装（静态地址 + 受信调用 + 五态映射）。"""

    def __init__(
        self,
        *,
        endpoints: DownstreamAgentsSection,
        token: str | None = None,
        request_timeout_seconds: float = 120.0,
    ) -> None:
        self._endpoints = endpoints
        self._token = token
        self._timeout = request_timeout_seconds
        self.clients: dict[str, Any] = {}
        self._http: dict[str, httpx.AsyncClient] = {}

    @property
    def timeout(self):
        return self._timeout

    @classmethod
    def from_config(
        cls,
        config: OrchestratorDeploymentConfig,
        *,
        environ: dict[str, str] | None = None,
        request_timeout_seconds: float | None = None,
    ) -> SpecialistA2AClient:
        """按部署配置装配：静态地址 + provisioning token（环境变量，只取不记）。"""
        env = os.environ if environ is None else environ
        token = env.get(config.trusted_channel.token_env) or None
        return cls(
            endpoints=config.downstream_agents,
            token=token,
            request_timeout_seconds=(
                config.downstream_agents.request_timeout_seconds
                if request_timeout_seconds is None
                else request_timeout_seconds
            ),
        )

    # ------------------------------------------------------------- 装配

    def _endpoint_url(self, agent_id: str) -> str:
        attr = SPECIALIST_AGENT_ATTRS.get(agent_id)
        if attr is None:
            raise _error(
                DownstreamNotReadyError,
                "orchestrator.a2a_unknown_agent",
                "target agent is not one of the four specialist agents",
                "agent_id",
            )
        endpoint = getattr(self._endpoints, attr)
        if endpoint is None:
            raise _error(
                DownstreamNotReadyError,
                "orchestrator.a2a_agent_not_deployed",
                "target agent has no static address in the deployment config",
                "agent_id",
            )
        return endpoint.url

    async def _client_for(self, agent_id: str) -> Any:
        """探活（AgentCard）并装配 a2a-sdk 客户端；未就绪即明确错误。"""
        cached = self.clients.get(agent_id)
        if cached is not None:
            return cached
        url = self._endpoint_url(agent_id)
        parsed = urlparse(url)
        card_url = f"{parsed.scheme}://{parsed.netloc}{_AGENT_CARD_PATH}"
        headers = {"Authorization": f"Bearer {self._token}"} if self._token else {}
        http = httpx.AsyncClient(timeout=httpx.Timeout(self._timeout), headers=headers)
        from a2a.types import a2a_pb2
        from google.protobuf import json_format

        try:
            response = await http.get(card_url)
            response.raise_for_status()
            card = json_format.ParseDict(response.json(), a2a_pb2.AgentCard())
        except Exception as exc:
            await http.aclose()
            raise _error(
                DownstreamNotReadyError,
                "orchestrator.a2a_agent_not_ready",
                sanitize_public_text(f"target agent endpoint is not ready: {type(exc).__name__}"),
                "agent_id",
            ) from exc

        from a2a.client import ClientConfig, ClientFactory

        factory = ClientFactory(ClientConfig(streaming=True, httpx_client=http))
        client = factory.create(card)
        self._http[agent_id] = http
        self.clients[agent_id] = client
        return client

    # ------------------------------------------------------------- 调用

    @staticmethod
    def _build_request(
        self,
        *,
        agent_id: str,
        goal: str,
        refs: list[ResourceRef],
        session_id: str,
        task_id: str | None,
        workspace_root: str | None,
        extra_metadata: dict[str, Any] | None,
    ):
        """构造 message/stream 请求（contextId=Builder Session；续答携带原 taskId）。"""
        from openjiuwen.extensions.a2a.a2a_transformer import A2ATransformer

        payload: dict[str, Any] = {
            "query": goal,
            "sessionId": session_id,
            "material_refs": [ref.model_dump(mode="json") for ref in refs],
        }
        if agent_id == AGENT_ID_DATA_FACTORY:
            payload["workspace_paths"] = [ref.locator for ref in refs if ref.kind is ResourceKind.WORKSPACE_PATH]
        if workspace_root:
            # 受信开通字段（builder-session 契约 §4）：仅传输用，绝不回显。
            payload["workspace_root"] = workspace_root
        if extra_metadata:
            payload.update(extra_metadata)
        request = A2ATransformer.to_a2a_request(payload)
        if task_id:
            # 续答：回到原 A2A Task（transformer 不映射 task_id，需显式设置）。
            request.message.task_id = task_id
        return request

    @staticmethod
    def _to_event(agent_id: str, session_id: str, event: Any) -> DownstreamEvent:
        """a2a 流式事件 → DownstreamEvent（五态映射 + 结构化交接提取）。"""
        from a2a.types import a2a_pb2

        artifacts: Any = ()
        text = ""
        final = False
        if event.HasField("task"):
            task = event.task
            task_id, context_id = task.id or "", task.context_id or ""
            state = map_task_state(a2a_pb2.TaskState.Name(task.status.state))
            artifacts = task.artifacts
            final = state in _TERMINAL_STATES or state is DownstreamState.WAITING_INPUT
        elif event.HasField("status_update"):
            update = event.status_update
            task_id, context_id = update.task_id or "", update.context_id or ""
            state = map_task_state(a2a_pb2.TaskState.Name(update.status.state))
            # protobuf TaskStatusUpdateEvent 无 final 字段（1.0.0 源码核验）：
            # 终态与等待输入即服务端流收尾信号（executor 随即结束流）。
            final = state in _TERMINAL_STATES or state is DownstreamState.WAITING_INPUT
        elif event.HasField("artifact_update"):
            update = event.artifact_update
            task_id, context_id = update.task_id or "", update.context_id or ""
            state = DownstreamState.WORKING
            artifacts = [update.artifact]
        elif event.HasField("message"):
            message = event.message
            task_id, context_id = message.task_id or "", message.context_id or ""
            state = DownstreamState.COMPLETED
            artifacts = [SimpleNamespace(name="message", parts=message.parts)]
            final = True
        else:
            raise _error(
                DownstreamTechnicalError,
                "orchestrator.a2a_bad_event",
                "response event carries neither task, status, artifact nor message",
            )
        handover = extract_handover(artifacts)
        if handover.notes:
            text = "\n".join(handover.notes)
        return DownstreamEvent(
            agent_id=agent_id,
            task_id=task_id,
            context_id=context_id or session_id,
            state=state,
            handover=handover,
            text=sanitize_public_text(text)[:500],
            final=final,
        )

    async def stream_call(
        self,
        agent_id: str,
        *,
        goal: str,
        material_refs: Any = (),
        session_id: str,
        task_id: str | None = None,
        workspace_root: str | None = None,
        extra_metadata: dict[str, Any] | None = None,
    ) -> AsyncIterator[DownstreamEvent]:
        """流式调用下游专业 Agent（message/stream），逐事件产出 DownstreamEvent。

        材料不完整在派发前拒绝；下游未就绪在探活期明确报错；传输/协议失败
        映射为技术性失败（不伪装为业务成功）。``task_id`` 非空时为续答
        （回到原 A2A Task），否则服务端为新 Task 生成独立标识。
        """
        if not goal or not goal.strip():
            raise _error(
                IncompleteMaterialsError,
                "orchestrator.a2a_goal_missing",
                "downstream call requires an explicit work objective",
                "goal",
            )
        refs = validate_material_refs(material_refs)
        client = await self.client_for(agent_id)
        request = self._build_request(
            agent_id=agent_id,
            goal=goal,
            refs=refs,
            session_id=session_id,
            task_id=task_id,
            workspace_root=workspace_root,
            extra_metadata=extra_metadata,
        )
        from a2a.client.errors import A2AClientError, A2AClientTimeoutError

        try:
            event_stream = client.send_message(request)
            async with aclosing(event_stream):
                async for event in event_stream:
                    yield self._to_event(agent_id, session_id, event)
        except A2AClientTimeoutError as exc:
            raise _error(
                DownstreamTechnicalError,
                "orchestrator.a2a_timeout",
                "downstream call timed out",
            ) from exc
        except A2AClientError as exc:
            raise _error(
                DownstreamTechnicalError,
                "orchestrator.a2a_call_failed",
                sanitize_public_text(f"downstream call failed: {type(exc.__cause__ or exc).__name__}"),
            ) from exc
        except httpx.TransportError as exc:
            raise _error(
                DownstreamNotReadyError,
                "orchestrator.a2a_agent_unreachable",
                "network error while calling the downstream agent",
                "agent_id",
            ) from exc

    async def call(self, agent_id: str, **kwargs: Any) -> DownstreamEvent:
        """非流式语义的一次完整调用：聚合流式事件到终态后返回最终结果。

        终态 FAILED 如实上抛 ``DownstreamCallFailedError``（技术失败不伪装为
        业务成功，业务失败也不伪装为成功结果）；CANCELLED/WAITING_INPUT 作为
        最终事件如实返回；流无任何事件是技术性失败。
        """
        final: DownstreamEvent | None = None
        merged = HandoverBundle()
        async for event in self.stream_call(agent_id, **kwargs):
            merged.refs = [*merged.refs, *event.handover.refs]
            merged.data_parts = [*merged.data_parts, *event.handover.data_parts]
            merged.notes = [*merged.notes, *event.handover.notes]
            final = event
        if final is None:
            raise _error(
                DownstreamTechnicalError,
                "orchestrator.a2a_no_response",
                "downstream agent returned no response event",
            )
        # 终态事件（TaskStatusUpdate/Task）本身可能不携带文本；文本摘录回退到
        # 流中累积的用户可读 notes（不如实回退即丢失失败原因）。
        merged_text = final.text or "\n".join(merged.notes)[:500]
        if final.state is DownstreamState.FAILED:
            raise _error(
                DownstreamCallFailedError,
                "orchestrator.a2a_task_failed",
                merged_text[:200] or "downstream task ended in a failed state",
            )
        merged_event = final.model_copy(update={"handover": merged, "text": merged_text, "final": True})
        # 完成门禁（VER-001/005）：仅文本的 COMPLETED 不是结构化成功结果。
        return require_structured_result(merged_event)

    # ------------------------------------------------------------- 取消

    async def cancel_task(self, agent_id: str, task_id: str) -> bool:
        """A2A 原生取消在途下游 Task（producer task 取消语义）；尽力停止。"""
        client = self.clients.get(agent_id)
        if client is None or not task_id:
            return False
        from a2a.types import a2a_pb2

        try:
            await client.cancel_task(a2a_pb2.CancelTaskRequest(id=task_id))
            return True
        except Exception:  # noqa: BLE001 — 尽力取消，失败不上抛
            return False

    async def aclose(self) -> None:
        """释放全部下游客户端与 HTTP 连接。"""
        for client in self.clients.values():
            try:
                await client.close()
            except Exception:  # noqa: BLE001 — 关闭失败不影响宿主
                pass
        self.clients.clear()
        for http in self._http.values():
            try:
                await http.aclose()
            except Exception:  # noqa: BLE001
                pass
        self._http.clear()
