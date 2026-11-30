from __future__ import annotations

import json
import subprocess
from datetime import UTC, datetime
from pathlib import Path

import yaml
from developer.assembly_skill import (
    ArtifactAssemblySkill,
    AssemblyRequest,
    SubprocessArtifactValidator,
)
from developer.configuration_skill import ConfigurationOutput
from developer.skills import SkillStatus


class TestableSubprocessArtifactValidator(SubprocessArtifactValidator):
    @classmethod
    def run(cls, command: list[str], *, cwd: Path):
        return cls._run(command, cwd=cwd)


def _configuration() -> ConfigurationOutput:
    return ConfigurationOutput(
        public_config={
            "schema_version": "1",
            "mode": "GATE",
            "router": {"type": "vector_similarity", "config": {}},
        },
        standard_intents_jsonl='{"intent_name":"a","intent_description":"A"}',
        router_type="vector_similarity",
        contract_version="1",
        summary={},
    )


def _template() -> Path:
    return Path(__file__).parents[2]


def test_subprocess_validator_default_timeout_allows_full_runtime_startup(
    monkeypatch,
    tmp_path: Path,
) -> None:
    observed: dict[str, int] = {}

    def fake_run(*args, **kwargs):
        observed["timeout"] = kwargs["timeout"]
        return subprocess.CompletedProcess(args[0], 0, "", "")

    monkeypatch.setattr(subprocess, "run", fake_run)
    TestableSubprocessArtifactValidator.run(["intent-agent"], cwd=tmp_path)

    assert observed["timeout"] == 300


def test_assembles_whitelist_artifact_manifest_and_report(tmp_path: Path) -> None:
    moment = datetime(2026, 7, 27, 1, 2, 3, 456000, tzinfo=UTC)
    skill = ArtifactAssemblySkill(
        clock=lambda: moment,
        validator=lambda path: {"passed": True, "stage": "startup", "detail": "ok"},
    )
    result = skill.assemble(AssemblyRequest(_template(), tmp_path, _configuration()))
    assert result.status is SkillStatus.SUCCESS
    artifact = result.output.artifact_path
    assert result.output.artifact_id == "20260727T010203456Z"
    assert (artifact / "src/intent_agent/core.py").is_file()
    assert (artifact / "src/intent_agent/routers/vector_similarity").is_dir()
    assert not (artifact / "src/intent_agent/routers/rule").exists()
    assert (artifact / "src/intent_agent/resources/intent-agent.yaml").is_file()
    assert (artifact / "src/intent_agent/resources/standard-intents.jsonl").is_file()
    packaging = (artifact / "pyproject.toml").read_text(encoding="utf-8")
    assert 'intent-agent = "intent_agent.runtime:main"' in packaging
    assert "developer.cli" not in packaging
    assert 'include = ["intent_agent*"]' in packaging
    manifest = yaml.safe_load(result.output.manifest_path.read_text())
    assert manifest["router_type"] == "vector_similarity"
    assert manifest["files"]
    report = yaml.safe_load(result.output.validation_report_path.read_text())
    assert report["source_integrity"] is True


def test_same_millisecond_uses_suffix_and_never_overwrites(tmp_path: Path) -> None:
    moment = datetime(2026, 7, 27, tzinfo=UTC)
    skill = ArtifactAssemblySkill(
        clock=lambda: moment,
        validator=lambda path: {"passed": True, "stage": "startup"},
    )
    first = skill.assemble(AssemblyRequest(_template(), tmp_path, _configuration()))
    second = skill.assemble(AssemblyRequest(_template(), tmp_path, _configuration()))
    assert first.output.artifact_id == "20260727T000000000Z"
    assert second.output.artifact_id == "20260727T000000000Z-01"
    assert first.output.artifact_path.is_dir()


def test_validation_failure_is_not_delivered(tmp_path: Path) -> None:
    skill = ArtifactAssemblySkill(validator=lambda path: {"passed": False, "stage": "build"})
    result = skill.assemble(AssemblyRequest(_template(), tmp_path, _configuration()))
    assert result.status is SkillStatus.ERROR
    assert result.error == "validation: build failed"


def test_missing_template_resource_fails_safely(tmp_path: Path) -> None:
    result = ArtifactAssemblySkill().assemble(AssemblyRequest(tmp_path / "missing", tmp_path / "out", _configuration()))
    assert result.status is SkillStatus.ERROR
    assert "required resource" in result.error


def test_resolve_artifact_root_requires_scoped_workspace_root() -> None:
    """相对 artifact_root 只在受信作用域内解析；缺失显式拒绝（不落 cwd）。

    评审 Major 1 回归：修复前相对路径在无根时静默按进程 cwd 解析，
    产物会写出到工作区之外。
    """
    import pytest
    from developer.assembly_skill import _resolve_artifact_root
    from developer.trusted_context import scoped_workspace_root

    assert _resolve_artifact_root("C:/abs/agents").is_absolute() is True

    with scoped_workspace_root(Path("C:/ws")):
        assert _resolve_artifact_root("agents") == Path("C:/ws/agents")
        assert _resolve_artifact_root("@workspace:agents") == Path("C:/ws/agents")

    with pytest.raises(ValueError, match="trusted workspace root"):
        _resolve_artifact_root("agents")


async def test_assembly_tool_consumes_compact_workspace_configuration_ref(
    tmp_path: Path,
) -> None:
    from developer.trusted_context import scoped_workspace_root

    bundle = tmp_path / "builder-state" / "developer" / "configurations" / "one.json"
    bundle.parent.mkdir(parents=True)
    configuration = _configuration()
    bundle.write_text(
        json.dumps(
            {
                "public_config": configuration.public_config,
                "standard_intents_jsonl": configuration.standard_intents_jsonl,
                "router_type": configuration.router_type,
                "contract_version": configuration.contract_version,
                "summary": configuration.summary,
                "base_artifact_id": "baseline-id",
            }
        ),
        encoding="utf-8",
    )
    skill = ArtifactAssemblySkill(validator=lambda path: {"passed": True, "stage": "startup"})

    with scoped_workspace_root(tmp_path):
        result = await skill.invoke_tool(
            template_root=str(_template()),
            artifact_root="agents",
            configuration_ref="@workspace:builder-state/developer/configurations/one.json",
        )

    assert result.status is SkillStatus.SUCCESS
    assert result.output.artifact_path.is_dir()
    manifest = yaml.safe_load(result.output.manifest_path.read_text(encoding="utf-8"))
    assert manifest["base_artifact_id"] == "baseline-id"
