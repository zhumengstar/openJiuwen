"""TEST-002 / VER-002：四类失败场景逐项定位 + Orchestrator 槽位明确未实现。"""

from __future__ import annotations

import os
from pathlib import Path
from typing import Any

import pytest
import yaml

from deployment.assembly import (
    STATUS_FAILED,
    STATUS_NOT_IMPLEMENTED,
    STATUS_PLANNED,
    plan_deployment,
)
from deployment.config import DeploymentConfig
from deployment.errors import FailureReason, SlotNotImplemented
from tests.deployment.conftest import CREDENTIAL_ENV, SECRET_VALUE


def _config(data: dict[str, Any]) -> DeploymentConfig:
    return DeploymentConfig.model_validate(data)


def _model_environ() -> dict[str, str]:
    return {
        CREDENTIAL_ENV: SECRET_VALUE,
        "BUILDER_LLM_MODEL": "deployment-test-model",
        "BUILDER_LLM_API_BASE": "http://127.0.0.1:9/v1",
    }


class TestMissingConfig:
    @staticmethod
    def test_missing_slot_located_others_unaffected(self, tmp_path: Path, deployment_dict: dict[str, Any]) -> None:
        del deployment_dict["agents"]["data-factory"]
        report = plan_deployment(_config(deployment_dict), environ=_model_environ())

        failure = report.slots["data-factory"]
        assert failure.status == STATUS_FAILED
        assert failure.error is not None
        assert failure.error.reason is FailureReason.MISSING_CONFIG
        assert failure.error.detail.field == "agents.data-factory"
        # 其余槽位不被拖垮，也不虚假 Ready。
        assert report.slots["evaluation"].status == STATUS_PLANNED
        assert report.slots["intent-ingestion"].status == STATUS_PLANNED
        assert report.overall_ready is False


class TestPortConflict:
    @staticmethod
    def test_duplicate_address_flags_both_slots(self, tmp_path: Path, deployment_dict: dict[str, Any]) -> None:
        conflicting = deployment_dict["agents"]["data-factory"]["port"]
        deployment_dict["agents"]["intent-ingestion"]["port"] = conflicting
        report = plan_deployment(_config(deployment_dict), environ=_model_environ())

        for name in ("intent-ingestion", "data-factory"):
            failure = report.slots[name]
            assert failure.status == STATUS_FAILED
            assert failure.error is not None
            assert failure.error.reason is FailureReason.PORT_CONFLICT
            assert failure.error.detail.field == f"agents.{name}.port"
        assert "data-factory" in str(report.slots["intent-ingestion"].error)
        assert "intent-ingestion" in str(report.slots["data-factory"].error)
        assert report.slots["evaluation"].status == STATUS_PLANNED

    @staticmethod
    def test_derived_a2a_port_conflict_detected(self, tmp_path: Path, deployment_dict: dict[str, Any]) -> None:
        # Evaluation 的 A2A 端点按 port+1 派生；占用同一地址必须判冲突。
        app_port = deployment_dict["agents"]["evaluation"]["port"]
        deployment_dict["agents"]["data-factory"]["port"] = app_port + 1
        report = plan_deployment(_config(deployment_dict), environ=_model_environ())

        assert report.slots["evaluation"].error is not None
        assert report.slots["evaluation"].error.reason is FailureReason.PORT_CONFLICT
        assert report.slots["data-factory"].error is not None
        assert report.slots["data-factory"].error.reason is FailureReason.PORT_CONFLICT


class TestDependencyUnavailable:
    @staticmethod
    def test_missing_model_env_points_at_slot_and_names_variable(
        self, tmp_path: Path, deployment_dict: dict[str, Any]
    ) -> None:
        environ = {CREDENTIAL_ENV: SECRET_VALUE}  # 缺 BUILDER_LLM_MODEL / API_BASE
        report = plan_deployment(_config(deployment_dict), environ=environ)

        failure = report.slots["intent-ingestion"]
        assert failure.status == STATUS_FAILED
        assert failure.error is not None
        assert failure.error.reason is FailureReason.DEPENDENCY_UNAVAILABLE
        message = str(failure.error)
        assert "BUILDER_LLM_MODEL" in message
        assert "BUILDER_LLM_API_BASE" in message
        # 错误消息绝不包含凭据值。
        assert SECRET_VALUE not in message
        assert SECRET_VALUE not in str(report.to_dict())
        assert report.slots["evaluation"].status == STATUS_PLANNED

    @staticmethod
    def test_missing_python_package_reported(self, tmp_path: Path, deployment_dict: dict[str, Any]) -> None:
        from deployment.slots import ADAPTERS, DataFactoryAdapter

        class BrokenDataFactoryAdapter(DataFactoryAdapter):
            @staticmethod
            def missing_dependencies(config, environ):  # noqa: ANN001
                return ["python package 'a2a' is not importable"]

        adapters = dict(ADAPTERS)
        adapters["data-factory"] = BrokenDataFactoryAdapter()
        report = plan_deployment(_config(deployment_dict), environ=_model_environ(), adapters=adapters)
        failure = report.slots["data-factory"]
        assert failure.error is not None
        assert failure.error.reason is FailureReason.DEPENDENCY_UNAVAILABLE
        assert "a2a" in str(failure.error)
        assert report.slots["evaluation"].status == STATUS_PLANNED


class TestDataFactoryDerivedConfig:
    @staticmethod
    def test_launch_uses_derived_config_and_env_reference(self, deployment_dict: dict[str, Any]) -> None:
        from deployment.slots import subprocess_environ

        report = plan_deployment(_config(deployment_dict), environ=_model_environ())
        launch = report.slots["data-factory"].launch
        assert launch is not None
        config_index = launch.argv.index("--config") + 1
        derived_path = Path(launch.argv[config_index])
        derived = yaml.safe_load(derived_path.read_text(encoding="utf-8"))

        assert derived["checkpointer"]["db_path"].endswith("checkpointer.sqlite3")
        assert Path(derived["workspace"]["root"]) == Path(deployment_dict["workspace_root"])
        assert {endpoint.kind for endpoint in launch.endpoints} == {"a2a", "agent_app"}
        assert "--agentapp-port" in launch.argv
        assert SECRET_VALUE not in derived_path.read_text(encoding="utf-8")
        assert launch.env["DF_AGENT_LLM_API_KEY"] == f"__env_ref__:{CREDENTIAL_ENV}"
        assert subprocess_environ(launch, base=_model_environ())["DF_AGENT_LLM_API_KEY"] == SECRET_VALUE


class TestDirectoryUnavailable:
    @staticmethod
    def test_state_root_as_file_locates_directory_failure(
        self, tmp_path: Path, deployment_dict: dict[str, Any]
    ) -> None:
        blocker = tmp_path / "state"
        blocker.write_text("not a directory", encoding="utf-8")
        report = plan_deployment(_config(deployment_dict), environ=_model_environ())

        for name in ("intent-ingestion", "data-factory", "intent-agent-developer", "evaluation"):
            failure = report.slots[name]
            assert failure.status == STATUS_FAILED, name
            assert failure.error is not None
            assert failure.error.reason is FailureReason.DIRECTORY_UNAVAILABLE
            assert "state_root" in str(failure.error)
            # 错误消息不含服务端绝对路径。
            assert str(tmp_path) not in str(failure.error)
        assert report.overall_ready is False


class TestSpecialistA2AEndpoints:
    """FEAT-005 / T003：Ingestion 与 Developer 槽位登记 A2A 端点（port+1 派生）。"""

    @staticmethod
    def test_ingestion_and_developer_register_derived_a2a_endpoints(
        self, tmp_path: Path, deployment_dict: dict[str, Any]
    ) -> None:
        from deployment.slots import (
            ENDPOINT_A2A,
            ENDPOINT_AGENT_APP,
            PROBE_A2A_CARD,
            PROBE_A2A_RPC,
        )

        config = _config(deployment_dict)
        report = plan_deployment(config, environ=_model_environ())
        for name, module in (
            ("intent-ingestion", "intent_ingestion.runtime.a2a_binding"),
            ("intent-agent-developer", "developer.a2a_binding"),
        ):
            slot = report.slots[name]
            assert slot.status == STATUS_PLANNED, f"{name}: {slot.error}"
            launch = slot.launch
            assert launch is not None
            by_kind = {ep.kind: ep for ep in launch.endpoints}
            assert set(by_kind) == {ENDPOINT_AGENT_APP, ENDPOINT_A2A}
            slot_cfg = config.agents[name]
            assert by_kind[ENDPOINT_A2A].port == slot_cfg.port + 1
            assert by_kind[ENDPOINT_A2A].host == slot_cfg.host
            assert launch.argv[1:3] == ("-m", module)
            # 凭据只以环境变量名进入 argv，值绝不出现。
            assert CREDENTIAL_ENV in launch.argv
            assert SECRET_VALUE not in " ".join(launch.argv)
            assert PROBE_A2A_CARD in launch.probes
            assert PROBE_A2A_RPC in launch.probes

    @staticmethod
    def test_ingestion_derived_a2a_port_conflict_detected(
        self, tmp_path: Path, deployment_dict: dict[str, Any]
    ) -> None:
        # Ingestion 的 A2A 端点按 port+1 派生；占用同一地址必须判冲突。
        app_port = deployment_dict["agents"]["intent-ingestion"]["port"]
        deployment_dict["agents"]["data-factory"]["port"] = app_port + 1
        report = plan_deployment(_config(deployment_dict), environ=_model_environ())

        assert report.slots["intent-ingestion"].error is not None
        assert report.slots["intent-ingestion"].error.reason is FailureReason.PORT_CONFLICT
        assert report.slots["data-factory"].error is not None
        assert report.slots["data-factory"].error.reason is FailureReason.PORT_CONFLICT


class TestOrchestratorSlotNotImplemented:
    """Orchestrator FEAT-001 后默认适配器已注册；未实现语义仅对缺席适配器成立。"""

    @staticmethod
    def test_configured_orchestrator_planned_by_default(self, tmp_path: Path, deployment_dict: dict[str, Any]) -> None:
        report = plan_deployment(_config(deployment_dict), environ=_model_environ())

        orchestrator = report.slots["orchestrator"]
        assert orchestrator.status == STATUS_PLANNED
        assert orchestrator.error is None
        assert orchestrator.launch is not None
        assert orchestrator.launch.argv[1:3] == ("-m", "orchestrator")
        # planned 不等于 ready：未启动前整体不就绪，其余槽位如实 planned。
        assert report.overall_ready is False
        assert report.slots["evaluation"].status == STATUS_PLANNED

    @staticmethod
    def test_orchestrator_without_adapter_still_not_implemented(
        self, tmp_path: Path, deployment_dict: dict[str, Any]
    ) -> None:
        from deployment.slots import ADAPTERS

        adapters = {k: v for k, v in ADAPTERS.items() if k != "orchestrator"}
        report = plan_deployment(_config(deployment_dict), environ=_model_environ(), adapters=adapters)

        orchestrator = report.slots["orchestrator"]
        assert orchestrator.status == STATUS_NOT_IMPLEMENTED
        assert isinstance(orchestrator.error, SlotNotImplemented)
        assert orchestrator.error.reason is FailureReason.NOT_IMPLEMENTED
        assert orchestrator.error.detail.field == "agents.orchestrator.module"
        # 绝不虚假 Ready：整体不就绪，其余槽位如实 planned。
        assert report.overall_ready is False
        assert report.slots["evaluation"].status == STATUS_PLANNED

    @staticmethod
    def test_require_all_ready_raises_slot_not_implemented(
        self, tmp_path: Path, deployment_dict: dict[str, Any]
    ) -> None:
        from deployment.slots import ADAPTERS

        adapters = {k: v for k, v in ADAPTERS.items() if k != "orchestrator"}
        report = plan_deployment(_config(deployment_dict), environ=_model_environ(), adapters=adapters)
        with pytest.raises(SlotNotImplemented):
            report.require_all_ready()


class TestFailureMessagesStayPublicSafe:
    @staticmethod
    def test_no_secret_or_absolute_path_in_any_failure(self, tmp_path: Path, deployment_dict: dict[str, Any]) -> None:
        deployment_dict["agents"]["intent-ingestion"]["port"] = deployment_dict["agents"]["data-factory"]["port"]
        environ = _model_environ()
        report = plan_deployment(_config(deployment_dict), environ=environ)
        rendered = yaml.safe_dump(report.to_dict())
        assert SECRET_VALUE not in rendered
        assert str(tmp_path) not in rendered
        assert os.path.expanduser("~") not in rendered
