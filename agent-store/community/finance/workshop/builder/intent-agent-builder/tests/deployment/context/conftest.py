"""FEAT-002 契约测试公共夹具。

- 单元级：双工作区（W1/W2）与语义目录夹具；
- 集成级：经 FEAT-001 装配机制（plan_deployment/start_slots）真实启动两个
  独立 Evaluation Agent 子进程（同一 Builder Session 下的两个独立 Agent
  Session，共享同一工作区 W1），凭据经环境变量注入，绝不进入 YAML。
"""

from __future__ import annotations

from pathlib import Path
from typing import Any

import pytest
import yaml

from deployment.assembly import STATUS_PLANNED, STATUS_READY, plan_deployment, start_slots
from deployment.config import load_deployment_config
from deployment.context.adapter import receive_builder_context
from deployment.slots import ENDPOINT_A2A, ENDPOINT_AGENT_APP
from tests.deployment.conftest import child_environ, make_deployment_dict

AGENT_A = "agent-a"
AGENT_B = "agent-b"
SLOT = "evaluation"
_START_RETRY_ATTEMPTS = 3


class RunningAgent:
    """一个真实运行的 Agent 子进程句柄（进程级集成验证）。"""

    def __init__(self, name: str, slot_report: Any, config_dir: Path) -> None:
        self.name = name
        self.report = slot_report
        self.config_dir = config_dir
        launch = slot_report.launch
        for endpoint in launch.endpoints:
            if endpoint.kind == ENDPOINT_AGENT_APP:
                self.app_base_url = endpoint.base_url
            elif endpoint.kind == ENDPOINT_A2A:
                self.a2a_rpc_url = f"{endpoint.base_url}/a2a/jsonrpc/"

    @property
    def derived_config_path(self) -> Path:
        return self.config_dir / "state" / SLOT / "deployment.derived.yaml"

    @property
    def process_log_path(self) -> Path:
        return self.config_dir / "state" / SLOT / "logs" / "process.log"

    def stop(self) -> None:
        if self.report.runtime is not None:
            self.report.runtime.stop()


@pytest.fixture(scope="module")
def running_two_agents(tmp_path_factory: pytest.TempPathFactory):
    """真实启动两个独立 Evaluation Agent 子进程，共享工作区 W1。

    两个 Agent 各有独立持久化状态目录（相互隔离的 Checkpointer/Session
    State 存储）；W1 由"WebUI 后端"（夹具）预先创建。
    """
    tmp = tmp_path_factory.mktemp("feat002-context")
    environ = child_environ()
    agents: dict[str, RunningAgent] = {}
    for name in (AGENT_A, AGENT_B):
        for attempt in range(_START_RETRY_ATTEMPTS):
            config_dir = tmp / name / f"attempt-{attempt + 1}"
            config_dir.mkdir(parents=True)
            config_path = config_dir / "deployment.yaml"
            config_path.write_text(
                yaml.safe_dump(
                    make_deployment_dict(config_dir / "state", tmp / "workspace"),
                    allow_unicode=True,
                ),
                encoding="utf-8",
            )
            config = load_deployment_config(config_path)
            report = plan_deployment(config, environ=environ)
            planned_slot = report.slots[SLOT]
            if planned_slot.status != STATUS_PLANNED:
                raise AssertionError(planned_slot.error)
            report = start_slots(
                report,
                config,
                config_path=config_path,
                environ=environ,
                timeout_per_slot=90.0,
                slots=[SLOT],
            )
            slot = report.slots[SLOT]
            if slot.status == STATUS_READY:
                agents[name] = RunningAgent(name, slot, config_dir)
                break
            has_start_error = slot.error is not None
            is_port_conflict = has_start_error and slot.error.reason.value == "port_conflict"
            is_last_attempt = attempt + 1 == _START_RETRY_ATTEMPTS
            should_stop_retrying = not is_port_conflict or is_last_attempt
            if should_stop_retrying:
                log_path = config_dir / "state" / SLOT / "logs" / "process.log"
                tail = (
                    log_path.read_text(encoding="utf-8", errors="replace")[-2000:] if log_path.is_file() else "<no log>"
                )
                raise AssertionError(f"{name} failed to start: {slot.error}; log: {tail}")

    workspace_w1 = tmp / "workspace" / SLOT
    workspace_w1.mkdir(parents=True, exist_ok=True)  # WebUI 后端预先创建工作区
    yield agents, workspace_w1
    for agent in agents.values():
        agent.stop()


@pytest.fixture()
def workspace_root(tmp_path: Path) -> Path:
    """单个已由 WebUI 后端预创建的工作区根。"""
    root = tmp_path / "workspace"
    root.mkdir()
    return root


@pytest.fixture()
def trusted_context(workspace_root: Path):
    """受信输入工厂：以 WebUI 后端来源构造可信 Builder Context。"""

    def _make(session_id: str):
        return receive_builder_context(
            session_id=session_id,
            workspace_root=str(workspace_root),
            source="webui-backend",
        )

    return _make


@pytest.fixture()
def dual_workspaces(tmp_path: Path) -> tuple[Path, Path]:
    """双 Builder Session 工作区 W1/W2（由 WebUI 后端预先创建）。"""
    w1 = tmp_path / "w1"
    w2 = tmp_path / "w2"
    w1.mkdir()
    w2.mkdir()
    return w1, w2
