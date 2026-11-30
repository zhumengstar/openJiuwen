"""Intent Agent Developer A2A 服务端薄绑定（Orchestrator FEAT-005 / T002）。

联调装配修正（所有者决策）：既有形态只有 AgentApp /query 绑定
（``binding.py``），没有 A2A 服务端；本模块补齐 A2A 薄绑定——复用同一业务
实例（``create_developer_agent`` 工厂产物），只做消息映射，不动业务逻辑与
领域模型。

接线形状按 site-packages 源码核验（``openjiuwen==0.1.16``、
``a2a-sdk==1.0.0``），与 Evaluation FEAT-001 / Ingestion FEAT-005 装配
形态一致：

- ``A2AServer``：``agent_card`` + ``invoke_handler``/``stream_handler``；
  handler 载荷由 ``A2ATransformer.from_a2a_request`` 产出——``query`` 取自
  text Part，``task_id``/``sessionId`` 取自协议字段，其余消息 metadata 经
  protobuf Struct 浅层解码后合入载荷顶层（嵌套值仍是 protobuf 对象，本模块
  统一递归解码为普通 dict/list）；
- 受信工作区（PR #27 评审修正，Builder 公共契约）：``workspace_root`` 经
  A2A ``message.metadata`` 提供，缺失/非绝对/不存在一律显式拒绝（反问
  INPUT_REQUIRED，业务不被调用）；Agent 不创建工作区。``material_refs``
  （工作区相对引用）经安全解析（拒绝绝对路径与 ``..`` 逃逸）落到业务输入
  的 ``material_refs``（相对 locator + 进程内绝对 ``path``）与追加到 query
  文本末尾的相对引用清单；产物写入根目录为受信工作区 ``agents/``
  （``inputs["artifact_root"]``，同时以相对路径写入 query 附录供模型消费）。
  绝对路径只进程内使用，不进入 query 文本、响应文本与 Data Part；
- 结构化产物交接：业务调用期间受信工作区 ``agents/`` 下新生成的产物目录
  （本轮真实产出）以工作区相对引用（url Part）随 COMPLETED 交接；
- 五态如实映射：进行中（流式首帧 WORKING）/业务请求补充输入
  （``NEEDS_INPUT`` → INPUT_REQUIRED，反问列出缺失输入）/成功（COMPLETED，
  携带结构化 Data Part）/业务或集成失败（FAILED，文本只含异常类型名等
  公共安全信息）/任务取消（CANCELED 由协议层 producer 取消语义覆盖）；
- 进程入口：``python -m developer.a2a_binding`` 在独立进程内完成
  工厂→AgentApp 绑定→A2A 服务端装配并以 uvicorn 并列承载（供
  ``deployment/slots.py`` 槽位启动计划使用）。模型设置可选：部署环境注入
  ``BUILDER_LLM_*`` 时为业务 ReActAgent 配置模型客户端；未注入时业务实例
  不带模型配置装配（调用期失败由五态映射如实呈现为 FAILED，不伪装成功）。
  ``--artifact-validator lite`` 仅供确定性 E2E 门禁：完整产物校验
  （wheel 构建 + 隔离安装 + self-check）耗时长且依赖网络，门禁以文件齐备性
  轻量校验代替；生产默认 ``full`` 不变。
"""

from __future__ import annotations

import argparse
import asyncio
import logging
import os
import uuid
from collections.abc import AsyncIterator, Mapping, Sequence
from dataclasses import asdict, is_dataclass
from pathlib import Path
from typing import Any

from transport_policy import (
    has_web_scheme,
    loopback_service_url,
    require_permitted_service_url,
)

from .binding import RuntimeBindingError, create_runtime_app
from .trusted_context import scoped_workspace_root

#: 部署环境变量约定（与 deployment/slots.py 的同名常量保持一致；本包不反向
#: 依赖 deployment，按既有部署契约字面重复）。
ENV_LLM_PROVIDER = "BUILDER_LLM_PROVIDER"
ENV_LLM_MODEL = "BUILDER_LLM_MODEL"
ENV_LLM_API_BASE = "BUILDER_LLM_API_BASE"
ENV_LLM_VERIFY_SSL = "BUILDER_LLM_VERIFY_SSL"

#: A2A 载荷中的传输键（不进业务 inputs；workspace_root/material_refs 单独消费）。
_TRANSPORT_KEYS = frozenset({"query", "sessionId", "task_id"})

#: 产物写入根目录（受信工作区内，相对标记；与运行控制授权范围一致）。
ARTIFACT_ROOT_RELATIVE = "agents"

EXIT_DEPENDENCY_MISSING = 3

LOGGER = logging.getLogger(__name__)


def _plain(value: Any) -> Any:
    """protobuf Struct/ListValue/Value → 普通 Python 对象（递归）。

    openjiuwen 0.1.16 ``A2ATransformer._from_struct`` 只做浅层解码：metadata
    合入载荷后，嵌套值仍是 protobuf 对象（源码核验）。业务层只接受普通
    dict/list，这里统一递归解码；非 protobuf 值原样返回。
    """
    try:
        from google.protobuf.struct_pb2 import ListValue, Struct, Value
    except ImportError:  # pragma: no cover — protobuf 是运行时依赖
        return value
    if isinstance(value, Struct):
        return {key: _plain(item) for key, item in value.items()}
    if isinstance(value, ListValue):
        return [_plain(item) for item in value.values]
    if isinstance(value, Value):
        kind = value.WhichOneof("kind")
        if kind is None or kind == "null_value":
            return None
        if kind == "struct_value":
            return _plain(value.struct_value)
        if kind == "list_value":
            return _plain(value.list_value)
        return getattr(value, kind)
    return value


class WorkspaceInputError(ValueError):
    """受信工作区/材料引用不可用：显式拒绝（反问），业务不被调用。"""


def _resolve_workspace(payload: dict[str, Any]) -> Path:
    """受信工作区（决策：缺失/非绝对/不存在显式拒绝；Agent 不创建工作区）。"""
    raw = _plain(payload.get("workspace_root"))
    if not raw or not isinstance(raw, str):
        raise WorkspaceInputError("缺少受信会话工作区（workspace_root）；请经 Orchestrator 受信通道提供")
    workspace = Path(raw)
    if not workspace.is_absolute():
        raise WorkspaceInputError("受信工作区必须是绝对路径（非绝对路径已拒绝）")
    if not workspace.is_dir():
        raise WorkspaceInputError("受信工作区不存在（Agent 不创建工作区）")
    return workspace


def _resolve_materials(payload: dict[str, Any], workspace: Path) -> list[dict[str, str]]:
    """material_refs（工作区相对引用）→ 业务输入（locator + 进程内绝对 path）。

    绝对路径与 ``..`` 逃逸显式拒绝；解析结果必须落在受信工作区内。
    """
    materials: list[dict[str, str]] = []
    for item in _plain(payload.get("material_refs")) or ():
        if not isinstance(item, Mapping):
            raise WorkspaceInputError("材料引用形态非法（必须是结构化引用对象）")
        locator = item.get("locator")
        if not isinstance(locator, str) or not locator.strip():
            raise WorkspaceInputError("材料引用缺少 locator")
        if has_web_scheme(locator):
            require_permitted_service_url(locator)
            materials.append({"kind": "http", "locator": locator, "path": locator})
            continue
        candidate = Path(locator)
        if candidate.is_absolute() or ".." in candidate.parts:
            raise WorkspaceInputError("材料引用必须是工作区相对安全路径（绝对路径/逃逸已拒绝）")
        resolved = (workspace / locator).resolve()
        if resolved != workspace.resolve() and workspace.resolve() not in resolved.parents:
            raise WorkspaceInputError("材料引用越出受信工作区（已拒绝）")
        materials.append({"kind": str(item.get("kind") or "workspace-path"), "locator": locator, "path": str(resolved)})
    return materials


def _augment_query(query: str, materials: list[dict[str, str]]) -> str:
    """把工作区上下文以**相对引用**追加进业务 query 文本（模型的可消费字段）。

    只含工作区相对路径；绝对路径不进入 query（不进 prompt/日志/消息）。
    清单类大材料的内容**不内联**（所有者决策：纯引用通道）——LLM 在工具
    参数中传 ``@workspace:<相对路径>`` 引用，由受信服务端经受信工作区根
    解析读取（``trusted_context`` / ``configuration_skill``），清单内容不
    进入业务消息上下文与 Session 历史。
    """
    lines = ["", "[受信工作区上下文]"]
    if materials:
        refs = "、".join(item["locator"] for item in materials)
        lines.append(f"材料引用（工作区相对路径）：{refs}")
    lines.append(f"产物输出目录（工作区相对路径）：{ARTIFACT_ROOT_RELATIVE}/")
    lines.append(
        "清单类大材料请以 @workspace:<相对路径> 引用形态传给工具"
        "（如 standard_intents_jsonl=@workspace:requirements/intents.jsonl），"
        "服务端将读取文件内容；不要在工具参数中内联大段 JSONL 内容。"
    )
    return query + "\n".join(lines)


def _result_data(result: Any) -> Any:
    """业务返回值 → 结构化 dict（与 binding.py 的规范化语义保持一致）。"""
    if isinstance(result, Mapping):
        return dict(result)
    if hasattr(result, "model_dump"):
        return result.model_dump()
    if hasattr(result, "to_dict"):
        return result.to_dict()
    if is_dataclass(result) and not isinstance(result, type):
        return asdict(result)
    return {"result": str(result)}


def _payload_to_inputs(payload: dict[str, Any]) -> tuple[dict[str, Any], str | None]:
    """A2A handler 载荷 → 业务调用参数（inputs/session）。

    消费受信 ``workspace_root`` 与 ``material_refs``（PR #27 评审修正）：
    解析失败显式拒绝（``WorkspaceInputError``），业务不被调用。
    """
    workspace = _resolve_workspace(payload)
    materials = _resolve_materials(payload, workspace)
    excluded_keys = _TRANSPORT_KEYS | {"workspace_root", "material_refs"}
    inputs: dict[str, Any] = {}
    for key, value in payload.items():
        is_business_input = key not in excluded_keys
        if is_business_input and value is not None:
            inputs[key] = _plain(value)
    inputs["query"] = _augment_query(str(payload.get("query") or ""), materials)
    # 结构化业务输入：材料（相对 locator + 进程内绝对 path）、受信工作区与
    # 产物写入根目录（绝对路径只进程内使用，不回显）。
    inputs["material_refs"] = materials
    inputs["workspace_root"] = str(workspace)
    inputs["artifact_root"] = str(workspace / ARTIFACT_ROOT_RELATIVE)
    # 材料的可消费形态说明在 _augment_query（query 文本是 ReAct 业务的可消费
    # 字段，其它 inputs 键不到达业务上下文——真实联调实验确认）。
    session = payload.get("sessionId")
    return inputs, session if isinstance(session, str) and session else None


def _workspace_diff_agents(workspace: Path, before: set[str]) -> list[str]:
    """业务调用期间受信工作区 ``agents/`` 下新生成的产物目录（相对引用）。"""
    root = workspace / ARTIFACT_ROOT_RELATIVE
    if not root.is_dir():
        return []
    return sorted(
        f"{ARTIFACT_ROOT_RELATIVE}/{item.name}" for item in root.iterdir() if item.is_dir() and item.name not in before
    )


def _result(payload: Any, *, task_id: str, session_key: str, produced: Sequence[str]) -> Any:
    """业务返回值 → openjiuwen AgentResult（五态 + 结构化 Data Part + 产物引用）。"""
    from openjiuwen.core.controller.schema.task import TaskStatus
    from openjiuwen.core.single_agent.schema.agent_result import (
        AgentResult,
        Artifact,
        Part,
    )

    data = _result_data(payload)
    if not isinstance(data, Mapping):
        data = {"result": str(data)}
    status_field = str(data.get("status") or "").upper()
    if status_field == "NEEDS_INPUT":
        status = TaskStatus.INPUT_REQUIRED
        missing = data.get("missing_inputs")
        lines = ["请补充以下构建输入："]
        lines.extend(f"- {item}" for item in missing or ["（业务未列出具体缺失项）"])
        text = "\n".join(lines)
    elif status_field in {"ERROR", "FAILED"}:
        status = TaskStatus.FAILED
        text = f"构建任务失败：{data.get('error') or '业务返回失败状态'}"
    else:
        status = TaskStatus.COMPLETED
        text = "Intent Agent Developer 处理完成。"
        if produced:
            text = "Intent Agent Developer 处理完成，本轮生成产物：" + "、".join(produced) + "。"
    artifacts = [
        Artifact(
            artifactId="result",
            name="result",
            parts=[Part(text=text), Part(data=dict(data))],
        )
    ]
    # 本轮真实生成的产物以工作区相对引用交接（结构化转交，非自然语言解析）。
    for locator in produced:
        artifacts.append(
            Artifact(
                artifactId="artifact",
                name="artifact",
                parts=[Part(url=locator, media_type="application/x-directory")],
            )
        )
    return AgentResult(
        task_id=task_id,
        sessionId=session_key,
        status=status,
        artifacts=artifacts,
        metadata={},
    )


def _failure_result(exc: Exception, *, task_id: str, session_key: str) -> Any:
    """业务异常 → FAILED（文本只含异常类型名，公共安全）。"""
    from openjiuwen.core.controller.schema.task import TaskStatus
    from openjiuwen.core.single_agent.schema.agent_result import (
        AgentResult,
        Artifact,
        Part,
    )

    data = {"status": "ERROR", "error": type(exc).__name__}
    return AgentResult(
        task_id=task_id,
        sessionId=session_key,
        status=TaskStatus.FAILED,
        artifacts=[
            Artifact(
                artifactId="result",
                name="result",
                parts=[
                    Part(text=f"构建调用未完成（{type(exc).__name__}）。"),
                    Part(data=data),
                ],
            )
        ],
        metadata={},
    )


def _clarify_result(exc: WorkspaceInputError, *, task_id: str, session_key: str) -> Any:
    """受信工作区/材料引用缺失或非法 → INPUT_REQUIRED 反问（业务未被调用）。"""
    from openjiuwen.core.controller.schema.task import TaskStatus
    from openjiuwen.core.single_agent.schema.agent_result import (
        AgentResult,
        Artifact,
        Part,
    )

    text = str(exc)
    return AgentResult(
        task_id=task_id,
        sessionId=session_key,
        status=TaskStatus.INPUT_REQUIRED,
        artifacts=[
            Artifact(
                artifactId="result",
                name="result",
                parts=[Part(text=text), Part(data={"status": "NEEDS_INPUT", "error": text})],
            )
        ],
        metadata={},
    )


class _A2AHandlers:
    """绑定到同一业务实例的 invoke/stream handler（薄映射，无业务逻辑）。"""

    def __init__(self, developer_agent: Any) -> None:
        self._agent = developer_agent
        self._sessions: dict[str, Any] = {}

    @property
    def sessions(self):
        return self._sessions

    def _session(self, session_id: str | None) -> Any:
        """sessionId → openJiuwen Agent Session 对象。

        业务 ReActAgent.invoke 的 ``session`` 只接受 Session 对象（0.1.16
        源码核验：HITL handler 调 ``session.get_state``）；裸字符串会在
        业务内部抛 AttributeError。装配层按 sessionId 建立真实会话对象。
        """
        if not session_id:
            return None
        if session_id not in self._sessions:
            from openjiuwen.core.session.agent import create_agent_session

            self._sessions[session_id] = create_agent_session(session_id=session_id)
        return self._sessions[session_id]

    async def invoke(self, payload: dict[str, Any]) -> Any:
        task_id = str(payload.get("task_id") or uuid.uuid4().hex)
        session_key = str(payload.get("sessionId") or task_id)
        try:
            inputs, session_id = _payload_to_inputs(payload)
        except WorkspaceInputError as exc:
            return _clarify_result(exc, task_id=task_id, session_key=session_key)
        workspace = Path(inputs["workspace_root"])
        agents_root = workspace / ARTIFACT_ROOT_RELATIVE
        before = {item.name for item in agents_root.iterdir() if item.is_dir()} if agents_root.is_dir() else set()
        try:
            # 供业务工具解析 @workspace: 引用的受信根：调用作用域登记（评审
            # Major 1 修复——进程级环境变量在多 Session 并发下互相覆写且调用
            # 后残留，`/query` 路径会静默复用上一会话的根值）。
            with scoped_workspace_root(workspace):
                result = await self._agent.invoke(inputs, session=self._session(session_id))
        except Exception as exc:  # noqa: BLE001 — 失败如实映射 FAILED，不上抛协议错误
            return _failure_result(exc, task_id=task_id, session_key=session_key)
        produced = _workspace_diff_agents(workspace, before)
        return _result(result, task_id=task_id, session_key=session_key, produced=produced)

    async def stream(self, payload: dict[str, Any]) -> AsyncIterator[Any]:
        from openjiuwen.core.controller.schema.task import TaskStatus
        from openjiuwen.core.single_agent.schema.agent_result import (
            AgentResult,
            Artifact,
            Part,
        )

        task_id = str(payload.get("task_id") or uuid.uuid4().hex)
        session_key = str(payload.get("sessionId") or task_id)
        yield AgentResult(
            task_id=task_id,
            sessionId=session_key,
            status=TaskStatus.WORKING,
            artifacts=[
                Artifact(
                    artifactId="progress",
                    name="progress",
                    parts=[Part(text="请求已受理，Intent Agent Developer 正在处理。")],
                )
            ],
            metadata={},
        )
        yield await self.invoke(payload)


def create_a2a_server(
    developer_agent: Any,
    *,
    interface_url: str,
    agent_id: str = "intent-agent-developer",
) -> Any:
    """创建 A2A 服务端（与 AgentApp 绑定共享同一业务实例）。"""
    if not callable(getattr(developer_agent, "invoke", None)):
        raise TypeError("developer_agent must provide an async invoke method")
    try:
        from openjiuwen.core.single_agent.schema.agent_card import AgentCard
        from openjiuwen.extensions.a2a.a2a_server import A2AServer
    except ImportError as exc:
        raise RuntimeBindingError(
            "a2a_import",
            "openJiuwen A2A server components are unavailable",
            "install the approved openJiuwen all-a2a packages and retry",
        ) from exc
    handlers = _A2AHandlers(developer_agent)
    card = AgentCard(
        id=agent_id,
        name=agent_id,
        description=(
            "Intent Agent Developer — 生成并优化可部署的 IntentAgent 产物；0.1.1 起接受 Orchestrator 经 A2A 调用。"
        ),
        interface_url=interface_url,
        input_params={
            "type": "object",
            "properties": {"query": {"type": "string"}},
        },
        output_params={"type": "object"},
    )
    return A2AServer(
        agent_card=card,
        adapter_id=f"{agent_id}-a2a",
        invoke_handler=handlers.invoke,
        stream_handler=handlers.stream,
        interface_url=interface_url,
    )


def _developer_template_root() -> Path | None:
    """从已安装的 intent_agent 包推导 Developer 工厂所需的 template_root。

    与 deployment 通用运行器的推导逻辑一致（既有布局：
    ``<template_root>/src/intent-agent-developer/intent_agent``）。
    """
    try:
        import intent_agent
    except ImportError:
        return None
    package_dir = Path(intent_agent.__file__).resolve().parent
    candidate = package_dir.parent.parent.parent
    expected = candidate / "src" / "intent-agent-developer" / "intent_agent"
    if expected.resolve() == package_dir:
        return candidate
    return None


def _model_config(api_key_env: str) -> Any:
    """部署环境注入模型设置时构造 ReActAgentConfig；未注入返回 None。"""
    model = os.environ.get(ENV_LLM_MODEL)
    api_base = os.environ.get(ENV_LLM_API_BASE)
    provider = os.environ.get(ENV_LLM_PROVIDER)
    if not (provider and model and api_base):
        return None
    from openjiuwen.core.single_agent import ReActAgentConfig

    config = ReActAgentConfig().configure_model_client(
        provider=provider,
        api_key=os.environ.get(api_key_env, "") if api_key_env else "",
        api_base=api_base,
        model_name=model,
        verify_ssl=os.environ.get(ENV_LLM_VERIFY_SSL, "false").lower() == "true",
    )
    # 大上下文业务调用需要更长的读取超时；默认 60s 在真实联调中会
    # ReadTimeout（实测）。经 BUILDER_LLM_TIMEOUT 环境变量可调，默认 300s；
    # 非法值显式报配置错误（评审 Minor：不以裸 ValueError 崩溃）。
    raw_timeout = os.environ.get("BUILDER_LLM_TIMEOUT", "300")
    try:
        timeout = float(raw_timeout)
    except ValueError as exc:
        raise ValueError(f"invalid BUILDER_LLM_TIMEOUT {raw_timeout!r}: must be a number (seconds)") from exc
    if timeout <= 0:
        raise ValueError(f"invalid BUILDER_LLM_TIMEOUT {raw_timeout!r}: must be positive")
    client_config = getattr(config, "model_client_config", None)
    if client_config is not None and hasattr(client_config, "timeout"):
        client_config.timeout = timeout
    return config


def _lite_artifact_validator(artifact: Path) -> Mapping[str, Any]:
    """确定性门禁的轻量产物校验（``--artifact-validator lite``）。

    只做真实文件齐备性检查（产物骨架文件存在）；完整校验（wheel 构建 +
    隔离安装 + self-check，``SubprocessArtifactValidator``）耗时长且依赖
    网络/包索引，不进 E2E 确定性门禁，由生产默认（full）与 Developer 既有
    测试覆盖。
    """
    required = (
        "pyproject.toml",
        "config/intent-agent.yaml",
        "data/standard-intents.jsonl",
    )
    missing = [name for name in required if not (artifact / name).is_file()]
    if missing:
        return {
            "passed": False,
            "stage": "lite",
            "detail": "required artifact files missing: " + ",".join(missing),
        }
    return {"passed": True, "stage": "lite", "detail": "ok"}


async def _serve_pair(app: Any, a2a_server: Any, *, host: str, port: int, a2a_port: int) -> None:
    """并列承载 AgentApp 与 A2A 服务端（同一进程、同一业务实例）。"""
    import uvicorn

    server = uvicorn.Server(uvicorn.Config(app.app, host=host, port=port, log_level="warning"))
    await asyncio.gather(
        server.serve(),
        a2a_server.start(host=host, port=a2a_port, log_level="warning"),
    )


def main(argv: Sequence[str] | None = None) -> int:
    """进程入口：工厂 → AgentApp 绑定 + A2A 服务端 → uvicorn 并列承载。"""
    parser = argparse.ArgumentParser(prog="python -m developer.a2a_binding")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--a2a-port", type=int, required=True)
    parser.add_argument(
        "--api-key-env",
        default="",
        help="凭据环境变量名（只读名，值绝不进入 argv 派生配置之外的位置）",
    )
    parser.add_argument(
        "--artifact-validator",
        choices=("full", "lite"),
        default="full",
        help="产物校验档位；lite 仅供确定性 E2E 门禁（完整校验耗时且依赖网络）",
    )
    args = parser.parse_args(argv)

    template_root = _developer_template_root()
    if template_root is not None:
        # 供业务工具解析 @template-root 引用（服务端路径不经 LLM 上下文传递）。
        os.environ["DEVELOPER_TEMPLATE_ROOT"] = str(template_root)
    if template_root is None:
        LOGGER.error("developer a2a binding: intent_agent package layout is not compatible with the developer factory")
        return EXIT_DEPENDENCY_MISSING

    from .runtime import create_developer_agent

    validator = _lite_artifact_validator if args.artifact_validator == "lite" else None
    try:
        agent = create_developer_agent(template_root, _model_config(args.api_key_env), assembly_validator=validator)
    except ValueError as exc:
        LOGGER.error("developer a2a binding: invalid model configuration: %s", exc)
        return EXIT_DEPENDENCY_MISSING
    app = create_runtime_app(agent)
    interface_url = loopback_service_url(args.host, args.a2a_port, "/a2a/jsonrpc/")
    a2a_server = create_a2a_server(agent, interface_url=interface_url)
    asyncio.run(
        _serve_pair(
            app,
            a2a_server,
            host=args.host,
            port=args.port,
            a2a_port=args.a2a_port,
        )
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
