"""FEAT-004 / T002（TEST-002）：Orchestrator 评测派发载荷组装契约。

DF-01 修复：``decision/loop.py`` 的评测派发携带按 FEAT-002 契约组装的
``evaluation_task`` 结构化输入——待测产物引用（决策动作）、测试集（Data
Factory 结果槽位 / 用户材料 ``testsets/``）、清单（Intent Ingestion 结果槽位 /
用户材料 ``requirements/``）、目标入口（运行控制转交的健康入口）；规则与开关
无结构化来源时省略（Evaluation 应用默认规则）。

只组装已确认材料：工作上下文缺测试集/清单引用时对应键省略（不伪造默认材料），
Evaluation 输入校验如实反问（INPUT_REQUIRED 既有 clarify 链路）。
"""

from __future__ import annotations

import asyncio
import hashlib

from evaluation_agent.input import validate_evaluation_task
from orchestrator.assembly import assemble
from orchestrator.config import OrchestratorDeploymentConfig
from orchestrator.decision import ScriptedDecisionEngine
from tests.orchestrator.conftest import (
    CREDENTIAL_ENV,
    PROVISIONING_TOKEN,
    PROVISIONING_TOKEN_ENV,
    FakeSpecialistAgent,
    downstream_section,
    free_port,
)
from tests.orchestrator.test_decision_loop import FakeRunControl

ARTIFACT_REF = {"kind": "workspace-path", "locator": "agents/dev/out/agent-v1"}

_FAST_CONFIG = {
    "max_concurrency": 2,
    "sample_timeout_seconds": 5.0,
    "transient_retry_backoff_seconds": 0.05,
}


def _orchestrator_config(tmp_path, fakes) -> OrchestratorDeploymentConfig:
    app_port, a2a_port = free_port(), free_port()
    return OrchestratorDeploymentConfig.model_validate(
        {
            "agent": {"id": "orchestrator", "name": "orchestrator", "version": "0.1.1"},
            "listen": {"host": "127.0.0.1", "port": app_port},
            "a2a": {"interface_url": f"http://127.0.0.1:{a2a_port}/a2a/jsonrpc/"},
            "persistence": {
                "state_root": str(tmp_path / "state"),
                "checkpointer_type": "persistence",
                "db_type": "sqlite",
            },
            "workspace_root": str(tmp_path / "orch-workspace"),
            "credentials": {"llm_api_key": {"env": CREDENTIAL_ENV, "required": True}},
            "downstream_agents": downstream_section(fakes),
        }
    )


def _refs_script(locators: list[str], *, data: dict | None = None):
    """fake 专业 Agent 脚本：完成终态携带工作区相对引用（写入结果槽位）。"""

    def _script(payload):
        from openjiuwen.core.single_agent.schema.agent_result import Artifact, Part

        artifacts = [
            Artifact(
                artifactId=f"ref-{index}",
                name="result",
                parts=[Part(url=locator)],
            )
            for index, locator in enumerate(locators)
        ]
        if data is not None:
            artifacts.append(
                Artifact(
                    artifactId="structured-result",
                    name="result-data",
                    parts=[Part(data=data)],
                )
            )
        return [
            {
                "status": "completed",
                "artifacts": artifacts,
            }
        ]

    return _script


def _plain(value):
    """metadata 经 transformer 以 protobuf 值合入载荷（0.1.16 实测形状），统一解码。"""
    import json

    from google.protobuf import json_format
    from google.protobuf.struct_pb2 import Struct, Value

    if isinstance(value, (Struct, Value)):
        return json.loads(json_format.MessageToJson(value))
    return value


async def _run_query(instance, session_id: str, text: str, workspace) -> list[dict]:
    chunks: list[dict] = []
    async for chunk, _last in instance.handle_query(
        [{"role": "user", "content": text}],
        session_id,
        asyncio.Event(),
        workspace_root=str(workspace),
    ):
        chunks.append(chunk)
    return chunks


async def test_dispatch_carries_contract_evaluation_task(tmp_path, monkeypatch):
    """TEST-002：派发载荷携带经 FEAT-002 校验通过的 evaluation_task（VER-001 中段）。

    测试集/清单经真实写回链路进入结果槽位（fake 下游结构化引用 → Session
    State），派发时组装进 ``evaluation_task`` 并被真实 Evaluation 输入校验
    （``validate_evaluation_task``）接受。
    """
    monkeypatch.setenv(CREDENTIAL_ENV, "sk-dispatch-test")
    monkeypatch.setenv(PROVISIONING_TOKEN_ENV, PROVISIONING_TOKEN)
    catalog_locator = "requirements/catalog.json"
    testset_locators = ["testsets/ts-1.json", "testsets/ts-2.json"]
    catalog_content = '{"intents":["transfer"]}'
    catalog_sha256 = hashlib.sha256(catalog_content.encode("utf-8")).hexdigest()
    fakes = {
        "intent_ingestion": FakeSpecialistAgent(
            agent_id="intent-ingestion",
            port=free_port(),
            script=_refs_script([catalog_locator]),
        ),
        "data_factory": FakeSpecialistAgent(
            agent_id="data-factory",
            port=free_port(),
            script=_refs_script(
                testset_locators,
                data={
                    "pipeline_result": {
                        "catalog_alignment": {
                            "status": "aligned",
                            "current_catalog": {"sha256": catalog_sha256},
                        }
                    }
                },
            ),
        ),
        "intent_agent_developer": FakeSpecialistAgent(agent_id="intent-agent-developer", port=free_port()),
        "evaluation": FakeSpecialistAgent(agent_id="evaluation", port=free_port()),
    }
    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "整理标准 Intent 清单",
            },
            {
                "kind": "call_agent",
                "target_agent": "data-factory",
                "goal": "生成评测测试集",
            },
            {"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF},
        ]
    )
    config = _orchestrator_config(tmp_path, fakes)
    run_control = FakeRunControl()
    assembly = await assemble(
        config,
        instance_overrides={"decision_engine": engine, "run_control": run_control},
    )
    workspace = tmp_path / "workspace"
    (workspace / "requirements").mkdir(parents=True)
    (workspace / catalog_locator).write_text(catalog_content, encoding="utf-8")
    (workspace / "testsets").mkdir()
    (workspace / "testsets" / "catalog_alignment_report.json").write_text(
        '{"status":"aligned","current_catalog":'
        + '{"locator":"requirements/catalog.json","sha256":"'
        + catalog_sha256
        + '"}}',
        encoding="utf-8",
    )
    async with (
        fakes["intent_ingestion"],
        fakes["data_factory"],
        fakes["evaluation"],
    ):
        await _run_query(assembly.instance, "bs-dispatch", "构建并评测", workspace)

    received = fakes["evaluation"].received
    assert len(received) == 1, "评测派发未到达 Evaluation"
    payload = received[0]
    # 既有转交字段保持（加法式扩展，不回退既有语义）。
    assert _plain(payload["evaluation_run_id"])
    assert _plain(payload["launched_entry"])["a2a_rpc_url"]
    # evaluation_task 经 FEAT-002 真实输入校验通过。
    task = _plain(payload.get("evaluation_task"))
    assert isinstance(task, dict), "派发载荷缺少 evaluation_task 结构化输入"
    validated = validate_evaluation_task(task)
    assert {ref["locator"] for ref in task["testsets"]} == set(testset_locators)
    assert task["intent_catalog"]["locator"] == catalog_locator
    assert len(validated.agents) == 1
    assert validated.agents[0].source.kind == "workspace-path"
    assert validated.agents[0].source.locator == ARTIFACT_REF["locator"]
    # 目标入口 = 运行控制转交的健康入口（fake 桥固定入口）。
    assert task["target_endpoint"] == "http://127.0.0.1:9/a2a/jsonrpc/"
    # 规则与开关无结构化来源：省略（Evaluation 应用有版本号的默认规则）。
    assert "acceptance_rules" not in task
    assert "switches" not in task


async def test_dispatch_omits_missing_materials_instead_of_fabricating(tmp_path, monkeypatch):
    """材料缺失：不伪造默认材料，也不绕过 lineage 门禁而分发。"""
    monkeypatch.setenv(CREDENTIAL_ENV, "sk-dispatch-test")
    monkeypatch.setenv(PROVISIONING_TOKEN_ENV, PROVISIONING_TOKEN)
    fakes = {
        "intent_ingestion": FakeSpecialistAgent(agent_id="intent-ingestion", port=free_port()),
        "data_factory": FakeSpecialistAgent(agent_id="data-factory", port=free_port()),
        "intent_agent_developer": FakeSpecialistAgent(agent_id="intent-agent-developer", port=free_port()),
        "evaluation": FakeSpecialistAgent(agent_id="evaluation", port=free_port()),
    }
    engine = ScriptedDecisionEngine([{"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF}])
    config = _orchestrator_config(tmp_path, fakes)
    run_control = FakeRunControl()
    assembly = await assemble(
        config,
        instance_overrides={"decision_engine": engine, "run_control": run_control},
    )
    workspace = tmp_path / "workspace"
    workspace.mkdir()
    async with fakes["evaluation"]:
        await _run_query(assembly.instance, "bs-dispatch-empty", "评测", workspace)

    assert fakes["evaluation"].received == []


# ------------------------------------------- 材料类型归属规则（PR #28 复审 Major）


def _state_with_refs(
    *,
    material_refs: list[dict] | None = None,
    data_factory_refs: list[dict] | None = None,
    ingestion_refs: list[dict] | None = None,
):
    """直接构造携带引用的 Session State（assemble_evaluation_task 单元输入）。"""
    from orchestrator.session.state import AgentResultRefs, SessionState

    return SessionState(
        session_id="bs-unit-materials",
        material_refs=material_refs or [],
        agent_result_refs=AgentResultRefs(
            data_factory=data_factory_refs or [],
            intent_ingestion=ingestion_refs or [],
        ),
    )


def _assemble(state):
    from finance_builder_base.contracts import ResourceRef

    from orchestrator.decision.loop import assemble_evaluation_task

    return assemble_evaluation_task(
        state,
        artifact_ref=ResourceRef.model_validate(ARTIFACT_REF),
        target_endpoint="http://127.0.0.1:9/a2a/jsonrpc/",
    )


def test_evaluation_task_preserves_runtime_agent_app_endpoint():
    """运行控制的可信 AgentApp 地址以可选字段交接，不从 A2A 地址推导。"""
    from finance_builder_base.contracts import ResourceRef

    from orchestrator.decision.loop import assemble_evaluation_task

    task = assemble_evaluation_task(
        _state_with_refs(),
        artifact_ref=ResourceRef.model_validate(ARTIFACT_REF),
        target_endpoint="http://127.0.0.1:9001/a2a/jsonrpc/",
        agent_app_endpoint="http://127.0.0.1:9000",
    )
    assert task["target_endpoint"] == "http://127.0.0.1:9001/a2a/jsonrpc/"
    assert task["agent_app_endpoint"] == "http://127.0.0.1:9000"


def test_slot_url_follows_slot_type_not_double_classified():
    """URL 经结果槽位获得类型归属：Data Factory 槽位 URL → 测试集（不进清单）， Intent Ingestion 槽位 URL → 清单（不进测试集）。"""
    testset_url = "https://example.test/testsets/ts-remote.json"
    catalog_url = "https://example.test/catalog.json"
    state = _state_with_refs(
        data_factory_refs=[{"kind": "http", "locator": testset_url}],
        ingestion_refs=[{"kind": "http", "locator": catalog_url}],
    )
    task = _assemble(state)
    assert [ref["locator"] for ref in task["testsets"]] == [testset_url]
    assert task["testsets"][0]["kind"] == "url"
    assert task["intent_catalog"]["locator"] == catalog_url
    assert task["intent_catalog"]["kind"] == "url"
    # 不交叉归类：清单 URL 不出现在测试集中，测试集 URL 不成为清单。
    assert catalog_url not in [ref["locator"] for ref in task["testsets"]]
    assert task["intent_catalog"]["locator"] != testset_url


def test_bare_user_url_is_not_classified_into_either_kind():
    """用户裸 HTTP URL 不做类型猜测：testsets 与 intent_catalog 均不收录。"""
    state = _state_with_refs(material_refs=[{"kind": "http", "locator": "https://example.test/catalog.json"}])
    task = _assemble(state)
    assert "testsets" not in task
    assert "intent_catalog" not in task


def test_user_workspace_materials_classified_by_prefix():
    """工作区用户材料仍按 testsets/、requirements/ 前缀归类（既有行为保持）。"""
    state = _state_with_refs(
        material_refs=[
            {"kind": "workspace-path", "locator": "testsets/ts-user.json"},
            {"kind": "workspace-path", "locator": "requirements/catalog-user.json"},
            {"kind": "workspace-path", "locator": "agents/other/artifact"},
        ]
    )
    task = _assemble(state)
    assert [ref["locator"] for ref in task["testsets"]] == ["testsets/ts-user.json"]
    assert task["intent_catalog"]["locator"] == "requirements/catalog-user.json"
