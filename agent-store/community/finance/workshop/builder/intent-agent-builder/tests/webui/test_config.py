"""FEAT-001 VER-001/VER-003：部署配置加载与 Orchestrator 地址消费。"""

from __future__ import annotations

from pathlib import Path

import pytest
import yaml

from tests.webui.conftest import ORCHESTRATOR_BASE_URL
from webui.backend.config import ConfigError, load_deployment_config


def write_config(tmp_path: Path, raw: dict) -> Path:
    path = tmp_path / "webui-partial.yml"
    path.write_text(yaml.safe_dump(raw), encoding="utf-8")
    return path


class TestVer001ConfigLoading:
    @staticmethod
    def test_full_config_loads(config) -> None:
        assert config.listen.host == "127.0.0.1"
        assert config.listen.port == 8080
        assert config.state_root
        assert config.workspace_root

    @staticmethod
    def test_missing_orchestrator_url_rejected(deploy: Path, tmp_path: Path) -> None:
        raw = yaml.safe_load((deploy / "webui.yml").read_text(encoding="utf-8"))
        del raw["orchestrator"]
        with pytest.raises(ConfigError):
            load_deployment_config(write_config(tmp_path, raw))

    @staticmethod
    def test_missing_workspace_root_rejected(deploy: Path, tmp_path: Path) -> None:
        raw = yaml.safe_load((deploy / "webui.yml").read_text(encoding="utf-8"))
        del raw["workspace_root"]
        with pytest.raises(ConfigError):
            load_deployment_config(write_config(tmp_path, raw))

    @staticmethod
    def test_missing_state_root_rejected(deploy: Path, tmp_path: Path) -> None:
        raw = yaml.safe_load((deploy / "webui.yml").read_text(encoding="utf-8"))
        del raw["state_root"]
        with pytest.raises(ConfigError):
            load_deployment_config(write_config(tmp_path, raw))

    @staticmethod
    def test_missing_config_file_rejected(tmp_path: Path) -> None:
        with pytest.raises(ConfigError):
            load_deployment_config(tmp_path / "nonexistent.yml")

    @staticmethod
    def test_non_http_orchestrator_url_rejected(deploy: Path, tmp_path: Path) -> None:
        raw = yaml.safe_load((deploy / "webui.yml").read_text(encoding="utf-8"))
        raw["orchestrator"] = {"base_url": "not-a-url"}
        with pytest.raises(ConfigError):
            load_deployment_config(write_config(tmp_path, raw))

    @staticmethod
    def test_config_error_message_is_public_safe(deploy: Path, tmp_path: Path) -> None:
        raw = yaml.safe_load((deploy / "webui.yml").read_text(encoding="utf-8"))
        raw["workspace_root"] = str(deploy)
        del raw["state_root"]
        with pytest.raises(ConfigError) as excinfo:
            load_deployment_config(write_config(tmp_path, raw))
        assert str(deploy) not in str(excinfo.value)


class TestVer003OrchestratorAddress:
    @staticmethod
    def test_backend_can_read_orchestrator_base_url(config) -> None:
        """后端配置可读到 Orchestrator 地址，供 FEAT-004 调用。"""
        assert config.orchestrator.base_url == ORCHESTRATOR_BASE_URL
