"""Intent Ingestion A2A 服务端薄绑定（Orchestrator FEAT-005 / T001）。

联调装配修正（所有者决策）：既有形态只有 AgentApp /query 绑定
（``binding.py``），没有 A2A 服务端；本模块补齐 A2A 薄绑定——复用同一业务
实例（工厂产物 ``IntentIngestionAgent``），只做消息映射，不动业务逻辑与
领域模型。

接线形状按 site-packages 源码核验（``openjiuwen==0.1.16``、
``a2a-sdk==1.0.0``），与 Evaluation FEAT-001 装配形态一致：

- ``A2AServer``：``agent_card`` + ``invoke_handler``/``stream_handler``；
  handler 载荷由 ``A2ATransformer.from_a2a_request`` 产出——``query`` 取自
  text Part，``task_id``/``sessionId`` 取自协议字段，其余消息 metadata 经
  protobuf Struct 解码后合入载荷顶层（普通 dict，非 Struct 对象）；
- 消息映射：``sessionId`` → 业务会话（``conversation_id``）；Orchestrator
  转交的 ``material_refs``（工作区相对引用）→ 业务 attachments（随受信
  ``workspace_root`` 解析为材料根内的绝对路径，越界由业务材料边界拒绝）；
  其余非传输键原样并入业务 ``data``；
- 五态如实映射：业务进行中（流式首帧 WORKING）/输入不足或业务拒绝
  （``input_required`` → INPUT_REQUIRED，反问）/成功（COMPLETED，携带
  结构化 Data Part）/集成失败（``integration_failed`` → FAILED）/任务停止
  （``stopped`` → CANCELED）；业务错误文本只含公共安全字段（reason/action），
  凭据与服务端绝对路径由业务层既有脱敏保证；
- 进程入口：``python -m intent_ingestion.runtime.a2a_binding`` 在独立进程内
  完成 工厂→AgentApp 绑定→A2A 服务端 装配并以 uvicorn 并列承载（供
  ``deployment/slots.py`` 槽位启动计划使用）。模型设置只从部署环境变量读取
  （与 ``deployment/slots.py`` 的环境变量约定一致），缺失时以公共安全消息
  退出，不回退到任何默认模型端点。
"""

from __future__ import annotations

import argparse
import asyncio
import logging
import os
import uuid
from collections.abc import AsyncIterator, Mapping, Sequence
from dataclasses import replace
from hashlib import sha256
from pathlib import Path
from typing import Any

from transport_policy import (
    has_web_scheme,
    loopback_service_url,
    require_permitted_service_url,
)

from .binding import RuntimeBindingError, create_runtime_app
from .online_agent import AgentResponse, IntentIngestionAgent

#: 部署环境变量约定（与 deployment/slots.py 的同名常量保持一致；本包不反向
#: 依赖 deployment，按既有部署契约字面重复）。
ENV_LLM_PROVIDER = "BUILDER_LLM_PROVIDER"
ENV_LLM_MODEL = "BUILDER_LLM_MODEL"
ENV_LLM_API_BASE = "BUILDER_LLM_API_BASE"
ENV_LLM_VERIFY_SSL = "BUILDER_LLM_VERIFY_SSL"
ENV_LLM_SSL_CERT = "BUILDER_LLM_SSL_CERT"

#: A2A 载荷中的传输键（不进业务 data）。
_TRANSPORT_KEYS = frozenset({"query", "sessionId", "task_id", "material_refs", "workspace_root"})

#: 业务状态 → A2A 五态映射中按取消处理的业务终态。
_CANCELLED_BUSINESS_STATES = frozenset({"stopped", "cancelled", "canceled"})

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


def _material_attachments(material_refs: Any, workspace_root: Any) -> list[str]:
    """Orchestrator 转交的材料引用 → 业务 attachments。

    只接受工作区相对引用与 http(s) URL（其余形态静默丢弃，由业务材料边界
    对缺失材料给出反问）；相对引用随受信 ``workspace_root`` 解析——解析结果
    是否合法由业务侧 ``allowed_material_roots`` 硬边界裁定，本绑定不做放行。
    """
    attachments: list[str] = []
    root = Path(str(_plain(workspace_root))) if workspace_root else None
    for item in _plain(material_refs) or ():
        if not isinstance(item, Mapping):
            continue
        locator = item.get("locator")
        if not isinstance(locator, str) or not locator:
            continue
        if has_web_scheme(locator):
            require_permitted_service_url(locator)
            attachments.append(locator)
            continue
        path = Path(locator)
        if path.is_absolute():
            continue
        attachments.append(str(root / locator) if root is not None else locator)
    return attachments


def _payload_to_call(payload: dict[str, Any]) -> tuple[str, list[str], dict[str, Any], str | None]:
    """A2A handler 载荷 → 业务调用参数（message/attachments/data/conversation_id）。"""
    query = str(payload.get("query") or "")
    session = payload.get("sessionId")
    conversation_id = session if isinstance(session, str) and session else None
    data = {key: _plain(value) for key, value in payload.items() if key not in _TRANSPORT_KEYS and value is not None}
    attachments = _material_attachments(payload.get("material_refs"), payload.get("workspace_root"))
    return query, attachments, data, conversation_id


def _error_text(error: Mapping[str, Any]) -> str:
    """业务错误对象 → 用户可读反问/失败文本（只含公共安全字段）。"""
    reason = str(error.get("reason") or "请求无法处理")
    action = str(error.get("action") or "")
    material = str(error.get("material") or "")
    head = f"{material}: {reason}" if material else reason
    return f"{head}\n{action}".strip()


def _write_atomic(path: Path, content: bytes) -> None:
    """Publish one immutable Agent result into the Session workspace."""

    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_name(f".{path.name}.{uuid.uuid4().hex}.tmp")
    try:
        temporary.write_bytes(content)
        os.replace(temporary, path)
    finally:
        if temporary.exists():
            temporary.unlink()


def _publish_formal_result(
    response: AgentResponse,
    *,
    online_agent: IntentIngestionAgent,
    workspace_root: Any,
) -> AgentResponse:
    """Map a private Ingestion result to a stable Session-workspace reference."""

    has_workspace_root = bool(workspace_root)
    is_successful = response.ok
    is_result = response.operation == "result"
    if not all((has_workspace_root, is_successful, is_result)):
        return response
    payload = dict(response.result or {})
    formal = payload.get("formal_result")
    if not isinstance(formal, Mapping):
        return response
    private_ref = str(formal.get("intent_list") or "").strip()
    output_format = str(formal.get("output_format") or "").lower()
    expected_sha256 = str(formal.get("sha256") or "").lower()
    if not private_ref or output_format not in {"csv", "xlsx"}:
        return response

    content = online_agent.read_formal_result(private_ref)
    if sha256(content).hexdigest() != expected_sha256:
        raise RuntimeBindingError(
            "formal_result_digest",
            "Intent Ingestion formal result digest does not match its content",
            "request the current formal result again",
        )

    work_id = str(response.work_id or "")
    input_version = int(payload.get("input_version", 0))
    baseline = int(payload.get("baseline", 0))
    is_valid_identity = all(
        (
            len(work_id) == 32,
            all(character in "0123456789abcdef" for character in work_id.lower()),
            input_version >= 1,
            baseline >= 1,
        )
    )
    if not is_valid_identity:
        raise RuntimeBindingError(
            "formal_result_identity",
            "Intent Ingestion formal result identity is invalid",
            "request the current formal result again",
        )

    root = online_agent.runtime_workspace_root(str(workspace_root))
    relative = Path(
        "requirements",
        "intent-ingestion",
        work_id,
        f"v{input_version:03d}-b{baseline:03d}",
        f"intents.{output_format}",
    )
    _write_atomic(root / relative, content)

    published_formal = dict(formal)
    published_formal["intent_list"] = relative.as_posix()
    report_ref = str(formal.get("report") or "").strip()
    if report_ref:
        report_content = online_agent.read_formal_result(report_ref)
        report_relative = Path(
            "reports",
            "intent-ingestion",
            work_id,
            f"v{input_version:03d}-b{baseline:03d}",
            "acceptance-report.json",
        )
        _write_atomic(root / report_relative, report_content)
        published_formal["report"] = report_relative.as_posix()
    payload["formal_result"] = published_formal
    return replace(response, result=payload)


def _result(response: AgentResponse, *, task_id: str, session_key: str) -> Any:
    """业务响应 → openjiuwen AgentResult（五态 + 结构化 Data Part）。"""
    from openjiuwen.core.controller.schema.task import TaskStatus
    from openjiuwen.core.single_agent.schema.agent_result import (
        AgentResult,
        Artifact,
        Part,
    )

    if response.ok:
        status = TaskStatus.CANCELED if response.status in _CANCELLED_BUSINESS_STATES else TaskStatus.COMPLETED
        text = f"Intent Ingestion 操作 {response.operation or '-'} 完成（状态 {response.status}）。"
    elif response.status == "input_required":
        status = TaskStatus.INPUT_REQUIRED
        text = _error_text(response.error or {})
    else:
        status = TaskStatus.FAILED
        text = _error_text(response.error or {})
    parts = [Part(text=text), Part(data=response.to_dict())]
    formal = (response.result or {}).get("formal_result")
    if isinstance(formal, Mapping):
        locator = str(formal.get("intent_list") or "")
        if locator.startswith("requirements/"):
            parts.append(Part(url=locator))
    return AgentResult(
        task_id=task_id,
        sessionId=session_key,
        status=status,
        artifacts=[
            Artifact(
                artifactId="result",
                name="result",
                parts=parts,
            )
        ],
        metadata={},
    )


class _A2AHandlers:
    """绑定到同一业务实例的 invoke/stream handler（薄映射，无业务逻辑）。"""

    def __init__(self, online_agent: IntentIngestionAgent) -> None:
        self._agent = online_agent

    async def invoke(self, payload: dict[str, Any]) -> Any:
        task_id = str(payload.get("task_id") or uuid.uuid4().hex)
        session_key = str(payload.get("sessionId") or task_id)
        query, attachments, data, conversation_id = _payload_to_call(payload)
        response = await self._agent.handle(query, attachments, data, conversation_id=conversation_id)
        response = _publish_formal_result(
            response,
            online_agent=self._agent,
            workspace_root=_plain(payload.get("workspace_root")),
        )
        return _result(response, task_id=task_id, session_key=session_key)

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
                    parts=[Part(text="请求已受理，Intent Ingestion 正在处理。")],
                )
            ],
            metadata={},
        )
        query, attachments, data, conversation_id = _payload_to_call(payload)
        response = await self._agent.handle(query, attachments, data, conversation_id=conversation_id)
        response = _publish_formal_result(
            response,
            online_agent=self._agent,
            workspace_root=_plain(payload.get("workspace_root")),
        )
        yield _result(response, task_id=task_id, session_key=session_key)


def create_a2a_server(
    online_agent: IntentIngestionAgent,
    *,
    interface_url: str,
    agent_id: str = "intent-ingestion",
) -> Any:
    """创建 A2A 服务端（与 AgentApp 绑定共享同一业务实例）。"""
    if not isinstance(online_agent, IntentIngestionAgent):
        raise TypeError("online_agent must be an IntentIngestionAgent")
    try:
        from openjiuwen.core.single_agent.schema.agent_card import AgentCard
        from openjiuwen.extensions.a2a.a2a_server import A2AServer
    except ImportError as exc:
        raise RuntimeBindingError(
            "a2a_import",
            "openJiuwen A2A server components are unavailable",
            "install the approved openJiuwen all-a2a packages and retry",
        ) from exc
    handlers = _A2AHandlers(online_agent)
    card = AgentCard(
        id=agent_id,
        name=agent_id,
        description=(
            "Intent Ingestion Agent — 验收分层 Intent 清单并检查设计期语义冲突；0.1.1 起接受 Orchestrator 经 A2A 调用。"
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
    parser = argparse.ArgumentParser(prog="python -m intent_ingestion.runtime.a2a_binding")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--a2a-port", type=int, required=True)
    parser.add_argument("--state-root", required=True)
    parser.add_argument("--material-root", required=True)
    parser.add_argument(
        "--api-key-env",
        default="",
        help="凭据环境变量名（只读名，值绝不进入 argv 派生配置之外的位置）",
    )
    args = parser.parse_args(argv)

    missing = [name for name in (ENV_LLM_PROVIDER, ENV_LLM_MODEL, ENV_LLM_API_BASE) if not os.environ.get(name)]
    if missing:
        LOGGER.error(
            "intent-ingestion a2a binding: required model settings are not injected: %s",
            ", ".join(missing),
        )
        return EXIT_DEPENDENCY_MISSING

    from .factory import ModelSettings, create_intent_ingestion_agent

    api_key = os.environ.get(args.api_key_env, "") if args.api_key_env else ""
    settings = ModelSettings(
        provider=os.environ[ENV_LLM_PROVIDER],
        model=os.environ[ENV_LLM_MODEL],
        api_base=os.environ[ENV_LLM_API_BASE],
        api_key=api_key,
        verify_ssl=os.environ.get(ENV_LLM_VERIFY_SSL, "false").lower() == "true",
        ssl_cert=os.environ.get(ENV_LLM_SSL_CERT) or None,
    )
    agent = create_intent_ingestion_agent(Path(args.state_root), Path(args.material_root), settings)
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
