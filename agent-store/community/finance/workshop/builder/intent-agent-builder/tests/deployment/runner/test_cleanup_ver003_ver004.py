"""TEST-003 · VER-003/004：一 Run 一实例、五类场景停止与最小清理、幂等、不误杀。

- VER-003：同 Run 连续调用命中同一实例；新 Run 获得不同实例与运行句柄；
  停止一个 Run 后其它 Run 与常驻 Agent 替身保持健康，被停止 Run 的会话/
  运行状态不出现在新 Run 中；
- VER-004：正常完成、用户取消、启动异常、健康检查超时、活动调用异常五类
  场景下实例被停止并完成同一进程范围内的最小清理；未创建实例的场景不误杀
  其它进程；重复停止幂等；未知句柄报错且绝不按 PID 猜测终止进程。
"""

from __future__ import annotations

import socket
import sys
from pathlib import Path

import httpx
import pytest
from finance_builder_base.runtime import spawn_process

from deployment.runner import (
    PHASE_CLEANUP,
    PHASE_HEALTH,
    PHASE_STARTUP,
    RunController,
    RunnerError,
    StopReason,
)
from deployment.runner.cleanup import RunRuntimeRecord, stop_run
from tests.deployment.runner.conftest import (
    a2a_send,
    evaluation_config,
    extract_instance_token,
    fixture_config,
    make_artifact,
    make_request,
    port_accepts_connection,
    standing_agent_healthy,
)


def _run_ports(handle) -> tuple[int, int]:
    app_port = int(handle.entry.app_base_url.rsplit(":", 1)[1])
    return app_port, app_port + 1


class TestVer003OneRunOneInstance:
    @staticmethod
    def test_same_run_same_instance_new_run_new_instance(
        self, controller: RunController, workspace: Path, tmp_path: Path, standing_agent
    ) -> None:
        artifact = make_artifact(workspace, "a1")
        # R1：同 Run 内连续两个"测试集"调用必须命中同一实例。
        handle_r1 = controller.start(make_request(artifact, "R1", evaluation_config(), session_id="S1"))
        token_t1 = extract_instance_token(a2a_send(handle_r1.entry.a2a_rpc_url, "测试集 T1", "S1"))
        token_t2 = extract_instance_token(a2a_send(handle_r1.entry.a2a_rpc_url, "测试集 T2", "S1"))
        assert token_t1 is not None and token_t1 == token_t2

        # R2：同一候选产物的新 Run 必须获得不同实例与运行句柄。
        handle_r2 = controller.start(make_request(artifact, "R2", evaluation_config(), session_id="S1"))
        assert handle_r2.handle_id != handle_r1.handle_id
        assert handle_r2.pid != handle_r1.pid
        assert handle_r2.entry.app_base_url != handle_r1.entry.app_base_url
        token_r2 = extract_instance_token(a2a_send(handle_r2.entry.a2a_rpc_url, "测试集 T1", "S1"))
        assert token_r2 is not None and token_r2 != token_t1
        # 两个实例的持久化状态根相互独立。
        state_r1 = tmp_path / "state" / "runner" / "R1" / "state"
        state_r2 = tmp_path / "state" / "runner" / "R2" / "state"
        states_are_distinct = state_r1 != state_r2
        first_state_exists = state_r1.is_dir()
        second_state_exists = state_r2.is_dir()
        assert all((states_are_distinct, first_state_exists, second_state_exists))

        # 停止 R1：R2 与常驻 Agent 替身保持健康；R1 端口释放。
        app_port, a2a_port = _run_ports(handle_r1)
        result = controller.stop(handle_r1.handle_id, reason=StopReason.COMPLETED)
        assert result.stopped is True and result.already_stopped is False
        assert not port_accepts_connection(a2a_port)
        token_r2_after = extract_instance_token(a2a_send(handle_r2.entry.a2a_rpc_url, "R1 停止后的 R2 调用", "S1"))
        assert token_r2_after == token_r2
        assert standing_agent_healthy(standing_agent)
        # R1 的会话/运行状态不出现在 R2：R2 仍是原实例，独立状态根。
        assert extract_instance_token(a2a_send(handle_r2.entry.a2a_rpc_url, "复用 R1 会话标识", "S1")) == token_r2
        controller.stop(handle_r2.handle_id, reason=StopReason.COMPLETED)


class TestVer004StopAndMinimalCleanup:
    @staticmethod
    def test_normal_completion_stops_and_cleans(
        self, controller: RunController, workspace: Path, standing_agent
    ) -> None:
        artifact = make_artifact(workspace, "a1")
        handle = controller.start(make_request(artifact, "R-done", fixture_config()))
        app_port, a2a_port = _run_ports(handle)
        result = controller.stop(handle.handle_id, reason=StopReason.COMPLETED)
        assert result.stopped is True
        assert result.reason == "completed"
        assert result.pid == handle.pid
        assert result.ports_released is True
        # 端口释放经 bind 探测确认后才宣告停止完成（major 修复的回归断言）。
        assert any("confirmed ports released" in action for action in result.actions)
        assert result.actions, "最小清理必须记录动作"
        assert controller.active_handles == ()
        assert controller.allocated_ports == ()
        assert not port_accepts_connection(app_port)
        assert not port_accepts_connection(a2a_port)
        assert standing_agent_healthy(standing_agent)

    @staticmethod
    def test_user_cancel_stops_and_cleans(self, controller: RunController, workspace: Path, standing_agent) -> None:
        artifact = make_artifact(workspace, "a1")
        handle = controller.start(make_request(artifact, "R-cancel", fixture_config()))
        result = controller.stop(handle.handle_id, reason=StopReason.CANCELLED)
        assert result.stopped is True and result.reason == "cancelled"
        assert controller.active_handles == ()
        assert standing_agent_healthy(standing_agent)

    @staticmethod
    def test_startup_failure_cleans_without_handover(
        self, controller: RunController, workspace: Path, standing_agent
    ) -> None:
        artifact = make_artifact(workspace, "a1")
        config = fixture_config(behavior={"exit_code": 3})
        with pytest.raises(RunnerError) as captured:
            controller.start(make_request(artifact, "R-spawnfail", config))
        error = captured.value
        assert error.phase == PHASE_STARTUP
        assert error.detail.code == "runner.startup_failed"
        # 启动失败即清理：无活跃句柄、登记进程已终止，且不转交任何入口。
        assert controller.active_handles == ()
        assert controller.allocated_ports == ()
        assert len(controller.records) == 1
        record = controller.records[0]
        assert record["stopped"] is True and record["process_alive"] is False
        assert standing_agent_healthy(standing_agent)

    @staticmethod
    def test_health_timeout_cleans_without_handover(
        self, controller: RunController, workspace: Path, standing_agent
    ) -> None:
        artifact = make_artifact(workspace, "a1")
        config = fixture_config(behavior={"card_delay_seconds": 30.0}, health_timeout_seconds=3.0)
        with pytest.raises(RunnerError) as captured:
            controller.start(make_request(artifact, "R-timeout", config))
        error = captured.value
        assert error.phase == PHASE_HEALTH
        assert error.detail.code == "runner.health_timeout"
        assert controller.active_handles == ()
        assert controller.allocated_ports == ()
        record = controller.records[0]
        assert record["stopped"] is True and record["process_alive"] is False
        assert standing_agent_healthy(standing_agent)

    @staticmethod
    def test_call_error_stops_and_cleans(self, controller: RunController, workspace: Path, standing_agent) -> None:
        artifact = make_artifact(workspace, "a1")
        handle = controller.start(make_request(artifact, "R-callerr", fixture_config()))
        # 活动调用异常：协议层拒绝的调用（缺 message 参数 → -32602）。
        envelope = {
            "jsonrpc": "2.0",
            "id": "broken-call",
            "method": "message/send",
            "params": {},
        }
        response = httpx.post(handle.entry.a2a_rpc_url, json=envelope, timeout=5.0)
        assert response.json()["error"]["code"] == -32602
        result = controller.stop(handle.handle_id, reason=StopReason.CALL_ERROR)
        assert result.stopped is True and result.reason == "call_error"
        assert controller.active_handles == ()
        assert standing_agent_healthy(standing_agent)

    @staticmethod
    def test_repeated_stop_is_idempotent(self, controller: RunController, workspace: Path, standing_agent) -> None:
        artifact = make_artifact(workspace, "a1")
        handle = controller.start(make_request(artifact, "R-idem", fixture_config()))
        first = controller.stop(handle.handle_id, reason=StopReason.COMPLETED)
        second = controller.stop(handle.handle_id, reason=StopReason.COMPLETED)
        assert first.stopped is True and first.already_stopped is False
        assert second.stopped is True and second.already_stopped is True
        assert second.pid == first.pid and second.actions == first.actions
        assert standing_agent_healthy(standing_agent)

    @staticmethod
    def test_no_instance_scenario_never_kills_others(
        self, controller: RunController, workspace: Path, standing_agent
    ) -> None:
        # 授权阶段失败：未创建实例，不得有任何终止动作波及其它进程。
        with pytest.raises(RunnerError):
            controller.start(make_request("requirements/spec", "R-denied", fixture_config()))
        assert controller.records == ()
        assert standing_agent_healthy(standing_agent)
        # 未知句柄：报错而非按 PID 猜测终止。
        with pytest.raises(RunnerError) as captured:
            controller.stop("handle-that-never-existed")
        assert captured.value.phase == PHASE_CLEANUP
        assert captured.value.detail.code == "runner.unknown_handle"
        assert standing_agent_healthy(standing_agent)

    @staticmethod
    def test_stop_confirms_port_release_before_reporting_stopped(
        self, controller: RunController, workspace: Path
    ) -> None:
        """回归（评审 major）：stop 返回 stopped=True 时端口必须已实际关闭。"""
        artifact = make_artifact(workspace, "a1")
        handle = controller.start(make_request(artifact, "R-portrel", fixture_config()))
        app_port, a2a_port = _run_ports(handle)
        result = controller.stop(handle.handle_id, reason=StopReason.COMPLETED)
        assert result.stopped is True and result.ports_released is True
        # bind 探测复核：两个监听端口都已可重新绑定（真实释放）。
        for port in (app_port, a2a_port):
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
                probe.bind(("127.0.0.1", port))

    @staticmethod
    def test_unreleased_ports_report_not_stopped_and_leave_owner_untouched() -> None:
        """端口在进程退出后仍被占用（不属于本 Run）：如实返回未停止且不触碰。"""
        blocker = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        blocker.bind(("127.0.0.1", 0))
        blocker.listen(1)
        held_port = int(blocker.getsockname()[1])
        record = RunRuntimeRecord(handle_id="h-held", evaluation_run_id="R-held", ports=(held_port,))
        try:
            result = stop_run(record, StopReason.COMPLETED, port_release_timeout=0.5)
            assert result.stopped is False and result.ports_released is False
            assert any("still occupied" in action for action in result.actions)
            # 未缓存失败结果，占用者未被触碰（仍可连接）。
            assert port_accepts_connection(held_port)
        finally:
            blocker.close()
        # 占用者自行释放后重试成功（失败结果未被缓存为幂等终态）。
        retry = stop_run(record, StopReason.COMPLETED, port_release_timeout=2.0)
        assert retry.stopped is True and retry.ports_released is True
        assert retry.already_stopped is False

    @staticmethod
    def test_pid_reuse_is_not_targeted(
        self, controller: RunController, workspace: Path, standing_agent, tmp_path: Path
    ) -> None:
        """实例退出后 PID 被无关进程复用时，重复停止不得波及该进程。"""
        artifact = make_artifact(workspace, "a1")
        handle = controller.start(make_request(artifact, "R-reuse", fixture_config()))
        controller.stop(handle.handle_id, reason=StopReason.COMPLETED)
        # 无关进程恰好存活（模拟 PID 复用场景下的邻居）。
        bystander = spawn_process([sys.executable, "-c", "import time; time.sleep(30)"])
        try:
            again = controller.stop(handle.handle_id, reason=StopReason.COMPLETED)
            assert again.already_stopped is True
            assert bystander.poll() is None, "重复停止波及了不属于本 Run 的进程"
        finally:
            bystander.terminate()
            bystander.wait(timeout=8.0)
        assert standing_agent_healthy(standing_agent)
