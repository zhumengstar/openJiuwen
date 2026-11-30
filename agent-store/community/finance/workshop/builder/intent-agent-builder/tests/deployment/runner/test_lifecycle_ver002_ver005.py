"""TEST-002 · VER-002/005：实例启动、健康检查门控、运行句柄与入口、白名单隔离。

- VER-002：真实替身（evaluation_agent）实例在健康检查（AgentCard 探活 +
  调用入口协议应答 + AgentApp 聚合健康）全部通过后才返回绑定
  ``evaluation_run_id`` 的运行句柄与稳定网络入口；
- VER-005：实例只能读到白名单环境变量（宿主放置的未授权变量不可见，
  未注入白名单的凭据读不到 → 启动失败）；Manifest/公共响应/日志/报告中
  不出现凭据明文。
"""

from __future__ import annotations

import json
from pathlib import Path

import httpx
import pytest

from deployment.runner import (
    PHASE_STARTUP,
    SOURCE_DEVELOPER,
    RunController,
    RunnerError,
)
from tests.deployment.runner.conftest import (
    AUTHORIZED_ENV,
    CREDENTIAL_ENV,
    SECRET_VALUE,
    UNAUTHORIZED_ENV,
    UNAUTHORIZED_VALUE,
    a2a_send,
    evaluation_config,
    fixture_config,
    make_artifact,
    make_request,
)


class TestVer002HealthGatedHandle:
    @staticmethod
    def test_handle_returned_only_after_health_and_entry_ready(
        self, controller: RunController, workspace: Path
    ) -> None:
        artifact = make_artifact(workspace, "a1")
        handle = controller.start(make_request(artifact, "R1", evaluation_config(), session_id="S1"))
        try:
            # 句柄绑定 evaluation_run_id 与 Builder Session。
            assert handle.evaluation_run_id == "R1"
            assert handle.session_id == "S1"
            assert handle.artifact.source == SOURCE_DEVELOPER
            # 健康检查已过：返回时 AgentCard 与调用入口真实可用。
            card = httpx.get(handle.entry.agent_card_url, timeout=5.0)
            assert card.status_code == 200
            assert card.json()["name"] == "candidate-a1"
            health = httpx.get(f"{handle.entry.app_base_url}/health", timeout=5.0)
            assert health.status_code == 200
            assert health.json()["status"] == "healthy"
            # 规定的网络调用入口可取得有效 Agent 响应。
            response = a2a_send(handle.entry.a2a_rpc_url, "就绪探针", "S1")
            assert "error" not in response
            assert response["result"]["status"]["state"] == "completed"
            assert response["result"]["contextId"] == "S1"
            # 进程真实存活，端口登记与入口一致。
            assert controller.records[0]["process_alive"] is True
            app_port = int(handle.entry.app_base_url.rsplit(":", 1)[1])
            assert set(controller.allocated_ports) == {app_port, app_port + 1}
        finally:
            controller.stop(handle.handle_id)

    @staticmethod
    def test_second_start_with_same_run_id_is_rejected(self, controller: RunController, workspace: Path) -> None:
        artifact = make_artifact(workspace, "a1")
        handle = controller.start(make_request(artifact, "R1", fixture_config()))
        try:
            with pytest.raises(RunnerError) as captured:
                controller.start(make_request(artifact, "R1", fixture_config()))
            assert captured.value.detail.code == "runner.run_already_active"
        finally:
            controller.stop(handle.handle_id)
        # 停止后同一 run_id 仍不得复用（新 Run 必须用新 id）。
        with pytest.raises(RunnerError):
            controller.start(make_request(artifact, "R1", fixture_config()))


class TestVer005EnvWhitelistIsolation:
    @staticmethod
    def test_instance_only_sees_whitelisted_env(self, controller: RunController, workspace: Path) -> None:
        artifact = make_artifact(workspace, "a1")
        handle = controller.start(make_request(artifact, "R-env", fixture_config()))
        try:
            base = handle.entry.agent_card_url.rsplit("/.well-known/", 1)[0]
            authorized = httpx.get(f"{base}/env/{AUTHORIZED_ENV}", timeout=5.0).json()
            assert authorized["present"] is True
            # 宿主放置的未授权变量与未注入白名单的凭据变量对实例不可见。
            unauthorized = httpx.get(f"{base}/env/{UNAUTHORIZED_ENV}", timeout=5.0).json()
            assert unauthorized["present"] is False
            credential = httpx.get(f"{base}/env/{CREDENTIAL_ENV}", timeout=5.0).json()
            assert credential["present"] is False
            # 经调用入口的探针回显同样只认白名单。
            response = a2a_send(
                handle.entry.a2a_rpc_url,
                "环境探针",
                "S1",
                metadata={"env_probe": [AUTHORIZED_ENV, UNAUTHORIZED_ENV, CREDENTIAL_ENV]},
            )
            env_present = response["result"]["metadata"]["env_present"]
            assert env_present == {
                AUTHORIZED_ENV: True,
                UNAUTHORIZED_ENV: False,
                CREDENTIAL_ENV: False,
            }
        finally:
            controller.stop(handle.handle_id)

    @staticmethod
    def test_credential_reaches_instance_only_via_whitelist(self, controller: RunController, workspace: Path) -> None:
        """凭据变量未注入白名单时，需要凭据的替身实例启动失败（读不到宿主凭据）。"""
        artifact = make_artifact(workspace, "a1")
        config = evaluation_config(env_whitelist={})
        with pytest.raises(RunnerError) as captured:
            controller.start(make_request(artifact, "R-nokey", config))
        error = captured.value
        assert error.phase == PHASE_STARTUP
        assert error.detail.code == "runner.startup_failed"
        # 错误消息给出可操作原因但不含凭据值与宿主绝对路径。
        assert SECRET_VALUE not in str(error)
        assert str(workspace) not in str(error)
        assert "credential" in error.detail.message
        assert controller.active_handles == ()

    @staticmethod
    def test_no_cleartext_credentials_in_public_surfaces(
        self, controller: RunController, workspace: Path, tmp_path: Path
    ) -> None:
        """Manifest/公共响应/Agent Session 应答/普通日志/停止报告均无凭据明文。"""
        artifact = make_artifact(workspace, "a1")
        handle = controller.start(make_request(artifact, "R-scan", evaluation_config()))
        response = a2a_send(handle.entry.a2a_rpc_url, "扫描探针", "S1")
        stop_result = controller.stop(handle.handle_id)

        from dataclasses import asdict

        public_surfaces = {
            "identity": handle.artifact.model_dump(mode="json"),
            "handle": handle.model_dump(mode="json"),
            "call_response": response,
            "stop_result": asdict(stop_result),
        }
        rendered = json.dumps(public_surfaces, ensure_ascii=False, default=str)
        assert SECRET_VALUE not in rendered
        assert UNAUTHORIZED_VALUE not in rendered
        # 句柄不泄露宿主绝对路径。
        assert str(workspace) not in rendered
        assert str(tmp_path) not in rendered

        # 派生 Manifest（服务化配置）：只有环境变量名占位，无凭据值。
        derived_path = tmp_path / "state" / "runner" / "R-scan" / "service.derived.yaml"
        derived_text = derived_path.read_text(encoding="utf-8")
        assert CREDENTIAL_ENV in derived_text
        assert SECRET_VALUE not in derived_text

        # 普通日志：进程日志全文扫描，无凭据明文。
        log_path = tmp_path / "state" / "runner" / "R-scan" / "logs" / "process.log"
        log_text = log_path.read_text(encoding="utf-8", errors="replace")
        assert SECRET_VALUE not in log_text
        assert UNAUTHORIZED_VALUE not in log_text
