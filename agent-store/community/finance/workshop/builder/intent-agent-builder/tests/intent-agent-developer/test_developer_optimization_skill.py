from __future__ import annotations

from datetime import UTC, datetime
from pathlib import Path

from developer.assembly_skill import ArtifactAssemblySkill, AssemblyRequest
from developer.configuration_skill import (
    ConfigurationOutput,
    RouterConfigurationSkill,
)
from developer.optimization_skill import (
    ConfigurationOptimizationSkill,
    EvaluationFinding,
    OptimizationRequest,
)
from developer.skills import SkillStatus
from intent_agent.descriptor import RouterDescriptorRegistry
from intent_agent.routers.vector_similarity import ROUTER_ROOT


def _config() -> dict:
    return {
        "query_rewrite": {
            "model_client": {
                "client_provider": "OpenAI",
                "api_base": "${MODEL_BASE}",
                "api_key": "${MODEL_KEY}",
                "timeout": 30,
                "verify_ssl": False,
            },
            "model_request": {"model": "${MODEL_NAME}"},
            "prompt": "{{context}} {{query}}",
        },
        "knowledge_service": {
            "headers": {
                "Content-Type": "application/json",
                "Authorization": "${TOKEN}",
            },
            "retrieval": {
                "endpoint": "https://service/retrieve",
                "timeout": 30,
                "routes": [{"name": "semantic", "top_k": 10}],
                "max_candidates": 20,
            },
        },
        "confidence": {"gate_threshold": 0.7, "margin_threshold": 0.1},
        "loop": {"candidate_limit": 3},
    }


def _baseline(tmp_path: Path) -> tuple[Path, ArtifactAssemblySkill]:
    first = datetime(2026, 7, 27, 0, 0, 0, tzinfo=UTC)
    second = datetime(2026, 7, 27, 0, 0, 1, tzinfo=UTC)
    counter = iter([first, first, second, second])
    assembler = ArtifactAssemblySkill(
        clock=lambda: next(counter),
        validator=lambda path: {"passed": True, "stage": "startup"},
    )
    output = ConfigurationOutput(
        public_config={
            "schema_version": "1",
            "mode": "GATE_LOOP",
            "router": {"type": "vector_similarity", "config": _config()},
        },
        standard_intents_jsonl='{"intent_name":"a","intent_description":"A"}',
        router_type="vector_similarity",
        contract_version="1",
        summary={},
    )
    result = assembler.assemble(AssemblyRequest(Path(__file__).parents[2], tmp_path, output))
    return result.output.artifact_path, assembler


def _skill(assembler: ArtifactAssemblySkill) -> ConfigurationOptimizationSkill:
    return ConfigurationOptimizationSkill(
        RouterConfigurationSkill(RouterDescriptorRegistry.discover(ROUTER_ROOT.parent)),
        assembler,
    )


def test_optimizes_authorized_field_into_new_artifact(tmp_path: Path) -> None:
    baseline, assembler = _baseline(tmp_path)
    original = (baseline / "config/intent-agent.yaml").read_bytes()
    result = _skill(assembler).optimize(
        OptimizationRequest(
            baseline,
            tmp_path,
            Path(__file__).parents[2],
            (
                EvaluationFinding(
                    "gate too aggressive",
                    "false-positive examples",
                    {"confidence.gate_threshold": 0.85},
                ),
            ),
        )
    )
    assert result.status is SkillStatus.SUCCESS
    assert result.output.artifact.artifact_path != baseline
    assert result.output.artifact.artifact_id.endswith("001000Z")
    assert result.output.changes[0].path == "confidence.gate_threshold"
    assert result.output.evaluation_executed is False
    assert (baseline / "config/intent-agent.yaml").read_bytes() == original
    assert (result.output.artifact.artifact_path / "optimization-summary.json").is_file()


def test_optimizes_schema_authorized_field_inside_route_array(tmp_path: Path) -> None:
    baseline, assembler = _baseline(tmp_path)
    result = _skill(assembler).optimize(
        OptimizationRequest(
            baseline,
            tmp_path,
            Path(__file__).parents[2],
            (
                EvaluationFinding(
                    "expected intent falls outside the retrieval window",
                    "aggregate recall at 20 is below the accepted target",
                    {"knowledge_service.retrieval.routes.0.top_k": 20},
                ),
            ),
        )
    )

    assert result.status is SkillStatus.SUCCESS
    assert result.output.changes[0].path == "knowledge_service.retrieval.routes.0.top_k"
    config = result.output.artifact.artifact_path / "config" / "intent-agent.yaml"
    assert "top_k: 20" in config.read_text(encoding="utf-8")


def test_rejects_algorithm_router_and_unknown_fields(tmp_path: Path) -> None:
    baseline, assembler = _baseline(tmp_path)
    result = _skill(assembler).optimize(
        OptimizationRequest(
            baseline,
            tmp_path,
            Path(__file__).parents[2],
            (
                EvaluationFinding(
                    "model request",
                    "recommendation",
                    {
                        "embedding_model": "new",
                        "router.type": "other",
                        "confidence.unknown": 0.5,
                    },
                ),
            ),
        )
    )
    assert result.status is SkillStatus.ERROR
    assert len(result.output["unresolved_items"]) == 3


def test_connection_change_requires_explicit_user_input(tmp_path: Path) -> None:
    baseline, assembler = _baseline(tmp_path)
    finding = EvaluationFinding(
        "service move",
        "user request",
        {"knowledge_service.retrieval.endpoint": "https://new/retrieve"},
    )
    blocked = _skill(assembler).optimize(OptimizationRequest(baseline, tmp_path, Path(__file__).parents[2], (finding,)))
    assert blocked.status is SkillStatus.ERROR

    allowed = _skill(assembler).optimize(
        OptimizationRequest(
            baseline,
            tmp_path,
            Path(__file__).parents[2],
            (finding,),
            ("knowledge_service.retrieval.endpoint",),
        )
    )
    assert allowed.status is SkillStatus.SUCCESS


def test_invalid_baseline_is_rejected(tmp_path: Path) -> None:
    result = _skill(ArtifactAssemblySkill()).optimize(
        OptimizationRequest(
            tmp_path / "missing",
            tmp_path,
            Path(__file__).parents[2],
            (),
        )
    )
    assert result.status is SkillStatus.ERROR
    assert "baseline" in result.error
