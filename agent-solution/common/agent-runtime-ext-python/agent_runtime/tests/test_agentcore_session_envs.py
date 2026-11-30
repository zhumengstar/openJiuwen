# coding: utf-8
# pylint: disable=protected-access
"""执行环境送进框架会话的判据（Feat-DFX-002b §4.2，V01／V05／V09／V11／V12）。

## 为什么必须经真会话读回

既有判据 `test_all_four_identity_fields_reach_the_framework` 只断言 `_request_envs`
的返回值——那个字典在引入本节前后**都**是对的，对「有没有送达会话」没有分辨力。
详设 §4.2.4 因此要求：读回一律经真实的框架会话读，不得只断言构造出的字典。

本组因此走完整链路：真 `AgentCoreHandler` → 真 `stream_query` → 真
`create_agent_session` → 运行入口拿到会话 → 读 `session.get_envs()`。
替身只替运行入口（记录实参后回一段空流），**不替会话**。

## 期望值来源

- 身份四项的键名与「空白值不写键」：权威 `CL-8da90dd80935` 与上游 `putIfNotBlank`（`isBlank`）。
- 部署层键盖过会话缺省：框架读 `_execute_timeout`，内置缺省 60（0.1.16／0.1.17.post1 实测读数，详设 §4.2.1）。
- 快照键名 `conversationId`／`messages`／`userId`／`spaceId`／`tenantId`／`stream`／`metadata`：
  逐字对 Java 对 `ServeRequest` 的 Jackson 序列化（详设 §2.3.2），不取自本实现的实现。
- 开关缺省为假：上游 `request-context.enabled` 的缺省 `false`（详设 §6.2）。

这些值都不由被测实现的返回值反推；每一条都写明改了哪处会让它红。
"""
from __future__ import annotations

import json
from typing import Any, Optional

import pytest

from agent_runtime.adapters.outbound.agentcore.handler import (
    REQUEST_CONTEXT_ENV_KEY,
    AgentCoreHandler,
)
from agent_runtime.domain.context import ServeRequest

#: 框架会话里该键的内置缺省（0.1.16／0.1.17.post1 实测，详设 §4.2.1）。部署层不设它时读到的就是它。
_FRAMEWORK_DEFAULT_EXECUTE_TIMEOUT = 60


class _Card:
    """智能体卡片替身：只带 `id`，够 `create_agent_session` 的 `pre_run()` 用。"""

    def __init__(self, agent_id: str) -> None:
        self.id = agent_id


class _Agent:
    def __init__(self, agent_id: str) -> None:
        self.card = _Card(agent_id)


class _ResourceMgr:
    """资源管理器替身：按标识答一个稳定实例（与仓内 `add_agent(card, lambda: agent)` 同形）。"""

    def __init__(self, agent_id: str) -> None:
        self._agent = _Agent(agent_id)

    async def get_agent(self, agent_id: str) -> object:
        return self._agent


class _RecordingRunner:
    """运行入口替身：记下 `session`／`envs` 实参，回一段空流。

    **它不替会话**：会话是真 `create_agent_session` 建出来的，本替身只是把它转手，
    判据随后在同一个会话对象上读回。这条分工使「处理器建了会话但没带 envs」也能被判红。
    """

    def __init__(self, agent_id: str, *, with_card: bool = True) -> None:
        self.resource_mgr = _ResourceMgr(agent_id) if with_card else None
        self.calls: list[dict[str, Any]] = []

    async def run_agent_streaming(self, agent_id: str, payload: Any, **kwargs: Any):
        self.calls.append({"agent_id": agent_id, "payload": payload, "kwargs": kwargs})
        return
        yield  # pragma: no cover  使本方法成为异步生成器

    async def run_workflow_streaming(self, agent_id: str, payload: Any, **kwargs: Any):
        self.calls.append({"agent_id": agent_id, "payload": payload, "kwargs": kwargs})
        return
        yield  # pragma: no cover


async def _drain(stream) -> list[Any]:
    return [chunk async for chunk in stream]


def _request(**overrides: Any) -> ServeRequest:
    base = dict(
        conversation_id="conv-1",
        user_id="user-1",
        space_id="space-1",
        tenant_id="tenant-1",
    )
    base.update(overrides)
    return ServeRequest.of_text("hello", **base)


async def _session_after_run(
    handler: AgentCoreHandler, request: ServeRequest
) -> tuple[Any, dict[str, Any]]:
    """跑一遍 `stream_query`，返回（真会话，运行入口收到的 kwargs）。"""
    await _drain(handler.stream_query(request))
    runner = handler._runner
    assert runner.calls, "运行入口没有被调用，判据无从读回"
    kwargs = runner.calls[-1]["kwargs"]
    session = kwargs.get("session")
    assert session is not None, "处理器没有建出框架会话（openjiuwen 未装或走了裸环境分支）"
    return session, kwargs


@pytest.mark.asyncio
async def test_v01_identity_and_deployment_envs_reach_the_framework_session():
    """V01：开关打开时，身份四项与部署层键都进会话，且部署层键盖过会话缺省。

    **能红的改法**：给 `create_agent_session` 去掉 `envs` 实参（会话里没有身份键、
    `_execute_timeout` 回到 60）；或只送身份、丢部署层（`_execute_timeout` 回到 60）。
    """
    runner = _RecordingRunner("agent-1")
    handler = AgentCoreHandler(agent_id="agent-1", runner=runner, envs={"_execute_timeout": 7})
    handler.set_request_context(True)

    session, _kwargs = await _session_after_run(handler, _request())
    envs = session.get_envs()

    assert envs["conversation_id"] == "conv-1"
    assert envs["user_id"] == "user-1"
    assert envs["space_id"] == "space-1"
    assert envs["tenant_id"] == "tenant-1"
    assert envs["_execute_timeout"] == 7, "部署层键必须盖过会话内置缺省（60）"
    assert session.get_env("_execute_timeout") == 7


@pytest.mark.asyncio
async def test_v01_request_layer_wins_over_deployment_layer():
    """两层同键时请求层胜（详设 §4.2.1「请求侧覆盖」）。

    实际两层的键不重叠，这条是防御性约定；但**次序写反**在部署层设过同名字段时就是
    真缺陷：宿主的部署层 `user_id` 会盖掉本次请求的用户，身份就错了。

    **能红的改法**：`_compose_envs` 里把部署层放到请求层之后合并。
    """
    runner = _RecordingRunner("agent-1")
    handler = AgentCoreHandler(
        agent_id="agent-1",
        runner=runner,
        envs={"_execute_timeout": 7, "user_id": "deploy-user"},
    )
    handler.set_request_context(True)

    session, _kwargs = await _session_after_run(handler, _request())
    assert session.get_envs()["user_id"] == "user-1", "同键时请求层必须胜出"


@pytest.mark.asyncio
async def test_v05_blank_identity_values_are_not_written_into_the_session():
    """V05：空白身份不写键（照 Java `isBlank`），不是写成空串。

    **能红的改法**：把 `_request_envs` 的空白判断去掉，会话里就会出现值为空串的 `user_id`。
    """
    runner = _RecordingRunner("agent-1")
    handler = AgentCoreHandler(agent_id="agent-1", runner=runner)
    handler.set_request_context(True)

    request = _request(user_id="   ", space_id="", tenant_id="tenant-1")
    session, _kwargs = await _session_after_run(handler, request)
    envs = session.get_envs()

    assert "user_id" not in envs, f"空白用户标识不该写键，实得 {envs.get('user_id')!r}"
    assert "space_id" not in envs, f"空空间标识不该写键，实得 {envs.get('space_id')!r}"
    assert envs["tenant_id"] == "tenant-1"


@pytest.mark.asyncio
async def test_v05_no_env_at_all_means_no_envs_argument():
    """V05 第二组：身份全空白、构造不带 `envs` 时，运行入口不收 `envs`，会话只有快照。

    **能红的改法**：`_compose_envs` 恒回非空字典（例如预先塞一个固定键），
    运行入口就会多一个空环境的实参；或 `_session_envs` 在合成结果为空时返回 `{}`
    而不是 `None`，会话构造的实参形态随之改变。
    """
    runner = _RecordingRunner("agent-1")
    handler = AgentCoreHandler(agent_id="agent-1", runner=runner)
    handler.set_request_context(True)

    request = ServeRequest.of_text("hello")
    session, kwargs = await _session_after_run(handler, request)
    envs = session.get_envs()

    assert "envs" not in kwargs, f"身份全空白且无部署层时不该给运行入口 envs 实参，实得 {kwargs.get('envs')!r}"
    assert set(envs) & {"conversation_id", "user_id", "space_id", "tenant_id"} == set()
    assert REQUEST_CONTEXT_ENV_KEY in envs, "快照仍应进会话，即使其余环境为空"


@pytest.mark.asyncio
async def test_v11_switch_off_keeps_the_session_untouched():
    """V11：开关关闭（缺省）时会话内容与引入前逐字相同。

    **能红的改法**：开关为假时仍把 `_session_envs` 的结果送进会话——会话里会出现身份键，
    `_execute_timeout` 也不再是缺省 60（若部署层设过它）。
    """
    runner = _RecordingRunner("agent-1")
    handler = AgentCoreHandler(agent_id="agent-1", runner=runner, envs={"_execute_timeout": 7})
    # 不调 set_request_context，即缺省关闭
    explicit_off = AgentCoreHandler(
        agent_id="agent-1", runner=_RecordingRunner("agent-1"), envs={"_execute_timeout": 7}
    )
    explicit_off.set_request_context(False)

    session, kwargs = await _session_after_run(handler, _request())
    envs = session.get_envs()

    for key in ("conversation_id", "user_id", "space_id", "tenant_id", REQUEST_CONTEXT_ENV_KEY):
        assert key not in envs, f"开关关闭时不应出现 {key}，实得 {envs.get(key)!r}"
    assert envs["_execute_timeout"] == _FRAMEWORK_DEFAULT_EXECUTE_TIMEOUT, (
        "开关关闭时部署层键不该生效（会话仍是内置缺省）"
    )
    # 运行入口的 `envs` 实参照旧给（详设 §4.2.1「运行入口的 envs 实参：不改，保留」）：
    # 帧架丢弃它，保留使替身可记录。本条的判据只看**会话**内容，不看这个实参。
    assert kwargs["envs"] == {
        "_execute_timeout": 7,
        "conversation_id": "conv-1",
        "user_id": "user-1",
        "space_id": "space-1",
        "tenant_id": "tenant-1",
    }, "开关关闭时运行入口实参仍与引入前相同（合成规则不变）"

    # 显式 `set_request_context(False)` 与「不调用」是同一件事，两组都要读回。
    session_off, kwargs_off = await _session_after_run(explicit_off, _request())
    assert kwargs_off["envs"] == kwargs["envs"]
    for key in ("conversation_id", "user_id", "space_id", "tenant_id", REQUEST_CONTEXT_ENV_KEY):
        assert key not in session_off.get_envs(), f"显式关闭时不应出现 {key}"


@pytest.mark.asyncio
async def test_v12_request_context_snapshot_matches_java_property_names():
    """V12：会话里带 `runtime.request_context`，解析后键名与值对 Java 的 Jackson 输出。

    **能红的改法**：不写快照（键缺失）；把键名写成蛇形（解析后与期望 JSON 不等）；
    漏掉 `stream` 或 `metadata` 一项。
    """
    runner = _RecordingRunner("agent-1")
    handler = AgentCoreHandler(agent_id="agent-1", runner=runner)
    handler.set_request_context(True)

    request = _request()
    request = ServeRequest(
        conversation_id="conv-1",
        user_id="user-1",
        space_id="space-1",
        tenant_id="tenant-1",
        messages=list(request.messages),
        stream=False,
        metadata={"k": "v"},
    )
    session, _kwargs = await _session_after_run(handler, request)
    snapshot_text = session.get_env(REQUEST_CONTEXT_ENV_KEY)
    assert snapshot_text, "开关打开时请求快照必须进会话"

    snapshot = json.loads(snapshot_text)
    assert snapshot["conversationId"] == "conv-1"
    assert snapshot["userId"] == "user-1"
    assert snapshot["spaceId"] == "space-1"
    assert snapshot["tenantId"] == "tenant-1"
    assert snapshot["stream"] is False
    assert snapshot["metadata"] == {"k": "v"}
    assert snapshot["messages"] == list(request.messages)
    assert set(snapshot) == {
        "conversationId",
        "messages",
        "userId",
        "spaceId",
        "tenantId",
        "stream",
        "metadata",
    }, "快照字段集必须与 Java 逐字一致（多一个少一个都不算对齐）"


@pytest.mark.asyncio
async def test_v09_without_card_branch_also_carries_envs():
    """V09（无卡片分支）：工作流入口走的这一支同样要带执行环境。

    **能红的改法**：只给「有卡片」那个分支传 `envs`（详设 §12.2 的变异 m2）——工作流内
    组件就读不到身份与部署层键。本判据走的是替身运行器没有资源管理器的形态，
    正是 `_agent_card()` 取不到卡片的那一支。
    """
    runner = _RecordingRunner("agent-1", with_card=False)
    handler = AgentCoreHandler(agent_id="agent-1", runner=runner, envs={"_execute_timeout": 7})
    handler.set_request_context(True)

    session, _kwargs = await _session_after_run(handler, _request())
    envs = session.get_envs()
    assert envs["conversation_id"] == "conv-1"
    assert envs["_execute_timeout"] == 7


@pytest.mark.asyncio
async def test_v12_snapshot_of_parts_and_bytes_matches_java_json():
    """V12 第三腿：带 parts 与 bytes 的请求同样能编码，折法与 Java 的 Jackson 输出一致。

    **这一腿来自实测缺陷**：M-env3（关掉开关判断）预跑时 FEAT-036 的 parts 用例与 REST
    multipart 用例连带转红——它们的 `messages` 带 `MessagePart`、元数据带 `bytes`，
    直接 `json.dumps` 必抛 `TypeError`，打开开关后这些请求会系统性失败。Java 侧
    `ObjectMapper` 对 `byte[]` 输出 base64、对 Map 原样展开，从不失败，本侧必须同形。

    **能红的改法**：去掉 `default=self._snapshot_json_default`（回到 `TypeError`）；
    或把 bytes 编码成 `str(bytes)` 而不是 base64（与 Java 输出不等）。
    """
    from agent_runtime.domain.message_part import MessagePart

    runner = _RecordingRunner("agent-1")
    handler = AgentCoreHandler(agent_id="agent-1", runner=runner)
    handler.set_request_context(True)

    request = ServeRequest(
        conversation_id="conv-1",
        user_id="user-1",
        messages=[
            {
                "role": "user",
                "content": "看图",
                "parts": [MessagePart(kind="image", raw=b"\x89PNG", media_type="image/png")],
            }
        ],
        metadata={"blob": b"\x00\x01"},
    )
    session, _kwargs = await _session_after_run(handler, request)
    snapshot = json.loads(session.get_env(REQUEST_CONTEXT_ENV_KEY))

    part = snapshot["messages"][0]["parts"][0]
    assert part["raw"] == "iVBORw==", "bytes 必须按 base64 编码（Jackson 对 byte[] 的缺省行为）"
    assert part["media_type"] == "image/png"
    assert snapshot["metadata"]["blob"] == "AAE=", "元数据里的 bytes 同样按 base64"


@pytest.mark.asyncio
async def test_v12_snapshot_encode_failure_raises_runtime_error(caplog):
    """快照编码失败抛 `RuntimeError`（对应上游 `IllegalStateException`），且消息不带请求内容。

    **能红的改法**：让 `TypeError` 直接漏出去（异常类型变了），或把快照内容拼进消息
    （请求正文进异常，违 §9）。
    """
    runner = _RecordingRunner("agent-1")
    handler = AgentCoreHandler(agent_id="agent-1", runner=runner)
    handler.set_request_context(True)

    request = ServeRequest(
        conversation_id="conv-1",
        messages=[],
        metadata={"bad": object()},
    )
    with pytest.raises(RuntimeError) as excinfo:
        await _drain(handler.stream_query(request))
    assert str(excinfo.value) == "Failed to encode request context"
    assert "conv-1" not in str(excinfo.value)
    # 日志同样不得记请求内容（详设 §9）：异常链里能带出的只有异常类型，不带快照的键值。
    assert "conv-1" not in caplog.text


def test_v11_switch_defaults_to_off():
    """开关缺省为假：不调 `set_request_context` 时字段就是假（对应上游缺省 false）。"""
    handler = AgentCoreHandler(agent_id="agent-1", runner=_RecordingRunner("agent-1"))
    assert handler._request_context_enabled is False
    handler.set_request_context(True)
    assert handler._request_context_enabled is True


def test_v01_run_kwargs_shapes_are_unchanged() -> None:
    """`_run_kwargs` 的既有对外形态不变：只给请求时只有 `envs`，只给会话时只有 `session`。"""
    handler = AgentCoreHandler(agent_id="agent-1", runner=_RecordingRunner("agent-1"))
    kwargs = handler._run_kwargs(request=_request())
    assert kwargs == {
        "envs": {
            "conversation_id": "conv-1",
            "user_id": "user-1",
            "space_id": "space-1",
            "tenant_id": "tenant-1",
        }
    }
    kwargs_with_session: Optional[dict[str, Any]] = handler._run_kwargs(session="S")
    assert kwargs_with_session == {"session": "S"}


@pytest.mark.asyncio
async def test_v06_stub_runner_receives_the_real_session_and_the_same_envs_argument():
    """V06：替身运行入口同时收到**真会话**（`get_env("user_id")` 为 `u1`）与同一份 `envs` 实参。

    **这一组与 V01 的分工**：V01 判「会话里有什么」，本组判「运行入口拿到的是同一个会话对象，
    且实参里的合成结果与会话一致」——两条分开才判得出「会话带了 envs 但实参被换掉」这种半对的情形
    （帧架丢弃实参，只有替身能看见它）。

    **能红的改法**：`_run_kwargs` 传 `session` 时丢掉 `envs`；或会话与实参用两份不同的合成结果
    （例如实参传给会话前又被就地改写）。
    """
    runner = _RecordingRunner("agent-1")
    handler = AgentCoreHandler(agent_id="agent-1", runner=runner, envs={"_execute_timeout": 7})
    handler.set_request_context(True)

    session, kwargs = await _session_after_run(handler, _request())

    assert session.get_env("user_id") == "user-1"
    assert kwargs["session"] is session, "运行入口拿到的必须是处理器建出的那一个会话对象"
    envs = kwargs["envs"]
    assert envs["_execute_timeout"] == 7
    for key in ("conversation_id", "user_id", "space_id", "tenant_id"):
        assert session.get_env(key) == envs[key], f"会话与实参的 {key} 必须一致"


@pytest.mark.asyncio
async def test_v07_framework_unavailable_degrades_without_a_session_but_keeps_envs(monkeypatch):
    """V07：屏蔽 `openjiuwen` 的导入 → `_make_session` 返回 `None`，运行入口收不到 `session`，
    但**仍收到 `envs` 实参**。

    **为什么这条不能省**：裸环境（未装框架）是真实部署形态之一。退化只在「会话」这一侧——
    若连 `envs` 实参也一起丢，替身与其它后端就再也看不到合成结果，而那是引入本节之前的对外形态。

    **能红的改法**：`_make_session` 的导入失败分支改成抛异常；或在没有会话时把 `envs` 也去掉。
    """
    import sys

    monkeypatch.setitem(sys.modules, "openjiuwen.core.session.agent", None)
    runner = _RecordingRunner("agent-1")
    handler = AgentCoreHandler(agent_id="agent-1", runner=runner, envs={"_execute_timeout": 7})
    handler.set_request_context(True)

    session = await handler._make_session("conv-1", envs={"user_id": "u1"})  # noqa: SLF001
    assert session is None, "框架不可用时应退化为不传会话"

    await _drain(handler.stream_query(_request()))
    kwargs = runner.calls[-1]["kwargs"]
    assert "session" not in kwargs, "没有会话时不得给运行入口一个 None"
    assert kwargs["envs"]["user_id"] == "user-1", "退化只发生在会话这一侧，envs 实参照旧"
    assert kwargs["envs"]["_execute_timeout"] == 7
