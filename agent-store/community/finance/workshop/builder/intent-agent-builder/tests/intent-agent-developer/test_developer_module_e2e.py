from __future__ import annotations

import json
from pathlib import Path

import yaml
from developer import (
    ArtifactAssemblySkill,
    AssemblyRequest,
    ConfigurationRequest,
    RouterConfigurationSkill,
    SkillStatus,
)
from intent_agent.descriptor import RouterDescriptorRegistry


def test_example_files_build_install_and_run_packaged_intent_agent(
    tmp_path: Path,
) -> None:
    template_root = Path(__file__).parents[2]
    example_root = template_root / "examples" / "intent-agent-developer"
    router_root = template_root / "src" / "intent-agent-developer" / "intent_agent" / "routers"
    supplied_config = yaml.safe_load((example_root / "vector-similarity.yaml").read_text(encoding="utf-8"))
    assert isinstance(supplied_config, dict)

    configured = RouterConfigurationSkill(RouterDescriptorRegistry.discover(router_root)).generate(
        ConfigurationRequest(
            router_type="vector_similarity",
            mode="gate",
            standard_intents_jsonl=(example_root / "standard-intents.jsonl").read_text(encoding="utf-8"),
            supplied_config=supplied_config,
        )
    )
    assert configured.status is SkillStatus.SUCCESS, configured.error

    assembled = ArtifactAssemblySkill().assemble(
        AssemblyRequest(
            template_root=template_root,
            artifact_root=tmp_path / "artifacts",
            configuration=configured.output,
        )
    )
    assert assembled.status is SkillStatus.SUCCESS, assembled.error

    artifact = assembled.output.artifact_path
    source_packaging = (template_root / "pyproject.toml").read_text(encoding="utf-8")
    assert "intent-agent-developer =" not in source_packaging
    packaging = (artifact / "pyproject.toml").read_text(encoding="utf-8")
    assert 'intent-agent = "intent_agent.runtime:main"' in packaging
    assert "developer.cli" not in packaging
    assert len(tuple((artifact / "dist").glob("*.whl"))) == 1

    report = json.loads((artifact / "validation-report.json").read_text(encoding="utf-8"))
    assert report == {
        "passed": True,
        "stage": "runtime",
        "detail": "ok",
        "isolated_environment": True,
        "wheel_installed": True,
        "dependencies_installed": True,
        "runtime_invoked": True,
        "route": "GATE",
        "source_integrity": True,
        "selected_router_only": True,
        "context_route": "GATE",
        "query_rewrite_invoked": True,
    }
