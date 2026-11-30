"""VER-003 / VER-005（后段）：运行控制拉起转交契约（进程内宿主 RunController）。

桥接层 ``RunControlBridge`` 进程内宿主真实 Runtime ``RunController``；实例为
真实子进程（stdlib fixture_service 与 evaluation_agent 服务化模板替身）。
"""

from __future__ import annotations

import os
import socket
from pathlib import Path
from typing import Any
from urllib.parse import urlparse

import httpx
import pytest
import yaml
from finance_builder_base.evaluation.models import EvaluationCase, ExpectedKind

from deployment.runner import RunConfig, hash_artifact_directory
from evaluation_agent.invoker import A2ASampleInvoker
from orchestrator.a2a import (
    DownstreamState,
    IncompleteResultError,
    RunControlBridge,
    RunControlLaunchError,
    SpecialistA2AClient,
)
from orchestrator.config import DownstreamAgentsSection
from orchestrator.session.state import AGENT_ID_EVALUATION

AGENT_ROOT = Path(__file__).resolve().parents[2]
SRC_ROOTS = (
    AGENT_ROOT / "src",
    AGENT_ROOT.parent / "base" / "src",
    AGENT_ROOT / "src" / "intent-agent-developer",
)
FIXTURE_MODULE = "tests.deployment.runner.fixture_service"


def make_artifact(workspace_root: Path, name: str = "a1", *, manifest: bool = True) -> str:
    """在 ``agents/`` 下准备候选产物目录；返回工作区相对路径。"""
    artifact = workspace_root / "agents" / name
    for relative, text in {
        "config/intent-agent.yaml": "schema_version: '1.0'\nname: candidate\n",
        "data/standard-intents.jsonl": '{"intent": "demo"}\n',
    }.items():
        path = artifact / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
    if manifest:
        record = {
            "artifact_id": name,
            "content_sha256": hash_artifact_directory(artifact),
        }
        (artifact / "artifact-manifest.yaml").write_text(yaml.safe_dump(record, allow_unicode=True), encoding="utf-8")
    return f"agents/{name}"


def make_generated_service_artifact(workspace_root: Path, name: str = "generated") -> str:
    """Create the minimum production-shaped generated package for a real A2A launch."""
    locator = make_artifact(workspace_root, name, manifest=False)
    artifact = workspace_root / locator
    package = artifact / "src" / "intent_agent"
    package.mkdir(parents=True)
    (package / "__init__.py").write_text("", encoding="utf-8")
    (package / "runtime.py").write_text(
        """class FakeAgent:
    async def invoke(self, request):
        return {
            "status": "SUCCESS",
            "result": {
                "route": "GATE",
                "intents": [{"intent_name": "财富", "name": "财富"}],
                "confidence": 1.0,
                "reason": None,
            },
            "error": None,
        }

def create_agent():
    return FakeAgent()
""",
        encoding="utf-8",
    )
    (package / "openjiuwen_adapter.py").write_text(
        """class OpenJiuwenIntentAgentAdapter:
    def __init__(self, core):
        self._core = core

    async def invoke(self, payload):
        return await self._core.invoke(payload)
""",
        encoding="utf-8",
    )
    manifest = {
        "artifact_id": name,
        "content_sha256": hash_artifact_directory(artifact),
    }
    (artifact / "artifact-manifest.yaml").write_text(yaml.safe_dump(manifest, allow_unicode=True), encoding="utf-8")
    return locator


def fixture_config(behavior: dict[str, Any] | None = None, **overrides: Any) -> RunConfig:
    """stdlib 夹具进程运行配置（行为旋钮经白名单环境传入）。"""
    import json

    env: dict[str, str] = {}
    if behavior is not None:
        env["FIXTURE_BEHAVIOR"] = json.dumps(behavior)
    base: dict[str, Any] = {
        "entry_module": FIXTURE_MODULE,
        "pythonpath": (str(AGENT_ROOT),) + tuple(str(p) for p in SRC_ROOTS),
        "env_whitelist": env,
        "health_timeout_seconds": 15.0,
    }
    base.update(overrides)
    return RunConfig(**base)


def evaluation_config(**overrides: Any) -> RunConfig:
    """evaluation_agent 服务化模板替身的运行配置（真实探活与调用）。"""
    base: dict[str, Any] = {
        "entry_module": "evaluation_agent",
        "pythonpath": tuple(str(p) for p in SRC_ROOTS),
        "credential_specs": {"llm_api_key": "ORCHESTRATOR_TEST_LLM_API_KEY"},
        "env_whitelist": {"ORCHESTRATOR_TEST_LLM_API_KEY": "sk-run-control-test"},
        "health_timeout_seconds": 90.0,
    }
    base.update(overrides)
    return RunConfig(**base)


@pytest.fixture()
def workspace(tmp_path: Path) -> Path:
    root = tmp_path / "workspace"
    (root / "agents").mkdir(parents=True)
    (root / "requirements").mkdir()
    return root


@pytest.fixture()
def bridge(tmp_path: Path):
    """进程内宿主桥；收尾停止全部残留实例（防孤儿子进程占用 basetemp）。"""
    instance = RunControlBridge(state_root=tmp_path / "state", environ=dict(os.environ))
    yield instance
    for controller in instance.controllers.values():
        for handle in controller.active_handles:
            try:
                controller.stop(handle.handle_id)
            except Exception:  # noqa: BLE001 — 尽力清理
                pass


def _port_open(port: int) -> bool:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.settimeout(1.0)
        return sock.connect_ex(("127.0.0.1", port)) == 0


async def test_ver003_launch_then_handover_and_stop(bridge, workspace):
    """VER-003 主链路：健康入口取得后才转交；Run 结束停止并最小清理。"""
    artifact = make_artifact(workspace)
    outcome = await bridge.launch_for_evaluation(
        workspace_root=workspace,
        session_id="bs-rc-1",
        evaluation_run_id="run-rc-1",
        artifact_path=artifact,
        run_config=fixture_config(),
    )
    assert outcome.artifact_source == "developer", "Manifest 一致标注 developer"
    assert outcome.artifact_locator == artifact
    # 转交的稳定入口真实可用（AgentCard 探活）。
    response = httpx.get(outcome.agent_card_url, timeout=3.0)
    assert response.status_code == 200
    # Run 结束：停止实例并最小清理（端口释放）。
    stopped = await bridge.stop_run(outcome.handle_id)
    assert stopped is True
    port = urlparse(outcome.agent_card_url).port
    assert not _port_open(port), "停止后实例端口必须释放"
    # 重复停止幂等。
    assert await bridge.stop_run(outcome.handle_id) is True


async def test_default_launch_serves_generated_artifact_prediction(bridge, workspace):
    """Real default: selected Developer artifact becomes a healthy prediction A2A service."""
    artifact = make_generated_service_artifact(workspace)
    outcome = await bridge.launch_for_evaluation(
        workspace_root=workspace,
        session_id="bs-generated",
        evaluation_run_id="run-generated",
        artifact_path=artifact,
    )
    invoker = A2ASampleInvoker(
        endpoint_url=outcome.a2a_rpc_url,
        run_id="run-generated",
        request_timeout_seconds=10.0,
    )
    try:
        await invoker.probe()
        response = await invoker.invoke(
            EvaluationCase(
                case_id="case-1",
                input={"query": "请帮我处理财富业务"},
                expected=["财富"],
                expected_kind=ExpectedKind.CLOSED,
            ),
            context_id="run-generated::ts-1::case-1",
        )
        assert response.prediction.labels == ("财富",)
        assert response.prediction.no_match is False
        health_url = f"{outcome.app_base_url}/health"
        assert httpx.get(health_url, timeout=3.0).status_code == 200
    finally:
        await invoker.aclose()
        assert await bridge.stop_run(outcome.handle_id) is True


async def test_ver003_user_modified_artifact_still_launches(bridge, workspace):
    """VER-003：Manifest/hash 不一致标注"用户修改版"，照常拉起。"""
    artifact = make_artifact(workspace, "a2")
    host_path = workspace / "agents" / "a2"
    # 用户在 Manifest 记录后修改产物内容（hash 漂移）。
    (host_path / "data" / "extra.jsonl").write_text('{"intent": "user"}\n', encoding="utf-8")
    outcome = await bridge.launch_for_evaluation(
        workspace_root=workspace,
        session_id="bs-rc-2",
        evaluation_run_id="run-rc-2",
        artifact_path=artifact,
        run_config=fixture_config(),
    )
    assert outcome.artifact_source == "user-modified"
    await bridge.stop_run(outcome.handle_id)


async def test_ver003_failure_phases_are_distinct(bridge, workspace):
    """VER-003/005 后段：越界/启动失败/健康超时/Run 占用明确区分。"""
    artifact = make_artifact(workspace, "a3")
    # 1) 授权越界：agents/ 范围之外。
    with pytest.raises(RunControlLaunchError) as outside:
        await bridge.launch_for_evaluation(
            workspace_root=workspace,
            session_id="bs-rc-3",
            evaluation_run_id="run-rc-3",
            artifact_path="requirements/r1",
            run_config=fixture_config(),
        )
    assert outside.value.phase == "authorization"
    # 2) 授权越界：产物不存在。
    with pytest.raises(RunControlLaunchError) as missing:
        await bridge.launch_for_evaluation(
            workspace_root=workspace,
            session_id="bs-rc-3",
            evaluation_run_id="run-rc-3b",
            artifact_path="agents/nonexistent",
            run_config=fixture_config(),
        )
    assert missing.value.phase == "authorization"
    # 3) 启动失败：进程立即退出。
    with pytest.raises(RunControlLaunchError) as startup:
        await bridge.launch_for_evaluation(
            workspace_root=workspace,
            session_id="bs-rc-3",
            evaluation_run_id="run-rc-3c",
            artifact_path=artifact,
            run_config=fixture_config(behavior={"exit_code": 3}),
        )
    assert startup.value.phase == "startup"
    # 4) 健康检查超时：进程存活但永不提供 AgentCard。
    with pytest.raises(RunControlLaunchError) as health:
        await bridge.launch_for_evaluation(
            workspace_root=workspace,
            session_id="bs-rc-3",
            evaluation_run_id="run-rc-3d",
            artifact_path=artifact,
            run_config=fixture_config(behavior={"serve_card": False}, health_timeout_seconds=3.0),
        )
    assert health.value.phase == "health"
    # 5) evaluation_run_id 复用拒绝（先成功拉起一次）。
    outcome = await bridge.launch_for_evaluation(
        workspace_root=workspace,
        session_id="bs-rc-3",
        evaluation_run_id="run-rc-3e",
        artifact_path=artifact,
        run_config=fixture_config(),
    )
    with pytest.raises(RunControlLaunchError) as reuse:
        await bridge.launch_for_evaluation(
            workspace_root=workspace,
            session_id="bs-rc-3",
            evaluation_run_id="run-rc-3e",
            artifact_path=artifact,
            run_config=fixture_config(),
        )
    assert reuse.value.phase == "authorization"
    await bridge.stop_run(outcome.handle_id)


async def test_ver003_handover_to_real_evaluation_server(bridge, workspace):
    """VER-003/005：真实 Evaluation 服务端契约——拉起后经转交入口真实调用。

    产物替身即 evaluation_agent 服务化模板（Runtime 0.1.1 约定）；转交入口经
    通信层客户端真实调用：普通消息 COMPLETED；缺材料的结构化评测任务
    INPUT_REQUIRED → 五态映射为等待输入。
    """
    artifact = make_artifact(workspace, "a4")
    outcome = await bridge.launch_for_evaluation(
        workspace_root=workspace,
        session_id="bs-rc-4",
        evaluation_run_id="run-rc-4",
        artifact_path=artifact,
        run_config=evaluation_config(),
    )
    try:
        client = SpecialistA2AClient(
            endpoints=DownstreamAgentsSection.model_validate({"evaluation": {"url": outcome.a2a_rpc_url}}),
            request_timeout_seconds=30.0,
        )
        # 普通消息：真实 Evaluation 服务端的空壳回显是仅文本 COMPLETED——
        # 完成门禁（评审 Major 1）拒绝把仅文本回复视为结构化成功结果。
        with pytest.raises(IncompleteResultError) as incomplete:
            await client.call(AGENT_ID_EVALUATION, goal="评测候选 agents/a4", session_id="bs-rc-4")
        assert incomplete.value.detail.code == "orchestrator.a2a_result_incomplete"
        # 结构化评测任务缺材料：真实输入校验返回 INPUT_REQUIRED（等待输入）。
        waiting = await client.call(
            AGENT_ID_EVALUATION,
            goal="评测候选 agents/a4",
            session_id="bs-rc-4",
            extra_metadata={"evaluation_task": {}},
        )
        assert waiting.state is DownstreamState.WAITING_INPUT
        assert waiting.text, "反问必须携带用户可读问题"
        await client.aclose()
    finally:
        assert await bridge.stop_run(outcome.handle_id) is True


async def test_ver003_stop_runs_for_session_cascade(bridge, workspace):
    """VER-003：按 Builder Session 停止全部活跃实例（取消级联的运行控制侧）。"""
    artifact = make_artifact(workspace, "a5")
    first = await bridge.launch_for_evaluation(
        workspace_root=workspace,
        session_id="bs-rc-5",
        evaluation_run_id="run-rc-5a",
        artifact_path=artifact,
        run_config=fixture_config(),
    )
    other = await bridge.launch_for_evaluation(
        workspace_root=workspace,
        session_id="bs-rc-other",
        evaluation_run_id="run-rc-5b",
        artifact_path=artifact,
        run_config=fixture_config(),
    )
    from deployment.runner import StopReason

    stopped = await bridge.stop_runs_for_session("bs-rc-5", reason=StopReason.CANCELLED)
    assert stopped == 1, "只停止目标 Session 的实例"
    other_port = urlparse(other.agent_card_url).port
    assert _port_open(other_port), "其它 Session 的实例不受影响"
    assert not _port_open(urlparse(first.agent_card_url).port)
    await bridge.stop_run(other.handle_id)
