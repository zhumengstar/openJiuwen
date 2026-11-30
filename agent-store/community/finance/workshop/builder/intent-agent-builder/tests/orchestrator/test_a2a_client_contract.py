"""VER-001 / VER-005（前段）：A2A 客户端封装与结构化产物转交契约。

fake A2A server 是真实 openjiuwen A2AServer（协议层非桩），记录业务载荷形状；
客户端为 ``SpecialistA2AClient`` 真实实现（a2a-sdk 1.0.0 客户端）。
"""

from __future__ import annotations

from types import SimpleNamespace

import pytest
from finance_builder_base.contracts import ResourceKind

from orchestrator.a2a import (
    DownstreamCallFailedError,
    DownstreamNotReadyError,
    DownstreamState,
    DownstreamTechnicalError,
    IncompleteMaterialsError,
    IncompleteResultError,
    SpecialistA2AClient,
)
from orchestrator.config import DownstreamAgentEndpoint, DownstreamAgentsSection
from orchestrator.session.state import (
    AGENT_ID_DATA_FACTORY,
    AGENT_ID_EVALUATION,
    AGENT_ID_INTENT_AGENT_DEVELOPER,
    AGENT_ID_INTENT_INGESTION,
)

_AGENT_ATTRS = {
    AGENT_ID_INTENT_INGESTION: "intent_ingestion",
    AGENT_ID_DATA_FACTORY: "data_factory",
    AGENT_ID_INTENT_AGENT_DEVELOPER: "intent_agent_developer",
    AGENT_ID_EVALUATION: "evaluation",
}


def _endpoints(mapping: dict[str, object]) -> DownstreamAgentsSection:
    return DownstreamAgentsSection.model_validate({attr: {"url": fake.interface_url} for attr, fake in mapping.items()})


def test_client_uses_downstream_timeout_from_deployment_config() -> None:
    config = SimpleNamespace(
        trusted_channel=SimpleNamespace(token_env="ORCHESTRATOR_TOKEN"),
        downstream_agents=DownstreamAgentsSection(request_timeout_seconds=600),
    )

    client = SpecialistA2AClient.from_config(config, environ={})

    assert client.timeout == 600


async def test_ver001_calls_carry_goal_materials_context_and_distinct_task_ids(fake_agent_factory, provisioned_token):
    """VER-001：四类 Agent 调用携带目标/材料相对引用/会话关联与独立 taskId。"""
    fakes = {attr: fake_agent_factory(agent_id) for agent_id, attr in _AGENT_ATTRS.items()}
    async with (
        fakes["intent_ingestion"],
        fakes["data_factory"],
        fakes["intent_agent_developer"],
        fakes["evaluation"],
    ):
        client = SpecialistA2AClient(endpoints=_endpoints(fakes), token=provisioned_token)
        seen_task_ids: set[str] = set()
        for agent_id, attr in _AGENT_ATTRS.items():
            event = await client.call(
                agent_id,
                goal="校验 Intent 层级并给出标准清单",
                material_refs=["materials/intents.csv", "https://example.com/spec.yaml"],
                session_id="bs-ver001",
            )
            assert event.state is DownstreamState.COMPLETED
            assert event.task_id and event.task_id not in seen_task_ids, "每次调用必须是独立 taskId"
            seen_task_ids.add(event.task_id)
            payload = fakes[attr].received[-1]
            assert payload["query"] == "校验 Intent 层级并给出标准清单"
            assert payload["sessionId"] == "bs-ver001", "contextId=Builder Session"
            locators = [ref["locator"] for ref in payload["material_refs"]]
            assert "materials/intents.csv" in locators
            assert "https://example.com/spec.yaml" in locators
            if agent_id == AGENT_ID_DATA_FACTORY:
                assert payload["workspace_paths"] == ["materials/intents.csv"]
            else:
                assert "workspace_paths" not in payload
        # 同 Agent 再次调用仍是全新独立 taskId
        again = await client.call(AGENT_ID_EVALUATION, goal="复测", session_id="bs-ver001")
        assert again.task_id not in seen_task_ids
        await client.aclose()


async def test_ver001_structured_handover_shapes(fake_agent_factory, provisioned_token):
    """VER-001：结构化产物（相对路径/URL/Data Part）校验转交，不解析自然语言。"""
    fake = fake_agent_factory(AGENT_ID_DATA_FACTORY)
    async with fake:
        client = SpecialistA2AClient(endpoints=_endpoints({"data_factory": fake}), token=provisioned_token)
        event = await client.call(AGENT_ID_DATA_FACTORY, goal="合成数据", session_id="bs-ver001b")
        await client.aclose()
    refs = {ref.locator: ref for ref in event.handover.refs}
    assert refs["agents/a1/out/report.json"].kind is ResourceKind.WORKSPACE_PATH
    assert refs["https://example.com/spec.yaml"].kind is ResourceKind.HTTP
    assert event.handover.data_parts == [{"accuracy": 0.9}]
    # text Part 只作用户可读摘要，绝不产生结果引用（不解析自然语言衔接）
    assert event.handover.notes == ["fake 处理完成"]
    assert event.text == "fake 处理完成"


async def test_data_factory_lineage_operation_is_carried_as_data_part(fake_agent_factory, provisioned_token):
    fake = fake_agent_factory(AGENT_ID_DATA_FACTORY)
    async with fake:
        client = SpecialistA2AClient(endpoints=_endpoints({"data_factory": fake}), token=provisioned_token)
        await client.call(
            AGENT_ID_DATA_FACTORY,
            goal="修订受影响数据",
            material_refs=["requirements/catalog.csv", "testsets/dataset.json"],
            session_id="bs-lineage-operation",
            extra_metadata={"data_part": {"lineage_operation": "reconcile_affected_data"}},
        )
        await client.aclose()

    payload = fake.received[-1]
    assert payload["data_part"] == {"lineage_operation": "reconcile_affected_data"}


async def test_ver005_incomplete_materials_rejected_before_dispatch(fake_agent_factory, provisioned_token):
    """VER-005 前段：材料不完整（空目标/非法引用）派发前明确拒绝。"""
    fake = fake_agent_factory(AGENT_ID_INTENT_INGESTION)
    async with fake:
        client = SpecialistA2AClient(endpoints=_endpoints({"intent_ingestion": fake}), token=provisioned_token)
        with pytest.raises(IncompleteMaterialsError):
            await client.call(AGENT_ID_INTENT_INGESTION, goal="  ", session_id="bs-x")
        with pytest.raises(IncompleteMaterialsError):
            await client.call(
                AGENT_ID_INTENT_INGESTION,
                goal="处理",
                material_refs=["../escape.csv"],
                session_id="bs-x",
            )
        with pytest.raises(IncompleteMaterialsError):
            await client.call(
                AGENT_ID_INTENT_INGESTION,
                goal="处理",
                material_refs=["D:/abs/path.csv"],
                session_id="bs-x",
            )
        await client.aclose()
    assert fake.received == [], "材料不完整不得派发任何请求"


async def test_ver005_downstream_not_ready_is_explicit(provisioned_token):
    """VER-005 前段：下游未就绪（未部署/不可达/未知 Agent）是明确错误。"""
    client = SpecialistA2AClient(endpoints=DownstreamAgentsSection())
    # 未部署（配置段无静态地址）
    with pytest.raises(DownstreamNotReadyError) as missing:
        await client.call(AGENT_ID_EVALUATION, goal="评测", session_id="bs-x")
    assert missing.value.detail.code == "orchestrator.a2a_agent_not_deployed"
    # 未知 Agent 标识
    with pytest.raises(DownstreamNotReadyError):
        await client.call("not-an-agent", goal="x", session_id="bs-x")
    # 已配置但不可达（探活失败）
    offline = SpecialistA2AClient(
        endpoints=DownstreamAgentsSection(evaluation=DownstreamAgentEndpoint(url="http://127.0.0.1:1/a2a/jsonrpc/")),
        request_timeout_seconds=2.0,
    )
    with pytest.raises(DownstreamNotReadyError) as offline_error:
        await offline.call(AGENT_ID_EVALUATION, goal="评测", session_id="bs-x")
    assert offline_error.value.detail.code == "orchestrator.a2a_agent_not_ready"
    await offline.aclose()


async def test_ver005_failed_task_is_explicit_not_success(fake_agent_factory, provisioned_token):
    """VER-005：下游 Task 失败如实上抛，不伪装为业务成功。"""
    fake = fake_agent_factory(
        AGENT_ID_EVALUATION,
        script=lambda payload: [{"status": "failed", "text": "评测执行失败"}],
    )
    async with fake:
        client = SpecialistA2AClient(endpoints=_endpoints({"evaluation": fake}), token=provisioned_token)
        with pytest.raises(DownstreamCallFailedError) as failed:
            await client.call(AGENT_ID_EVALUATION, goal="评测", session_id="bs-x")
        await client.aclose()
    assert failed.value.detail.code == "orchestrator.a2a_task_failed"
    assert "评测执行失败" in str(failed.value)


async def test_ver005_text_only_completed_is_incomplete_not_success(fake_agent_factory, provisioned_token):
    """VER-001/005 回归（评审 Major 1）：仅文本的 COMPLETED 拒绝为输出不完整。

    真实 fake A2A server 走真实协议路径返回 ``completed`` + 纯文本 artifact；
    客户端不得视为成功结果，错误码与业务失败/技术失败明确区分。
    """
    fake = fake_agent_factory(
        AGENT_ID_DATA_FACTORY,
        script=lambda payload: [{"status": "completed", "text": "done"}],
    )
    async with fake:
        client = SpecialistA2AClient(endpoints=_endpoints({"data_factory": fake}), token=provisioned_token)
        with pytest.raises(IncompleteResultError) as incomplete:
            await client.call(AGENT_ID_DATA_FACTORY, goal="合成数据", session_id="bs-text-only")
        await client.aclose()
    assert incomplete.value.detail.code == "orchestrator.a2a_result_incomplete"
    # 与业务失败、技术失败明确区分
    assert not isinstance(incomplete.value, DownstreamCallFailedError)
    assert not isinstance(incomplete.value, DownstreamTechnicalError)


async def test_trusted_channel_token_required(fake_agent_factory, provisioned_token):
    """信任边界复用：不带 provisioning token 的调用被受信通道拒绝，不得到达业务层。"""
    fake = fake_agent_factory(AGENT_ID_EVALUATION)  # 默认挂受信通道中间件
    async with fake:
        client = SpecialistA2AClient(endpoints=_endpoints({"evaluation": fake}), token=None)
        # AgentCard 发现路由豁免（可探活），但 message/stream 无 token 被 401 拒绝。
        with pytest.raises(DownstreamTechnicalError):
            await client.call(AGENT_ID_EVALUATION, goal="评测", session_id="bs-x")
        await client.aclose()
    assert fake.received == [], "未鉴权请求不得到达业务 handler"
