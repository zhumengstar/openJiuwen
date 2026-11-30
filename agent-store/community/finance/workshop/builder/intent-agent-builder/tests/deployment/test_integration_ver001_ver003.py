"""TEST-003/004 · VER-001/003：五个 Agent 进程装配验证 + 最小契约探测。

- VER-001：合法 YAML 装配后五个 Agent 以独立进程真实启动并就绪，
  静态地址与配置一致；Orchestrator 槽位自 Orchestrator FEAT-001 起
  由 SlotNotImplemented 转为可装配并就绪（VER-007）。
- VER-003：对每个就绪槽位按形态执行最小契约探测（AgentApp /health、
  /reset_conversation、/query SSE；A2A AgentCard 与 JSON-RPC 调用入口），
  证明复用 openJiuwen 既有能力；健康聚合逐项独立如实呈现。
"""

from __future__ import annotations

import socket
from pathlib import Path
from typing import Any

import pytest
import yaml

from deployment.assembly import (
    STATUS_PLANNED,
    STATUS_READY,
    AssemblyReport,
    plan_deployment,
    start_slots,
)
from deployment.config import DeploymentConfig, load_deployment_config
from deployment.errors import FailureReason
from deployment.probe import collect_health, run_contract_probes
from deployment.slots import ENDPOINT_A2A, ENDPOINT_AGENT_APP
from tests.deployment.conftest import (
    SECRET_VALUE,
    child_environ,
    free_port,
    make_deployment_dict,
)

READY_SLOTS = ("intent-ingestion", "data-factory", "intent-agent-developer", "evaluation")


@pytest.fixture(scope="module")
def running_deployment(tmp_path_factory: pytest.TempPathFactory):
    """真实启动五个 Agent 进程（Orchestrator 自 FEAT-001 起可装配并就绪）。"""
    tmp = tmp_path_factory.mktemp("deployment")
    config_path = tmp / "deployment.yaml"
    config_path.write_text(
        yaml.safe_dump(
            make_deployment_dict(tmp / "state", tmp / "workspace"),
            allow_unicode=True,
        ),
        encoding="utf-8",
    )
    config = load_deployment_config(config_path)
    environ = child_environ()
    report = plan_deployment(config, environ=environ)
    assert report.slots["orchestrator"].status == STATUS_PLANNED
    for name in READY_SLOTS:
        assert report.slots[name].status == STATUS_PLANNED, f"{name} not planned: {report.slots[name].error}"

    report = start_slots(
        report,
        config,
        config_path=config_path,
        environ=environ,
        timeout_per_slot=90.0,
    )
    started_slots = (*READY_SLOTS, "orchestrator")
    failures = {name: report.slots[name].error for name in started_slots if report.slots[name].status != STATUS_READY}
    if failures:
        tails = {}
        for name in failures:
            log_path = tmp / "state" / name / "logs" / "process.log"
            if log_path.is_file():
                tails[name] = log_path.read_text(encoding="utf-8", errors="replace")[-2000:]
        for name in started_slots:
            runtime = report.slots[name].runtime
            if runtime is not None:
                runtime.stop()
        raise AssertionError(f"slots failed to start: {failures}; logs: {tails}")

    yield report, config
    for name in started_slots:
        runtime = report.slots[name].runtime
        if runtime is not None:
            runtime.stop()


class TestVer001IndependentProcesses:
    @staticmethod
    def test_four_agents_ready_as_distinct_processes(
        self, running_deployment: tuple[AssemblyReport, DeploymentConfig]
    ) -> None:
        report, _ = running_deployment
        pids = set()
        for name in READY_SLOTS:
            slot = report.slots[name]
            assert slot.status == STATUS_READY, name
            assert slot.runtime is not None
            assert slot.runtime.process.poll() is None, f"{name} process exited"
            pids.add(slot.runtime.pid)
        assert len(pids) == len(READY_SLOTS), "每个 Agent 必须是独立进程"

    @staticmethod
    def test_static_addresses_match_config(self, running_deployment: tuple[AssemblyReport, DeploymentConfig]) -> None:
        report, config = running_deployment
        for name in READY_SLOTS:
            slot_cfg = config.agents[name]
            launch = report.slots[name].launch
            assert launch is not None
            app_endpoints = [ep for ep in launch.endpoints if ep.kind == ENDPOINT_AGENT_APP]
            if app_endpoints:
                expected_app_port = slot_cfg.port + 1 if name == "data-factory" else slot_cfg.port
                assert (app_endpoints[0].host, app_endpoints[0].port) == (
                    slot_cfg.host,
                    expected_app_port,
                )
            a2a_endpoints = [ep for ep in launch.endpoints if ep.kind == ENDPOINT_A2A]
            for ep in a2a_endpoints:
                assert ep.host == slot_cfg.host
            # 配置的静态地址确实在监听（就绪地址即配置地址）。
            with socket.create_connection((slot_cfg.host, slot_cfg.port), timeout=2.0):
                pass

    @staticmethod
    def test_orchestrator_assembled_and_ready(
        self, running_deployment: tuple[AssemblyReport, DeploymentConfig]
    ) -> None:
        report, _ = running_deployment
        orchestrator = report.slots["orchestrator"]
        assert orchestrator.status == STATUS_READY
        assert orchestrator.error is None
        assert orchestrator.runtime is not None
        assert orchestrator.runtime.process.poll() is None, "orchestrator 进程已退出"
        # 五个槽位全部就绪 → 整体就绪如实为真。
        assert report.overall_ready is True
        assert report.to_dict()["overall_ready"] is True


class TestVer003MinimalContractProbes:
    @staticmethod
    def test_per_slot_contract_probes_pass(self, running_deployment: tuple[AssemblyReport, DeploymentConfig]) -> None:
        report, _ = running_deployment
        for name in (*READY_SLOTS, "orchestrator"):
            launch = report.slots[name].launch
            assert launch is not None
            results = run_contract_probes(launch)
            assert results, name
            for result in results:
                assert result.ok, f"{name}/{result.probe}: {result.error}"

    @staticmethod
    def test_evaluation_agent_app_endpoints_are_openjiuwen_native(
        self, running_deployment: tuple[AssemblyReport, DeploymentConfig]
    ) -> None:
        report, _ = running_deployment
        launch = report.slots["evaluation"].launch
        assert launch is not None
        by_probe = {r.probe: r for r in run_contract_probes(launch)}
        # AgentApp /health：Evaluation 聚合就绪语义（进程 + 持久化）。
        health = by_probe["agent_app_health"]
        assert health.detail["status"] == "healthy"
        assert health.detail["checks"] == {"process": "ok", "persistence": "ok"}
        # A2A AgentCard：a2a-sdk 既有路由返回卡片。
        card = by_probe["a2a_agent_card"]
        assert card.detail["agent_name"] == "evaluation-agent"
        # JSON-RPC 调用入口：协议级 -32601 证明是 a2a-sdk 路由而非自研信封。
        rpc = by_probe["a2a_jsonrpc"]
        assert rpc.detail["jsonrpc_error_code"] == -32601

    @staticmethod
    def test_health_aggregation_is_honest_per_slot(
        self, running_deployment: tuple[AssemblyReport, DeploymentConfig]
    ) -> None:
        report, _ = running_deployment
        health = collect_health(report)
        for name in (*READY_SLOTS, "orchestrator"):
            assert health["slots"][name]["status"] == STATUS_READY, name
        # 五个槽位全部就绪 → 聚合整体如实就绪。
        assert health["overall_ready"] is True
        # 聚合内容不含凭据值。
        assert SECRET_VALUE not in yaml.safe_dump(health)


class TestStartupFailureIsolation:
    @staticmethod
    def test_occupied_port_flags_port_conflict_without_touching_others(
        self, tmp_path: Path, deployment_dict: dict[str, Any], deployment_yaml: Path
    ) -> None:
        occupied = free_port()
        deployment_dict["agents"]["evaluation"]["port"] = occupied
        config_path = tmp_path / "occupied.yaml"
        config_path.write_text(yaml.safe_dump(deployment_dict, allow_unicode=True), encoding="utf-8")
        config = load_deployment_config(config_path)
        environ = child_environ()
        report = plan_deployment(config, environ=environ)
        assert report.slots["evaluation"].status == STATUS_PLANNED

        blocker = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        blocker.bind(("127.0.0.1", occupied))
        blocker.listen(1)
        try:
            report = start_slots(
                report,
                config,
                config_path=config_path,
                environ=environ,
                timeout_per_slot=10.0,
                slots=["evaluation"],
            )
        finally:
            blocker.close()
        failure = report.slots["evaluation"]
        assert failure.status == "failed"
        assert failure.error is not None
        assert failure.error.reason is FailureReason.PORT_CONFLICT
        assert f"127.0.0.1:{occupied}" in str(failure.error)
        # 其余槽位未被启动、状态如实保持 planned。
        assert report.slots["data-factory"].status == STATUS_PLANNED
