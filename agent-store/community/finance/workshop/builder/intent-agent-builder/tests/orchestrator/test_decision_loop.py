"""FEAT-004 VER-001~005 后段（T003/TEST-003）：编排循环契约测试。

规则引擎确定性驱动完整闭环；下游为 FEAT-003 的 fake A2A server 夹具
（真实 openjiuwen A2AServer，非桩替换协议层）；运行控制以 fake 桥注入
（不拉起真实子进程）。覆盖：动态路径与非法决策拒绝（VER-001）、归因重路由
与不可分类不随机重试（VER-002）、达标/耗尽诚实终止（VER-003）、预算覆盖
（VER-004）、材料不完整/未完成 Run 不视为成功（VER-005）。
"""

from __future__ import annotations

import asyncio
import hashlib
import json
import re
from dataclasses import dataclass
from pathlib import Path
from types import SimpleNamespace

import pytest
from finance_builder_base.contracts import ResourceKind, ResourceRef

from orchestrator.assembly import assemble
from orchestrator.config import OrchestratorDeploymentConfig
from orchestrator.decision import ScriptedDecisionEngine
from orchestrator.decision.loop import (
    _agent_result_payload_json,
    _catalog_alignment_status,
    _catalog_intent_names,
    _current_catalog_identity,
    _developer_dispatch_inputs,
    _effective_catalog_alignment_status,
    _latest_diagnosis_allows_automatic_data_mutation,
    _lineage_material_refs,
    _persisted_wrong_route_diagnosis_result,
    _wrong_route_diagnosis_material_refs,
)
from orchestrator.session.context import FrozenAgentResultSummary
from orchestrator.session.state import (
    AgentResultSummary,
    CorrectionBudget,
    PendingQuestion,
    SessionState,
    SessionStatus,
)
from tests.orchestrator.conftest import downstream_section
from tests.test_identifiers import DECISION_WORK_ID, SECONDARY_DECISION_WORK_ID

ARTIFACT_REF = {"kind": "workspace-path", "locator": "agents/dev/out/agent-v1"}
ARTIFACT_LOCATOR = ARTIFACT_REF["locator"]


def _write_intent_catalog(workspace: Path, locator: str, names: tuple[str, ...]) -> None:
    path = workspace / Path(locator)
    path.parent.mkdir(parents=True, exist_ok=True)
    rows = ["intent_name,intent_description,layer"]
    rows.extend(f"{name},{name} description,{name}" for name in names)
    path.write_text("\n".join(rows) + "\n", encoding="utf-8")


@pytest.mark.parametrize("status", ["aligned", "affected", "unknown"])
def test_catalog_alignment_status_reads_latest_data_factory_result(status: str) -> None:
    results = [
        FrozenAgentResultSummary(
            agent_id="data-factory",
            state="completed",
            payload_json=json.dumps({"pipeline_result": {"catalog_alignment": {"status": status}}}),
        )
    ]

    assert _catalog_alignment_status(results) == status


def test_wrong_route_diagnosis_materials_use_latest_trusted_roles(tmp_path: Path) -> None:
    state = SessionState(session_id="bs-diagnosis")
    state.material_refs = [
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="requirements/catalog-v1.csv"),
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="testsets/regression-v1.json"),
    ]
    state.agent_result_refs.intent_ingestion = [
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="requirements/catalog-v2.csv")
    ]
    state.agent_result_refs.data_factory = [
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="testsets/regression-v2.json"),
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="testsets/knowledge-v2.jsonl"),
    ]
    state.agent_result_refs.evaluation = [
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="evaluations/run-1/result.jsonl"),
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="evaluations/run-2/result.jsonl"),
    ]
    for locator in ("requirements/catalog-v1.csv", "requirements/catalog-v2.csv"):
        path = tmp_path / locator
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("intent_name,intent_description\nA,A\n", encoding="utf-8")

    refs = _wrong_route_diagnosis_material_refs(
        state,
        workspace_root=tmp_path,
        preferred_material_refs=[
            ResourceRef(
                kind=ResourceKind.WORKSPACE_PATH,
                locator="evaluations/current/result.jsonl",
            ),
            ResourceRef(
                kind=ResourceKind.WORKSPACE_PATH,
                locator="testsets/regression-current.json",
            ),
        ],
    )

    assert [ref.locator for ref in refs] == [
        "requirements/catalog-v2.csv",
        "evaluations/current/result.jsonl",
        "testsets/regression-current.json",
        "testsets/knowledge-v2.jsonl",
    ]


def test_wrong_route_diagnosis_restores_persisted_user_evaluation(
    tmp_path: Path,
) -> None:
    state = SessionState(session_id="bs-persisted-evaluation")
    state.material_refs = [
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="requirements/catalog.csv"),
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="evaluations/old/result.jsonl"),
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="evaluations/latest/result.jsonl"),
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="testsets/regression.json"),
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="testsets/knowledge.jsonl"),
    ]
    catalog = tmp_path / "requirements" / "catalog.csv"
    catalog.parent.mkdir(parents=True)
    catalog.write_text(
        "intent_name,intent_description\nA,A\n",
        encoding="utf-8",
    )

    refs = _wrong_route_diagnosis_material_refs(
        state,
        workspace_root=tmp_path,
    )

    assert [ref.locator for ref in refs] == [
        "requirements/catalog.csv",
        "evaluations/latest/result.jsonl",
        "testsets/regression.json",
        "testsets/knowledge.jsonl",
    ]


def test_wrong_route_diagnosis_summary_stays_visible_to_decision_engine() -> None:
    rendered = _agent_result_payload_json(
        [
            {
                "pipeline_result": {
                    "diagnosis_operation": "diagnose_wrong_routes",
                    "result": "success",
                    "wrong_route_diagnosis": {
                        "status": "completed",
                        "issues": [],
                        "summary": {
                            "wrong_route_count": 67,
                            "evidence_classification_counts": {"knowledge_exact_query_missing": 67},
                        },
                        "confusion_pairs": [
                            {
                                "expected_intent": f"expected-{index}",
                                "predicted_intent": f"predicted-{index}",
                                "count": 10 - index,
                                "query": "must-not-enter-the-decision-prompt",
                            }
                            for index in range(10)
                        ],
                        "cases": [{"padding": "x" * 1000}] * 100,
                    },
                }
            }
        ]
    )

    payload = json.loads(rendered)
    result = payload[0]["pipeline_result"]
    assert result["diagnosis_operation"] == "diagnose_wrong_routes"
    assert result["summary"]["wrong_route_count"] == 67
    assert result["confusion_pairs"] == [
        {
            "expected_intent": f"expected-{index}",
            "predicted_intent": f"predicted-{index}",
            "count": 10 - index,
        }
        for index in range(8)
    ]
    assert "cases" not in result
    assert "must-not-enter-the-decision-prompt" not in rendered


def test_registered_wrong_route_diagnosis_is_recovered_for_next_turn(
    tmp_path: Path,
) -> None:
    state = SessionState(session_id="bs-diagnosis-next-turn")
    older = tmp_path / "testsets" / "older" / "wrong_route_diagnosis.json"
    latest = tmp_path / "testsets" / "wrong_route_diagnosis.json"
    older.parent.mkdir(parents=True)
    older.write_text(
        json.dumps({"kind": "wrong_route_diagnosis", "status": "completed"}),
        encoding="utf-8",
    )
    latest.write_text(
        json.dumps(
            {
                "kind": "wrong_route_diagnosis",
                "status": "completed",
                "summary": {"wrong_route_count": 3},
                "confusion_pairs": [
                    {
                        "expected_intent": "登录记录",
                        "predicted_intent": "登录管理",
                        "count": 3,
                        "query": "must-not-be-restored",
                    }
                ],
                "cases": [{"query": "must-not-be-restored"}],
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    state.agent_result_refs.data_factory = [
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="testsets/older/wrong_route_diagnosis.json",
        ),
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="testsets/wrong_route_diagnosis.json",
        ),
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="testsets/pipeline_status.json",
        ),
    ]

    result = _persisted_wrong_route_diagnosis_result(state, tmp_path)

    assert result is not None
    payload = json.loads(result.payload_json)[0]["pipeline_result"]
    assert payload["summary"]["wrong_route_count"] == 3
    assert payload["confusion_pairs"] == [
        {
            "expected_intent": "登录记录",
            "predicted_intent": "登录管理",
            "count": 3,
        }
    ]
    assert "must-not-be-restored" not in result.payload_json


async def test_persisted_diagnosis_survives_full_recent_result_window(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    """三条普通历史摘要不能挤掉当前已登记的诊断证据。"""

    engine = _DiagnosisVisibilityEngine()
    assembly, _rc = await _assemble_with_loop(
        deployment_dict,
        injected_credentials,
        fakes=specialist_fakes,
        engine=engine,
    )
    instance = assembly.instance
    workspace = workspace_factory("w-diagnosis-full-recent-window")
    report = workspace / "testsets" / "wrong_route_diagnosis.json"
    report.parent.mkdir(parents=True, exist_ok=True)
    report.write_text(
        json.dumps(
            {
                "kind": "wrong_route_diagnosis",
                "status": "completed",
                "summary": {"wrong_route_count": 3},
                "confusion_pairs": [
                    {
                        "expected_intent": "登录记录",
                        "predicted_intent": "登录管理",
                        "count": 3,
                    }
                ],
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    state = await instance.ensure_session_state("bs-diagnosis-full-recent-window")
    state.agent_result_refs.data_factory = [
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="testsets/wrong_route_diagnosis.json",
        )
    ]
    state.recent_agent_results = []
    recent_agent_ids = ("intent-ingestion", "intent-agent-developer", "evaluation")
    for index, agent_id in enumerate(recent_agent_ids, start=1):
        state.recent_agent_results.append(
            AgentResultSummary(
                agent_id=agent_id,
                state="completed",
                payload_json=json.dumps({"sequence": index}),
            )
        )
    instance.sessions[state.session_id] = await instance.state_store.save(state.session_id, state)

    await _run_query(
        instance,
        state.session_id,
        [{"role": "user", "content": "继续处理上一轮诊断"}],
        workspace,
    )

    assert engine.diagnosis_visible is True


def test_wrong_route_diagnosis_blocks_uncontracted_data_mutation() -> None:
    results = [
        FrozenAgentResultSummary(
            agent_id="data-factory",
            state="completed",
            payload_json=json.dumps(
                [
                    {
                        "pipeline_result": {
                            "diagnosis_operation": "diagnose_wrong_routes",
                            "summary": {
                                "automatic_data_mutation_allowed": False,
                            },
                        }
                    }
                ]
            ),
        )
    ]

    assert _latest_diagnosis_allows_automatic_data_mutation(results) is False


def test_catalog_alignment_status_ignores_other_agents_and_invalid_values() -> None:
    results = [
        FrozenAgentResultSummary(
            agent_id="intent-ingestion",
            state="completed",
            payload_json='{"catalog_alignment":{"status":"affected"}}',
        ),
        FrozenAgentResultSummary(
            agent_id="data-factory",
            state="completed",
            payload_json='{"catalog_alignment":{"status":"passed"}}',
        ),
    ]

    assert _catalog_alignment_status(results) == ""


def test_lineage_material_refs_exclude_diagnostic_reports(tmp_path: Path) -> None:
    catalog_ref = ResourceRef(
        kind=ResourceKind.WORKSPACE_PATH,
        locator="requirements/intent-ingestion/work/v002-b001/intents.csv",
    )
    catalog = tmp_path / catalog_ref.locator
    catalog.parent.mkdir(parents=True, exist_ok=True)
    catalog.write_text("intent_name,intent_description\n财富,财富服务\n", encoding="utf-8")
    state = SessionState(session_id="lineage-report-filter")
    state.agent_result_refs.intent_ingestion = [catalog_ref]
    refs = [
        catalog_ref,
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="testsets/data_lineage_manifest.json",
        ),
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="testsets/development-regression.json",
        ),
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="reports/run-1/summary.json",
        ),
    ]

    selected = _lineage_material_refs(
        state,
        refs,
        workspace_root=tmp_path,
    )

    assert [ref.locator for ref in selected] == [
        catalog_ref.locator,
        "testsets/data_lineage_manifest.json",
        "testsets/development-regression.json",
    ]


def test_lineage_material_refs_expand_trusted_manifest_assets(tmp_path: Path) -> None:
    catalog = ResourceRef(
        kind=ResourceKind.WORKSPACE_PATH,
        locator="requirements/intent-ingestion/work/v002-b001/intents.csv",
    )
    manifest = ResourceRef(
        kind=ResourceKind.WORKSPACE_PATH,
        locator="testsets/data_lineage_manifest.json",
    )
    regression = ResourceRef(
        kind=ResourceKind.WORKSPACE_PATH,
        locator="testsets/development-regression.json",
    )
    knowledge = ResourceRef(
        kind=ResourceKind.WORKSPACE_PATH,
        locator="testsets/knowledge-samples.jsonl",
    )
    state = SessionState(session_id="lineage-manifest-expansion")
    state.agent_result_refs.intent_ingestion = [catalog]
    state.material_refs = [catalog, manifest, regression, knowledge]
    for ref in (catalog, regression, knowledge):
        path = tmp_path / ref.locator
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("trusted\n", encoding="utf-8")
    manifest_path = tmp_path / manifest.locator
    manifest_path.write_text(
        json.dumps(
            {
                "kind": "data_factory_lineage",
                "assets": [
                    {"locator": regression.locator, "sha256": "a" * 64},
                    {"locator": knowledge.locator, "sha256": "b" * 64},
                ],
            }
        ),
        encoding="utf-8",
    )

    selected = _lineage_material_refs(
        state,
        [catalog, manifest],
        workspace_root=tmp_path,
    )

    assert [ref.locator for ref in selected] == [
        catalog.locator,
        manifest.locator,
        regression.locator,
        knowledge.locator,
    ]


def test_lineage_material_refs_do_not_trust_manifest_locator_alone(
    tmp_path: Path,
) -> None:
    catalog = ResourceRef(
        kind=ResourceKind.WORKSPACE_PATH,
        locator="requirements/intent-ingestion/work/v002-b001/intents.csv",
    )
    manifest = ResourceRef(
        kind=ResourceKind.WORKSPACE_PATH,
        locator="testsets/data_lineage_manifest.json",
    )
    untrusted = ResourceRef(
        kind=ResourceKind.WORKSPACE_PATH,
        locator="testsets/untrusted-existing.jsonl",
    )
    state = SessionState(session_id="lineage-manifest-untrusted-asset")
    state.agent_result_refs.intent_ingestion = [catalog]
    state.material_refs = [catalog, manifest]
    for ref in (catalog, untrusted):
        path = tmp_path / ref.locator
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("existing\n", encoding="utf-8")
    manifest_path = tmp_path / manifest.locator
    manifest_path.write_text(
        json.dumps(
            {
                "kind": "data_factory_lineage",
                "assets": [
                    {"locator": untrusted.locator, "sha256": "a" * 64},
                ],
            }
        ),
        encoding="utf-8",
    )

    selected = _lineage_material_refs(
        state,
        [catalog, manifest],
        workspace_root=tmp_path,
    )

    assert [ref.locator for ref in selected] == [catalog.locator, manifest.locator]


def test_developer_dispatch_replaces_historical_catalog_in_goal_and_refs(
    tmp_path: Path,
) -> None:
    old = ResourceRef(
        kind=ResourceKind.WORKSPACE_PATH,
        locator="requirements/accepted-intents.csv",
    )
    current = ResourceRef(
        kind=ResourceKind.WORKSPACE_PATH,
        locator="requirements/intent-ingestion/work/v002-b001/intents.csv",
    )
    current_path = tmp_path / current.locator
    current_path.parent.mkdir(parents=True)
    current_path.write_text("intent_name,intent_description\n财富,财富服务\n", encoding="utf-8")
    testset = ResourceRef(
        kind=ResourceKind.WORKSPACE_PATH,
        locator="testsets/development-regression.json",
    )
    state = SessionState(session_id="developer-current-catalog")
    state.material_refs = [old]
    state.agent_result_refs.intent_ingestion = [current]

    refs, goal = _developer_dispatch_inputs(
        state,
        [old, testset],
        "请使用 requirements/accepted-intents.csv 重建。",
        workspace_root=tmp_path,
    )

    assert [ref.locator for ref in refs] == [current.locator, testset.locator]
    assert old.locator not in goal
    assert goal.count(current.locator) == 2
    assert "不得回退到会话历史目录" in goal


def test_developer_dispatch_replaces_historical_artifact_with_best_candidate(
    tmp_path: Path,
) -> None:
    old = ResourceRef(
        kind=ResourceKind.WORKSPACE_PATH,
        locator="agents/baseline-v1",
    )
    best = ResourceRef(
        kind=ResourceKind.WORKSPACE_PATH,
        locator="agents/candidate-v2",
    )
    report = ResourceRef(
        kind=ResourceKind.WORKSPACE_PATH,
        locator="reports/latest/report.md",
    )
    state = SessionState(
        session_id="developer-best-candidate",
        best_candidate_artifact=best,
        material_refs=[old],
        artifact_refs=[best],
    )

    refs, goal = _developer_dispatch_inputs(
        state,
        [old, report],
        "请基于 @workspace:agents/baseline-v1 继续修正。",
        workspace_root=tmp_path,
    )

    assert [ref.locator for ref in refs] == [best.locator, report.locator]
    assert old.locator not in goal
    assert goal.count(best.locator) == 2
    assert "不得回退到历史产物" in goal


def test_catalog_alignment_gate_survives_next_user_turn(tmp_path) -> None:
    report = tmp_path / "reports" / "catalog_alignment_report.json"
    report.parent.mkdir(parents=True)
    report.write_text('{"status":"unknown"}', encoding="utf-8")
    state = SessionState(session_id="lineage-session")
    state.agent_result_refs.data_factory = [
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="reports/catalog_alignment_report.json",
        )
    ]

    assert _effective_catalog_alignment_status([], state=state, workspace_root=tmp_path) == "unknown"


def test_missing_alignment_evidence_is_unknown_for_current_catalog(tmp_path) -> None:
    catalog = tmp_path / "requirements" / "catalog.csv"
    catalog.parent.mkdir(parents=True)
    catalog.write_text("intent_name,intent_description\n财富,财富服务\n", encoding="utf-8")
    state = SessionState(session_id="lineage-missing")
    state.material_refs = [
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="requirements/catalog.csv",
        )
    ]

    assert _effective_catalog_alignment_status([], state=state, workspace_root=tmp_path) == "unknown"


def test_persisted_alignment_report_must_match_current_catalog_sha(tmp_path) -> None:
    catalog = tmp_path / "requirements" / "catalog.csv"
    catalog.parent.mkdir(parents=True)
    catalog.write_text("intent_name,intent_description\n财富,新版财富服务\n", encoding="utf-8")
    report = tmp_path / "reports" / "catalog_alignment_report.json"
    report.parent.mkdir(parents=True)
    report.write_text(
        json.dumps(
            {
                "status": "aligned",
                "current_catalog": {
                    "locator": "requirements/catalog.csv",
                    "sha256": hashlib.sha256(b"old catalog").hexdigest(),
                },
            }
        ),
        encoding="utf-8",
    )
    state = SessionState(session_id="lineage-stale")
    state.material_refs = [
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="requirements/catalog.csv",
        )
    ]
    state.agent_result_refs.data_factory = [
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="reports/catalog_alignment_report.json",
        )
    ]

    assert _effective_catalog_alignment_status([], state=state, workspace_root=tmp_path) == "unknown"


def test_latest_ingestion_catalog_wins_over_older_aligned_report(tmp_path) -> None:
    first = tmp_path / "requirements" / "catalog-v1.csv"
    second = tmp_path / "requirements" / "catalog-v2.csv"
    first.parent.mkdir(parents=True)
    first.write_text("intent_name,intent_description\n财富,旧版财富服务\n", encoding="utf-8")
    second.write_text("intent_name,intent_description\n财富,新版财富服务\n", encoding="utf-8")
    report = tmp_path / "reports" / "catalog_alignment_report.json"
    report.parent.mkdir(parents=True)
    report.write_text(
        json.dumps(
            {
                "status": "aligned",
                "current_catalog": {
                    "locator": "requirements/catalog-v1.csv",
                    "sha256": hashlib.sha256(first.read_bytes()).hexdigest(),
                },
            }
        ),
        encoding="utf-8",
    )
    state = SessionState(session_id="lineage-latest-ingestion")
    state.agent_result_refs.intent_ingestion = [
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="requirements/catalog-v1.csv",
        ),
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="requirements/catalog-v2.csv",
        ),
    ]
    state.agent_result_refs.data_factory = [
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="reports/catalog_alignment_report.json",
        )
    ]

    assert _current_catalog_identity(state, workspace_root=tmp_path) == (
        "requirements/catalog-v2.csv",
        hashlib.sha256(second.read_bytes()).hexdigest(),
    )
    assert _effective_catalog_alignment_status([], state=state, workspace_root=tmp_path) == "unknown"


def test_persisted_alignment_report_accepts_matching_catalog_sha(tmp_path) -> None:
    catalog = tmp_path / "requirements" / "catalog.csv"
    catalog.parent.mkdir(parents=True)
    catalog.write_text("intent_name,intent_description\n财富,财富服务\n", encoding="utf-8")
    digest = hashlib.sha256(catalog.read_bytes()).hexdigest()
    report = tmp_path / "reports" / "catalog_alignment_report.json"
    report.parent.mkdir(parents=True)
    report.write_text(
        json.dumps(
            {
                "status": "aligned",
                "current_catalog": {
                    "locator": "requirements/catalog.csv",
                    "sha256": digest,
                },
            }
        ),
        encoding="utf-8",
    )
    state = SessionState(session_id="lineage-current")
    state.material_refs = [
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="requirements/catalog.csv",
        )
    ]
    state.agent_result_refs.data_factory = [
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="reports/catalog_alignment_report.json",
        )
    ]

    assert _effective_catalog_alignment_status([], state=state, workspace_root=tmp_path) == "aligned"


def test_compacted_alignment_result_falls_back_to_complete_report(tmp_path) -> None:
    catalog = tmp_path / "requirements" / "catalog.csv"
    catalog.parent.mkdir(parents=True)
    catalog.write_text("intent_name,intent_description\n财富,财富服务\n", encoding="utf-8")
    digest = hashlib.sha256(catalog.read_bytes()).hexdigest()
    report = tmp_path / "testsets" / "catalog_alignment_report.json"
    report.parent.mkdir(parents=True)
    report.write_text(
        json.dumps(
            {
                "status": "aligned",
                "current_catalog": {
                    "locator": "requirements/catalog.csv",
                    "sha256": digest,
                },
            }
        ),
        encoding="utf-8",
    )
    state = SessionState(session_id="lineage-compacted-result")
    state.material_refs = [
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="requirements/catalog.csv",
        )
    ]
    results = [
        FrozenAgentResultSummary(
            agent_id="data-factory",
            state="completed",
            payload_json=json.dumps(
                {
                    "pipeline_result": {
                        "catalog_alignment": {
                            "status": "aligned",
                            "current_catalog": "<nested-value-omitted>",
                        }
                    }
                }
            ),
        )
    ]

    assert _effective_catalog_alignment_status(results, state=state, workspace_root=tmp_path) == "aligned"


def test_explicit_alignment_sha_mismatch_remains_unknown(tmp_path) -> None:
    catalog = tmp_path / "requirements" / "catalog.csv"
    catalog.parent.mkdir(parents=True)
    catalog.write_text("intent_name,intent_description\n财富,财富服务\n", encoding="utf-8")
    state = SessionState(session_id="lineage-explicit-mismatch")
    state.material_refs = [
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="requirements/catalog.csv",
        )
    ]
    results = [
        FrozenAgentResultSummary(
            agent_id="data-factory",
            state="completed",
            payload_json=json.dumps(
                {
                    "catalog_alignment": {
                        "status": "aligned",
                        "current_catalog": {"sha256": hashlib.sha256(b"another catalog").hexdigest()},
                    }
                }
            ),
        )
    ]

    assert _effective_catalog_alignment_status(results, state=state, workspace_root=tmp_path) == "unknown"


class FakeRunControl:
    """fake 运行控制桥：记录拉起/停止，返回固定入口（不拉起真实子进程）。

    ``stop_run_calls`` 逐项记录 ``(handle_id, reason)``——契约断言"每个已拉起
    Run 最终恰好清理一次，不影响其它 Run"（Runtime FEAT-003 已接受约束）。
    """

    def __init__(self) -> None:
        self.launched: list[dict[str, str]] = []
        self.stopped_sessions: list[str] = []
        self.stop_run_calls: list[tuple[str, str]] = []

    async def launch_for_evaluation(
        self, *, workspace_root, session_id, evaluation_run_id, artifact_path, run_config=None
    ):
        self.launched.append({"session_id": session_id, "run_id": evaluation_run_id, "artifact": artifact_path})
        return SimpleNamespace(
            handle_id=f"h-{evaluation_run_id}",
            evaluation_run_id=evaluation_run_id,
            session_id=session_id,
            a2a_rpc_url="http://127.0.0.1:9/a2a/jsonrpc/",
            app_base_url="http://127.0.0.1:9",
            agent_card_url="http://127.0.0.1:9/.well-known/agent-card.json",
            artifact_locator=artifact_path,
            artifact_sha256="0" * 64,
            artifact_source="developer",
        )

    async def stop_runs_for_session(self, session_id: str, *, reason) -> int:
        self.stopped_sessions.append(session_id)
        return 0

    async def stop_run(self, handle_id: str, *, reason=None) -> bool:
        self.stop_run_calls.append((handle_id, getattr(reason, "value", reason)))
        return True

    def handle_ids(self) -> list[str]:
        """全部已拉起 Run 的句柄（与 launched 一一对应）。"""
        return [f"h-{item['run_id']}" for item in self.launched]

    def stop_count_by_handle(self) -> dict[str, int]:
        counts: dict[str, int] = {}
        for handle_id, _reason in self.stop_run_calls:
            counts[handle_id] = counts.get(handle_id, 0) + 1
        return counts


def make_evaluation_script(verdicts: list[dict | None]):
    """fake Evaluation 脚本：逐次调用依次给出结论 Data Part + 报告引用。"""

    def _script(payload):
        from openjiuwen.core.single_agent.schema.agent_result import Artifact, Part

        index = min(_script.calls, len(verdicts) - 1)
        _script.calls += 1
        verdict = verdicts[index]
        locator = f"reports/run-{_script.calls}/summary.json"
        artifacts = [
            Artifact(artifactId="result", name="result", parts=[Part(text="评测完成")]),
            Artifact(
                artifactId="report",
                name="report",
                parts=[Part(url=locator, media_type="application/json")],
            ),
        ]
        if verdict is not None:
            artifacts.append(
                Artifact(
                    artifactId="verdict",
                    name="verdict",
                    parts=[Part(data=verdict)],
                )
            )
        return [{"status": "completed", "artifacts": artifacts}]

    _script.calls = 0
    return _script


def _passed_verdict() -> dict:
    return {"conclusion": "passed", "completed": True, "completion_note": "全部用例达标"}


def _failed_verdict(attribution: str) -> dict:
    return {
        "conclusion": "failed",
        "completed": True,
        "completion_note": "存在未通过用例",
        "attribution": attribution,
    }


async def _seed_aligned_lineage(instance, session_id: str, messages, workspace) -> None:
    """Keep legacy loop tests focused while the dedicated gate tests use real state."""

    state = instance.sessions.get(session_id) or await instance.state_store.load(session_id)
    if state is None:
        state = SessionState(session_id=session_id)
        state.correction_budget.system_default = instance.config.decision.default_correction_budget
    text = "\n".join(str(message.get("content") or "") for message in messages if isinstance(message, dict))
    mentioned = re.findall(r"requirements/[A-Za-z0-9_./-]+", text)
    existing = [
        ref.locator
        for ref in reversed(state.agent_result_refs.intent_ingestion)
        if ref.locator.startswith("requirements/")
    ]
    historical = [ref.locator for ref in reversed(state.material_refs) if ref.locator.startswith("requirements/")]
    locator = next(
        iter([*reversed(mentioned), *existing, *historical]),
        "requirements/_test-lineage/catalog.csv",
    )
    catalog = workspace / Path(locator)
    catalog.parent.mkdir(parents=True, exist_ok=True)
    if not catalog.is_file():
        catalog.write_text(
            "intent_name,intent_description\n测试意图,测试边界\n",
            encoding="utf-8",
        )
    if not mentioned and not any(ref.locator == locator for ref in state.agent_result_refs.intent_ingestion):
        state.agent_result_refs.intent_ingestion.append(ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=locator))
    report = workspace / "testsets" / "catalog_alignment_report.json"
    report.parent.mkdir(parents=True, exist_ok=True)
    report.write_text(
        json.dumps(
            {
                "status": "aligned",
                "current_catalog": {
                    "locator": locator,
                    "sha256": hashlib.sha256(catalog.read_bytes()).hexdigest(),
                },
            }
        ),
        encoding="utf-8",
    )
    saved = await instance.state_store.save(session_id, state)
    instance.sessions[session_id] = saved


async def _run_query(
    instance,
    session_id: str,
    messages,
    workspace,
    *,
    seed_lineage: bool = True,
) -> list[dict]:
    if seed_lineage:
        await _seed_aligned_lineage(instance, session_id, messages, workspace)
    chunks: list[dict] = []
    async for chunk, _last in instance.handle_query(
        messages, session_id, asyncio.Event(), workspace_root=str(workspace)
    ):
        chunks.append(chunk)
    return chunks


async def _assemble_with_loop(
    deployment_dict,
    injected_credentials,
    *,
    fakes: dict,
    engine: ScriptedDecisionEngine,
    decision_config: dict | None = None,
):
    config_dict = {**deployment_dict, "downstream_agents": downstream_section(fakes)}
    if decision_config:
        config_dict["decision"] = decision_config
    config = OrchestratorDeploymentConfig.model_validate(config_dict)
    run_control = FakeRunControl()
    assembly = await assemble(
        config,
        instance_overrides={"decision_engine": engine, "run_control": run_control},
    )
    return assembly, run_control


@pytest.fixture()
def specialist_fakes(fake_agent_factory):
    return {
        "intent_ingestion": fake_agent_factory("intent-ingestion"),
        "data_factory": fake_agent_factory("data-factory"),
        "intent_agent_developer": fake_agent_factory("intent-agent-developer"),
    }


# ------------------------------------------------------------------ VER-001


async def test_developer_is_blocked_without_alignment_evidence(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "call_agent",
                "target_agent": "intent-agent-developer",
                "goal": "构建 Agent",
            }
        ]
    )
    assembly, _run_control = await _assemble_with_loop(
        deployment_dict,
        injected_credentials,
        fakes=specialist_fakes,
        engine=engine,
    )
    developer = specialist_fakes["intent_agent_developer"]
    async with developer:
        workspace = workspace_factory("w-lineage-missing")
        chunks = await _run_query(
            assembly.instance,
            "bs-lineage-missing",
            [{"role": "user", "content": "构建 Agent"}],
            workspace,
            seed_lineage=False,
        )

    assert chunks[-1].get("waiting_input") is True
    assert "缺少可验证的 lineage" in chunks[-1]["text"]
    assert developer.received == []


async def test_ver_001_dynamic_path_and_structured_decisions(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    """VER-001：从任意 Agent 开始的动态路径；每轮决策结构化留痕（动作+目标+依据）。"""
    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "call_agent",
                "target_agent": "intent-agent-developer",
                "goal": "直接组装（材料已含清单与数据）",
                "reason": "跳过清单与数据阶段",
            },
            {"kind": "finish_turn", "reply": "产物已交付。", "passed": None},
        ]
    )
    assembly, _rc = await _assemble_with_loop(
        deployment_dict,
        injected_credentials,
        fakes=specialist_fakes,
        engine=engine,
    )
    instance = assembly.instance
    async with specialist_fakes["intent_agent_developer"] as developer:
        workspace = workspace_factory("w-dynamic")
        chunks = await _run_query(instance, "bs-dynamic", [{"role": "user", "content": "构建财报 Agent"}], workspace)
    assert chunks[-1]["text"].startswith("产物已交付")
    assert developer.received, "决策的 call_agent 未到达下游"
    # 结构化决策留痕：动作 + 目标 + 依据。
    records = instance.executions_for_session("bs-dynamic")
    decisions = records[0]["decisions"]
    assert [d["kind"] for d in decisions] == ["call_agent", "finish_turn"]
    assert decisions[0]["target"] == "intent-agent-developer"
    assert decisions[0]["reason"] == "跳过清单与数据阶段"
    # 结果引用写回对应槽位（FEAT-003 链路在循环内复用）。
    state = instance.sessions["bs-dynamic"]
    assert state.agent_result_refs.intent_agent_developer
    assert state.status is SessionStatus.WAITING_INPUT


async def test_single_professional_action_scope_stops_before_second_dispatch(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    """当前轮限制为一个专业动作时，不能依赖模型自觉输出 finish_turn。"""

    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "call_agent",
                "target_agent": "intent-agent-developer",
                "goal": "验证当前候选",
                "reason": "先验证产物侧假设",
            },
            {
                "kind": "call_agent",
                "target_agent": "data-factory",
                "goal": "不应执行的第二个动作",
                "reason": "继续历史流程",
            },
        ]
    )
    assembly, _run_control = await _assemble_with_loop(
        deployment_dict,
        injected_credentials,
        fakes=specialist_fakes,
        engine=engine,
    )
    developer = specialist_fakes["intent_agent_developer"]
    data_factory = specialist_fakes["data_factory"]
    async with developer, data_factory:
        workspace = workspace_factory("w-single-professional-action")
        chunks = await _run_query(
            assembly.instance,
            "bs-single-professional-action",
            [
                {
                    "role": "user",
                    "content": "只执行一个新的专业 Agent 动作，完成后立即停止。",
                }
            ],
            workspace,
        )

    assert developer.received
    assert data_factory.received == []
    assert "仅执行一次 intent-agent-developer" in chunks[-1]["text"]
    decisions = assembly.instance.executions_for_session("bs-single-professional-action")[0]["decisions"]
    assert [item["kind"] for item in decisions] == ["call_agent", "finish_turn"]


async def test_ingestion_finding_decision_is_forwarded_as_structured_metadata(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "继续修订/处理：登记业务裁决",
                "reason": "用户确认当前 finding",
                "finding_id": "semantic-ba34591a88a96e22",
                "decision": "confirm",
                "note": "保留两个 Intent，双边改写，定投操作优先",
            },
            {"kind": "finish_turn", "reply": "裁决已登记。"},
        ]
    )
    assembly, _rc = await _assemble_with_loop(
        deployment_dict,
        injected_credentials,
        fakes=specialist_fakes,
        engine=engine,
    )
    ingestion = specialist_fakes["intent_ingestion"]
    async with ingestion:
        workspace = workspace_factory("w-ingestion-finding-decision")
        await _run_query(
            assembly.instance,
            "bs-ingestion-finding-decision",
            [{"role": "user", "content": "确认该目录冲突"}],
            workspace,
        )

    assert ingestion.received[-1]["finding_id"] == "semantic-ba34591a88a96e22"
    assert ingestion.received[-1]["decision"] == "confirm"
    assert ingestion.received[-1]["note"] == "保留两个 Intent，双边改写，定投操作优先"


async def test_ingestion_work_id_is_recovered_from_current_user_turn(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    """模型漏填结构化字段时，当前用户明确给出的唯一 work_id 仍能续办。"""
    work_id = DECISION_WORK_ID
    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "继续修订/处理：验证基金定投与偏债基金边界",
            },
            {"kind": "finish_turn", "reply": "验证请求已提交。"},
        ]
    )
    assembly, _rc = await _assemble_with_loop(
        deployment_dict, injected_credentials, fakes=specialist_fakes, engine=engine
    )
    ingestion = specialist_fakes["intent_ingestion"]
    async with ingestion:
        workspace = workspace_factory("w-ingestion-user-work-id")
        await _run_query(
            assembly.instance,
            "bs-ingestion-user-work-id",
            [
                {
                    "role": "user",
                    "content": f"继续 work_id={work_id} 并验证目录边界",
                }
            ],
            workspace,
        )

    assert ingestion.received[-1]["work_id"] == work_id


async def test_ingestion_current_review_targets_are_forwarded_structurally(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    work_id = DECISION_WORK_ID
    catalog = f"requirements/intent-ingestion/{work_id}/v009-b001/intents.csv"
    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "复核当前目录中的基金定投边界",
                "reason": "人工复核提出新的目录边界证据",
                "work_id": work_id,
                "ingestion_operation": "review_current",
                "material_refs": [{"kind": "workspace-path", "locator": catalog}],
                "review_targets": [
                    {
                        "intent_names": ["基金定投", "偏债基金"],
                        "boundary_rule": "查询定投计划属于基金定投，操作维度优先",
                    },
                    {
                        "intent_names": ["基金定投", "查询定投计划"],
                        "boundary_rule": "模型虚构的目录目标不得传给 Ingestion",
                    },
                ],
            },
            {"kind": "finish_turn", "reply": "定向复核已提交。"},
        ]
    )
    assembly, _rc = await _assemble_with_loop(
        deployment_dict, injected_credentials, fakes=specialist_fakes, engine=engine
    )
    ingestion = specialist_fakes["intent_ingestion"]
    async with ingestion:
        workspace = workspace_factory("w-ingestion-current-review")
        _write_intent_catalog(workspace, catalog, ("基金定投", "偏债基金"))
        await _run_query(
            assembly.instance,
            "bs-ingestion-current-review",
            [{"role": "user", "content": f"使用 {catalog} 复核基金边界"}],
            workspace,
        )

    assert ingestion.received[-1]["operation"] == "review_current"
    assert ingestion.received[-1]["work_id"] == work_id
    assert ingestion.received[-1]["review_targets"] == [
        {
            "intent_names": ["基金定投", "偏债基金"],
            "boundary_rule": "查询定投计划属于基金定投，操作维度优先",
        }
    ]


async def test_ingestion_review_uses_explicit_work_id_for_nonstandard_catalog(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    work_id = DECISION_WORK_ID
    catalog = "requirements/imported-catalogs/current-intents.csv"
    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "复核当前目录中的基金边界",
                "work_id": work_id,
                "ingestion_operation": "review_current",
                "material_refs": [{"kind": "workspace-path", "locator": catalog}],
                "review_targets": [
                    {
                        "intent_names": ["基金定投", "偏债基金"],
                        "boundary_rule": "所有基金定投操作归基金定投",
                    }
                ],
            },
            {"kind": "finish_turn", "reply": "定向复核已提交。"},
        ]
    )
    assembly, _rc = await _assemble_with_loop(
        deployment_dict, injected_credentials, fakes=specialist_fakes, engine=engine
    )
    ingestion = specialist_fakes["intent_ingestion"]
    async with ingestion:
        workspace = workspace_factory("w-ingestion-review-nonstandard-catalog")
        _write_intent_catalog(workspace, catalog, ("基金定投", "偏债基金"))
        await _run_query(
            assembly.instance,
            "bs-ingestion-review-nonstandard-catalog",
            [{"role": "user", "content": f"使用 {catalog} 复核基金边界"}],
            workspace,
        )

    assert ingestion.received[-1]["work_id"] == work_id


async def test_ingestion_review_blocks_catalog_work_id_mismatch(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    action_work_id = DECISION_WORK_ID
    catalog_work_id = "another-work"
    catalog = f"requirements/intent-ingestion/{catalog_work_id}/v009-b001/intents.csv"
    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "复核当前目录中的基金边界",
                "work_id": action_work_id,
                "ingestion_operation": "review_current",
                "material_refs": [{"kind": "workspace-path", "locator": catalog}],
                "review_targets": [
                    {
                        "intent_names": ["基金定投", "偏债基金"],
                        "boundary_rule": "所有基金定投操作归基金定投",
                    }
                ],
            },
            {"kind": "finish_turn", "reply": "身份不一致，停止复核。"},
        ]
    )
    assembly, _rc = await _assemble_with_loop(
        deployment_dict, injected_credentials, fakes=specialist_fakes, engine=engine
    )
    ingestion = specialist_fakes["intent_ingestion"]
    async with ingestion:
        workspace = workspace_factory("w-ingestion-review-work-id-mismatch")
        _write_intent_catalog(workspace, catalog, ("基金定投", "偏债基金"))
        await _run_query(
            assembly.instance,
            "bs-ingestion-review-work-id-mismatch",
            [{"role": "user", "content": f"使用 {catalog} 复核基金边界"}],
            workspace,
        )

    assert ingestion.received == []


async def test_duplicate_ingestion_current_review_is_suppressed_in_one_turn(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    work_id = DECISION_WORK_ID
    catalog = f"requirements/intent-ingestion/{work_id}/v009-b001/intents.csv"
    action = {
        "kind": "call_agent",
        "target_agent": "intent-ingestion",
        "goal": "复核当前基金边界",
        "work_id": work_id,
        "ingestion_operation": "review_current",
        "material_refs": [{"kind": "workspace-path", "locator": catalog}],
        "review_targets": [
            {
                "intent_names": ["基金定投", "偏债基金"],
                "boundary_rule": "所有基金定投操作归基金定投",
            }
        ],
    }
    engine = ScriptedDecisionEngine([action, action, {"kind": "finish_turn", "reply": "重复复核已抑制。"}])
    assembly, _rc = await _assemble_with_loop(
        deployment_dict, injected_credentials, fakes=specialist_fakes, engine=engine
    )
    ingestion = specialist_fakes["intent_ingestion"]
    async with ingestion:
        workspace = workspace_factory("w-ingestion-current-review-dedup")
        _write_intent_catalog(workspace, catalog, ("基金定投", "偏债基金"))
        await _run_query(
            assembly.instance,
            "bs-ingestion-current-review-dedup",
            [{"role": "user", "content": f"使用 {catalog} 复核一次即可"}],
            workspace,
        )

    assert len(ingestion.received) == 1


async def test_all_unknown_ingestion_review_targets_are_blocked_before_dispatch(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    work_id = DECISION_WORK_ID
    catalog = f"requirements/intent-ingestion/{work_id}/v009-b001/intents.csv"
    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "复核不存在的目录目标",
                "work_id": work_id,
                "ingestion_operation": "review_current",
                "material_refs": [{"kind": "workspace-path", "locator": catalog}],
                "review_targets": [
                    {
                        "intent_names": ["基金定投", "查询定投计划"],
                        "boundary_rule": "模型输出包含目录外名称",
                    }
                ],
            },
            {"kind": "finish_turn", "reply": "目录外目标已拒绝。"},
        ]
    )
    assembly, _rc = await _assemble_with_loop(
        deployment_dict, injected_credentials, fakes=specialist_fakes, engine=engine
    )
    ingestion = specialist_fakes["intent_ingestion"]
    async with ingestion:
        workspace = workspace_factory("w-ingestion-current-review-invalid")
        _write_intent_catalog(workspace, catalog, ("基金定投", "偏债基金"))
        await _run_query(
            assembly.instance,
            "bs-ingestion-current-review-invalid",
            [{"role": "user", "content": f"使用 {catalog} 复核目录"}],
            workspace,
        )

    assert ingestion.received == []


def test_catalog_intent_names_supports_formal_xlsx_output(tmp_path: Path) -> None:
    from openpyxl import Workbook

    locator = "requirements/intent-ingestion/work-1/v001-b001/intents.xlsx"
    path = tmp_path / Path(locator)
    path.parent.mkdir(parents=True)
    workbook = Workbook()
    worksheet = workbook.active
    worksheet.append(("intent_name", "intent_description", "layer"))
    worksheet.append(("登录记录", "查询历史登录记录", "账户"))
    worksheet.append(("登录管理", "管理登录方式", "账户"))
    workbook.save(path)
    workbook.close()

    assert _catalog_intent_names(tmp_path, locator) == frozenset({"登录记录", "登录管理"})


async def test_duplicate_ingestion_finding_decision_is_not_dispatched_twice(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    """同一用户轮次可登记多个 finding，但重复 ID 不得污染下游审计。"""
    first = "semantic-ba34591a88a96e22"
    second = "semantic-43f2fea57161e348"
    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "继续修订/处理：登记第一项业务裁决",
                "reason": "用户确认第一项 finding",
                "finding_id": first,
                "decision": "confirm",
            },
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "继续修订/处理：不得重复第一项",
                "reason": "模型错误地再次选择第一项",
                "finding_id": first,
                "decision": "confirm",
            },
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "继续修订/处理：登记第二项业务裁决",
                "reason": "用户确认第二项 finding",
                "finding_id": second,
                "decision": "confirm",
            },
            {"kind": "finish_turn", "reply": "两项裁决已分别登记。"},
        ]
    )
    assembly, _rc = await _assemble_with_loop(
        deployment_dict,
        injected_credentials,
        fakes=specialist_fakes,
        engine=engine,
    )
    ingestion = specialist_fakes["intent_ingestion"]
    async with ingestion:
        workspace = workspace_factory("w-ingestion-multiple-decisions")
        await _run_query(
            assembly.instance,
            "bs-ingestion-multiple-decisions",
            [{"role": "user", "content": "确认两项目录冲突"}],
            workspace,
        )

    assert [item["finding_id"] for item in ingestion.received] == [first, second]


async def test_ingestion_bulk_decisions_forwarded_as_structured_metadata(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    """decisions 数组经 extra_metadata 随 A2A 载荷整批透传。"""
    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "继续修订/处理：批量登记业务裁决",
                "reason": "用户批量确认当前 findings",
                "work_id": DECISION_WORK_ID,
                "decisions": [
                    {
                        "finding_id": "semantic-ba34591a88a96e22",
                        "decision": "confirm",
                        "note": "保留两个 Intent，双边改写，定投计划操作优先",
                    },
                    {
                        "finding_id": "semantic-0123456789abcdef",
                        "decision": "reject",
                    },
                ],
            },
            {"kind": "finish_turn", "reply": "批量裁决已登记。"},
        ]
    )
    assembly, _rc = await _assemble_with_loop(
        deployment_dict, injected_credentials, fakes=specialist_fakes, engine=engine
    )
    ingestion = specialist_fakes["intent_ingestion"]
    async with ingestion:
        workspace = workspace_factory("w-ingestion-bulk-decisions")
        await _run_query(
            assembly.instance,
            "bs-ingestion-bulk-decisions",
            [{"role": "user", "content": "批量确认目录冲突"}],
            workspace,
        )

    assert ingestion.received[-1]["decisions"] == [
        {
            "finding_id": "semantic-ba34591a88a96e22",
            "decision": "confirm",
            "note": "保留两个 Intent，双边改写，定投计划操作优先",
        },
        {"finding_id": "semantic-0123456789abcdef", "decision": "reject"},
    ]
    assert ingestion.received[-1]["work_id"] == DECISION_WORK_ID


async def test_ingestion_bulk_decisions_filter_inactive_finding_ids(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    """有完整活动集合证据时，只把仍活动的 Finding 交给 Ingestion。"""
    from openjiuwen.core.single_agent.schema.agent_result import Artifact, Part

    active_id = "semantic-ba34591a88a96e22"
    stale_id = "semantic-0123456789abcdef"
    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "继续修订/处理：取得最新复核状态",
            },
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "继续修订/处理：登记活动项",
                "decisions": [
                    {"finding_id": active_id, "decision": "confirm"},
                    {"finding_id": stale_id, "decision": "confirm"},
                ],
            },
            {"kind": "finish_turn", "reply": "活动项已登记。"},
        ]
    )

    def _script(_payload):
        return [
            {
                "status": "completed",
                "artifacts": [
                    Artifact(
                        artifactId="result",
                        name="result",
                        parts=[
                            Part(
                                data={
                                    "ok": True,
                                    "operation": "continue",
                                    "work_id": DECISION_WORK_ID,
                                    "status": "needs_review",
                                    "result": {
                                        "feedback": {
                                            "items": [
                                                {
                                                    "finding_id": active_id,
                                                    "status": "needs_review",
                                                }
                                            ]
                                        }
                                    },
                                }
                            )
                        ],
                    )
                ],
            }
        ]

    assembly, _rc = await _assemble_with_loop(
        deployment_dict, injected_credentials, fakes=specialist_fakes, engine=engine
    )
    ingestion = specialist_fakes["intent_ingestion"]
    async with ingestion:
        ingestion.set_script(_script)
        workspace = workspace_factory("w-filter-inactive-ingestion-decisions")
        await _run_query(
            assembly.instance,
            "bs-filter-inactive-ingestion-decisions",
            [{"role": "user", "content": "只登记当前活动项"}],
            workspace,
        )

    assert len(ingestion.received) == 2
    assert ingestion.received[-1]["decisions"] == [{"finding_id": active_id, "decision": "confirm"}]
    assert ingestion.received[-1]["work_id"] == DECISION_WORK_ID


async def test_ingestion_bulk_decisions_suppress_all_inactive_ids(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    """批量动作全为失活 ID 时不产生第二次下游写入。"""
    from openjiuwen.core.single_agent.schema.agent_result import Artifact, Part

    active_id = "semantic-ba34591a88a96e22"
    stale_id = "semantic-0123456789abcdef"
    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "继续修订/处理：取得最新复核状态",
            },
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "继续修订/处理：不得登记失活项",
                "decisions": [{"finding_id": stale_id, "decision": "confirm"}],
            },
            {"kind": "finish_turn", "reply": "失活项已忽略。"},
        ]
    )

    def _script(_payload):
        return [
            {
                "status": "completed",
                "artifacts": [
                    Artifact(
                        artifactId="result",
                        name="result",
                        parts=[
                            Part(
                                data={
                                    "ok": True,
                                    "operation": "continue",
                                    "status": "needs_review",
                                    "result": {
                                        "feedback": {
                                            "items": [
                                                {
                                                    "finding_id": active_id,
                                                    "status": "needs_review",
                                                }
                                            ]
                                        }
                                    },
                                }
                            )
                        ],
                    )
                ],
            }
        ]

    assembly, _rc = await _assemble_with_loop(
        deployment_dict, injected_credentials, fakes=specialist_fakes, engine=engine
    )
    ingestion = specialist_fakes["intent_ingestion"]
    async with ingestion:
        ingestion.set_script(_script)
        workspace = workspace_factory("w-suppress-inactive-ingestion-decisions")
        await _run_query(
            assembly.instance,
            "bs-suppress-inactive-ingestion-decisions",
            [{"role": "user", "content": "不要重复登记旧项"}],
            workspace,
        )

    assert len(ingestion.received) == 1


async def test_ingestion_empty_bulk_decisions_rejected_before_dispatch(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    """空 decisions 数组 fail-closed：解析层显式拒绝，绝不派发到下游。"""
    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "空批裁决",
                "decisions": [],
            },
            {"kind": "finish_turn", "reply": "不应到达。"},
        ]
    )
    assembly, _rc = await _assemble_with_loop(
        deployment_dict, injected_credentials, fakes=specialist_fakes, engine=engine
    )
    instance = assembly.instance
    workspace = workspace_factory("w-empty-bulk")
    chunks = await _run_query(instance, "bs-empty-bulk", [{"role": "user", "content": "批量确认"}], workspace)
    final = chunks[-1]
    assert final["downstream_error"] == "orchestrator.decision_empty_decisions"
    assert not specialist_fakes["intent_ingestion"].received


async def test_ver_001_invalid_engine_output_rejected(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    """VER-001 边界：决策输出非法（未知动作）显式拒绝，不静默落到默认路径。"""
    engine = ScriptedDecisionEngine([{"kind": "restart_pipeline"}])
    assembly, _rc = await _assemble_with_loop(
        deployment_dict, injected_credentials, fakes=specialist_fakes, engine=engine
    )
    instance = assembly.instance
    workspace = workspace_factory("w-invalid-decision")
    chunks = await _run_query(instance, "bs-bad", [{"role": "user", "content": "构建"}], workspace)
    final = chunks[-1]
    assert final["downstream_error"] == "orchestrator.decision_unknown_action"
    assert "显式拒绝" in final["text"]
    assert not specialist_fakes["intent_ingestion"].received
    assert not specialist_fakes["data_factory"].received
    assert not specialist_fakes["intent_agent_developer"].received


async def test_ver_001_ask_user_waits_for_input(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    """VER-001/反问：ask_user 走时点二正式入口（待答问题随 Session 持久化）。"""
    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "ask_user",
                "questions": [{"question": "验收阈值是多少？", "reason": "缺验收目标"}],
            }
        ]
    )
    assembly, _rc = await _assemble_with_loop(
        deployment_dict, injected_credentials, fakes=specialist_fakes, engine=engine
    )
    instance = assembly.instance
    workspace = workspace_factory("w-ask")
    chunks = await _run_query(instance, "bs-ask", [{"role": "user", "content": "构建"}], workspace)
    assert chunks[-1].get("waiting_input") is True
    assert "验收阈值" in chunks[-1]["text"]
    state = instance.sessions["bs-ask"]
    assert state.status is SessionStatus.WAITING_INPUT
    assert [q.question for q in state.pending_questions] == ["验收阈值是多少？"]
    persisted = await assembly.state_store.restore_or_raise("bs-ask")
    assert persisted.pending_questions == state.pending_questions


async def test_launch_registers_explicit_user_materials_before_evaluation(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """评测动作内的用户材料先入 Session，再组装结构化 evaluation_task。"""
    evaluation = fake_agent_factory("evaluation", script=make_evaluation_script([_passed_verdict()]))
    fakes = {**specialist_fakes, "evaluation": evaluation}
    catalog = "requirements/catalog-v1/intents.jsonl"
    testset = "testsets/dataset-v1/samples.jsonl"
    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "launch_for_evaluation",
                "artifact_ref": ARTIFACT_REF,
                "material_refs": [
                    {"kind": "workspace-path", "locator": catalog},
                    {"kind": "workspace-path", "locator": testset},
                ],
            }
        ]
    )
    assembly, _run_control = await _assemble_with_loop(
        deployment_dict,
        injected_credentials,
        fakes=fakes,
        engine=engine,
    )
    instance = assembly.instance
    session_id = "bs-launch-user-materials"
    async with evaluation:
        workspace = workspace_factory("w-launch-user-materials")
        chunks = await _run_query(
            instance,
            session_id,
            [{"role": "user", "content": f"请使用 {catalog} 和 {testset} 评测"}],
            workspace,
        )

    assert chunks[-1].get("evaluation_passed") is True
    assert [ref.locator for ref in instance.sessions[session_id].material_refs] == [
        catalog,
        testset,
    ]


async def test_current_user_materials_override_old_result_slots(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """本轮用户明确给出的 v2 优先于 Session 专业 Agent 旧结果 v1。"""
    evaluation = fake_agent_factory("evaluation", script=make_evaluation_script([_passed_verdict()]))
    fakes = {**specialist_fakes, "evaluation": evaluation}
    catalog_v1 = "requirements/catalog-v1/intents.jsonl"
    testset_v1 = "testsets/dataset-v1/samples.jsonl"
    catalog_v2 = "requirements/catalog-v2/intents.jsonl"
    testset_v2 = "testsets/dataset-v2/samples.jsonl"
    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "launch_for_evaluation",
                "artifact_ref": ARTIFACT_REF,
                "material_refs": [
                    {"kind": "workspace-path", "locator": catalog_v2},
                    {"kind": "workspace-path", "locator": testset_v2},
                ],
            }
        ]
    )
    assembly, _run_control = await _assemble_with_loop(
        deployment_dict, injected_credentials, fakes=fakes, engine=engine
    )
    session_id = "bs-current-materials-override-results"
    seeded = SessionState(session_id=session_id)
    seeded.agent_result_refs.intent_ingestion = [ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=catalog_v1)]
    seeded.agent_result_refs.data_factory = [ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=testset_v1)]
    await assembly.state_store.save(session_id, seeded)

    async with evaluation:
        workspace = workspace_factory("w-current-materials-override-results")
        await _run_query(
            assembly.instance,
            session_id,
            [
                {
                    "role": "user",
                    "content": f"请改用 {catalog_v2} 和 {testset_v2} 评测",
                }
            ],
            workspace,
        )

    task = evaluation.received[-1]["evaluation_task"]
    assert task["intent_catalog"]["locator"] == catalog_v2
    assert [item["locator"] for item in task["testsets"]] == [testset_v2, testset_v1]


async def test_model_generated_materials_are_not_registered_or_preferred(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """未出现在用户输入中的模型引用不得登记或覆盖可信结果槽位。"""
    evaluation = fake_agent_factory("evaluation", script=make_evaluation_script([_passed_verdict()]))
    fakes = {**specialist_fakes, "evaluation": evaluation}
    catalog_v1 = "requirements/catalog-v1/intents.jsonl"
    testset_v1 = "testsets/dataset-v1/samples.jsonl"
    invented_catalog = "requirements/invented/intents.jsonl"
    invented_testset = "testsets/invented/samples.jsonl"
    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "launch_for_evaluation",
                "artifact_ref": ARTIFACT_REF,
                "material_refs": [
                    {"kind": "workspace-path", "locator": invented_catalog},
                    {"kind": "workspace-path", "locator": invented_testset},
                ],
            }
        ]
    )
    assembly, _run_control = await _assemble_with_loop(
        deployment_dict, injected_credentials, fakes=fakes, engine=engine
    )
    session_id = "bs-reject-model-generated-materials"
    seeded = SessionState(session_id=session_id)
    seeded.agent_result_refs.intent_ingestion = [ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=catalog_v1)]
    seeded.agent_result_refs.data_factory = [ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=testset_v1)]
    await assembly.state_store.save(session_id, seeded)

    async with evaluation:
        workspace = workspace_factory("w-reject-model-generated-materials")
        await _run_query(
            assembly.instance,
            session_id,
            [{"role": "user", "content": "请评测当前产物"}],
            workspace,
        )

    state = assembly.instance.sessions[session_id]
    assert state.material_refs == []
    task = evaluation.received[-1]["evaluation_task"]
    assert task["intent_catalog"]["locator"] == catalog_v1
    assert [item["locator"] for item in task["testsets"]] == [testset_v1]


async def test_lineage_dispatch_excludes_historical_catalog_versions(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    specialist_fakes,
):
    """多版本 Session 的 lineage 请求只向 Data Factory 转交当前目录。"""

    catalog_v1 = "requirements/catalog-v1/intents.csv"
    catalog_v2 = "requirements/catalog-v2/intents.csv"
    manifest = "testsets/data_lineage_manifest.json"
    dataset = "testsets/main-dataset.xlsx"
    acceptance = "requirements/catalog-v2/acceptance.json"
    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "call_agent",
                "target_agent": "data-factory",
                "goal": "按最新目录执行 lineage 检查",
                "lineage_operation": "inspect_lineage",
                "material_refs": [
                    {"kind": "workspace-path", "locator": catalog_v1},
                    {"kind": "workspace-path", "locator": catalog_v2},
                    {"kind": "workspace-path", "locator": acceptance},
                    {"kind": "workspace-path", "locator": manifest},
                ],
            },
            {"kind": "finish_turn", "reply": "lineage 检查已完成"},
        ]
    )
    assembly, _run_control = await _assemble_with_loop(
        deployment_dict,
        injected_credentials,
        fakes=specialist_fakes,
        engine=engine,
    )
    session_id = "bs-lineage-current-catalog-only"
    seeded = SessionState(session_id=session_id)
    seeded.agent_result_refs.intent_ingestion = [
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=catalog_v1),
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=catalog_v2),
    ]
    seeded.material_refs = [
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=acceptance),
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=manifest),
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=dataset),
    ]
    await assembly.state_store.save(session_id, seeded)
    workspace = workspace_factory("w-lineage-current-catalog-only")
    for locator in (catalog_v1, catalog_v2):
        path = workspace / locator
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(
            "intent_name,intent_description\n财富,财富服务\n",
            encoding="utf-8",
        )
    dataset_path = workspace / dataset
    dataset_path.parent.mkdir(parents=True, exist_ok=True)
    dataset_path.write_text("trusted dataset\n", encoding="utf-8")
    (workspace / manifest).write_text(
        json.dumps(
            {
                "kind": "data_factory_lineage",
                "assets": [{"locator": dataset, "sha256": "a" * 64}],
            }
        ),
        encoding="utf-8",
    )

    async with specialist_fakes["data_factory"]:
        chunks = await _run_query(
            assembly.instance,
            session_id,
            [{"role": "user", "content": "请检查当前目录与数据的 lineage"}],
            workspace,
            seed_lineage=False,
        )

    assert specialist_fakes["data_factory"].received, chunks
    payload = specialist_fakes["data_factory"].received[-1]
    assert payload["data_part"]["lineage_operation"] == "inspect_lineage"
    assert [ref["locator"] for ref in payload["material_refs"]] == [
        catalog_v2,
        acceptance,
        manifest,
        dataset,
    ]


# ------------------------------------------------------------------ VER-002


@dataclass
class DecisionLoopAttrFixtures:
    deployment_dict: object
    injected_credentials: object
    workspace_factory: object
    fake_agent_factory: object
    specialist_fakes: object
    attribution_text: object
    category: object
    target_attr: object
    target_agent: object


@pytest.fixture
async def decision_loop_attr_fixtures(request):
    """Assemble decision-loop attribute fixtures into one dataclass."""
    return DecisionLoopAttrFixtures(
        deployment_dict=request.getfixturevalue("deployment_dict"),
        injected_credentials=request.getfixturevalue("injected_credentials"),
        workspace_factory=request.getfixturevalue("workspace_factory"),
        fake_agent_factory=request.getfixturevalue("fake_agent_factory"),
        specialist_fakes=request.getfixturevalue("specialist_fakes"),
        attribution_text=request.getfixturevalue("attribution_text"),
        category=request.getfixturevalue("category"),
        target_attr=request.getfixturevalue("target_attr"),
        target_agent=request.getfixturevalue("target_agent"),
    )


@pytest.mark.parametrize(
    ("attribution_text", "category", "target_attr", "target_agent"),
    [
        ("标准 Intent 清单存在语义冲突，层级校验未通过", "intent-manifest", "intent_ingestion", "intent-ingestion"),
        ("训练数据集质量不达标，数据覆盖不足", "data", "data_factory", "data-factory"),
        ("生成的 agent 产物组装错误，配置缺失", "artifact", "intent_agent_developer", "intent-agent-developer"),
    ],
)
async def test_ver_002_failed_evaluation_reroutes_by_attribution(
    decision_loop_attr_fixtures: DecisionLoopAttrFixtures,
):
    """VER-002：FAILED + 归因类别 → 转交正确 Agent 修正 → 重新评估 → 达标结束。"""
    fx = decision_loop_attr_fixtures
    deployment_dict = fx.deployment_dict
    injected_credentials = fx.injected_credentials
    workspace_factory = fx.workspace_factory
    fake_agent_factory = fx.fake_agent_factory
    specialist_fakes = fx.specialist_fakes
    attribution_text = fx.attribution_text
    category = fx.category
    target_attr = fx.target_attr
    target_agent = fx.target_agent
    evaluation = fake_agent_factory(
        "evaluation",
        script=make_evaluation_script([_failed_verdict(attribution_text), _passed_verdict()]),
    )
    fakes = {**specialist_fakes, "evaluation": evaluation}
    engine = ScriptedDecisionEngine(
        [
            {"kind": "call_agent", "target_agent": "intent-agent-developer", "goal": "组装 Intent Agent"},
            {"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF},
            {"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF},
        ]
    )
    assembly, run_control = await _assemble_with_loop(deployment_dict, injected_credentials, fakes=fakes, engine=engine)
    instance = assembly.instance
    session_id = f"bs-reroute-{category}"
    catalog_ref = ResourceRef(
        kind=ResourceKind.WORKSPACE_PATH,
        locator="requirements/catalog-v1/intents.jsonl",
    )
    testset_ref = ResourceRef(
        kind=ResourceKind.WORKSPACE_PATH,
        locator="testsets/dataset-v1/samples.jsonl",
    )
    seeded = SessionState(session_id=session_id)
    seeded.agent_result_refs.intent_ingestion = [catalog_ref]
    seeded.agent_result_refs.data_factory = [testset_ref]
    await assembly.state_store.save(session_id, seeded)
    async with (
        specialist_fakes["intent_ingestion"],
        specialist_fakes["data_factory"],
        specialist_fakes["intent_agent_developer"],
        evaluation,
    ):
        workspace = workspace_factory(f"w-reroute-{category}")
        chunks = await _run_query(instance, session_id, [{"role": "user", "content": "构建"}], workspace)
    final = chunks[-1]
    assert "评测达标" in final["text"]
    assert final.get("evaluation_passed") is True
    # 修正转交：归因目标被调用（产物归因时 Developer 为首调 + 修正共两次）。
    expected_calls = 2 if target_attr == "intent_agent_developer" else 1
    target_fake = fakes.get(target_attr)
    assert target_fake is not None
    assert len(target_fake.received) == expected_calls
    correction_payload = target_fake.received[-1]
    try:
        material_refs = correction_payload["material_refs"]
        correction_query = correction_payload["query"]
    except KeyError as exc:
        raise AssertionError("correction payload misses required contract fields") from exc
    correction_locators: set[str] = set()
    for ref in material_refs:
        try:
            locator = ref["locator"]
        except KeyError as exc:
            raise AssertionError("correction material ref misses locator") from exc
        correction_locators.add(str(locator))
    report_locator = "reports/run-1/summary.json"
    assert report_locator in correction_locators
    assert report_locator in correction_query
    assert catalog_ref.locator in correction_locators
    if category == "intent-manifest":
        assert correction_locators == {catalog_ref.locator, report_locator}
        assert "新的可追踪 Intent 清单版本" in correction_query
    elif category == "data":
        assert correction_locators == {
            catalog_ref.locator,
            testset_ref.locator,
            report_locator,
        }
        assert ARTIFACT_LOCATOR not in correction_locators
    else:
        # Developer 的 Skill 消费清单/基线产物/评测报告，不消费测试集
        # （评审 Minor：最小材料集合）。
        assert correction_locators == {
            catalog_ref.locator,
            ARTIFACT_LOCATOR,
            report_locator,
        }
    # 重新评估：Evaluation 被调用两次；运行控制拉起两个 Run。
    assert len(evaluation.received) == 2
    assert len(run_control.launched) == 2
    # 实例清理：每个已拉起 Run 恰好停止一次（不跨 Run 复用、不残留）。
    assert len(run_control.handle_ids()) == 2
    assert run_control.stop_count_by_handle() == {handle: 1 for handle in run_control.handle_ids()}
    # 预算消耗与归因随 Session 持久化。
    state = instance.sessions[session_id]
    assert state.correction_budget.used_rounds == 1
    assert state.evaluation_attribution.categories == [category]
    assert state.evaluation_attribution.related_agent == target_agent
    persisted = await assembly.state_store.restore_or_raise(session_id)
    assert persisted.correction_budget.used_rounds == 1


async def test_ver_002_unclassifiable_attribution_never_retries_randomly(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """VER-002 边界：归因不可分类 → 反问用户，绝不随机选 Agent 重试。"""
    evaluation = fake_agent_factory(
        "evaluation",
        script=make_evaluation_script([_failed_verdict("原因不明，需人工判断归属")]),
    )
    fakes = {**specialist_fakes, "evaluation": evaluation}
    engine = ScriptedDecisionEngine([{"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF}])
    assembly, _rc = await _assemble_with_loop(deployment_dict, injected_credentials, fakes=fakes, engine=engine)
    instance = assembly.instance
    async with (
        specialist_fakes["intent_ingestion"],
        specialist_fakes["data_factory"],
        specialist_fakes["intent_agent_developer"],
        evaluation,
    ):
        workspace = workspace_factory("w-unclassified")
        chunks = await _run_query(instance, "bs-unclassified", [{"role": "user", "content": "构建"}], workspace)
    final = chunks[-1]
    assert final.get("waiting_input") is True
    assert "无法归类" in final["text"]
    # 不随机重试：三个修正目标均未被调用，预算未消耗，反问随 Session 持久化。
    for fake in specialist_fakes.values():
        assert not fake.received
    state = instance.sessions["bs-unclassified"]
    assert state.correction_budget.used_rounds == 0
    assert state.pending_questions
    assert state.evaluation_attribution.related_agent is None


async def test_category_evidence_returns_to_dynamic_correction_and_consumes_on_dispatch(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """FEAT-005 facts enable a dynamic correction hypothesis without faking root cause."""

    evaluation = fake_agent_factory(
        "evaluation",
        script=make_evaluation_script([_failed_verdict("原因不明，只有类别级错误事实"), _passed_verdict()]),
    )
    fakes = {**specialist_fakes, "evaluation": evaluation}
    engine = ScriptedDecisionEngine(
        [
            {
                "kind": "call_agent",
                "target_agent": "intent-agent-developer",
                "goal": "组装 Intent Agent",
            },
            {"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF},
            # 模拟模型误选：同一候选尚未修正就再次评测，确定性门禁必须拒绝。
            {"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF},
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "复核主要混淆对是否属于目录边界问题",
            },
            {"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF},
        ]
    )
    assembly, run_control = await _assemble_with_loop(deployment_dict, injected_credentials, fakes=fakes, engine=engine)
    session_id = "bs-structured-badcase"
    workspace = workspace_factory("w-structured-badcase")
    summary_path = workspace / "reports/run-1/summary.json"
    summary_path.parent.mkdir(parents=True, exist_ok=True)
    summary_path.write_text(
        json.dumps(
            {
                "conclusion": "failed",
                "completed": True,
                "padding": "x" * 25000,
                "badcase_analysis": {
                    "testsets": [
                        {
                            "testset_id": "ts-1",
                            "intents": [
                                {
                                    "intent": "登录记录",
                                    "error_count": 3,
                                    "f1": 0.5,
                                }
                            ],
                            "confusion_pairs": [
                                {
                                    "expected_intent": "登录记录",
                                    "predicted_intent": "登录管理",
                                    "count": 3,
                                }
                            ],
                            "error_distribution": {
                                "no_match": 0,
                                "wrong_route": 3,
                                "business_error": 0,
                                "technical_failure": 0,
                            },
                        }
                    ]
                },
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )

    async with (
        specialist_fakes["intent_ingestion"],
        specialist_fakes["intent_agent_developer"],
        evaluation,
    ):
        chunks = await _run_query(
            assembly.instance,
            session_id,
            [{"role": "user", "content": "构建并评测"}],
            workspace,
        )

    assert chunks[-1].get("evaluation_passed") is True
    correction = specialist_fakes["intent_ingestion"].received[-1]
    assert "wrong_route=3" in correction["query"]
    assert "不是模块根因" in correction["query"]
    assert "先验证该修正假设" in correction["query"]
    assert correction["operation"] == "start"
    assert "reports/run-1/summary.json" in {ref["locator"] for ref in correction["material_refs"]}
    state = assembly.instance.sessions[session_id]
    assert state.correction_budget.used_rounds == 1
    assert state.evaluation_attribution.categories == ["wrong_route"]
    assert state.evaluation_attribution.related_agent == "intent-ingestion"
    assert len(evaluation.received) == 2
    assert run_control.stop_count_by_handle() == {handle: 1 for handle in run_control.handle_ids()}


# ------------------------------------------------------------------ VER-003


async def test_ver_003_passed_finishes_immediately_with_artifact_and_report(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """VER-003：达标立即结束（产物 + 报告引用），不再决策、不消耗预算。"""
    evaluation = fake_agent_factory("evaluation", script=make_evaluation_script([_passed_verdict()]))
    fakes = {**specialist_fakes, "evaluation": evaluation}
    engine = ScriptedDecisionEngine([{"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF}])
    assembly, run_control = await _assemble_with_loop(deployment_dict, injected_credentials, fakes=fakes, engine=engine)
    instance = assembly.instance
    async with evaluation:
        workspace = workspace_factory("w-passed")
        chunks = await _run_query(instance, "bs-passed", [{"role": "user", "content": "构建"}], workspace)
    final = chunks[-1]
    assert final.get("evaluation_passed") is True
    assert ARTIFACT_LOCATOR in final["text"]
    assert "reports/run-1/summary.json" in final["text"]
    assert len(engine.decided) == 1, "达标后不应再咨询决策引擎"
    # 实例清理：达标终态恰好停止本 Run 一次（reason=completed）。
    assert run_control.stop_run_calls == [(run_control.handle_ids()[0], "completed")]
    state = instance.sessions["bs-passed"]
    assert state.correction_budget.used_rounds == 0
    assert state.best_candidate_artifact.locator == ARTIFACT_LOCATOR
    assert state.status is SessionStatus.WAITING_INPUT


async def test_ver_003_budget_exhausted_finishes_honestly(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """VER-003：预算耗尽结束（未达标 + 最佳候选 + 报告），不再发起新修正。"""
    evaluation = fake_agent_factory(
        "evaluation",
        script=make_evaluation_script([_failed_verdict("训练数据集质量不达标"), _failed_verdict("数据集仍不达标")]),
    )
    fakes = {**specialist_fakes, "evaluation": evaluation}
    engine = ScriptedDecisionEngine(
        [
            {"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF},
            {"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF},
        ]
    )
    assembly, run_control = await _assemble_with_loop(
        deployment_dict,
        injected_credentials,
        fakes=fakes,
        engine=engine,
        decision_config={"default_correction_budget": 1},
    )
    instance = assembly.instance
    async with specialist_fakes["data_factory"] as factory, evaluation:
        workspace = workspace_factory("w-exhausted")
        chunks = await _run_query(instance, "bs-exhausted", [{"role": "user", "content": "构建"}], workspace)
    final = chunks[-1]
    assert final.get("evaluation_passed") is False, "未达标不得伪装为成功"
    assert "未达标" in final["text"]
    assert "最佳候选" in final["text"] and ARTIFACT_LOCATOR in final["text"]
    assert "reports/run-2/summary.json" in final["text"]
    assert "不再发起新修正" in final["text"]
    # 实例清理：两个 Run 各恰好停止一次（含预算耗尽终态）。
    assert run_control.stop_count_by_handle() == {handle: 1 for handle in run_control.handle_ids()}
    assert len(run_control.handle_ids()) == 2
    # 预算语义：仅消耗一轮、只修正一次；耗尽后决策层未再输出修正动作。
    state = instance.sessions["bs-exhausted"]
    assert state.correction_budget.used_rounds == 1
    assert state.correction_budget.effective_limit == 1
    assert len(factory.received) == 1
    assert len(evaluation.received) == 2
    assert len(engine.decided) == 2, "预算耗尽后不得再咨询决策引擎发起修正"
    assert state.best_candidate_artifact.locator == ARTIFACT_LOCATOR


# ------------------------------------------------------------------ VER-004


async def test_ver_004_budget_override_applied_and_persisted(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    """VER-004：任务开始时的用户覆盖生效并随 Session 持久化，后续轮次沿用。"""
    engine = ScriptedDecisionEngine([{"kind": "finish_turn", "reply": "本轮结束。"}])
    assembly, _rc = await _assemble_with_loop(
        deployment_dict, injected_credentials, fakes=specialist_fakes, engine=engine
    )
    instance = assembly.instance
    workspace = workspace_factory("w-override")
    messages = [
        {
            "role": "user",
            "content": "构建",
            "metadata": {"correction_budget_override": 5},
        }
    ]
    chunks = await _run_query(instance, "bs-override", messages, workspace)
    assert "downstream_error" not in chunks[-1]
    state = instance.sessions["bs-override"]
    assert state.correction_budget.user_override == 5
    assert state.correction_budget.effective_limit == 5
    persisted = await assembly.state_store.restore_or_raise("bs-override")
    assert persisted.correction_budget.user_override == 5


async def test_ver_004_default_budget_from_deployment_config(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    """VER-004：未覆盖时使用部署配置的系统默认预算。"""
    engine = ScriptedDecisionEngine([{"kind": "finish_turn", "reply": "本轮结束。"}])
    assembly, _rc = await _assemble_with_loop(
        deployment_dict,
        injected_credentials,
        fakes=specialist_fakes,
        engine=engine,
        decision_config={"default_correction_budget": 2},
    )
    instance = assembly.instance
    workspace = workspace_factory("w-default-budget")
    await _run_query(instance, "bs-default-budget", [{"role": "user", "content": "构建"}], workspace)
    budget = instance.sessions["bs-default-budget"].correction_budget
    assert budget.user_override is None
    assert budget.system_default == 2
    assert budget.effective_limit == 2


@pytest.mark.parametrize("override", [0, -1, 11, "3", True])
async def test_ver_004_invalid_budget_override_rejected(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes, override
):
    """VER-004 边界：非法预算（负数/零/超上限/非整数）显式拒绝，不落盘。"""
    engine = ScriptedDecisionEngine([{"kind": "finish_turn", "reply": "本轮结束。"}])
    assembly, _rc = await _assemble_with_loop(
        deployment_dict, injected_credentials, fakes=specialist_fakes, engine=engine
    )
    instance = assembly.instance
    workspace = workspace_factory(f"w-bad-budget-{override}")
    messages = [
        {
            "role": "user",
            "content": "构建",
            "metadata": {"correction_budget_override": override},
        }
    ]
    chunks = await _run_query(instance, "bs-bad-budget", messages, workspace)
    final = chunks[-1]
    assert final["downstream_error"] == "orchestrator.budget_override_invalid"
    assert "被拒绝" in final["text"]
    assert not engine.decided, "非法预算拒绝后不应进入决策循环"
    assert instance.sessions["bs-bad-budget"].correction_budget.user_override is None


async def test_ver_004_override_after_task_start_rejected(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    """VER-004 边界：修正闭环已启动（已有已用轮次）后覆盖显式拒绝。"""
    engine = ScriptedDecisionEngine([{"kind": "finish_turn", "reply": "本轮结束。"}])
    assembly, _rc = await _assemble_with_loop(
        deployment_dict, injected_credentials, fakes=specialist_fakes, engine=engine
    )
    seeded = SessionState(session_id="bs-mid-task")
    seeded.correction_budget = CorrectionBudget(used_rounds=1)
    await assembly.state_store.save("bs-mid-task", seeded)
    workspace = workspace_factory("w-mid-task")
    messages = [
        {
            "role": "user",
            "content": "继续",
            "metadata": {"correction_budget_override": 5},
        }
    ]
    chunks = await _run_query(assembly.instance, "bs-mid-task", messages, workspace)
    final = chunks[-1]
    assert final["downstream_error"] == "orchestrator.budget_override_not_at_start"
    persisted = await assembly.state_store.restore_or_raise("bs-mid-task")
    assert persisted.correction_budget.user_override is None
    assert persisted.correction_budget.used_rounds == 1


# ------------------------------------------------------------------ VER-005


def _text_only_script(payload):
    return [{"status": "completed", "text": "看着不错，应该达标了"}]


async def test_ver_005_text_only_completion_is_not_success(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """VER-005：仅文本的 COMPLETED 不是结构化成功结果（完成门禁在循环内生效）。"""
    evaluation = fake_agent_factory("evaluation", script=_text_only_script)
    fakes = {**specialist_fakes, "evaluation": evaluation}
    engine = ScriptedDecisionEngine([{"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF}])
    assembly, run_control = await _assemble_with_loop(deployment_dict, injected_credentials, fakes=fakes, engine=engine)
    instance = assembly.instance
    async with evaluation:
        workspace = workspace_factory("w-text-only")
        chunks = await _run_query(instance, "bs-text-only", [{"role": "user", "content": "构建"}], workspace)
    final = chunks[-1]
    assert final["downstream_error"] == "orchestrator.a2a_result_incomplete"
    assert "不视为成功" in final["text"]
    assert "evaluation_passed" not in final
    # 实例清理：Evaluation 调用失败（异常终态）也恰好停止本 Run 一次。
    assert run_control.stop_run_calls == [(run_control.handle_ids()[0], "call_error")]


async def test_ver_005_missing_report_is_not_success(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """VER-005：报告缺失/不可解析（材料不完整）不视为成功，如实结束。"""
    evaluation = fake_agent_factory("evaluation", script=make_evaluation_script([None]))
    fakes = {**specialist_fakes, "evaluation": evaluation}
    engine = ScriptedDecisionEngine([{"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF}])
    assembly, run_control = await _assemble_with_loop(deployment_dict, injected_credentials, fakes=fakes, engine=engine)
    instance = assembly.instance
    async with evaluation:
        workspace = workspace_factory("w-no-report")
        chunks = await _run_query(instance, "bs-no-report", [{"role": "user", "content": "构建"}], workspace)
    final = chunks[-1]
    assert final["downstream_error"] == "orchestrator.decision_evaluation_report_missing"
    assert "不视为成功" in final["text"]
    assert instance.sessions["bs-no-report"].correction_budget.used_rounds == 0
    # 实例清理：报告缺失终态恰好停止本 Run 一次。
    assert run_control.stop_run_calls == [(run_control.handle_ids()[0], "completed")]


async def test_ver_005_indeterminate_never_enters_correction_loop(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """VER-005/VER-002：INDETERMINATE 不进入修正循环，如实结束且不消耗预算。"""
    evaluation = fake_agent_factory(
        "evaluation",
        script=make_evaluation_script(
            [{"conclusion": "indeterminate", "completed": True, "completion_note": "部分样本未执行"}]
        ),
    )
    fakes = {**specialist_fakes, "evaluation": evaluation}
    engine = ScriptedDecisionEngine([{"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF}])
    assembly, run_control = await _assemble_with_loop(deployment_dict, injected_credentials, fakes=fakes, engine=engine)
    instance = assembly.instance
    async with (
        specialist_fakes["intent_ingestion"],
        specialist_fakes["data_factory"],
        specialist_fakes["intent_agent_developer"],
        evaluation,
    ):
        workspace = workspace_factory("w-indeterminate")
        chunks = await _run_query(instance, "bs-indeterminate", [{"role": "user", "content": "构建"}], workspace)
    final = chunks[-1]
    assert "不进入修正循环" in final["text"]
    assert "evaluation_passed" not in final
    for fake in specialist_fakes.values():
        assert not fake.received, "INDETERMINATE 不得触发修正重试"
    assert instance.sessions["bs-indeterminate"].correction_budget.used_rounds == 0
    # 实例清理：无法判定终态恰好停止本 Run 一次。
    assert run_control.stop_run_calls == [(run_control.handle_ids()[0], "completed")]


async def test_ver_005_incomplete_run_not_treated_as_passed(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """VER-005：未完成 Run（completed=False）即使声称达标也不视为成功。"""
    evaluation = fake_agent_factory(
        "evaluation",
        script=make_evaluation_script([{"conclusion": "passed", "completed": False, "completion_note": "Run 未完成"}]),
    )
    fakes = {**specialist_fakes, "evaluation": evaluation}
    engine = ScriptedDecisionEngine([{"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF}])
    assembly, run_control = await _assemble_with_loop(deployment_dict, injected_credentials, fakes=fakes, engine=engine)
    instance = assembly.instance
    async with evaluation:
        workspace = workspace_factory("w-incomplete-run")
        chunks = await _run_query(instance, "bs-incomplete", [{"role": "user", "content": "构建"}], workspace)
    final = chunks[-1]
    assert final.get("evaluation_passed") is not True
    assert "无法判定或未完成" in final["text"]
    # 实例清理：未完成 Run 终态恰好停止本 Run 一次。
    assert run_control.stop_run_calls == [(run_control.handle_ids()[0], "completed")]


async def test_ver_005_cancel_propagates_through_decision_loop(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """VER-005/取消：断连信号在循环内传播——停止派发、级联取消在途下游 Task。"""
    ingestion = specialist_fakes["intent_ingestion"]
    ingestion.set_script(
        lambda payload: [
            {"status": "working", "text": "开始处理"},
            {"status": "working", "hang": True},
        ]
    )
    engine = ScriptedDecisionEngine([{"kind": "call_agent", "target_agent": "intent-ingestion", "goal": "校验清单"}])
    assembly, run_control = await _assemble_with_loop(
        deployment_dict, injected_credentials, fakes=specialist_fakes, engine=engine
    )
    instance = assembly.instance
    cancel_event = asyncio.Event()
    workspace = workspace_factory("w-loop-cancel")
    async with ingestion:
        chunks: list[dict] = []

        async def _drive() -> None:
            async for chunk, _last in instance.handle_query(
                [{"role": "user", "content": "构建"}],
                "bs-loop-cancel",
                cancel_event,
                workspace_root=str(workspace),
            ):
                chunks.append(chunk)

        driver = asyncio.create_task(_drive())
        for _ in range(200):
            if ingestion.received:
                break
            await asyncio.sleep(0.05)
        assert ingestion.received, "下游调用未开始"
        cancel_event.set()
        await asyncio.wait_for(driver, timeout=15.0)
    final = chunks[-1]
    assert final["stopped_by_disconnect"] is True
    assert ingestion.cancelled_task_ids, "在途下游 Task 未被 A2A 原生取消"
    assert run_control.stopped_sessions == ["bs-loop-cancel"]
    state = instance.sessions["bs-loop-cancel"]
    assert state.status is SessionStatus.CANCELLED
    execution = instance.executions_for_session("bs-loop-cancel")[0]
    assert execution["stopped_by_cancel"] is True


# ------------------------------------------------------- 实例清理（PR #25 复审）


def _failed_task_script(payload):
    return [{"status": "failed", "text": "评测执行失败（断言错误）"}]


async def test_run_instance_stopped_on_evaluation_task_failed(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """实例清理：Evaluation 任务失败（下游异常终态）恰好停止本 Run 一次。"""
    evaluation = fake_agent_factory("evaluation", script=_failed_task_script)
    fakes = {**specialist_fakes, "evaluation": evaluation}
    engine = ScriptedDecisionEngine([{"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF}])
    assembly, run_control = await _assemble_with_loop(deployment_dict, injected_credentials, fakes=fakes, engine=engine)
    async with evaluation:
        workspace = workspace_factory("w-eval-failed")
        chunks = await _run_query(
            assembly.instance,
            "bs-eval-failed",
            [{"role": "user", "content": "构建"}],
            workspace,
        )
    final = chunks[-1]
    assert final["downstream_error"] == "orchestrator.a2a_task_failed"
    assert "不视为成功" in final["text"]
    assert run_control.stop_run_calls == [(run_control.handle_ids()[0], "call_error")]


async def test_run_instance_retained_for_clarify_and_stopped_on_answer_terminal(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """
    实例清理·反问选型（保留并关联）+ 续答闭环（Major 1 诊断场景转正式测试）： WAITING_INPUT 保留实例且 Run 关联按 Session 登记（含句柄/产物/Run 标识）； 答轮续答原 A2A Task
    时实例可用；续答 PASSED+report 经共享终态入口处理—— evaluation_passed=true、达标产物与报告写回、实例恰好停止一次。
    """
    calls = {"n": 0}

    def _clarify_then_pass(payload):
        from openjiuwen.core.single_agent.schema.agent_result import Artifact, Part

        calls["n"] += 1
        if calls["n"] == 1:
            return [{"status": "input-required", "text": "请提供验收阈值"}]
        return [
            {
                "status": "completed",
                "artifacts": [
                    Artifact(
                        artifactId="result",
                        name="result",
                        parts=[Part(text="评测完成")],
                    ),
                    Artifact(
                        artifactId="report",
                        name="report",
                        parts=[
                            Part(
                                url="reports/run-answer/summary.json",
                                media_type="application/json",
                            )
                        ],
                    ),
                    Artifact(
                        artifactId="verdict",
                        name="verdict",
                        parts=[Part(data=_passed_verdict())],
                    ),
                ],
            }
        ]

    evaluation = fake_agent_factory("evaluation", script=_clarify_then_pass)
    fakes = {**specialist_fakes, "evaluation": evaluation}
    engine = ScriptedDecisionEngine([{"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF}])
    assembly, run_control = await _assemble_with_loop(deployment_dict, injected_credentials, fakes=fakes, engine=engine)
    instance = assembly.instance
    async with evaluation:
        workspace = workspace_factory("w-eval-clarify")
        first = await _run_query(
            instance,
            "bs-eval-clarify",
            [{"role": "user", "content": "构建"}],
            workspace,
        )
        assert first[-1].get("waiting_input") is True
        assert "验收阈值" in first[-1]["text"]
        # 反问转达时实例保留：不停止，Run 关联按 Session 登记（含续答最小上下文）。
        assert run_control.stop_run_calls == []
        handle = run_control.handle_ids()[0]
        retained = instance.evaluation_run_handles["bs-eval-clarify"]
        assert retained.handle_id == handle
        assert retained.artifact_locator == ARTIFACT_LOCATOR
        state = instance.sessions["bs-eval-clarify"]
        assert state.pending_questions and state.clarify_routes
        # 答轮：按路由续答 Evaluation 原 A2A Task（实例存活可用）；不重新拉起。
        second = await _run_query(
            instance,
            "bs-eval-clarify",
            [{"role": "user", "content": "阈值 0.9"}],
            workspace,
        )
    assert second[-1].get("stopped_by_disconnect") is False
    assert calls["n"] == 2, "续答未路由回 Evaluation 原 Task"
    assert len(run_control.launched) == 1, "续答不得隐式重新拉起实例"
    # 续答 PASSED 进入共享终态入口：evaluation_passed=true + 产物/报告写回。
    final = second[-1]
    assert final.get("evaluation_passed") is True
    assert ARTIFACT_LOCATOR in final["text"]
    assert "reports/run-answer/summary.json" in final["text"]
    state = instance.sessions["bs-eval-clarify"]
    assert state.best_candidate_artifact.locator == ARTIFACT_LOCATOR
    # 续答进入完成终态：恰好停止一次，登记移除，待答问题清除。
    assert run_control.stop_run_calls == [(handle, "completed")]
    assert "bs-eval-clarify" not in instance.evaluation_run_handles
    assert not state.pending_questions


async def test_retained_run_stopped_on_session_cleanup(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """实例清理·反问保留：Session 清理（/reset_conversation 共用入口）停止 被保留的 Evaluation Run，恰好一次。"""
    evaluation = fake_agent_factory(
        "evaluation",
        script=lambda payload: [{"status": "input-required", "text": "请提供验收阈值"}],
    )
    fakes = {**specialist_fakes, "evaluation": evaluation}
    engine = ScriptedDecisionEngine([{"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF}])
    assembly, run_control = await _assemble_with_loop(deployment_dict, injected_credentials, fakes=fakes, engine=engine)
    instance = assembly.instance
    async with evaluation:
        workspace = workspace_factory("w-eval-clarify-clear")
        first = await _run_query(
            instance,
            "bs-eval-clarify-clear",
            [{"role": "user", "content": "构建"}],
            workspace,
        )
        assert first[-1].get("waiting_input") is True
        handle = run_control.handle_ids()[0]
        retained = instance.evaluation_run_handles.get("bs-eval-clarify-clear")
        assert retained is not None and retained.handle_id == handle
        await instance.clear_session("bs-eval-clarify-clear")
    assert run_control.stop_run_calls == [(handle, "cancelled")]
    assert "bs-eval-clarify-clear" not in instance.evaluation_run_handles
    assert "bs-eval-clarify-clear" not in instance.sessions


async def test_retained_run_covered_by_cascade_on_answer_cancel(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """实例清理·反问保留+取消：答轮在途取消时级联（stop_runs_for_session） 覆盖被保留句柄，登记移除且不重复 stop_run（每个 Run 恰好清理一次）。"""
    calls = {"n": 0}

    def _clarify_then_hang(payload):
        calls["n"] += 1
        if calls["n"] == 1:
            return [{"status": "input-required", "text": "请提供验收阈值"}]
        return [{"status": "working", "text": "评测中"}, {"status": "working", "hang": True}]

    evaluation = fake_agent_factory("evaluation", script=_clarify_then_hang)
    fakes = {**specialist_fakes, "evaluation": evaluation}
    engine = ScriptedDecisionEngine([{"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF}])
    assembly, run_control = await _assemble_with_loop(deployment_dict, injected_credentials, fakes=fakes, engine=engine)
    instance = assembly.instance
    async with evaluation:
        workspace = workspace_factory("w-eval-clarify-cancel")
        first = await _run_query(
            instance,
            "bs-eval-clarify-cancel",
            [{"role": "user", "content": "构建"}],
            workspace,
        )
        assert first[-1].get("waiting_input") is True
        assert instance.evaluation_run_handles.get("bs-eval-clarify-cancel")
        cancel_event = asyncio.Event()
        chunks: list[dict] = []

        async def _drive() -> None:
            async for chunk, _last in instance.handle_query(
                [{"role": "user", "content": "阈值 0.9"}],
                "bs-eval-clarify-cancel",
                cancel_event,
                workspace_root=str(workspace),
            ):
                chunks.append(chunk)

        driver = asyncio.create_task(_drive())
        for _ in range(200):
            if calls["n"] >= 2:
                break
            await asyncio.sleep(0.05)
        assert calls["n"] >= 2, "续答未开始"
        cancel_event.set()
        await asyncio.wait_for(driver, timeout=15.0)
    assert chunks[-1]["stopped_by_disconnect"] is True
    # 级联覆盖被保留句柄：stop_runs_for_session 记录，无重复 stop_run。
    assert "bs-eval-clarify-cancel" in run_control.stopped_sessions
    assert run_control.stop_run_calls == []
    assert "bs-eval-clarify-cancel" not in instance.evaluation_run_handles


async def test_instance_stopped_before_correction_dispatch(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """修正顺序：取得 completed verdict 后先停止待测实例，再派发修正 Agent。"""
    events: list[str] = []

    def _correct_script(payload):
        events.append("correct-dispatched")
        from tests.orchestrator.conftest import default_completed_script

        return default_completed_script(payload)

    factory = fake_agent_factory("data-factory", script=_correct_script)
    evaluation = fake_agent_factory(
        "evaluation",
        script=make_evaluation_script([_failed_verdict("训练数据集质量不达标"), _passed_verdict()]),
    )
    fakes = {**specialist_fakes, "data_factory": factory, "evaluation": evaluation}
    engine = ScriptedDecisionEngine(
        [
            {"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF},
            {"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF},
        ]
    )
    assembly, run_control = await _assemble_with_loop(deployment_dict, injected_credentials, fakes=fakes, engine=engine)
    original_stop = run_control.stop_run

    async def _stop_recorder(handle_id: str, *, reason=None) -> bool:
        events.append(f"stop:{handle_id}")
        return await original_stop(handle_id, reason=reason)

    run_control.stop_run = _stop_recorder  # type: ignore[method-assign]
    async with factory, evaluation:
        workspace = workspace_factory("w-stop-before-correct")
        chunks = await _run_query(
            assembly.instance,
            "bs-stop-before-correct",
            [{"role": "user", "content": "构建"}],
            workspace,
        )
    assert chunks[-1].get("evaluation_passed") is True
    first_handle = run_control.handle_ids()[0]
    assert events[0] == f"stop:{first_handle}", events
    assert events[1] == "correct-dispatched", "修正派发必须先停止待测实例（Run 结束即停止）"
    # 两个 Run 各恰好清理一次。
    assert run_control.stop_count_by_handle() == {handle: 1 for handle in run_control.handle_ids()}


async def test_run_instance_covered_by_cascade_on_cancel_during_evaluation(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """实例清理·取消：评测在途时取消，级联（stop_runs_for_session）覆盖本 Run， 循环 finally 不再重复 stop_run（每个 Run 恰好清理一次）。"""
    evaluation = specialist_fakes.get("evaluation") or fake_agent_factory("evaluation")
    evaluation.set_script(
        lambda payload: [
            {"status": "working", "text": "评测中"},
            {"status": "working", "hang": True},
        ]
    )
    fakes = {**specialist_fakes, "evaluation": evaluation}
    engine = ScriptedDecisionEngine([{"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF}])
    assembly, run_control = await _assemble_with_loop(deployment_dict, injected_credentials, fakes=fakes, engine=engine)
    instance = assembly.instance
    cancel_event = asyncio.Event()
    workspace = workspace_factory("w-eval-cancel")
    await _seed_aligned_lineage(
        instance,
        "bs-eval-cancel",
        [{"role": "user", "content": "构建"}],
        workspace,
    )
    async with evaluation:
        chunks: list[dict] = []

        async def _drive() -> None:
            async for chunk, _last in instance.handle_query(
                [{"role": "user", "content": "构建"}],
                "bs-eval-cancel",
                cancel_event,
                workspace_root=str(workspace),
            ):
                chunks.append(chunk)

        driver = asyncio.create_task(_drive())
        for _ in range(200):
            if evaluation.received:
                break
            await asyncio.sleep(0.05)
        assert evaluation.received, "评测调用未开始"
        cancel_event.set()
        await asyncio.wait_for(driver, timeout=15.0)
    assert chunks[-1]["stopped_by_disconnect"] is True
    assert len(run_control.launched) == 1
    # 级联已停止本 Session 全部 Run；循环不再重复 stop_run。
    assert run_control.stopped_sessions == ["bs-eval-cancel"]
    assert run_control.stop_run_calls == []


# ------------------------------------------- PR #25 二轮复审（问题 2/3）


async def test_engine_cannot_claim_passed_via_finish_turn(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    """问题 2：决策引擎输出 finish_turn(passed=true) 被拒绝——绕过 Evaluation 自称达标即非法输出，不映射为 evaluation_passed。"""
    engine = ScriptedDecisionEngine([{"kind": "finish_turn", "reply": "直接达标", "passed": True}])
    assembly, run_control = await _assemble_with_loop(
        deployment_dict, injected_credentials, fakes=specialist_fakes, engine=engine
    )
    instance = assembly.instance
    workspace = workspace_factory("w-claim-passed")
    chunks = await _run_query(instance, "bs-claim-passed", [{"role": "user", "content": "构建"}], workspace)
    final = chunks[-1]
    assert final["downstream_error"] == "orchestrator.decision_forbidden_field"
    assert "evaluation_passed" not in final
    assert not run_control.launched, "未发起评测不得出现达标结论"
    for fake in specialist_fakes.values():
        assert not fake.received


def _passed_without_report_script(payload):
    """PASSED Data Part 但无报告引用（问题 3 反例夹具）。"""
    from openjiuwen.core.single_agent.schema.agent_result import Artifact, Part

    return [
        {
            "status": "completed",
            "artifacts": [
                Artifact(artifactId="result", name="result", parts=[Part(text="评测完成")]),
                Artifact(
                    artifactId="verdict",
                    name="verdict",
                    parts=[Part(data=_passed_verdict())],
                ),
            ],
        }
    ]


async def test_passed_without_report_reference_is_not_success(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """问题 3：有 PASSED Data Part、无有效报告引用 → 不判达标（材料不完整）。"""
    evaluation = fake_agent_factory("evaluation", script=_passed_without_report_script)
    fakes = {**specialist_fakes, "evaluation": evaluation}
    engine = ScriptedDecisionEngine([{"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF}])
    assembly, run_control = await _assemble_with_loop(deployment_dict, injected_credentials, fakes=fakes, engine=engine)
    instance = assembly.instance
    async with evaluation:
        workspace = workspace_factory("w-passed-no-report")
        chunks = await _run_query(
            instance,
            "bs-passed-no-report",
            [{"role": "user", "content": "构建"}],
            workspace,
        )
    final = chunks[-1]
    assert final["downstream_error"] == "orchestrator.decision_evaluation_report_missing"
    assert "不视为成功" in final["text"]
    assert "evaluation_passed" not in final
    # 实例仍按终态恰好清理一次。
    assert run_control.stop_run_calls == [(run_control.handle_ids()[0], "completed")]


# ------------------------------------------- PR #25 三轮复审（Major 1/2）


def _evaluation_answer_script(second_verdict: dict, third_verdict: dict | None = None):
    """fake Evaluation：首次反问 → 续答给 second_verdict → 复评给 third_verdict。

    续答与复评的 COMPLETED 都携带报告引用 + 结论 Data Part（诚实终态形状）。
    """
    from openjiuwen.core.single_agent.schema.agent_result import Artifact, Part

    calls = {"n": 0}

    def _script(payload):
        calls["n"] += 1
        if calls["n"] == 1:
            return [{"status": "input-required", "text": "请提供验收阈值"}]
        verdict = second_verdict if calls["n"] == 2 else (third_verdict or second_verdict)
        run_no = calls["n"]
        return [
            {
                "status": "completed",
                "artifacts": [
                    Artifact(artifactId="result", name="result", parts=[Part(text="评测完成")]),
                    Artifact(
                        artifactId="report",
                        name="report",
                        parts=[
                            Part(
                                url=f"reports/run-a{run_no}/summary.json",
                                media_type="application/json",
                            )
                        ],
                    ),
                    Artifact(
                        artifactId="verdict",
                        name="verdict",
                        parts=[Part(data=verdict)],
                    ),
                ],
            }
        ]

    return _script


async def test_evaluation_answer_failed_consumes_budget_and_reroutes(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """续答闭环·FAILED：共享终态入口消耗预算、写归因、先停实例再派修正， 并在同一答轮内继续决策循环重新评估（与首轮 FAILED 链路一致）。"""
    evaluation = fake_agent_factory(
        "evaluation",
        script=_evaluation_answer_script(_failed_verdict("训练数据集质量不达标"), _passed_verdict()),
    )
    fakes = {**specialist_fakes, "evaluation": evaluation}
    engine = ScriptedDecisionEngine(
        [
            {"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF},
            {"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF},
        ]
    )
    assembly, run_control = await _assemble_with_loop(deployment_dict, injected_credentials, fakes=fakes, engine=engine)
    instance = assembly.instance
    factory = specialist_fakes["data_factory"]
    async with factory, evaluation:
        workspace = workspace_factory("w-eval-answer-failed")
        first = await _run_query(
            instance,
            "bs-eval-answer-failed",
            [{"role": "user", "content": "构建"}],
            workspace,
        )
        assert first[-1].get("waiting_input") is True
        second = await _run_query(
            instance,
            "bs-eval-answer-failed",
            [{"role": "user", "content": "阈值 0.9"}],
            workspace,
        )
    final = second[-1]
    # 续答 FAILED → 修正派发 → 决策循环继续 → 复评 PASSED。
    assert final.get("evaluation_passed") is True
    assert "评测达标" in final["text"]
    # 预算消耗一轮、归因写回、修正转交 Data Factory、复评拉起新 Run。
    state = instance.sessions["bs-eval-answer-failed"]
    assert state.correction_budget.used_rounds == 1
    assert state.evaluation_attribution.categories == ["data"]
    assert state.evaluation_attribution.related_agent == "data-factory"
    assert factory.received, "续答 FAILED 未按归因转交修正"
    assert len(evaluation.received) == 3
    assert len(run_control.launched) == 2
    # 两个 Run 各恰好清理一次（首个在修正派发前停止）。
    assert run_control.stop_count_by_handle() == {handle: 1 for handle in run_control.handle_ids()}
    assert "bs-eval-answer-failed" not in instance.evaluation_run_handles
    assert not state.pending_questions
    answer_executions = [
        execution
        for execution in instance.executions_for_session("bs-eval-answer-failed")
        if execution.get("downstream_task")
    ]
    assert answer_executions
    assert all(execution["completed"] for execution in answer_executions)


async def test_evaluation_answer_failed_then_correction_clarifies_without_stale_route(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """续答 FAILED 后修正 Agent 再次反问时，只保留当前问题的有效路由。"""
    evaluation = fake_agent_factory(
        "evaluation",
        script=_evaluation_answer_script(_failed_verdict("训练数据集质量不达标")),
    )
    correction_calls = {"n": 0}

    def _clarify_then_complete(payload):
        from openjiuwen.core.single_agent.schema.agent_result import Artifact, Part

        correction_calls["n"] += 1
        if correction_calls["n"] == 1:
            return [{"status": "input-required", "text": "请提供数据覆盖范围"}]
        return [
            {
                "status": "completed",
                "text": "数据修正完成",
                "artifacts": [
                    Artifact(
                        artifactId="corrected-dataset",
                        name="corrected-dataset",
                        parts=[Part(url="datasets/corrected/catalog.csv")],
                    )
                ],
            }
        ]

    factory = fake_agent_factory("data_factory", script=_clarify_then_complete)
    fakes = {
        **specialist_fakes,
        "data_factory": factory,
        "evaluation": evaluation,
    }
    engine = ScriptedDecisionEngine([{"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF}])
    assembly, _run_control = await _assemble_with_loop(
        deployment_dict, injected_credentials, fakes=fakes, engine=engine
    )
    instance = assembly.instance
    session_key = "bs-eval-answer-correction-clarify"
    async with factory, evaluation:
        workspace = workspace_factory("w-eval-answer-correction-clarify")
        await _run_query(
            instance,
            session_key,
            [{"role": "user", "content": "构建"}],
            workspace,
        )
        evaluation_question_id = instance.sessions[session_key].pending_questions[0].question_id
        second = await _run_query(
            instance,
            session_key,
            [{"role": "user", "content": "阈值 0.9"}],
            workspace,
        )
        assert second[-1].get("waiting_input") is True
        state = instance.sessions[session_key]
        assert len(state.pending_questions) == 1
        assert len(state.clarify_routes) == 1
        assert state.clarify_routes[0].agent_id == "data-factory"
        assert state.clarify_routes[0].question_id != evaluation_question_id

        third = await _run_query(
            instance,
            session_key,
            [{"role": "user", "content": "覆盖全部类别"}],
            workspace,
        )
    assert "datasets/corrected/catalog.csv" in third[-1]["text"]
    state = instance.sessions[session_key]
    assert not state.pending_questions
    assert not state.clarify_routes


async def test_evaluation_answer_indeterminate_never_enters_correction(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """续答闭环·INDETERMINATE：不进修正循环、不视为成功、不消耗预算。"""
    evaluation = fake_agent_factory(
        "evaluation",
        script=_evaluation_answer_script(
            {"conclusion": "indeterminate", "completed": True, "completion_note": "部分样本未执行"}
        ),
    )
    fakes = {**specialist_fakes, "evaluation": evaluation}
    engine = ScriptedDecisionEngine([{"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF}])
    assembly, run_control = await _assemble_with_loop(deployment_dict, injected_credentials, fakes=fakes, engine=engine)
    instance = assembly.instance
    async with evaluation:
        workspace = workspace_factory("w-eval-answer-indet")
        await _run_query(
            instance,
            "bs-eval-answer-indet",
            [{"role": "user", "content": "构建"}],
            workspace,
        )
        second = await _run_query(
            instance,
            "bs-eval-answer-indet",
            [{"role": "user", "content": "阈值 0.9"}],
            workspace,
        )
    final = second[-1]
    assert "不进入修正循环" in final["text"]
    assert "evaluation_passed" not in final
    for fake in specialist_fakes.values():
        assert not fake.received, "续答 INDETERMINATE 不得触发修正"
    state = instance.sessions["bs-eval-answer-indet"]
    assert state.correction_budget.used_rounds == 0
    assert len(engine.decided) == 1, "无法判定不得继续咨询决策引擎"
    # 实例恰好停止一次，登记移除。
    assert run_control.stop_run_calls == [(run_control.handle_ids()[0], "completed")]
    assert "bs-eval-answer-indet" not in instance.evaluation_run_handles


async def test_retain_run_registration_races_with_session_cleanup(
    deployment_dict,
    injected_credentials,
    workspace_factory,
    fake_agent_factory,
    specialist_fakes,
):
    """Major 2 精确交错：清理发生在反问路由写入后、Run 关联登记前—— 登记被代际复检拒绝并就地停止实例；最终无 Session、无 Run 关联、 待测实例恰好停止一次。"""
    evaluation = fake_agent_factory(
        "evaluation",
        script=lambda payload: [{"status": "input-required", "text": "请提供验收阈值"}],
    )
    fakes = {**specialist_fakes, "evaluation": evaluation}
    engine = ScriptedDecisionEngine([{"kind": "launch_for_evaluation", "artifact_ref": ARTIFACT_REF}])
    assembly, run_control = await _assemble_with_loop(deployment_dict, injected_credentials, fakes=fakes, engine=engine)
    instance = assembly.instance
    original_retain = instance.retain_evaluation_run

    async def _retain_after_clear(session_key, record, *, expected_generation):
        # 交错注入：登记前清理（清理的临界区推进代际后登记必被拒绝）。
        await instance.clear_session(session_key)
        return await original_retain(session_key, record, expected_generation=expected_generation)

    instance.retain_evaluation_run = _retain_after_clear
    async with evaluation:
        workspace = workspace_factory("w-retain-race")
        chunks = await _run_query(instance, "bs-retain-race", [{"role": "user", "content": "构建"}], workspace)
    final = chunks[-1]
    assert final["stopped_by_disconnect"] is True
    handle = run_control.handle_ids()[0]
    # 登记被拒绝：实例就地停止恰好一次，关联与 Session 都不残留。
    assert run_control.stop_run_calls == [(handle, "cancelled")]
    assert "bs-retain-race" not in instance.evaluation_run_handles
    assert "bs-retain-race" not in instance.sessions
    assert await assembly.state_store.load("bs-retain-race") is None


class _RepeatForeverEngine:
    """永远输出同一 call_agent 动作的引擎（DF-04 熔断测试用）。"""

    def __init__(self, target: str) -> None:
        self._target = target
        self.calls = 0

    async def decide(self, context):
        from orchestrator.decision.actions import NextAction, NextActionKind

        self.calls += 1
        return NextAction(
            kind=NextActionKind.CALL_AGENT,
            target_agent=self._target,
            goal="反复调用同一下游",
            reason="熔断测试",
        )


class _AlternatingLineageEngine:
    """Alternate inspect/reconcile to reproduce the real two-state cycle."""

    def __init__(self) -> None:
        self.calls = 0

    async def decide(self, context):  # noqa: ANN001
        from orchestrator.decision.actions import NextAction, NextActionKind

        self.calls += 1
        operation = "inspect_lineage" if self.calls % 2 else "reconcile_affected_data"
        return NextAction(
            kind=NextActionKind.CALL_AGENT,
            target_agent="data-factory",
            goal="检查或修订目录—数据关系",
            reason="两状态循环回归",
            lineage_operation=operation,
        )


class _IngestionResultAwareEngine:
    """首步调用 Ingestion，次步必须基于结构化 finding 向用户反问。"""

    def __init__(self) -> None:
        self.seen_contexts = []

    async def decide(self, context):
        from orchestrator.decision.actions import NextAction, NextActionKind

        self.seen_contexts.append(context)
        if not context.turn_agent_results:
            return NextAction(
                kind=NextActionKind.CALL_AGENT,
                target_agent="intent-ingestion",
                goal="继续修订目录边界",
                reason="请求 Ingestion 复核",
            )
        payload = json.loads(context.turn_agent_results[-1].payload_json)
        finding = payload[0]["result"]["feedback"]["items"][0]
        return NextAction(
            kind=NextActionKind.ASK_USER,
            reason="Ingestion 返回需要业务确认的目录冲突",
            questions=[
                PendingQuestion(
                    question=(f"请处理 {finding['finding_id']}：{finding['user_action_required']}"),
                    reason="ingestion-finding-user-action-required",
                )
            ],
        )


class _DiagnosisVisibilityEngine:
    """结束当前轮，并记录决策上下文是否保留结构化诊断。"""

    def __init__(self) -> None:
        self.diagnosis_visible = False

    async def decide(self, context):  # noqa: ANN001
        from orchestrator.decision.actions import NextAction, NextActionKind

        self.diagnosis_visible = any(
            "diagnose_wrong_routes" in result.payload_json for result in context.turn_agent_results
        )
        return NextAction(
            kind=NextActionKind.FINISH_TURN,
            reply="已读取上一轮诊断。",
        )


async def test_completed_ingestion_findings_reach_next_decision(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    """真实缺口回归：完成 Data Part 进入下一轮上下文，活动 finding 优先且有界。"""
    from openjiuwen.core.single_agent.schema.agent_result import Artifact, Part

    inactive = [
        {
            "finding_id": f"inactive-{index}",
            "status": "not_conflict",
            "affected_intents": [f"类别{index}"],
            "reason": "边界清晰",
            "user_action_required": "无需修改；保留复核证据",
        }
        for index in range(20)
    ]
    active = [
        {
            "finding_id": "semantic-conflict-1",
            "finding_kind": "description_boundary_overlap",
            "status": "conflict",
            "affected_intents": ["示例贷款产品A", "示例贷款产品A申请"],
            "reason": "申请动作与产品入口重叠",
            "user_action_required": "确认合并、改写或保留现状",
        },
        {
            "finding_id": "semantic-review-2",
            "status": "needs_review",
            "affected_intents": ["跨境汇款", "跨境支付通"],
            "reason": "缺少子类边界证据",
            "user_action_required": "补充业务边界信息",
        },
    ]

    def _script(_payload):
        return [
            {
                "status": "completed",
                "artifacts": [
                    Artifact(
                        artifactId="result",
                        name="result",
                        parts=[
                            Part(
                                data={
                                    "ok": True,
                                    "operation": "continue",
                                    "work_id": "work-1",
                                    "status": "not_accepted",
                                    "result": {"feedback": {"items": [*inactive, *active]}},
                                }
                            )
                        ],
                    )
                ],
            }
        ]

    engine = _IngestionResultAwareEngine()
    assembly, _rc = await _assemble_with_loop(
        deployment_dict,
        injected_credentials,
        fakes=specialist_fakes,
        engine=engine,
    )
    instance = assembly.instance
    async with specialist_fakes["intent_ingestion"] as fake:
        fake.set_script(_script)
        workspace = workspace_factory("w-ingestion-result-routing")
        chunks = await _run_query(
            instance,
            "bs-ingestion-result-routing",
            [{"role": "user", "content": "继续处理目录歧义"}],
            workspace,
        )

    assert len(engine.seen_contexts) == 2
    result = engine.seen_contexts[1].turn_agent_results[-1]
    payload = json.loads(result.payload_json)[0]
    feedback = payload["result"]["feedback"]
    assert feedback["total_count"] == 22
    assert feedback["active_count"] == 2
    assert [item["finding_id"] for item in feedback["items"]] == [
        "semantic-conflict-1",
        "semantic-review-2",
    ]
    assert chunks[-1]["waiting_input"] is True
    assert "semantic-conflict-1" in chunks[-1]["text"]
    assert "orchestrator.decision_no_progress" not in chunks[-1]["text"]


class _CrossTurnIngestionResultEngine:
    """第一轮调用 Ingestion，第二用户轮必须恢复其无引用结果。"""

    def __init__(self) -> None:
        self.seen_contexts = []

    async def decide(self, context):
        from orchestrator.decision.actions import NextAction, NextActionKind

        self.seen_contexts.append(context)
        ingestion_results = [item for item in context.turn_agent_results if item.agent_id == "intent-ingestion"]
        if context.latest_query == "第一轮" and not ingestion_results:
            return NextAction(
                kind=NextActionKind.CALL_AGENT,
                target_agent="intent-ingestion",
                goal="复核当前目录边界",
                reason="跨轮持久化回归",
            )
        if context.latest_query == "第二轮":
            assert ingestion_results
            payload = json.loads(ingestion_results[-1].payload_json)
            assert payload[0]["result"]["target_reviews"][0]["status"] == ("not_conflict")
            return NextAction(
                kind=NextActionKind.FINISH_TURN,
                reply="已恢复上一轮 Ingestion 结论。",
            )
        return NextAction(
            kind=NextActionKind.FINISH_TURN,
            reply="第一轮完成。",
        )


async def test_ref_less_ingestion_result_is_recovered_in_next_user_turn(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    """真实反例：无 artifact ref 的 target_reviews 仍跨用户轮可见。"""

    from openjiuwen.core.single_agent.schema.agent_result import Artifact, Part

    def _script(_payload):
        return [
            {
                "status": "completed",
                "artifacts": [
                    Artifact(
                        artifactId="result",
                        name="result",
                        parts=[
                            Part(
                                data={
                                    "ok": True,
                                    "operation": "review_current",
                                    "work_id": "work-1",
                                    "status": "not_accepted",
                                    "result": {
                                        "feedback": {"items": []},
                                        "target_reviews": [
                                            {
                                                "finding_id": "semantic-1234567890abcdef",
                                                "status": "not_conflict",
                                                "affected_intents": ["登录记录", "登录管理"],
                                                "reason": "查看与设置边界可区分",
                                                "user_action_required": "无需修改；保留复核证据",
                                            }
                                        ],
                                    },
                                }
                            )
                        ],
                    )
                ],
            }
        ]

    engine = _CrossTurnIngestionResultEngine()
    assembly, _rc = await _assemble_with_loop(
        deployment_dict,
        injected_credentials,
        fakes=specialist_fakes,
        engine=engine,
    )
    instance = assembly.instance
    workspace = workspace_factory("w-ingestion-cross-turn")
    async with specialist_fakes["intent_ingestion"] as fake:
        fake.set_script(_script)
        first = await _run_query(
            instance,
            "bs-ingestion-cross-turn",
            [{"role": "user", "content": "第一轮"}],
            workspace,
        )
        second = await _run_query(
            instance,
            "bs-ingestion-cross-turn",
            [{"role": "user", "content": "第二轮"}],
            workspace,
        )

    assert first[-1]["text"] == "第一轮完成。"
    assert second[-1]["text"] == "已恢复上一轮 Ingestion 结论。"
    state = instance.sessions["bs-ingestion-cross-turn"]
    assert len(state.recent_agent_results) == 1
    assert state.recent_agent_results[0].agent_id == "intent-ingestion"


async def test_df04_step_budget_breaks_endless_loop(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    """DF-04：每轮决策步数上限——无限重复决策被熔断，如实结束（不空转）。"""
    engine = _RepeatForeverEngine("intent-ingestion")
    assembly, _rc = await _assemble_with_loop(
        deployment_dict,
        injected_credentials,
        fakes=specialist_fakes,
        engine=engine,
        decision_config={"engine": "llm", "max_steps_per_turn": 6},
    )
    instance = assembly.instance
    async with specialist_fakes["intent_ingestion"] as fake:
        workspace = workspace_factory("w-stepcap")
        chunks = await _run_query(instance, "bs-stepcap", [{"role": "user", "content": "持续推进"}], workspace)
    text = chunks[-1]["text"]
    assert "orchestrator.decision_step_budget_exceeded" in text
    assert engine.calls == 6, f"应在第 6 步熔断，实际 {engine.calls} 次"
    assert len(fake.received) <= 6


async def test_df04_no_progress_breaker_stops_repeated_same_target(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    """DF-04：同一下游动作连续无进展熔断（真实实验 2485 次空转的回归）。

    下游以"完成但无结构化结果引用"形态反复返回（结果集合不变化），
    连续 max_repeat_no_progress 次后如实结束。
    """
    engine = _RepeatForeverEngine("intent-ingestion")
    assembly, _rc = await _assemble_with_loop(
        deployment_dict,
        injected_credentials,
        fakes=specialist_fakes,
        engine=engine,
        decision_config={"engine": "llm", "max_repeat_no_progress": 3},
    )
    instance = assembly.instance
    async with specialist_fakes["intent_ingestion"] as fake:
        from openjiuwen.core.single_agent.schema.agent_result import Artifact, Part

        def _no_progress_script(payload):
            return [
                {"status": "working"},
                {
                    "status": "completed",
                    "artifacts": [
                        Artifact(
                            artifactId="result",
                            name="result",
                            parts=[Part(data={"ok": False, "code": "MISSING_INPUT"})],
                        )
                    ],
                },
            ]

        fake.set_script(_no_progress_script)
        workspace = workspace_factory("w-noprogress")
        chunks = await _run_query(instance, "bs-noprogress", [{"role": "user", "content": "持续推进"}], workspace)
    text = chunks[-1]["text"]
    assert "orchestrator.decision_no_progress" in text
    assert engine.calls == 5, f"应在识别首个结果后第 3 次重复时熔断，实际 {engine.calls} 次"


async def test_lineage_no_progress_breaker_detects_two_state_cycle(
    deployment_dict, injected_credentials, workspace_factory, specialist_fakes
):
    engine = _AlternatingLineageEngine()
    assembly, _rc = await _assemble_with_loop(
        deployment_dict,
        injected_credentials,
        fakes=specialist_fakes,
        engine=engine,
        decision_config={"engine": "llm", "max_repeat_no_progress": 2},
    )
    instance = assembly.instance
    counter = 0

    async with specialist_fakes["data_factory"] as fake:
        from openjiuwen.core.single_agent.schema.agent_result import Artifact, Part

        def _affected_script(_payload):
            nonlocal counter
            counter += 1
            operation = "inspect" if counter % 2 else "reconcile"
            return [
                {"status": "working"},
                {
                    "status": "completed",
                    "artifacts": [
                        Artifact(
                            artifactId="result",
                            name="result",
                            parts=[
                                Part(
                                    data={
                                        "pipeline_result": {
                                            "catalog_alignment": {
                                                "status": "affected",
                                                "checked_at": f"2026-08-27T00:00:0{counter}Z",
                                                "reconciliation": {
                                                    "operation": operation,
                                                    "issues": ["semantic_revalidation_failed"],
                                                },
                                            }
                                        }
                                    }
                                )
                            ],
                        )
                    ],
                },
            ]

        fake.set_script(_affected_script)
        workspace = workspace_factory("w-lineage-cycle")
        chunks = await _run_query(
            instance,
            "bs-lineage-cycle",
            [{"role": "user", "content": "继续目录—数据修订"}],
            workspace,
        )

    assert "orchestrator.decision_no_progress" in chunks[-1]["text"]
    assert "decision_step_budget_exceeded" not in chunks[-1]["text"]
    assert engine.calls < 12


def _multi_version_state() -> SessionState:
    """两轮修正后的典型状态：Ingestion/DF 槽位各有 v1、v2（追加序）。"""
    state = SessionState(session_id="bs-multi-version")
    state.agent_result_refs.intent_ingestion = [
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="requirements/catalog-v1/intents.jsonl"),
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="requirements/catalog-v2/intents.jsonl"),
    ]
    state.agent_result_refs.data_factory = [
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="testsets/dataset-v1/samples.jsonl"),
        ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="testsets/dataset-v2/samples.jsonl"),
    ]
    return state


def _failed_verdict_with_report():
    from orchestrator.decision.loop import (
        EvaluationVerdict,
        EvaluationVerdictConclusion,
    )

    return EvaluationVerdict(
        conclusion=EvaluationVerdictConclusion.FAILED,
        completed=True,
        summary_text="类别定义重叠",
        report_locator="reports/run-2/summary.json",
        report_ref=ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator="reports/run-2/summary.json"),
    )


def test_correction_request_orders_latest_version_first():
    """评审 Major 回归：多轮修正后修正材料最新版本在前，报告恒排末位。

    修复前材料保持槽位到达序（最旧在前）——Ingestion 首附件选择在第二
    轮修正时会拿到 v1，基于已被 v2 修订过的旧清单再修订。
    """
    from orchestrator.decision.attribution import AttributionCategory
    from orchestrator.decision.loop import assemble_correction_request

    state = _multi_version_state()
    verdict = _failed_verdict_with_report()
    artifact = ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=ARTIFACT_LOCATOR)

    manifest_goal, manifest_refs = assemble_correction_request(
        state,
        category=AttributionCategory.INTENT_MANIFEST,
        verdict=verdict,
        artifact_ref=artifact,
    )
    assert [ref.locator for ref in manifest_refs] == [
        "requirements/catalog-v2/intents.jsonl",
        "requirements/catalog-v1/intents.jsonl",
        "reports/run-2/summary.json",
    ]
    assert "reports/run-2/summary.json" in manifest_goal

    _data_goal, data_refs = assemble_correction_request(
        state,
        category=AttributionCategory.DATA,
        verdict=verdict,
        artifact_ref=artifact,
    )
    assert [ref.locator for ref in data_refs] == [
        "requirements/catalog-v2/intents.jsonl",
        "requirements/catalog-v1/intents.jsonl",
        "testsets/dataset-v2/samples.jsonl",
        "testsets/dataset-v1/samples.jsonl",
        "reports/run-2/summary.json",
    ]

    _artifact_goal, artifact_refs = assemble_correction_request(
        state,
        category=AttributionCategory.ARTIFACT,
        verdict=verdict,
        artifact_ref=artifact,
    )
    # Developer 不消费测试集；产物随清单（最新在前）转交。
    assert [ref.locator for ref in artifact_refs] == [
        "requirements/catalog-v2/intents.jsonl",
        "requirements/catalog-v1/intents.jsonl",
        ARTIFACT_LOCATOR,
        "reports/run-2/summary.json",
    ]


def test_evaluation_task_uses_latest_catalog_and_testsets():
    """评审 Major 同型修复：评测任务的清单取 Ingestion 最新版本。

    修复前 catalogs[0] 是槽位最旧引用——多轮修正后评测仍按首轮清单
    校验预测标签。
    """
    from orchestrator.decision.loop import assemble_evaluation_task

    state = _multi_version_state()
    artifact = ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=ARTIFACT_LOCATOR)
    task = assemble_evaluation_task(state, artifact_ref=artifact, target_endpoint="http://127.0.0.1:9000/a2a")
    assert task["intent_catalog"]["locator"] == "requirements/catalog-v2/intents.jsonl"
    assert [item["locator"] for item in task["testsets"]] == [
        "testsets/dataset-v2/samples.jsonl",
        "testsets/dataset-v1/samples.jsonl",
    ]


def test_evaluation_task_excludes_data_factory_control_and_diagnosis_reports():
    """Data Factory evidence below testsets/ is not a runnable test dataset."""
    from orchestrator.decision.loop import assemble_evaluation_task

    state = SessionState(session_id="bs-lineage-metadata")
    state.agent_result_refs.data_factory = [
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="testsets/catalog_alignment_report.json",
        ),
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="testsets/data_lineage_manifest.json",
        ),
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="testsets/wrong_route_diagnosis.json",
        ),
    ]
    preferred = [
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="testsets/development-regression-v10.json",
        ),
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="testsets/data_lineage_manifest.json",
        ),
    ]
    task = assemble_evaluation_task(
        state,
        artifact_ref=ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=ARTIFACT_LOCATOR),
        target_endpoint="http://127.0.0.1:9000/a2a",
        preferred_material_refs=preferred,
    )

    assert [item["locator"] for item in task["testsets"]] == ["testsets/development-regression-v10.json"]


def test_evaluation_task_preserves_user_rule_and_analysis_switches(tmp_path):
    """用户指定的 95% 门槛与开关映射到 Evaluation 既有契约。"""
    from orchestrator.decision.actions import (
        EvaluationAcceptancePolicy,
        EvaluationAnalysisSwitches,
    )
    from orchestrator.decision.loop import assemble_evaluation_task

    testset_locator = "testsets/development-regression-v10.json"
    testset_path = tmp_path / testset_locator
    testset_path.parent.mkdir(parents=True)
    testset_path.write_text(
        json.dumps(
            {
                "testset_id": "demo-bank-menu-v3-clean-v6-labels",
                "samples": [],
                # 回归真实 1071 条测试集大于报告 20K 摘要截断边界的形状。
                "padding": "x" * 25_000,
            }
        ),
        encoding="utf-8",
    )
    preferred = [ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=testset_locator)]
    rules = EvaluationAcceptancePolicy.model_validate(
        {
            "version": "task-1.0",
            "logic": "all",
            "conditions": [
                {
                    "testset_ref": preferred[0].model_dump(mode="json"),
                    "metric": "accuracy",
                    "operator": ">=",
                    "threshold": 0.95,
                }
            ],
        }
    )
    task = assemble_evaluation_task(
        SessionState(session_id="bs-evaluation-policy"),
        artifact_ref=ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=ARTIFACT_LOCATOR),
        target_endpoint="http://127.0.0.1:9000/a2a",
        preferred_material_refs=preferred,
        workspace_root=tmp_path,
        acceptance_rules=rules,
        switches=EvaluationAnalysisSwitches(badcase_analysis=True, diagnostic_mode=False),
    )

    assert task["acceptance_rules"] == {
        "version": "task-1.0",
        "logic": "all",
        "conditions": [
            {
                "testset_id": "demo-bank-menu-v3-clean-v6-labels",
                "metric": "accuracy",
                "operator": ">=",
                "threshold": 0.95,
            }
        ],
    }
    assert task["switches"] == {
        "badcase_analysis": True,
        "diagnostic_mode": False,
    }


def test_evaluation_task_rules_exclude_session_knowledge_asset(tmp_path):
    """量化规则绑定的唯一测试集不得被 Session 中的知识资产扩张。"""
    from orchestrator.decision.actions import EvaluationAcceptancePolicy
    from orchestrator.decision.loop import assemble_evaluation_task

    testset_locator = "testsets/development-regression-v10.json"
    testset_path = tmp_path / testset_locator
    testset_path.parent.mkdir(parents=True)
    testset_path.write_text(
        json.dumps({"testset_id": "development-regression-v10", "samples": []}),
        encoding="utf-8",
    )
    state = SessionState(session_id="bs-evaluation-material-roles")
    state.material_refs = [
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="testsets/data_lineage_manifest.json",
        ),
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator=testset_locator,
        ),
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="testsets/knowledge-samples-v10.jsonl",
        ),
    ]
    state.agent_result_refs.data_factory = [
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="testsets/catalog_alignment_report.json",
        )
    ]
    rules = EvaluationAcceptancePolicy.model_validate(
        {
            "version": "task-1.0",
            "logic": "all",
            "conditions": [
                {
                    "testset_ref": {
                        "kind": "workspace-path",
                        "locator": testset_locator,
                    },
                    "metric": "accuracy",
                    "operator": ">=",
                    "threshold": 0.95,
                }
            ],
        }
    )

    task = assemble_evaluation_task(
        state,
        artifact_ref=ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=ARTIFACT_LOCATOR),
        target_endpoint="http://127.0.0.1:9000/a2a",
        workspace_root=tmp_path,
        acceptance_rules=rules,
    )

    assert task["testsets"] == [{"kind": "workspace-path", "locator": testset_locator}]
    assert task["acceptance_rules"]["conditions"] == [
        {
            "testset_id": "development-regression-v10",
            "metric": "accuracy",
            "operator": ">=",
            "threshold": 0.95,
        }
    ]


def test_evaluation_task_prefers_new_user_catalog_over_old_session_catalog():
    """本轮显式提供的用户 catalog 必须覆盖 Session 中较早版本。"""
    from orchestrator.decision.loop import assemble_evaluation_task

    state = SessionState(session_id="bs-user-catalog-versions")
    state.material_refs = [
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="requirements/catalog-v1/intents.jsonl",
        ),
        ResourceRef(
            kind=ResourceKind.WORKSPACE_PATH,
            locator="requirements/catalog-v2/intents.jsonl",
        ),
    ]
    artifact = ResourceRef(kind=ResourceKind.WORKSPACE_PATH, locator=ARTIFACT_LOCATOR)
    task = assemble_evaluation_task(state, artifact_ref=artifact, target_endpoint="http://127.0.0.1:9000/a2a")
    assert task["intent_catalog"]["locator"] == "requirements/catalog-v2/intents.jsonl"


def test_bounded_result_value_sanitizes_sensitive_keys_and_paths():
    """评审 Minor 回归：敏感键丢弃、整串绝对路径替换、相对路径保留。"""
    from orchestrator.decision.loop import _bounded_result_value

    bounded = _bounded_result_value(
        {
            "api_key": "should-drop",
            "Authorization_Token": "should-drop",
            "reason": "边界重叠",
            "windows_path": r"D:\secret\data",
            "posix_path": "/etc/hosts",
            "relative": "requirements/intents.csv",
        }
    )
    assert "api_key" not in bounded
    assert "Authorization_Token" not in bounded
    assert bounded["windows_path"] == "<absolute-path-omitted>"
    assert bounded["posix_path"] == "<absolute-path-omitted>"
    assert bounded["relative"] == "requirements/intents.csv"
    assert bounded["reason"] == "边界重叠"


def test_agent_result_payload_json_degrades_to_truncated_form():
    """超长结果退化为 truncated_json 形态（契约已在 system prompt 声明）。"""
    from orchestrator.decision.loop import _agent_result_payload_json

    huge = {
        "ok": True,
        "status": "completed",
        "result": {
            "feedback": {
                "items": [
                    {
                        "finding_id": f"f-{index}",
                        "status": "conflict",
                        "affected_intents": ["z" * 240] * 8,
                    }
                    for index in range(8)
                ]
            }
        },
    }
    rendered = _agent_result_payload_json([huge])
    assert len(rendered) <= 4000
    payload = json.loads(rendered)
    assert isinstance(payload, dict)
    assert "truncated_json" in payload


def test_targeted_ingestion_review_keeps_target_verdict_without_truncation():
    """定向复核优先返回目标结论，无关活动 Finding 只保留计数。"""
    from orchestrator.decision.loop import _agent_result_payload_json

    active_items = [
        {
            "finding_id": f"semantic-other-{index}",
            "status": "conflict",
            "affected_intents": [f"其他{index}甲", f"其他{index}乙"],
            "reason": "无关活动 finding " + "长说明" * 200,
        }
        for index in range(8)
    ]
    rendered = _agent_result_payload_json(
        [
            {
                "ok": True,
                "operation": "review_current",
                "work_id": SECONDARY_DECISION_WORK_ID,
                "status": "not_accepted",
                "result": {
                    "target_reviews": [
                        {
                            "finding_id": "semantic-target",
                            "status": "not_conflict",
                            "affected_intents": ["基金定投", "偏债基金"],
                            "reason": "目标边界已对齐",
                        }
                    ],
                    "feedback": {"items": active_items},
                    "acceptance_conclusion": "not_accepted",
                    "acceptance": {"resolved_findings": active_items * 4},
                },
            }
        ]
    )

    payload = json.loads(rendered)[0]
    assert payload["result"]["target_reviews"][0]["status"] == "not_conflict"
    assert payload["result"]["feedback"] == {
        "total_count": 8,
        "active_count": 8,
        "items": [],
        "omitted_unrelated_active_count": 8,
    }
    assert payload["result"]["acceptance_conclusion"] == "not_accepted"


def test_ingestion_decisions_remain_visible_in_bounded_result():
    """跨多 finding 裁决时，下一轮必须知道哪些决定已经写入。"""
    from orchestrator.decision.loop import _agent_result_payload_json

    rendered = _agent_result_payload_json(
        [
            {
                "ok": True,
                "operation": "continue",
                "work_id": SECONDARY_DECISION_WORK_ID,
                "status": "not_accepted",
                "result": {
                    "decisions": [
                        {
                            "finding_id": "semantic-one",
                            "decision": "reject",
                            "note": "业务边界可区分，保留现状",
                            "internal": "不得进入决策摘要",
                        }
                    ],
                    "review_rounds": ["large-internal-payload"],
                },
            }
        ]
    )

    payload = json.loads(rendered)[0]
    assert payload["result"]["decisions"] == [
        {
            "finding_id": "semantic-one",
            "decision": "reject",
            "note": "业务边界可区分，保留现状",
        }
    ]
    assert "review_rounds" not in payload["result"]


def test_ingestion_feedback_and_current_decisions_remain_visible_together():
    """已裁决 finding 不再作为待裁决项，决定本身仍进入下一轮。"""
    from orchestrator.decision.loop import _agent_result_payload_json

    rendered = _agent_result_payload_json(
        [
            {
                "ok": True,
                "operation": "continue",
                "work_id": SECONDARY_DECISION_WORK_ID,
                "status": "not_accepted",
                "result": {
                    "task": {"current_input_version": 2, "current_baseline": 3},
                    "feedback": {
                        "items": [
                            {
                                "finding_id": "semantic-current",
                                "status": "needs_review",
                                "reason": "等待下一项裁决",
                            },
                            {
                                "finding_id": "semantic-next",
                                "status": "needs_review",
                                "reason": "尚未裁决",
                            },
                        ]
                    },
                    "decisions": [
                        {
                            "finding_id": "semantic-stale",
                            "decision": "reject",
                            "note": "旧版本决定",
                            "input_version": 1,
                            "baseline": 3,
                        },
                        {
                            "finding_id": "semantic-current",
                            "decision": "confirm",
                            "note": "当前版本决定",
                            "input_version": 2,
                            "baseline": 3,
                        },
                    ],
                },
            }
        ]
    )

    payload = json.loads(rendered)[0]["result"]
    assert payload["feedback"]["active_count"] == 1
    assert [item["finding_id"] for item in payload["feedback"]["items"]] == ["semantic-next"]
    assert payload["decisions"] == [
        {
            "finding_id": "semantic-current",
            "decision": "confirm",
            "note": "当前版本决定",
            "input_version": 2,
            "baseline": 3,
        }
    ]
