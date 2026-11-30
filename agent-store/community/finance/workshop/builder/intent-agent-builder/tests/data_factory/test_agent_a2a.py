"""FEAT-009 agent entry + A2A receiver (Agent Message alignment)."""

from __future__ import annotations

import asyncio
import json
import uuid
from pathlib import Path

import pytest

from data_factory.a2a.adapter import AgentMessageReceiver
from data_factory.agent import DataFactoryAgent, _produced_lineage_assets, create_agent
from data_factory.boundary.agent_message import AgentMessage
from data_factory.boundary.inputs import (
    is_lineage_check_request,
    is_lineage_reconcile_request,
    is_wrong_route_diagnosis_request,
    lineage_asset_paths,
)
from data_factory.core_bridge import OPENJIUWEN_AVAILABLE, require_openjiuwen
from data_factory.deployment_config import DeploymentConfig
from data_factory.lineage import build_lineage_manifest, load_json_object, sha256_file
from tests.data_factory.helpers import stub_pipeline_writes_testsets


def _make_config(tmp_path: Path) -> DeploymentConfig:
    ws = tmp_path / "workspace"
    ws.mkdir(parents=True, exist_ok=True)
    return DeploymentConfig.from_dict(
        {
            "server": {"host": "127.0.0.1", "port": 8765},
            "agent_llm": {"api_key": "sk-test", "model": "__YOUR_MODEL_ID__", "base_url": "http://localhost:9999/v1"},
            "synthesis_llm": {
                "api_key": "sk-synth",
                "model": "__YOUR_MODEL_ID__",
                "base_url": "http://localhost:9999/v1",
            },
            "inspection_llm": {
                "api_key": "sk-insp",
                "model": "__YOUR_MODEL_ID__",
                "base_url": "http://localhost:9999/v1",
            },
            "embedding": {"api_key": "sk-emb", "model": "text-embedding-test"},
            "workspace": {"root": str(ws)},
        }
    )


def _touch_file(agent: DataFactoryAgent, session_id: str, path: str) -> None:
    p = agent.workspace.session_root(session_id) / path
    p.parent.mkdir(parents=True, exist_ok=True)
    if path.replace("\\", "/").lower().endswith(".csv"):
        p.write_text(
            "intent_name,intent_description\npay_bill,Pay a bill\n",
            encoding="utf-8",
        )
    else:
        p.write_bytes(b"dummy")


def test_agent_invoke_completes(tmp_path: Path) -> None:
    config = _make_config(tmp_path)
    agent = DataFactoryAgent(config=config, require_core=False)
    stub_pipeline_writes_testsets(agent)
    session_id = str(uuid.uuid4())
    _touch_file(agent, session_id, "intents/catalog.csv")

    msg = AgentMessage(
        natural_language="请基于意图清单生成全套数据",
        workspace_paths=["intents/catalog.csv"],
        data_part={"target_count": 100},
    )
    result = asyncio.run(agent.invoke(msg, session_id))
    assert result["status"] == "completed"
    assert result["result"] in ("success", "completed_with_issues"), (
        f"Expected success/completed_with_issues, got {result['result']}"
    )
    assert result["conclusion"] is not None


def test_a2a_receiver_roundtrip(tmp_path: Path) -> None:
    config = _make_config(tmp_path)
    agent = DataFactoryAgent(config=config, require_core=False)
    stub_pipeline_writes_testsets(agent)
    receiver = AgentMessageReceiver(agent)
    session_id = str(uuid.uuid4())
    _touch_file(agent, session_id, "intents/catalog.csv")

    raw = {
        "natural_language": "请基于意图清单生成全套数据",
        "workspace_paths": ["intents/catalog.csv"],
        "data_part": {"target_count": 100},
    }
    msg = receiver.build_agent_message(raw)
    validation = receiver.validate(msg)
    assert validation.ok is True

    result = asyncio.run(agent.invoke(msg, session_id))
    assert result["status"] == "completed"


def test_agent_stream_persists_before_terminal_event(tmp_path: Path) -> None:
    """The terminal event is last and cannot precede Session persistence."""
    config = _make_config(tmp_path)
    agent = DataFactoryAgent(config=config, require_core=False)
    stub_pipeline_writes_testsets(agent)
    session_id = str(uuid.uuid4())
    _touch_file(agent, session_id, "intents/catalog.csv")
    msg = AgentMessage(
        natural_language="请基于意图清单生成全套数据",
        workspace_paths=["intents/catalog.csv"],
        data_part={"target_count": 2},
    )

    async def collect() -> list[dict]:
        return [event async for event in agent.handle_agent_message(msg, session_id)]

    events = asyncio.run(collect())
    assert events[-1]["type"] == "status"
    assert events[-1]["status"] == "completed"
    assert any(event["type"] == "message" for event in events[:-1])
    assert any(event["type"] == "file" for event in events[:-1])
    ctx = agent.session_store.get(session_id)
    assert ctx is not None
    assert ctx.status == "completed"
    assert ctx.artifacts


def test_a2a_receiver_rejects_forbidden_field(tmp_path: Path) -> None:
    config = _make_config(tmp_path)
    agent = DataFactoryAgent(config=config, require_core=False)
    receiver = AgentMessageReceiver(agent)

    raw = {
        "natural_language": "test",
        "data_part": {"api_key": "sk-secret"},
    }
    msg = receiver.build_agent_message(raw)
    validation = receiver.validate(msg)
    assert validation.ok is False
    assert validation.code == "FORBIDDEN_FIELD"


def test_create_agent_hard_requires_core_when_missing(tmp_path: Path) -> None:
    if OPENJIUWEN_AVAILABLE:
        config = _make_config(tmp_path)
        agent = create_agent(config=config, require_core=True)
        assert agent.core_status["available"] is True
        return
    with pytest.raises(RuntimeError, match="hard production dependency"):
        create_agent(require_core=True)


def test_require_openjiuwen_message_when_missing() -> None:
    if OPENJIUWEN_AVAILABLE:
        mod = require_openjiuwen()
        assert mod is not None
        return
    with pytest.raises(RuntimeError, match="openjiuwen-core"):
        require_openjiuwen()


def test_lineage_check_skips_all_model_calls(tmp_path: Path) -> None:
    config = DeploymentConfig.from_dict({"workspace": {"root": str(tmp_path / "workspace")}})
    agent = DataFactoryAgent(config=config, require_core=False)
    session_id = str(uuid.uuid4())
    root = agent.workspace.session_root(session_id)
    catalog = root / "requirements" / "catalog.csv"
    dataset = root / "testsets" / "dataset.json"
    manifest_path = root / "testsets" / "data_lineage_manifest.json"
    catalog.parent.mkdir(parents=True, exist_ok=True)
    dataset.parent.mkdir(parents=True, exist_ok=True)
    catalog.write_text("intent_name,intent_description\n转账,办理转账\n", encoding="utf-8")
    dataset.write_text("[]", encoding="utf-8")
    manifest = build_lineage_manifest(
        catalog_path=catalog,
        catalog_locator="requirements/catalog.csv",
        assets={"testsets/dataset.json": dataset},
    )
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False), encoding="utf-8")

    async def fail_if_called(*args, **kwargs):  # noqa: ANN002, ANN003
        raise AssertionError("lineage fast path must not call a model")

    agent.call_agent_llm = fail_if_called  # type: ignore[method-assign]
    result = asyncio.run(
        agent.invoke(
            AgentMessage(
                natural_language="仅执行 data_inspection 目录—数据对齐检查",
                workspace_paths=[
                    "requirements/catalog.csv",
                    "testsets/dataset.json",
                    "testsets/data_lineage_manifest.json",
                ],
            ),
            session_id,
        )
    )

    assert result["status"] == "completed"
    pipeline = result["metadata"]["pipeline_result"]
    assert pipeline["catalog_alignment"]["status"] == "aligned"
    assert (root / "testsets" / "catalog_alignment_report.json").is_file()


def test_wrong_route_diagnosis_skips_models_and_emits_structured_report(
    tmp_path: Path,
) -> None:
    config = DeploymentConfig.from_dict({"workspace": {"root": str(tmp_path / "workspace")}})
    agent = DataFactoryAgent(config=config, require_core=False)
    session_id = str(uuid.uuid4())
    root = agent.workspace.session_root(session_id)
    files = {
        "requirements/catalog.csv": "intent_name,intent_description\nA,A definition\nB,B definition\n",
        "evaluations/run-1/result.jsonl": json.dumps(
            {
                "kind": "sample",
                "sample_id": "s1",
                "matched": False,
                "expected_intents": ["A"],
                "predicted_labels": ["B"],
            }
        )
        + "\n",
        "testsets/regression.json": json.dumps(
            {"samples": [{"sample_id": "s1", "query": "same query", "expected_intents": ["A"]}]}
        ),
        "testsets/knowledge.jsonl": json.dumps({"sample_id": "k1", "intent_name": "A", "content": "same query"}) + "\n",
    }
    for locator, content in files.items():
        path = root / locator
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content, encoding="utf-8")

    async def fail_if_called(*args, **kwargs):  # noqa: ANN002, ANN003
        raise AssertionError("diagnosis fast path must not call a model")

    agent.call_agent_llm = fail_if_called  # type: ignore[method-assign]
    message = AgentMessage(
        natural_language="根据普通错路由证据执行只读结构化诊断",
        workspace_paths=list(files),
        data_part={"diagnosis_operation": "diagnose_wrong_routes"},
    )
    assert is_wrong_route_diagnosis_request(message) is True

    result = asyncio.run(agent.invoke(message, session_id))

    pipeline = result["metadata"]["pipeline_result"]
    assert pipeline["diagnosis_operation"] == "diagnose_wrong_routes"
    assert pipeline["wrong_route_diagnosis"]["status"] == "completed"
    assert pipeline["wrong_route_diagnosis"]["summary"]["wrong_route_count"] == 1
    assert (root / "testsets" / "wrong_route_diagnosis.json").is_file()


def test_lineage_contract_separates_control_report_and_reconciliation() -> None:
    message = AgentMessage(
        natural_language="更新受影响样本，完成后复检 lineage",
        workspace_paths=[
            "requirements/catalog.csv",
            "testsets/dataset.json",
            "testsets/data_lineage_manifest.json",
            "testsets/catalog_alignment_report.json",
        ],
        data_part={"lineage_operation": "reconcile_affected_data"},
    )

    assert is_lineage_reconcile_request(message) is True
    assert is_lineage_check_request(message) is False
    assert lineage_asset_paths(message) == ["testsets/dataset.json"]


def test_lineage_reconciliation_rebinds_unaffected_asset_without_model(
    tmp_path: Path,
) -> None:
    config = DeploymentConfig.from_dict({"workspace": {"root": str(tmp_path / "workspace")}})
    agent = DataFactoryAgent(config=config, require_core=False)
    session_id = str(uuid.uuid4())
    root = agent.workspace.session_root(session_id)
    catalog = root / "requirements" / "catalog.csv"
    dataset = root / "testsets" / "dataset.json"
    manifest_path = root / "testsets" / "data_lineage_manifest.json"
    report_path = root / "testsets" / "catalog_alignment_report.json"
    acceptance_path = root / "requirements" / "acceptance.json"
    catalog.parent.mkdir(parents=True, exist_ok=True)
    dataset.parent.mkdir(parents=True, exist_ok=True)
    catalog.write_text(
        "intent_name,intent_description\n财富,旧定义\n转账,办理转账\n",
        encoding="utf-8",
    )
    dataset.write_text(
        json.dumps(
            {"samples": [{"query": "我要转账", "expected_intents": ["转账"]}]},
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    old_manifest = build_lineage_manifest(
        catalog_path=catalog,
        catalog_locator="requirements/catalog.csv",
        assets={"testsets/dataset.json": dataset},
    )
    manifest_path.write_text(json.dumps(old_manifest, ensure_ascii=False), encoding="utf-8")
    catalog.write_text(
        "intent_name,intent_description\n财富,新定义\n转账,办理转账\n",
        encoding="utf-8",
    )
    from data_factory.lineage import compare_catalog_lineage, file_sha256

    affected = compare_catalog_lineage(
        catalog_path=catalog,
        catalog_locator="requirements/catalog.csv",
        manifest=old_manifest,
        assets={"testsets/dataset.json": dataset},
        accepted_catalog_sha256=file_sha256(catalog),
    )
    report_path.write_text(json.dumps(affected, ensure_ascii=False), encoding="utf-8")
    acceptance_path.write_text(
        json.dumps({"formal_result": {"sha256": file_sha256(catalog)}}),
        encoding="utf-8",
    )

    async def fail_if_called(*args, **kwargs):  # noqa: ANN002, ANN003
        raise AssertionError("reconciliation fast path must not call a model")

    agent.call_agent_llm = fail_if_called  # type: ignore[method-assign]
    result = asyncio.run(
        agent.invoke(
            AgentMessage(
                natural_language="仅处理受影响 Intent，完成后复检 lineage",
                workspace_paths=[
                    "requirements/catalog.csv",
                    "requirements/acceptance.json",
                    "testsets/dataset.json",
                    "testsets/data_lineage_manifest.json",
                    "testsets/catalog_alignment_report.json",
                ],
                data_part={"lineage_operation": "reconcile_affected_data"},
            ),
            session_id,
        )
    )

    pipeline = result["metadata"]["pipeline_result"]
    assert pipeline["lineage_operation"] == "reconcile_affected_data"
    assert pipeline["catalog_alignment"]["status"] == "aligned"
    reconciliation = pipeline["catalog_alignment"]["reconciliation"]
    assert reconciliation["affected_intents"] == ["财富"]
    assert reconciliation["affected_record_count"] == 0
    assert report_path.is_file()


def test_lineage_reconciliation_recomputes_changes_instead_of_trusting_stale_report(
    tmp_path: Path,
) -> None:
    config = DeploymentConfig.from_dict({"workspace": {"root": str(tmp_path / "workspace")}})
    agent = DataFactoryAgent(config=config, require_core=False)
    session_id = str(uuid.uuid4())
    root = agent.workspace.session_root(session_id)
    catalog = root / "requirements" / "catalog.csv"
    acceptance = root / "requirements" / "acceptance.json"
    dataset = root / "testsets" / "dataset.json"
    manifest_path = root / "testsets" / "data_lineage_manifest.json"
    report_path = root / "testsets" / "catalog_alignment_report.json"
    catalog.parent.mkdir(parents=True, exist_ok=True)
    dataset.parent.mkdir(parents=True, exist_ok=True)
    catalog.write_text(
        "intent_name,intent_description\n财富,财富服务\n转账,旧转账定义\n",
        encoding="utf-8",
    )
    dataset.write_text(
        json.dumps(
            {"samples": [{"query": "我要转账", "expected_intents": ["转账"]}]},
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    manifest = build_lineage_manifest(
        catalog_path=catalog,
        catalog_locator="requirements/catalog.csv",
        assets={"testsets/dataset.json": dataset},
    )
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False), encoding="utf-8")
    catalog.write_text(
        "intent_name,intent_description\n财富,财富服务\n转账,新转账定义\n",
        encoding="utf-8",
    )
    acceptance.write_text(
        json.dumps({"formal_result": {"sha256": sha256_file(catalog)}}),
        encoding="utf-8",
    )
    # The supplied control report is stale and names an unrelated Intent.  A
    # reconciliation must recompute against the current catalog and manifest.
    report_path.write_text(
        json.dumps(
            {
                "status": "affected",
                "changes": {
                    "added": [],
                    "removed": [],
                    "renamed": [],
                    "definition_changed": ["财富"],
                },
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )

    result = asyncio.run(
        agent.invoke(
            AgentMessage(
                natural_language="仅处理受影响 Intent",
                workspace_paths=[
                    "requirements/catalog.csv",
                    "requirements/acceptance.json",
                    "testsets/dataset.json",
                    "testsets/data_lineage_manifest.json",
                    "testsets/catalog_alignment_report.json",
                ],
                data_part={"lineage_operation": "reconcile_affected_data"},
            ),
            session_id,
        )
    )

    alignment = result["metadata"]["pipeline_result"]["catalog_alignment"]
    assert alignment["status"] == "affected"
    assert alignment["reconciliation"]["affected_intents"] == ["转账"]
    assert alignment["reconciliation"]["affected_record_count"] == 1
    assert load_json_object(manifest_path)["source_catalog"]["sha256"] != sha256_file(catalog)


def test_lineage_reconciliation_semantically_revalidates_only_affected_records(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    agent = DataFactoryAgent(config=_make_config(tmp_path), require_core=False)
    session_id = str(uuid.uuid4())
    root = agent.workspace.session_root(session_id)
    catalog = root / "requirements" / "catalog.csv"
    dataset = root / "testsets" / "dataset.json"
    manifest_path = root / "testsets" / "data_lineage_manifest.json"
    acceptance_path = root / "requirements" / "acceptance.json"
    catalog.parent.mkdir(parents=True, exist_ok=True)
    dataset.parent.mkdir(parents=True, exist_ok=True)
    catalog.write_text(
        "intent_name,intent_description\n示例财富计划A,旧边界\n心愿定投,旧边界\n余额查询,查询余额\n",
        encoding="utf-8",
    )
    dataset.write_text(
        json.dumps(
            {
                "samples": [
                    *[
                        {
                            "sample_id": f"f-{index}",
                            "query": f"示例财富计划A样本{index}",
                            "expected_intents": ["示例财富计划A"],
                        }
                        for index in range(3)
                    ],
                    *[
                        {
                            "sample_id": f"w-{index}",
                            "query": f"心愿定投样本{index}",
                            "expected_intents": ["心愿定投"],
                        }
                        for index in range(3)
                    ],
                    {
                        "sample_id": "unaffected",
                        "query": "查询余额",
                        "expected_intents": ["余额查询"],
                    },
                ]
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    old_manifest = build_lineage_manifest(
        catalog_path=catalog,
        catalog_locator="requirements/catalog.csv",
        assets={"testsets/dataset.json": dataset},
    )
    manifest_path.write_text(json.dumps(old_manifest, ensure_ascii=False), encoding="utf-8")
    catalog.write_text(
        "intent_name,intent_description\n示例财富计划A,新边界\n心愿定投,新边界\n余额查询,查询余额\n",
        encoding="utf-8",
    )
    acceptance_path.write_text(
        json.dumps({"formal_result": {"sha256": sha256_file(catalog)}}),
        encoding="utf-8",
    )

    class PassingChecker:
        calls: list[str] = []

        def check(self, sample, **_kwargs):  # noqa: ANN001, ANN003
            self.calls.append(sample.row_id)
            return True, None

    checker = PassingChecker()
    monkeypatch.setattr(
        "data_factory.agent.build_model_checker",
        lambda *_args, **_kwargs: checker,
    )

    result = asyncio.run(
        agent.invoke(
            AgentMessage(
                natural_language="仅处理受影响 Intent",
                workspace_paths=[
                    "requirements/catalog.csv",
                    "requirements/acceptance.json",
                    "testsets/dataset.json",
                    "testsets/data_lineage_manifest.json",
                ],
                data_part={"lineage_operation": "reconcile_affected_data"},
            ),
            session_id,
        )
    )

    alignment = result["metadata"]["pipeline_result"]["catalog_alignment"]
    assert alignment["status"] == "aligned"
    assert checker.calls == ["f-0", "f-1", "f-2", "w-0", "w-1", "w-2"]
    semantic = alignment["reconciliation"]["semantic_revalidation"]
    assert semantic == {
        "status": "passed",
        "checked_count": 6,
        "passed_count": 6,
        "failed_count": 0,
        "failures": [],
        "issues": [],
    }
    assert load_json_object(manifest_path)["source_catalog"]["sha256"] == sha256_file(catalog)


def test_failed_semantic_revalidation_keeps_asset_and_manifest_unchanged(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    agent = DataFactoryAgent(config=_make_config(tmp_path), require_core=False)
    session_id = str(uuid.uuid4())
    root = agent.workspace.session_root(session_id)
    catalog = root / "requirements" / "catalog.csv"
    dataset = root / "testsets" / "dataset.json"
    manifest_path = root / "testsets" / "data_lineage_manifest.json"
    catalog.parent.mkdir(parents=True, exist_ok=True)
    dataset.parent.mkdir(parents=True, exist_ok=True)
    catalog.write_text("intent_name,intent_description\n财富,旧边界\n", encoding="utf-8")
    dataset.write_text(
        json.dumps(
            {
                "samples": [
                    {
                        "sample_id": "bad",
                        "query": "不再匹配的新边界",
                        "expected_intents": ["财富"],
                    }
                ]
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    manifest = build_lineage_manifest(
        catalog_path=catalog,
        catalog_locator="requirements/catalog.csv",
        assets={"testsets/dataset.json": dataset},
    )
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False), encoding="utf-8")
    catalog.write_text("intent_name,intent_description\n财富,新边界\n", encoding="utf-8")
    before_dataset = dataset.read_bytes()
    before_manifest = manifest_path.read_bytes()

    class FailingChecker:
        @staticmethod
        def check(_sample, **_kwargs):  # noqa: ANN001, ANN003
            return False, "model_intent_mismatch"

    monkeypatch.setattr(
        "data_factory.agent.build_model_checker",
        lambda *_args, **_kwargs: FailingChecker(),
    )

    result = asyncio.run(
        agent.invoke(
            AgentMessage(
                natural_language="仅处理受影响 Intent",
                workspace_paths=[
                    "requirements/catalog.csv",
                    "testsets/dataset.json",
                    "testsets/data_lineage_manifest.json",
                ],
                data_part={"lineage_operation": "reconcile_affected_data"},
            ),
            session_id,
        )
    )

    alignment = result["metadata"]["pipeline_result"]["catalog_alignment"]
    assert alignment["status"] == "affected"
    assert alignment["issues"] == ["semantic_revalidation_failed"]
    assert alignment["reconciliation"]["semantic_revalidation"]["failed_count"] == 1
    assert dataset.read_bytes() == before_dataset
    assert manifest_path.read_bytes() == before_manifest


def test_explicit_mode_and_complete_data_part_skip_agent_llm(tmp_path: Path) -> None:
    agent = DataFactoryAgent(config=_make_config(tmp_path), require_core=False)

    async def fail_if_called(*args, **kwargs):  # noqa: ANN002, ANN003
        raise AssertionError("explicit mode/config must not call the Agent LLM")

    agent.call_agent_llm = fail_if_called  # type: ignore[method-assign]
    message = AgentMessage(
        natural_language="仅执行 data_inspection 数据检查",
        data_part={"batch_size": 8},
    )
    mode = asyncio.run(agent.infer_run_mode(message))
    asyncio.run(agent.merge_nl_config(message))

    assert mode == ("data_inspection", False)
    assert message.data_part == {"batch_size": 8}


def test_partial_data_part_still_extracts_explicit_missing_config(tmp_path: Path) -> None:
    agent = DataFactoryAgent(config=_make_config(tmp_path), require_core=False)
    calls = 0

    async def extract(*args, **kwargs):  # noqa: ANN002, ANN003
        nonlocal calls
        calls += 1
        return '{"target_count": 12}'

    agent.call_agent_llm = extract  # type: ignore[method-assign]
    message = AgentMessage(
        natural_language="每个意图生成 12 条样本",
        data_part={"batch_size": 8},
    )

    asyncio.run(agent.merge_nl_config(message))

    assert calls == 1
    assert message.data_part == {"batch_size": 8, "target_count": 12}


def test_lineage_manifest_only_claims_current_run_outputs(tmp_path: Path) -> None:
    session_root = tmp_path / "session"
    current = session_root / "testsets" / "candidate_samples.xlsx"
    stale = session_root / "testsets" / "old_dataset.json"
    report = session_root / "testsets" / "synthesis_report.xlsx"
    outside = tmp_path / "outside.json"
    for path in (current, stale, report, outside):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(b"data")
    stage_results = {
        "synthesis": {
            "payload": {
                "artifacts": {
                    "candidate_samples": str(current),
                    "synthesis_report": str(report),
                    "outside_dataset": str(outside),
                }
            }
        }
    }

    assets = _produced_lineage_assets(stage_results, session_root=session_root)

    assert assets == {"testsets/candidate_samples.xlsx": current.resolve()}
    assert stale.resolve() not in assets.values()
