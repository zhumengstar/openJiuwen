"""FEAT-004 / T003 全链路验收公共基建（TEST-003）。

链路形态（真实三进程）：

- Orchestrator：测试进程内真实装配（``assemble``），决策层注入
  ``ScriptedDecisionEngine``（确定性），运行控制为真实 ``RunControlBridge``
  子类（仅注入测试必需的 RunConfig：候选实例入口模块与 PYTHONPATH——生产
  形态由受信调用方提供运行配置，见 ``deployment.runner.RunConfig``）；
- Evaluation：**真实服务端独立子进程**（``python -m evaluation_agent
  --config <yaml>`` 既有进程入口），工作区指向会话工作区（与 Orchestrator
  读取报告引用同一工作区，对应生产形态 WebUI 后端供应的共享工作区）；
- 候选实例：运行控制真实拉起的最小候选（``chain_candidate`` 进程，
  确定性意图判定，无 LLM/网络/凭据）；
- Ingestion / Data Factory：FEAT-003 契约替身（fake A2A server，真实
  openjiuwen A2AServer），产出清单/测试集的工作区相对引用经真实写回链路
  进入 Session 结果槽位（Record 允许的外部前置等效夹具形态）。

Windows 端口/子进程抖动按 deployment 既有缓解模式：端口保留集互斥
（port+1 派生端点一并保留）、就绪等待、候选实例端口避开全部静态端口。
"""

from __future__ import annotations

import asyncio
import json
import os
import socket
import subprocess
import sys
import time
from pathlib import Path
from typing import Any

import httpx
import yaml
from finance_builder_base.runtime import spawn_process

from deployment.runner import RunConfig, hash_artifact_directory
from orchestrator.a2a.run_control import RunControlBridge

AGENT_ROOT = Path(__file__).resolve().parents[2]
REPO_ROOT = AGENT_ROOT.parents[3]
SRC_ROOTS: tuple[str, ...] = (
    str(AGENT_ROOT / "src"),
    str(AGENT_ROOT.parent / "base" / "src"),
    str(AGENT_ROOT / "src" / "intent-agent-developer"),
)
#: 候选实例子进程的导入路径：AGENT_ROOT 使 ``tests.evaluation_agent.chain_candidate``
#: 可导入（tests 为 package），其余为业务源码根。
CANDIDATE_PYTHONPATH: tuple[str, ...] = (str(AGENT_ROOT), *SRC_ROOTS)
EVIDENCE_DIR = REPO_ROOT / ".specify" / "evaluation-FEAT-004" / "evidence"

CANDIDATE_ENTRY_MODULE = "tests.evaluation_agent.chain_candidate"
CANDIDATE_CREDENTIAL_ENV = "EVALUATION_CHAIN_CANDIDATE_LLM_API_KEY"
CANDIDATE_SECRET = "__YOUR_API_KEY__"

ARTIFACT_LOCATOR = "agents/candidate"
ARTIFACT_REF = {"kind": "workspace-path", "locator": ARTIFACT_LOCATOR}
CATALOG_LOCATOR = "requirements/catalog.json"
TESTSET_LOCATOR = "testsets/ts-chain.json"
TESTSET_ID = "ts-chain"


def _bind_free(port: int) -> bool:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        try:
            sock.bind(("127.0.0.1", port))
        except OSError:
            return False
        return True


class PortReservations:
    """端口保留集互斥（含 port+1 派生端点），防 Windows 端口抖动。"""

    def __init__(self) -> None:
        self._reserved: set[int] = set()

    def take(self, *, with_next: bool = False) -> int:
        for _ in range(50):
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
                sock.bind(("127.0.0.1", 0))
                port = int(sock.getsockname()[1])
            candidates = {port, port + 1} if with_next else {port}
            if port + 1 > 65535 or self._reserved & candidates:
                continue
            if with_next and not _bind_free(port + 1):
                continue
            self._reserved.update(candidates)
            return port
        raise RuntimeError("no free port available")

    @property
    def all(self) -> tuple[int, ...]:
        return tuple(sorted(self._reserved))


def write_chain_workspace(workspace: Path, samples: list[dict[str, Any]]) -> None:
    """预置会话工作区：测试集、标准 Intent 清单、候选产物（目录 + Manifest）。

    候选产物按 Runtime FEAT-003 既有测试形态预置（目录 + Manifest 内容
    hash），与运行控制的产物身份固定约定一致。
    """
    workspace.mkdir(parents=True, exist_ok=True)
    testset = workspace / TESTSET_LOCATOR
    testset.parent.mkdir(parents=True, exist_ok=True)
    testset.write_text(
        json.dumps(
            {"testset_id": TESTSET_ID, "version": "v1", "samples": samples},
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    catalog = workspace / CATALOG_LOCATOR
    catalog.parent.mkdir(parents=True, exist_ok=True)
    catalog.write_text(
        json.dumps(
            {
                "version": "c1",
                "intents": [
                    {"name": "账单查询", "description": "查询账单"},
                    {"name": "转账", "description": "转账汇款"},
                    {"name": "余额查询", "description": "查询余额"},
                ],
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    artifact = workspace / ARTIFACT_LOCATOR
    for relative, text in {
        "config/intent-agent.yaml": "schema_version: '1.0'\nname: candidate\n",
        "data/standard-intents.jsonl": '{"intent": "账单查询"}\n',
    }.items():
        path = artifact / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
    manifest = {
        "artifact_id": "candidate",
        "content_sha256": hash_artifact_directory(artifact),
    }
    (artifact / "artifact-manifest.yaml").write_text(yaml.safe_dump(manifest, allow_unicode=True), encoding="utf-8")


class EvaluationSubprocess:
    """真实 Evaluation 服务端子进程（既有 ``python -m evaluation_agent`` 入口）。"""

    def __init__(
        self,
        *,
        workspace: Path,
        state_root: Path,
        port: int,
        credential_env: str,
        credential_value: str,
        log_path: Path,
    ) -> None:
        self.port = port
        self.a2a_url = f"http://127.0.0.1:{port + 1}/a2a/jsonrpc/"
        self.card_url = f"http://127.0.0.1:{port + 1}/.well-known/agent-card.json"
        self.log_path = log_path
        config_dict = {
            "agent": {
                "id": "evaluation-agent",
                "name": "evaluation-agent",
                "version": "0.1.1",
            },
            "listen": {"host": "127.0.0.1", "port": port},
            "a2a": {"interface_url": self.a2a_url},
            "persistence": {
                "state_root": str(state_root),
                "checkpointer_type": "persistence",
                "db_type": "sqlite",
            },
            # 与 Orchestrator 共享同一会话工作区（生产形态由 WebUI 后端供应）。
            "workspace_root": str(workspace),
            "credentials": {"llm_api_key": {"env": credential_env, "required": True}},
        }
        config_path = state_root / "deployment.derived.yaml"
        state_root.mkdir(parents=True, exist_ok=True)
        config_path.write_text(yaml.safe_dump(config_dict, allow_unicode=True), encoding="utf-8")
        child_env = dict(os.environ)
        child_env["PYTHONPATH"] = os.pathsep.join(SRC_ROOTS)
        child_env["PYTHONUTF8"] = "1"
        child_env["PYTHONDONTWRITEBYTECODE"] = "1"
        child_env[credential_env] = credential_value
        with log_path.open("wb") as log_file:
            self.process = spawn_process(
                [sys.executable, "-m", "evaluation_agent", "--config", str(config_path)],
                env=child_env,
                stdout=log_file,
                stderr=subprocess.STDOUT,
            )

    def wait_ready(self, timeout: float = 60.0) -> None:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if self.process.poll() is not None:
                raise AssertionError("evaluation subprocess exited early: " + self.log_tail())
            try:
                httpx.get(self.card_url, timeout=1.0)
                return
            except httpx.HTTPError:
                time.sleep(0.3)
        raise AssertionError("evaluation subprocess not ready")

    def log_tail(self, limit: int = 1500) -> str:
        if not self.log_path.is_file():
            return ""
        return self.log_path.read_text(encoding="utf-8", errors="replace")[-limit:]

    def stop(self) -> None:
        self.process.terminate()
        try:
            self.process.wait(timeout=15)
        except subprocess.TimeoutExpired:
            self.process.kill()


class ChainRunControlBridge(RunControlBridge):
    """真实运行控制桥：仅注入测试必需的 RunConfig（候选入口模块与 PYTHONPATH）。

    生产形态下运行配置由受信调用方提供（``RunConfig.pythonpath`` 的契约语义
    即"受信调用方声明的进程导入路径"）；测试环境包未经 pip 安装，经此注入，
    与 tests/orchestrator/test_a2a_run_control.py 同一形态。授权/身份固定/
    健康检查/停止清理全部为真实 RunController 路径。
    """

    def __init__(self, *, state_root: Path, static_ports: tuple[int, ...]) -> None:
        super().__init__(state_root=state_root, environ=dict(os.environ))
        self._static_ports = static_ports

    async def launch_for_evaluation(
        self, *, workspace_root, session_id, evaluation_run_id, artifact_path, run_config=None
    ):
        del run_config
        return await super().launch_for_evaluation(
            workspace_root=workspace_root,
            session_id=session_id,
            evaluation_run_id=evaluation_run_id,
            artifact_path=artifact_path,
            run_config=RunConfig(
                entry_module=CANDIDATE_ENTRY_MODULE,
                pythonpath=CANDIDATE_PYTHONPATH,
                credential_specs={"llm_api_key": CANDIDATE_CREDENTIAL_ENV},
                env_whitelist={CANDIDATE_CREDENTIAL_ENV: CANDIDATE_SECRET},
                health_timeout_seconds=90.0,
                static_ports=self._static_ports,
            ),
        )

    def run_records(self) -> list[dict[str, Any]]:
        """全部 Run 的公共安全登记快照（核验实例停止与端口释放）。"""
        records: list[dict[str, Any]] = []
        for controller in self._controllers.values():
            records.extend(dict(record) for record in controller.records)
        return records


async def run_chain_query(
    instance: Any,
    session_id: str,
    text: str,
    *,
    workspace: Path,
    cancel_event: asyncio.Event,
    cancel_when: Any = None,
) -> list[dict[str, Any]]:
    """驱动 Orchestrator 一轮 /query 编排（真实决策循环 + 真实下游调用）。

    ``cancel_when(chunk)`` 返回真时置位取消信号（取消路径用例）；
    取消后中断消费（模拟断连），由后台 worker 独立完成级联与写回。
    """
    chunks: list[dict[str, Any]] = []
    async for chunk, _last in instance.handle_query(
        [{"role": "user", "content": text}],
        session_id,
        cancel_event,
        workspace_root=str(workspace),
    ):
        chunks.append(chunk)
        has_cancellation_predicate = cancel_when is not None
        cancellation_not_requested = not cancel_event.is_set()
        should_cancel = has_cancellation_predicate and cancel_when(chunk)
        if all((has_cancellation_predicate, cancellation_not_requested, should_cancel)):
            cancel_event.set()
    return chunks


# ------------------------------------------------------------ 验收证据与扫描


def write_evidence(name: str, payload: dict[str, Any]) -> Path:
    """验收证据写 ``.specify/evaluation-FEAT-004/evidence/``（本地，不入库）。"""
    EVIDENCE_DIR.mkdir(parents=True, exist_ok=True)
    path = EVIDENCE_DIR / name
    path.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return path


def collect_texts(value: Any) -> list[str]:
    """递归收集结构中的全部字符串（公共安全扫描在原始文本上做）。"""
    if isinstance(value, str):
        return [value]
    if isinstance(value, dict):
        collected: list[str] = []
        for item in value.values():
            collected.extend(collect_texts(item))
        return collected
    if isinstance(value, (list, tuple)):
        collected = []
        for item in value:
            collected.extend(collect_texts(item))
        return collected
    return []


def assert_public_safe(raw_text: str, *, forbidden: list[str], label: str) -> None:
    """公共安全扫描：凭据值/完整 Prompt/服务端绝对路径一律不得出现。"""
    for needle in forbidden:
        if needle in raw_text:
            raise AssertionError(f"{label}: 出现违禁内容片段 {needle[:24]!r}…")
