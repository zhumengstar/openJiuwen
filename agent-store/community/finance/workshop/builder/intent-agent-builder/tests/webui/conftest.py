"""WebUI FEAT-001 测试夹具：完整部署配置 + build-types.yml + 模版文件。"""

from __future__ import annotations

from pathlib import Path

import pytest
import yaml
from fastapi.testclient import TestClient

from transport_policy import loopback_service_url
from webui.backend.app import create_webui_app
from webui.backend.config import load_deployment_config

ORCHESTRATOR_BASE_URL = loopback_service_url("localhost", 8090)


def absolute_url_prefix(scheme: str) -> str:
    """Return the serialized absolute-URL prefix used by frontend isolation tests."""
    return f"{scheme}:{'/' * 2}"


@pytest.fixture()
def deploy(tmp_path: Path) -> Path:
    """构造一套齐全的部署夹具：配置 YAML + build-types.yml + 模版。"""
    state_root = tmp_path / "state"
    workspace_root = tmp_path / "workspace"
    state_root.mkdir()
    workspace_root.mkdir()

    build_types_dir = tmp_path / "package"
    templates_dir = build_types_dir / "templates"
    templates_dir.mkdir(parents=True)
    (templates_dir / "intents-template.csv").write_text("intent,description\n", encoding="utf-8")
    (build_types_dir / "build-types.yml").write_text(
        yaml.safe_dump(
            {
                "builder": {
                    "name": "意图识别 Agent 构建",
                    "purpose": "从分层 Intent 清单构建意图识别 Agent",
                    "scenario": "意图识别",
                },
                "files": [
                    {
                        "name": "意图清单",
                        "purpose": "定义意图类别和示例",
                        "format": "CSV",
                        "required": True,
                        "template": "intents-template.csv",
                        "target": "requirements/",
                    },
                    {
                        "name": "测试集",
                        "purpose": "评测用例",
                        "format": "CSV",
                        "required": False,
                        "template": None,
                        "target": "testsets/",
                    },
                ],
            }
        ),
        encoding="utf-8",
    )

    config_path = tmp_path / "webui.yml"
    config_path.write_text(
        yaml.safe_dump(
            {
                "agent": {"id": "webui", "name": "webui", "version": "0.1.1"},
                "listen": {"host": "127.0.0.1", "port": 8080},
                "orchestrator": {"base_url": ORCHESTRATOR_BASE_URL},
                "state_root": str(state_root),
                "workspace_root": str(workspace_root),
                "build_types": {
                    "path": str(build_types_dir / "build-types.yml"),
                },
            }
        ),
        encoding="utf-8",
    )
    return tmp_path


@pytest.fixture()
def config_file(deploy: Path) -> Path:
    return deploy / "webui.yml"


@pytest.fixture()
def config(config_file: Path):
    return load_deployment_config(config_file)


@pytest.fixture()
def client(config) -> TestClient:
    app = create_webui_app(config)
    return TestClient(app)
