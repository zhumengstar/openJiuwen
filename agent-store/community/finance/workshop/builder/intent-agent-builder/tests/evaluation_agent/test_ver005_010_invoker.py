"""VER-005 / VER-010：逐样本调用契约与载荷契约（假目标 Agent 真实 A2A 服务器）。"""

from __future__ import annotations

import json

import httpx
import pytest

from evaluation_agent.contracts import (
    PayloadContractError,
    judge_match,
    parse_prediction,
)
from evaluation_agent.execution import EvaluationRunEngine, ResultCategory
from evaluation_agent.input import build_snapshot, validate_evaluation_task
from evaluation_agent.invoker import (
    A2AProtocolNotSupportedError,
    A2ASampleInvoker,
    A2AWithAgentAppFallbackInvoker,
    AgentAppSampleInvoker,
    TechnicalInvokerError,
)
from tests.evaluation_agent.fake_target import FakeTargetAgent
from tests.evaluation_agent.feat002_helpers import (
    make_sample,
    make_task_input,
    write_catalog,
    write_testset,
)
from transport_policy import loopback_service_url


async def _run(tmp_path, fake, samples, *, run_id="run-1", constraints=None, testsets=None):
    catalog = write_catalog(tmp_path)
    locators = testsets or [write_testset(tmp_path, "ts.json", samples, testset_id="ts-1")]
    task = make_task_input(fake.rpc_url, locators, catalog, constraints=constraints)
    snapshot = await build_snapshot(validate_evaluation_task(task), tmp_path)
    engine = EvaluationRunEngine(
        workspace_root=tmp_path,
        run_id=run_id,
        invoker=A2ASampleInvoker(endpoint_url=fake.rpc_url, run_id=run_id),
        constraints=snapshot.constraints,
    )
    return await engine.run(snapshot)


async def test_ver_005_per_sample_isolated_ids_and_context_in_message(tmp_path):
    """VER-005：每样本独立 contextId/taskId；执行记录含标识/响应/耗时/分类； 多轮 Context 以消息内容传入。"""
    samples = [
        make_sample(
            "s1",
            "MARK-A 查一下账单",
            ["账单查询"],
            context=[
                {"role": "user", "content": "前文-甲-用户"},
                {"role": "agent", "content": "前文-甲-应答"},
            ],
        ),
        make_sample("s2", "MARK-B 我要转账", ["转账"]),
    ]
    behaviors = {
        "MARK-A": {"type": "labels", "labels": ["账单查询"]},
        "MARK-B": {"type": "labels", "labels": ["转账"]},
    }
    async with FakeTargetAgent(behaviors) as fake:
        outcome = await _run(tmp_path, fake, samples)

    records = {record.sample_id: record for record in outcome.records}
    assert set(records) == {"s1", "s2"}
    # 每样本独立 contextId（{run_id}::{testset_id}::{sample_id}）与 taskId
    assert records["s1"].context_id == "run-1::ts-1::s1"
    assert records["s2"].context_id == "run-1::ts-1::s2"
    assert records["s1"].task_id and records["s2"].task_id
    assert records["s1"].task_id != records["s2"].task_id
    # 目标 Agent 侧收到的确实是这两个独立 contextId
    assert {req["context_id"] for req in fake.requests} == {
        "run-1::ts-1::s1",
        "run-1::ts-1::s2",
    }
    # 执行记录：样本标识、响应、耗时、错误分类
    for record in records.values():
        assert record.category is ResultCategory.EXECUTED
        assert record.matched is True
        assert record.latency_ms > 0
        assert record.attempts == 1
        assert record.response_excerpt
    # 多轮 Context 作为消息内容传入（不依赖目标 Agent 会话记忆）
    text_a = next(req["text"] for req in fake.requests if "MARK-A" in req["text"])
    assert "前文-甲-用户" in text_a
    assert "前文-甲-应答" in text_a
    assert "MARK-A 查一下账单" in text_a
    # 无 Context 时不得用 Evaluation 私有段落标记改变待测 Agent 的原始输入。
    text_b = next(req["text"] for req in fake.requests if "MARK-B" in req["text"])
    assert text_b == "MARK-B 我要转账"


async def test_ver_005_entry_not_ready_starts_nothing(tmp_path):
    """VER-005 边界：转交入口未就绪时不开始执行任何样本。"""
    from evaluation_agent.invoker import EntryNotReadyError

    samples = [make_sample("s1", "查账单", ["账单查询"])]
    catalog = write_catalog(tmp_path)
    locator = write_testset(tmp_path, "ts.json", samples, testset_id="ts-1")
    task = make_task_input(loopback_service_url("127.0.0.1", 9, "/a2a/jsonrpc/"), [locator], catalog)
    snapshot = await build_snapshot(validate_evaluation_task(task), tmp_path)
    engine = EvaluationRunEngine(
        workspace_root=tmp_path,
        run_id="run-dead",
        invoker=A2ASampleInvoker(endpoint_url=loopback_service_url("127.0.0.1", 9, "/a2a/jsonrpc/"), run_id="run-dead"),
        constraints=snapshot.constraints,
    )
    with pytest.raises(EntryNotReadyError):
        await engine.run(snapshot)
    assert engine.records == [], "入口未就绪不得执行任何样本"


async def test_ver_010_labels_no_match_and_schema_version(tmp_path):
    """VER-010：Data Part 结构化标签与 NO_MATCH 判定正确；载荷必须含 schema_version。"""
    samples = [
        make_sample("s1", "MARK-L 查账单", ["账单查询"]),
        make_sample("s2", "MARK-N 完全无关的话", ["NO_MATCH"]),
        make_sample("s3", "MARK-P 缺版本载荷", ["账单查询"]),
    ]
    behaviors = {
        "MARK-L": {"type": "labels", "labels": ["账单查询"]},
        "MARK-N": {"type": "no_match"},
        "MARK-P": {"type": "bad_payload"},
    }
    async with FakeTargetAgent(behaviors) as fake:
        outcome = await _run(tmp_path, fake, samples)

    records = {record.sample_id: record for record in outcome.records}
    # 结构化标签按载荷契约解析
    assert records["s1"].category is ResultCategory.EXECUTED
    assert records["s1"].predicted_labels == ("账单查询",)
    assert records["s1"].no_match is False
    assert records["s1"].matched is True
    # NO_MATCH 显式标记表示与判定正确（期望 NO_MATCH 且预测 NO_MATCH）
    assert records["s2"].category is ResultCategory.EXECUTED
    assert records["s2"].no_match is True
    assert records["s2"].predicted_labels == ()
    assert records["s2"].matched is True
    # 缺 schema_version 的载荷违反契约 → 业务错误
    assert records["s3"].category is ResultCategory.BUSINESS_ERROR
    assert records["s3"].error is not None


def test_ver_010_payload_contract_unit():
    """VER-010 单元：schema_version 缺失/不兼容与 NO_MATCH 排他性的契约断言。"""
    with pytest.raises(PayloadContractError):
        parse_prediction({"labels": ["x"]})
    with pytest.raises(PayloadContractError):
        parse_prediction({"schema_version": "9.9", "labels": ["x"]})
    with pytest.raises(PayloadContractError):
        parse_prediction({"schema_version": "1.0", "labels": ["x"], "no_match": True})
    with pytest.raises(PayloadContractError):
        parse_prediction({"schema_version": "1.0"})
    prediction = parse_prediction({"schema_version": "1.0", "labels": [], "no_match": True})
    assert judge_match(prediction, ("NO_MATCH",)) is True
    assert judge_match(prediction, ("账单查询",)) is False


class _ProtocolMismatchInvoker:
    @staticmethod
    async def probe():
        return None

    @staticmethod
    def context_id_for(testset_id, sample_id):
        return f"run::{testset_id}::{sample_id}"

    @staticmethod
    async def invoke(case, *, context_id):
        raise A2AProtocolNotSupportedError("method not found")

    @staticmethod
    async def cancel_sample(*, context_id, task_id=None):
        return False

    @staticmethod
    async def aclose():
        return None


class _TechnicalFailureInvoker(_ProtocolMismatchInvoker):
    @staticmethod
    async def invoke(case, *, context_id):
        raise TechnicalInvokerError("network failure")


async def test_agent_app_fallback_only_activates_for_a2a_method_mismatch(monkeypatch):
    """-32601 分类错误才回退；回退请求保留逐样本会话标识与结构化预测契约。"""
    import evaluation_agent.invoker.a2a_invoker as invoker_module

    observed = []

    async def handler(request):
        observed.append(request)
        if request.url.path == "/health":
            return httpx.Response(200, json={"status": "healthy"})
        return httpx.Response(
            200,
            json={"prediction": {"schema_version": "1.0", "labels": ["账单查询"], "no_match": False}},
        )

    transport = httpx.MockTransport(handler)
    original_client = httpx.AsyncClient

    def client_factory(*args, **kwargs):
        return original_client(*args, transport=transport, **kwargs)

    monkeypatch.setattr(invoker_module.httpx, "AsyncClient", client_factory)
    invoker = A2AWithAgentAppFallbackInvoker(
        primary=_ProtocolMismatchInvoker(),
        fallback=AgentAppSampleInvoker(endpoint_url="https://agent.test", run_id="run"),
    )
    await invoker.probe()
    response = await invoker.invoke(make_sample("s1", "查账单", ["账单查询"]), context_id="run::ts::s1")
    await invoker.aclose()

    assert response.prediction.labels == ("账单查询",)
    assert [request.url.path for request in observed] == ["/health", "/query"]
    query = json.loads(observed[-1].content)
    assert query["conversation_id"] == "run::ts::s1"
    assert query["stream"] is False


async def test_agent_app_fallback_does_not_hide_non_protocol_failures():
    invoker = A2AWithAgentAppFallbackInvoker(
        primary=_TechnicalFailureInvoker(),
        fallback=AgentAppSampleInvoker(endpoint_url="https://agent.test", run_id="run"),
    )
    await invoker.probe()
    with pytest.raises(TechnicalInvokerError, match="network failure"):
        await invoker.invoke(make_sample("s1", "查账单", ["账单查询"]), context_id="run::ts::s1")
