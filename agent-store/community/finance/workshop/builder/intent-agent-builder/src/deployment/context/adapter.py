"""可信 Builder Context 模型、来源校验与注入适配（T001，VER-001）。

语义（Builder Session 契约 + Runtime L1）：

- 可信 Builder Context 只能来自受信调用方（WebUI 后端 / Orchestrator）；
  浏览器或普通 Agent 消息中的绝对工作目录**不是可信输入**，非可信来源的
  workspace 覆盖一律拒绝；
- 注入映射（本 Plan 固定的 L2 决策）：AgentApp 会话式调用使用
  ``conversation_id = builder_session_id``，A2A 调用使用
  ``contextId = builder_session_id``，直接使用同一值；未来框架或部署要求
  不同时由本适配层维护映射，不改变对外语义；
- 注入探针记录每次注入的绑定值与 Agent 应答中的回显，可观测两个 Agent
  收到相同的可信 Context；
- 宿主工作区绝对路径禁令只管**公共业务交换**：业务消息、探针证据、日志与
  报告中绝不出现宿主绝对路径，所有错误消息经 ``ErrorDetail`` 校验（不含
  绝对路径）；对外业务交换一律使用 ``workspace_context()`` 的相对 locator；
- 受信开通通道是绝对路径禁令的**声明例外**（仅传输用）：AgentApp
  ``POST /query`` 经 ``QueryRequest.space_id``、A2A 经
  ``message.metadata.workspace_root`` 逐调用携带宿主绝对路径——这两个字段
  由本适配层从已校验的可信 Context 生成，只被接收方进程内消费，绝不回显到
  业务消息、探针证据、日志或报告。

载荷形状已按 site-packages 源码核验（``openjiuwen==0.1.16``、
``openjiuwen-runtime-service==0.1.0``、``a2a-sdk==1.0.0``）：
``QueryRequest.conversation_id`` 必填、``space_id`` 为模型唯一的工作空间
语义字段（原样透传至 query 钩子）；A2A ``message.contextId`` 经
``a2a_transformer`` 映射为会话载荷 ``sessionId``，``message.metadata`` 合并
进调用载荷顶层。
"""

from __future__ import annotations

import json
import uuid
from dataclasses import dataclass, field
from pathlib import Path, PurePosixPath, PureWindowsPath
from typing import Any

import httpx
from finance_builder_base.contracts import (
    ContractModel,
    ErrorDetail,
    ResourceRef,
    sanitize_public_text,
)
from finance_builder_base.core.models import WorkspaceContext
from pydantic import Field, field_validator

#: 受信调用方来源标识：只有这些来源可以提供可信 Builder Context。
TRUSTED_SOURCE_WEBUI_BACKEND = "webui-backend"
TRUSTED_SOURCE_ORCHESTRATOR = "orchestrator"
TRUSTED_SOURCES: frozenset[str] = frozenset({TRUSTED_SOURCE_WEBUI_BACKEND, TRUSTED_SOURCE_ORCHESTRATOR})

_ENTRY_AGENT_APP = "agent_app"
_ENTRY_A2A = "a2a"


class TrustedContextError(ValueError):
    """可信 Context 接收/校验/注入失败；消息公共安全（不含宿主绝对路径）。"""

    def __init__(self, detail: ErrorDetail) -> None:
        super().__init__(detail.message)
        self.detail = detail


def _reject(code: str, message: str, field_name: str | None = None) -> TrustedContextError:
    return TrustedContextError(ErrorDetail(code=code, message=message, field=field_name))


class TrustedBuilderContext(ContractModel):
    """受信调用方提供的 Builder Session 关联信息与 Workspace Context。

    ``workspace_root`` 是宿主侧绝对路径（WebUI 后端已创建的工作区），只用于
    进程内路径解析；对外交换一律使用 ``workspace_context()`` 的相对 locator。
    """

    session_id: str = Field(min_length=1)
    workspace_root: str = Field(min_length=1)
    source: str = Field(min_length=1)

    @field_validator("session_id")
    @classmethod
    def session_id_has_no_path_separator(cls, value: str) -> str:
        if value.strip() != value or not value.strip():
            raise ValueError("session_id must be a non-empty token without padding")
        if "/" in value or "\\" in value:
            raise ValueError("session_id must not contain path separators")
        return value

    @field_validator("source")
    @classmethod
    def source_must_be_trusted(cls, value: str) -> str:
        if value not in TRUSTED_SOURCES:
            raise ValueError("builder context source is not trusted")
        return value

    def workspace_context(self) -> WorkspaceContext:
        """导出 base 公共 WorkspaceContext（相对 locator，绝不含宿主绝对路径）。"""
        return WorkspaceContext(
            session_id=self.session_id,
            workspace=ResourceRef.model_validate({"kind": "workspace-path", "locator": "."}),
        )

    def workspace_root_path(self) -> Path:
        """宿主侧工作区根（仅进程内使用，不得写入公共消息/日志/报告）。"""
        return Path(self.workspace_root)


def receive_builder_context(
    *,
    session_id: str,
    workspace_root: str,
    source: str,
    workspace_override: str | None = None,
    override_source: str | None = None,
) -> TrustedBuilderContext:
    """接收并校验可信 Builder Context；非可信来源与其 workspace 覆盖一律拒绝。

    - ``source`` 必须是受信调用方（WebUI 后端 / Orchestrator）；
    - ``workspace_override`` 只在覆盖本身来自受信来源时接受——浏览器或普通
      Agent 消息中携带的绝对工作目录不是可信输入，必须拒绝；
    - 工作区根必须是已存在的宿主绝对目录（由 WebUI 后端预先创建；Runtime
      不创建工作区）。
    """
    if source not in TRUSTED_SOURCES:
        raise _reject(
            "context.untrusted_source",
            "builder context source is not a trusted caller",
            "source",
        )
    effective_root = workspace_root
    if workspace_override is not None:
        if override_source not in TRUSTED_SOURCES:
            raise _reject(
                "context.untrusted_workspace_override",
                "workspace override from an untrusted source is rejected; an "
                "absolute working directory carried by a browser or agent "
                "message is not trusted input",
                "workspace_override",
            )
        effective_root = workspace_override
    if not (PurePosixPath(effective_root).is_absolute() or PureWindowsPath(effective_root).is_absolute()):
        raise _reject(
            "context.workspace_not_absolute",
            "workspace root from the trusted caller must be an absolute path",
            "workspace_root",
        )
    root_path = Path(effective_root)
    if not root_path.is_dir():
        raise _reject(
            "context.workspace_unusable",
            "workspace root does not exist or is not a directory; the "
            "workspace must be created by the WebUI backend beforehand",
            "workspace_root",
        )
    try:
        return TrustedBuilderContext(session_id=session_id, workspace_root=str(root_path), source=source)
    except ValueError as exc:
        raise _reject(
            "context.invalid",
            "builder context failed validation: "
            f"{sanitize_public_text(str(exc).splitlines()[0] if str(exc) else 'invalid')}",
        ) from exc


# ------------------------------------------------------------------ 注入映射


def _trusted_channel_headers(token: str | None) -> dict[str, str]:
    """受信通道鉴权头（决策 2）；token 只进请求头，不进任何证据/日志。"""
    if not token:
        return {}
    return {"Authorization": f"Bearer {token}"}


def agent_app_conversation_id(context: TrustedBuilderContext) -> str:
    """AgentApp 会话式调用映射：``conversation_id = builder_session_id``。"""
    return context.session_id


def a2a_context_id(context: TrustedBuilderContext) -> str:
    """A2A 调用映射：``contextId = builder_session_id``。"""
    return context.session_id


def agent_app_query_payload(
    context: TrustedBuilderContext,
    messages: list[dict[str, Any]],
    *,
    stream: bool = True,
) -> dict[str, Any]:
    """AgentApp ``POST /query`` 载荷（openjiuwen-runtime-service QueryRequest 形状）。

    ``space_id`` 是受信开通字段（声明例外）：携带宿主工作区绝对路径，仅传输用，
    接收方进程内消费后绝不回显；业务字段（``messages`` 等）仍不得含绝对路径。
    """
    return {
        "messages": messages,
        "conversation_id": agent_app_conversation_id(context),
        "space_id": context.workspace_root,
        "stream": stream,
    }


def agent_app_reset_payload(context: TrustedBuilderContext) -> dict[str, Any]:
    """AgentApp ``POST /reset_conversation`` 载荷（重置本 Agent 的该 Session）。"""
    return {"conversation_id": agent_app_conversation_id(context)}


def a2a_send_envelope(
    context: TrustedBuilderContext,
    text: str,
    *,
    metadata: dict[str, Any] | None = None,
    method: str = "message/send",
) -> dict[str, Any]:
    """A2A JSON-RPC 调用信封；``message.contextId = builder_session_id``。

    ``message.metadata.workspace_root`` 是受信开通字段（声明例外）：默认携带
    宿主工作区绝对路径（经 a2a_transformer 合并进调用载荷顶层），仅传输用且
    绝不回显；调用方 metadata 中的同名字段一律以已校验的可信 Context 为准。
    """
    merged_metadata = dict(metadata) if metadata else {}
    merged_metadata["workspace_root"] = context.workspace_root
    message: dict[str, Any] = {
        "role": "user",
        "parts": [{"kind": "text", "text": text}],
        "messageId": uuid.uuid4().hex,
        "contextId": a2a_context_id(context),
        "kind": "message",
        "metadata": merged_metadata,
    }
    return {
        "jsonrpc": "2.0",
        "id": uuid.uuid4().hex,
        "method": method,
        "params": {"message": message},
    }


# ------------------------------------------------------------------ 注入探针


@dataclass(frozen=True, slots=True)
class InjectionObservation:
    """一次注入的探针观测：绑定值 + Agent 应答回显（均不含绝对路径）。"""

    agent: str
    entry: str  # _ENTRY_AGENT_APP / _ENTRY_A2A
    injected_session: str
    observed_session: str | None
    workspace_locator: str


@dataclass(slots=True)
class InjectionProbe:
    """注入探针：观测多个 Agent 是否收到相同的可信 Builder Context。"""

    _observations: list[InjectionObservation] = field(default_factory=list)

    def record(
        self,
        *,
        agent: str,
        entry: str,
        context: TrustedBuilderContext,
        observed_session: str | None,
    ) -> InjectionObservation:
        observation = InjectionObservation(
            agent=agent,
            entry=entry,
            injected_session=context.session_id,
            observed_session=observed_session,
            workspace_locator=context.workspace_context().workspace.locator,
        )
        self._observations.append(observation)
        return observation

    def observations(self, agent: str | None = None) -> list[InjectionObservation]:
        if agent is None:
            return list(self._observations)
        return [item for item in self._observations if item.agent == agent]

    def observed_same_context(self, agent_a: str, agent_b: str) -> bool:
        """两个 Agent 是否收到相同可信 Context（注入值一致且各自回显一致）。"""
        obs_a = self.observations(agent_a)
        obs_b = self.observations(agent_b)
        if not obs_a or not obs_b:
            return False
        for observation in obs_a + obs_b:
            if observation.observed_session != observation.injected_session:
                return False
        return all(
            item.injected_session == obs_a[0].injected_session and item.workspace_locator == obs_a[0].workspace_locator
            for item in obs_a + obs_b
        )


# ------------------------------------------------------------------ 注入驱动


async def inject_agent_app_query(
    app_base_url: str,
    context: TrustedBuilderContext,
    text: str,
    *,
    agent: str = "agent",
    probe: InjectionProbe | None = None,
    token: str | None = None,
    timeout: float = 20.0,
) -> dict[str, Any]:
    """经 AgentApp ``POST /query`` 注入可信 Context（SSE），返回探针证据。

    证据只含会话绑定回显与相对 locator，不含任何宿主绝对路径。``token`` 是
    部署级共享 provisioning token（受信通道鉴权，决策 2），经
    ``Authorization: Bearer`` 头发送，绝不写入探针证据。
    """
    payload = agent_app_query_payload(context, [{"role": "user", "content": text}], stream=True)
    chunks: list[dict[str, Any]] = []
    async with httpx.AsyncClient() as client:
        async with client.stream(
            "POST",
            f"{app_base_url}/query",
            json=payload,
            headers=_trusted_channel_headers(token),
            timeout=timeout,
        ) as response:
            if response.status_code != 200:
                raise _reject(
                    "context.injection_failed",
                    f"agent-app query returned status {response.status_code}",
                )
            async for line in response.aiter_lines():
                if line.startswith("data:"):
                    try:
                        chunks.append(json.loads(line[5:].strip()))
                    except json.JSONDecodeError:
                        continue
    observed = None
    for chunk in reversed(chunks):
        if isinstance(chunk, dict) and isinstance(chunk.get("conversation_id"), str):
            observed = chunk["conversation_id"]
            break
    if probe is not None:
        probe.record(
            agent=agent,
            entry=_ENTRY_AGENT_APP,
            context=context,
            observed_session=observed,
        )
    return {
        "agent": agent,
        "entry": _ENTRY_AGENT_APP,
        "observed_session": observed,
        "chunks": chunks,
    }


async def inject_a2a_send(
    a2a_rpc_url: str,
    context: TrustedBuilderContext,
    text: str,
    *,
    agent: str = "agent",
    probe: InjectionProbe | None = None,
    metadata: dict[str, Any] | None = None,
    token: str | None = None,
    timeout: float = 30.0,
) -> dict[str, Any]:
    """经 A2A ``message/send`` 注入可信 Context，返回探针证据。

    应答 Task 的 ``contextId`` 是 Agent 侧收到的会话绑定回显（0.1.16
    transformer 将 ``contextId`` 映射为会话载荷 ``sessionId``）。``token``
    是部署级共享 provisioning token（受信通道鉴权，决策 2），经
    ``Authorization: Bearer`` 头发送，绝不写入探针证据。
    """
    envelope = a2a_send_envelope(context, text, metadata=metadata)
    async with httpx.AsyncClient() as client:
        response = await client.post(
            a2a_rpc_url,
            json=envelope,
            headers=_trusted_channel_headers(token),
            timeout=timeout,
        )
    if response.status_code != 200:
        raise _reject(
            "context.injection_failed",
            f"a2a message/send returned status {response.status_code}",
        )
    try:
        body = response.json()
    except json.JSONDecodeError as exc:
        raise _reject("context.injection_failed", "a2a message/send did not return JSON") from exc
    if isinstance(body.get("error"), dict):
        raise _reject(
            "context.injection_failed",
            sanitize_public_text(f"a2a message/send returned a protocol error: {body['error'].get('code')}"),
        )
    result = body.get("result")
    observed = result.get("contextId") if isinstance(result, dict) else None
    if not isinstance(observed, str):
        observed = None
    if probe is not None:
        probe.record(
            agent=agent,
            entry=_ENTRY_A2A,
            context=context,
            observed_session=observed,
        )
    return {
        "agent": agent,
        "entry": _ENTRY_A2A,
        "observed_session": observed,
        "result": result,
    }


async def inject_agent_app_reset(
    app_base_url: str,
    context: TrustedBuilderContext,
    *,
    token: str | None = None,
    timeout: float = 10.0,
) -> bool:
    """经 AgentApp ``POST /reset_conversation`` 重置本 Agent 的该 Session。"""
    async with httpx.AsyncClient() as client:
        response = await client.post(
            f"{app_base_url}/reset_conversation",
            json=agent_app_reset_payload(context),
            headers=_trusted_channel_headers(token),
            timeout=timeout,
        )
    if response.status_code != 200:
        return False
    try:
        body = response.json()
    except json.JSONDecodeError:
        return False
    return bool(isinstance(body, dict) and body.get("status") == "ok")
