"""TEST-001 / VER-004：部署配置加载校验、凭据 env 占位解析与 YAML 脱敏扫描。"""

from __future__ import annotations

from pathlib import Path
from typing import Any

import pytest
import yaml

from deployment.config import (
    SLOT_NAMES,
    CredentialEnvSpec,
    assert_yaml_public_safe,
    load_deployment_config,
    resolve_credential_env,
    scan_yaml_public_safety,
)
from deployment.errors import DeploymentConfigError
from tests.deployment.conftest import CREDENTIAL_ENV, EXAMPLE_YAML, SECRET_VALUE


class TestLoadValidConfig:
    @staticmethod
    def test_example_yaml_loads_five_declared_slots() -> None:
        config = load_deployment_config(EXAMPLE_YAML)
        assert set(config.agents) == set(SLOT_NAMES)
        assert config.agents["evaluation"].module == "evaluation_agent"
        assert config.agents["data-factory"].port == 8312
        assert config.credentials["llm_api_key"].env == "BUILDER_LLM_API_KEY"
        assert config.state_root == "runtime/state"
        assert config.workspace_root == "runtime/workspace"

    @staticmethod
    def test_generated_config_loads(self, deployment_yaml: Path, deployment_dict: dict[str, Any]) -> None:
        config = load_deployment_config(deployment_yaml)
        assert config.agents["orchestrator"].module == "builder_orchestrator"
        assert config.credentials["llm_api_key"].required is True

    @staticmethod
    def test_missing_file_reports_public_safe_error(tmp_path: Path) -> None:
        with pytest.raises(DeploymentConfigError) as excinfo:
            load_deployment_config(tmp_path / "absent.yaml")
        assert excinfo.value.detail.code == "deployment.config_missing"
        assert str(tmp_path) not in str(excinfo.value)


class TestLoadInvalidConfig:
    @staticmethod
    def _load(tmp_path: Path, data: Any) -> DeploymentConfigError:
        path = tmp_path / "bad.yaml"
        path.write_text(yaml.safe_dump(data), encoding="utf-8")
        with pytest.raises(DeploymentConfigError) as excinfo:
            load_deployment_config(path)
        return excinfo.value

    def test_unknown_slot_rejected(self, tmp_path: Path, deployment_dict: dict[str, Any]) -> None:
        deployment_dict["agents"]["unknown-agent"] = {
            "module": "whatever",
            "host": "127.0.0.1",
            "port": 8399,
        }
        error = self._load(tmp_path, deployment_dict)
        assert error.detail.code == "deployment.config_invalid"
        assert "unknown-agent" in str(error)

    @pytest.mark.parametrize("port", [0, 65536, -1])
    def test_invalid_port_rejected(self, tmp_path: Path, deployment_dict: dict[str, Any], port: int) -> None:
        deployment_dict["agents"]["evaluation"]["port"] = port
        error = self._load(tmp_path, deployment_dict)
        assert error.detail.code == "deployment.config_invalid"

    def test_host_with_scheme_rejected(self, tmp_path: Path, deployment_dict: dict[str, Any]) -> None:
        deployment_dict["agents"]["evaluation"]["host"] = "http://127.0.0.1"
        error = self._load(tmp_path, deployment_dict)
        assert error.detail.code == "deployment.config_invalid"

    def test_module_must_be_python_identifier(self, tmp_path: Path, deployment_dict: dict[str, Any]) -> None:
        deployment_dict["agents"]["data-factory"]["module"] = "data-factory"
        error = self._load(tmp_path, deployment_dict)
        assert error.detail.code == "deployment.config_invalid"

    def test_missing_slot_field_rejected(self, tmp_path: Path, deployment_dict: dict[str, Any]) -> None:
        del deployment_dict["agents"]["evaluation"]["port"]
        error = self._load(tmp_path, deployment_dict)
        assert error.detail.code == "deployment.config_invalid"

    def test_extra_field_rejected(self, tmp_path: Path, deployment_dict: dict[str, Any]) -> None:
        deployment_dict["agents"]["evaluation"]["api_key"] = "placeholder"
        error = self._load(tmp_path, deployment_dict)
        assert error.detail.code == "deployment.config_invalid"

    def test_missing_roots_rejected(self, tmp_path: Path) -> None:
        error = self._load(tmp_path, {"agents": {}})
        assert error.detail.code == "deployment.config_invalid"


class TestCredentialEnvPlaceholders:
    @staticmethod
    def test_required_credential_missing_names_env_not_value() -> None:
        spec = CredentialEnvSpec(env=CREDENTIAL_ENV, required=True)
        with pytest.raises(DeploymentConfigError) as excinfo:
            resolve_credential_env("llm_api_key", spec, environ={})
        message = str(excinfo.value)
        assert excinfo.value.detail.field == "llm_api_key"
        assert SECRET_VALUE not in message

    @staticmethod
    def test_optional_credential_missing_returns_none() -> None:
        spec = CredentialEnvSpec(env=CREDENTIAL_ENV, required=False)
        assert resolve_credential_env("llm_api_key", spec, environ={}) is None

    @staticmethod
    def test_credential_resolves_from_environ() -> None:
        spec = CredentialEnvSpec(env=CREDENTIAL_ENV, required=True)
        value = resolve_credential_env("llm_api_key", spec, environ={CREDENTIAL_ENV: SECRET_VALUE})
        assert value == SECRET_VALUE

    @staticmethod
    def test_invalid_env_name_rejected() -> None:
        with pytest.raises(ValueError):
            CredentialEnvSpec(env="1NOT-AN-ENV", required=True)


class TestYamlPublicSafetyScan:
    @staticmethod
    def test_committed_example_yaml_passes() -> None:
        assert_yaml_public_safe(EXAMPLE_YAML.read_text(encoding="utf-8"))

    @staticmethod
    def test_env_placeholder_lines_do_not_false_positive() -> None:
        text = "credentials:\n  llm_api_key:\n    env: BUILDER_LLM_API_KEY\n    required: true\n"
        assert scan_yaml_public_safety(text) == []

    @pytest.mark.parametrize(
        "line",
        [
            "api_key: sk-live-abcdef",
            "api-key: sk-live-abcdef",
            "access_token: tok-live-abcdef",
            "password: hunter2",
            "authorization: Bearer tok-live",
            "token: tok-live-abcdef",
            "llm_api_key: sk-live-abcdef",
        ],
    )
    def test_credential_assignments_flagged_without_echoing_value(self, line: str) -> None:
        findings = scan_yaml_public_safety(f"credentials:\n  {line}\n")
        assert findings and all(f.kind == "credential" for f in findings)
        secret_part = line.split(":", 1)[1].strip()
        for finding in findings:
            assert secret_part not in finding.message

    @pytest.mark.parametrize(
        "line",
        [
            "state_root: C:\\Users\\someone\\state",
            "state_root: c:/Users/someone/state",
            "state_root: /home/someone/state",
            "state_root: /Users/someone/state",
            "state_root: \\\\fileserver\\share\\state",
        ],
    )
    def test_personal_machine_paths_flagged(self, line: str) -> None:
        findings = scan_yaml_public_safety(line + "\n")
        assert findings and all(f.kind == "personal_path" for f in findings)

    @staticmethod
    def test_assert_raises_with_line_numbers_only() -> None:
        with pytest.raises(DeploymentConfigError) as excinfo:
            assert_yaml_public_safe("state_root: /home/someone/state\n")
        message = str(excinfo.value)
        assert "line 1" in message
        assert "someone" not in message
