from __future__ import annotations

from pathlib import Path

import pytest
from developer import (
    ArtifactAssemblySkill,
    ConfigurationOptimizationSkill,
    RouterConfigurationSkill,
    SkillStatus,
)
from developer.trusted_context import scoped_workspace_root
from intent_agent.descriptor import RouterDescriptorRegistry

ROUTER_ROOT = (
    Path(__file__).parents[2] / "src" / "intent-agent-developer" / "intent_agent" / "routers" / "vector_similarity"
)


def test_optimization_tool_schema_exposes_enforced_finding_contract() -> None:
    findings = ConfigurationOptimizationSkill.input_schema["properties"]["findings"]
    item = findings["items"]

    assert item["required"] == ["issue", "evidence", "proposed_changes"]
    assert item["additionalProperties"] is False
    assert item["properties"]["issue"]["type"] == "string"
    assert item["properties"]["evidence"]["type"] == "string"
    assert item["properties"]["proposed_changes"]["type"] == "object"
    assert "knowledge_service.retrieval.routes.0.top_k" in item["properties"]["proposed_changes"]["description"]


@pytest.mark.asyncio
async def test_optimization_skill_exposes_structured_tool_entry(tmp_path: Path) -> None:
    configuration = RouterConfigurationSkill(RouterDescriptorRegistry.discover(ROUTER_ROOT.parent))
    skill = ConfigurationOptimizationSkill(configuration, ArtifactAssemblySkill())
    result = await skill.invoke_tool(
        baseline_artifact=str(tmp_path / "missing-baseline"),
        artifact_root=str(tmp_path / "artifacts"),
        template_root=str(tmp_path / "template"),
        findings=[],
    )
    assert result.status is SkillStatus.ERROR
    assert result.error == "baseline: required artifact files missing"


@pytest.mark.asyncio
async def test_optimization_tool_resolves_workspace_baseline(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    baseline = tmp_path / "agents" / "baseline"
    (baseline / "config").mkdir(parents=True)
    (baseline / "data").mkdir()
    (baseline / "artifact-manifest.yaml").write_text(
        "artifact_id: baseline\nrouter_type: vector_similarity\n",
        encoding="utf-8",
    )
    (baseline / "config" / "intent-agent.yaml").write_text(
        "mode: GATE\nrouter:\n  type: vector_similarity\n  config:\n    confidence:\n      gate_threshold: 0.7\n",
        encoding="utf-8",
    )
    (baseline / "data" / "standard-intents.jsonl").write_text(
        '{"intent_name":"a","intent_description":"A"}\n',
        encoding="utf-8",
    )
    configuration = RouterConfigurationSkill(RouterDescriptorRegistry.discover(ROUTER_ROOT.parent))
    skill = ConfigurationOptimizationSkill(configuration, ArtifactAssemblySkill())
    monkeypatch.setenv("DEVELOPER_TEMPLATE_ROOT", str(Path(__file__).parents[2]))

    with scoped_workspace_root(tmp_path):
        result = await skill.invoke_tool(
            baseline_artifact="@workspace:agents/baseline",
            artifact_root="agents/optimized",
            template_root="@template-root",
            findings=[
                {
                    "issue": "reranker behavior has no authorized configuration lever",
                    "evidence": "@workspace:reports/diagnosis.json",
                    "proposed_changes": {},
                }
            ],
        )

    assert result.status is SkillStatus.ERROR
    assert result.error == "optimization: no authorized configuration change"


@pytest.mark.asyncio
async def test_optimization_tool_rejects_metrics_only_evidence_for_guessed_change(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    baseline = tmp_path / "agents" / "baseline"
    (baseline / "config").mkdir(parents=True)
    (baseline / "data").mkdir()
    (tmp_path / "reports").mkdir()
    (baseline / "artifact-manifest.yaml").write_text(
        "artifact_id: baseline\nrouter_type: vector_similarity\n",
        encoding="utf-8",
    )
    (baseline / "config" / "intent-agent.yaml").write_text(
        "mode: GATE\nrouter:\n  type: vector_similarity\n  config:\n"
        "    knowledge_service:\n      retrieval:\n        routes:\n"
        "        - name: semantic\n          top_k: 30\n",
        encoding="utf-8",
    )
    (baseline / "data" / "standard-intents.jsonl").write_text(
        '{"intent_name":"a","intent_description":"A"}\n',
        encoding="utf-8",
    )
    (tmp_path / "reports" / "diagnosis.json").write_text(
        '{"recall_at_20":0.984127,"recommended_hypothesis":"inspect the reranker decision path"}',
        encoding="utf-8",
    )
    configuration = RouterConfigurationSkill(RouterDescriptorRegistry.discover(ROUTER_ROOT.parent))
    skill = ConfigurationOptimizationSkill(configuration, ArtifactAssemblySkill())
    monkeypatch.setenv("DEVELOPER_TEMPLATE_ROOT", str(Path(__file__).parents[2]))

    with scoped_workspace_root(tmp_path):
        result = await skill.invoke_tool(
            baseline_artifact="@workspace:agents/baseline",
            artifact_root="@workspace:agents",
            template_root="@template-root",
            findings=[
                {
                    "issue": "retrieval recall needs improvement",
                    "evidence": "@workspace:reports/diagnosis.json",
                    "proposed_changes": {"knowledge_service.retrieval.routes.0.top_k": 50},
                }
            ],
        )

    assert result.status is SkillStatus.ERROR
    assert result.error == "optimization: proposed changes lack structured evidence"
    assert result.output == {
        "unresolved_items": (
            "knowledge_service.retrieval.routes.0.top_k: proposed value is not authorized by structured evidence",
        )
    }
    assert sorted(path.name for path in (tmp_path / "agents").iterdir()) == ["baseline"]


@pytest.mark.asyncio
async def test_optimization_tool_accepts_exact_structured_evidence(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    baseline = tmp_path / "agents" / "baseline"
    (baseline / "config").mkdir(parents=True)
    (baseline / "data").mkdir()
    (tmp_path / "reports").mkdir()
    (baseline / "artifact-manifest.yaml").write_text(
        "artifact_id: baseline\nrouter_type: vector_similarity\n",
        encoding="utf-8",
    )
    (baseline / "config" / "intent-agent.yaml").write_text(
        "mode: GATE\nrouter:\n  type: vector_similarity\n  config:\n"
        "    query_rewrite:\n"
        "      model_client:\n"
        "        client_provider: __YOUR_LLM_PROVIDER__\n"
        "        api_base: ${MODEL_BASE}\n"
        "        api_key: ${MODEL_KEY}\n"
        "        timeout: 30\n"
        "        verify_ssl: false\n"
        "      model_request:\n"
        "        model: ${MODEL_NAME}\n"
        "      prompt: '{{context}} {{query}}'\n"
        "    knowledge_service:\n"
        "      headers:\n"
        "        Content-Type: application/json\n"
        "        Authorization: ${TOKEN}\n"
        "      retrieval:\n"
        "        endpoint: https://service.example.internal/retrieve\n"
        "        timeout: 30\n"
        "        routes:\n"
        "        - name: semantic\n"
        "          top_k: 10\n"
        "        max_candidates: 20\n"
        "    confidence:\n"
        "      gate_threshold: 0.7\n"
        "      margin_threshold: 0.1\n"
        "    loop:\n"
        "      candidate_limit: 3\n",
        encoding="utf-8",
    )
    (baseline / "data" / "standard-intents.jsonl").write_text(
        '{"intent_name":"a","intent_description":"A"}\n',
        encoding="utf-8",
    )
    (tmp_path / "reports" / "recommendation.jsonl").write_text(
        '{"finding":{"proposed_changes":{"confidence.gate_threshold":0.8}}}\n',
        encoding="utf-8",
    )
    configuration = RouterConfigurationSkill(RouterDescriptorRegistry.discover(ROUTER_ROOT.parent))
    skill = ConfigurationOptimizationSkill(
        configuration,
        ArtifactAssemblySkill(
            validator=lambda path: {
                "passed": True,
                "stage": "runtime",
                "detail": "focused evidence authorization test",
            }
        ),
    )
    monkeypatch.setenv("DEVELOPER_TEMPLATE_ROOT", str(Path(__file__).parents[2]))

    with scoped_workspace_root(tmp_path):
        result = await skill.invoke_tool(
            baseline_artifact="@workspace:agents/baseline",
            artifact_root="@workspace:agents",
            template_root="@template-root",
            findings=[
                {
                    "issue": "gate threshold recommendation",
                    "evidence": "@workspace:reports/recommendation.jsonl",
                    "proposed_changes": {"confidence.gate_threshold": 0.8},
                }
            ],
        )

    assert result.status is SkillStatus.SUCCESS
    assert result.output.changes[0].path == "confidence.gate_threshold"


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("evidence", "content"),
    [
        ("model summary says use 0.8", None),
        ("@workspace:reports/recommendation.json", "not json"),
        (
            "@workspace:reports/recommendation.json",
            '{"proposed_changes":{"confidence.gate_threshold":0.9}}',
        ),
        (
            "@workspace:reports/recommendation.jsonl",
            '{"proposed_changes":{"confidence.gate_threshold":0.8}}\nnot-json',
        ),
        ("@workspace:../recommendation.json", '{"path":"confidence.gate_threshold","value":0.8}'),
    ],
)
async def test_optimization_tool_fails_closed_for_untrusted_or_mismatched_evidence(
    tmp_path: Path,
    evidence: str,
    content: str | None,
) -> None:
    reports = tmp_path / "reports"
    reports.mkdir()
    if content is not None and ".." not in evidence:
        suffix = ".jsonl" if evidence.endswith(".jsonl") else ".json"
        (reports / f"recommendation{suffix}").write_text(content, encoding="utf-8")
    skill = ConfigurationOptimizationSkill(
        RouterConfigurationSkill(RouterDescriptorRegistry.discover(ROUTER_ROOT.parent)),
        ArtifactAssemblySkill(),
    )

    with scoped_workspace_root(tmp_path):
        result = await skill.invoke_tool(
            baseline_artifact="@workspace:agents/baseline",
            artifact_root="@workspace:agents",
            template_root="@template-root",
            findings=[
                {
                    "issue": "gate threshold recommendation",
                    "evidence": evidence,
                    "proposed_changes": {"confidence.gate_threshold": 0.8},
                }
            ],
        )

    assert result.status is SkillStatus.ERROR
    assert result.error == "optimization: proposed changes lack structured evidence"
