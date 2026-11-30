"""运行控制契约测试公共夹具（FEAT-003）。

- 产物替身：``evaluation_agent``（真实子进程、真实探活、真实调用、真实停止）；
- 白名单隔离探针：``fixture_service``（同模板 argv 形状的 stdlib 夹具进程）；
- 常驻 Agent 替身：``standing_agent`` 夹具（不由 controller 管理，用于不误杀核验）；
- 凭据只经环境变量注入，值绝不进入 YAML、公共响应与错误消息。
"""

from __future__ import annotations

import json
import os
import socket
import subprocess
import sys
import time
import uuid
from pathlib import Path
from typing import Any

import httpx
import pytest
import yaml
from finance_builder_base.runtime import spawn_process

from deployment.runner import (
    RunConfig,
    RunController,
    RunRequest,
    hash_artifact_directory,
)

SECRET_VALUE = "__YOUR_API_KEY__"
CREDENTIAL_ENV = "BUILDER_RUNNER_TEST_LLM_API_KEY"
UNAUTHORIZED_ENV = "BUILDER_RUNNER_UNAUTHORIZED"
UNAUTHORIZED_VALUE = "runner-UNAUTHORIZED-0f1e2d3c4b"
_STANDING_AGENT_START_RETRY_ATTEMPTS = 3
AUTHORIZED_ENV = "RUNNER_FIXTURE_AUTHORIZED"
AUTHORIZED_VALUE = "fixture-authorized-value"

AGENT_ROOT = Path(__file__).resolve().parents[3]
SRC_ROOTS = (
    AGENT_ROOT / "src",
    AGENT_ROOT.parent / "base" / "src",
    AGENT_ROOT / "src" / "intent-agent-developer",
)

FIXTURE_MODULE = "tests.deployment.runner.fixture_service"


def _free_adjacent_port_pair() -> tuple[int, int]:
    """Select a currently bindable app/A2A pair for a two-listener fixture."""
    for _ in range(50):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as first:
            first.bind(("127.0.0.1", 0))
            app_port = int(first.getsockname()[1])
        a2a_port = app_port + 1
        if a2a_port > 65535:
            continue
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as second:
            try:
                second.bind(("127.0.0.1", a2a_port))
            except OSError:
                continue
        return app_port, a2a_port
    raise RuntimeError("no free adjacent port pair available for standing fixture")


# ------------------------------------------------------------------ 产物夹具


def make_artifact(
    workspace_root: Path,
    name: str = "a1",
    *,
    manifest: bool = True,
    files: dict[str, str] | None = None,
) -> str:
    """在 ``agents/`` 下准备一个候选产物目录；返回工作区相对路径。"""
    artifact = workspace_root / "agents" / name
    content = {
        "config/intent-agent.yaml": "schema_version: '1.0'\nname: candidate\n",
        "data/standard-intents.jsonl": '{"intent": "demo"}\n',
    }
    if files:
        content.update(files)
    for relative, text in content.items():
        path = artifact / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
    if manifest:
        record = {
            "artifact_id": name,
            "content_sha256": hash_artifact_directory(artifact),
            "files": sorted(content),
        }
        (artifact / "artifact-manifest.yaml").write_text(yaml.safe_dump(record, allow_unicode=True), encoding="utf-8")
    return f"agents/{name}"


# ------------------------------------------------------------------ 请求构造


def evaluation_config(**overrides: Any) -> RunConfig:
    """真实替身（evaluation_agent）的运行配置：凭据经白名单注入。"""
    base: dict[str, Any] = {
        "entry_module": "evaluation_agent",
        "pythonpath": tuple(str(p) for p in SRC_ROOTS),
        "credential_specs": {"llm_api_key": CREDENTIAL_ENV},
        "env_whitelist": {CREDENTIAL_ENV: SECRET_VALUE},
        "health_timeout_seconds": 90.0,
    }
    base.update(overrides)
    return RunConfig(**base)


def fixture_config(
    behavior: dict[str, Any] | None = None,
    whitelist: dict[str, str] | None = None,
    **overrides: Any,
) -> RunConfig:
    """stdlib 夹具进程的运行配置（行为旋钮经白名单环境传入）。"""
    env = {AUTHORIZED_ENV: AUTHORIZED_VALUE}
    if behavior is not None:
        env["FIXTURE_BEHAVIOR"] = json.dumps(behavior)
    if whitelist:
        env.update(whitelist)
    base: dict[str, Any] = {
        "entry_module": FIXTURE_MODULE,
        "pythonpath": (str(AGENT_ROOT),) + tuple(str(p) for p in SRC_ROOTS),
        "env_whitelist": env,
        "health_timeout_seconds": 15.0,
    }
    base.update(overrides)
    return RunConfig(**base)


def make_request(
    artifact_path: str,
    run_id: str,
    config: RunConfig,
    *,
    session_id: str = "S1",
    source: str = "orchestrator",
    scope: str = "agents",
) -> RunRequest:
    return RunRequest(
        source=source,
        session_id=session_id,
        evaluation_run_id=run_id,
        artifact_path=artifact_path,
        authorized_scope=scope,
        config=config,
    )


# ------------------------------------------------------------------ 调用探针


def a2a_send(
    rpc_url: str,
    text: str,
    context_id: str,
    *,
    metadata: dict[str, Any] | None = None,
    timeout: float = 30.0,
) -> dict[str, Any]:
    """A2A ``message/send`` 调用探针（contextId = Builder Session，FEAT-002 映射）。"""
    message: dict[str, Any] = {
        "role": "user",
        "parts": [{"kind": "text", "text": text}],
        "messageId": uuid.uuid4().hex,
        "contextId": context_id,
        "kind": "message",
    }
    if metadata:
        message["metadata"] = dict(metadata)
    envelope = {
        "jsonrpc": "2.0",
        "id": uuid.uuid4().hex,
        "method": "message/send",
        "params": {"message": message},
    }
    response = httpx.post(rpc_url, json=envelope, timeout=timeout)
    if response.status_code != 200:
        raise AssertionError(f"A2A 调用返回 {response.status_code}")
    return response.json()


def extract_instance_token(payload: Any) -> str | None:
    """从 A2A 响应 JSON 中提取业务实例 token（递归查找 metadata.instance_token）。"""
    if isinstance(payload, dict):
        token = payload.get("instance_token")
        if isinstance(token, str):
            return token
        for value in payload.values():
            found = extract_instance_token(value)
            if found is not None:
                return found
    elif isinstance(payload, list):
        for item in payload:
            found = extract_instance_token(item)
            if found is not None:
                return found
    return None


def port_accepts_connection(port: int, host: str = "127.0.0.1") -> bool:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.settimeout(1.0)
        return sock.connect_ex((host, port)) == 0


# ------------------------------------------------------------------ 公共夹具


@pytest.fixture()
def workspace(tmp_path: Path) -> Path:
    root = tmp_path / "workspace"
    (root / "agents").mkdir(parents=True)
    (root / "requirements").mkdir()
    return root


@pytest.fixture()
def host_environ() -> dict[str, str]:
    """宿主环境：放置凭据变量与未授权变量（白名单隔离的观测对象）。"""
    env = dict(os.environ)
    env[CREDENTIAL_ENV] = SECRET_VALUE
    env[UNAUTHORIZED_ENV] = UNAUTHORIZED_VALUE
    return env


@pytest.fixture()
def controller(tmp_path: Path, workspace: Path, host_environ: dict[str, str]) -> RunController:
    return RunController(
        workspace_root=workspace,
        state_root=tmp_path / "state",
        environ=host_environ,
    )


@pytest.fixture()
def standing_agent(tmp_path: Path, host_environ: dict[str, str]):
    """常驻 Agent 替身：不由 controller 管理的独立服务（不误杀核验对象）。"""
    env = dict(host_environ)
    env["PYTHONPATH"] = os.pathsep.join([str(AGENT_ROOT)] + [str(p) for p in SRC_ROOTS])
    process = None
    base_url = ""
    for attempt in range(_STANDING_AGENT_START_RETRY_ATTEMPTS):
        app_port, a2a_port = _free_adjacent_port_pair()
        config_path = tmp_path / f"standing-{attempt + 1}.yaml"
        config_path.write_text(
            yaml.safe_dump(
                {
                    "agent": {"name": "standing-agent"},
                    "listen": {"host": "127.0.0.1", "port": app_port},
                    "a2a": {"interface_url": f"http://127.0.0.1:{a2a_port}/a2a/jsonrpc/"},
                }
            ),
            encoding="utf-8",
        )
        candidate = spawn_process(
            [sys.executable, "-m", FIXTURE_MODULE, "--config", str(config_path)],
            env=env,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        candidate_base_url = f"http://127.0.0.1:{a2a_port}"
        deadline = time.monotonic() + 15.0
        while time.monotonic() < deadline and candidate.poll() is None:
            try:
                response = httpx.get(f"{candidate_base_url}/.well-known/agent-card.json", timeout=1.0)
                if response.status_code == 200:
                    process = candidate
                    base_url = candidate_base_url
                    break
            except httpx.HTTPError:
                pass
            time.sleep(0.2)
        if process is not None:
            break
        if candidate.poll() is None:
            candidate.kill()
            candidate.wait(timeout=5.0)
    if process is None:
        raise RuntimeError("standing agent fixture did not become ready")
    yield {"process": process, "card_url": f"{base_url}/.well-known/agent-card.json"}
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=8.0)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=8.0)


def standing_agent_healthy(standing_agent: dict[str, Any]) -> bool:
    process = standing_agent["process"]
    if process.poll() is not None:
        return False
    try:
        response = httpx.get(standing_agent["card_url"], timeout=2.0)
    except httpx.HTTPError:
        return False
    return response.status_code == 200 and response.json().get("name") == "standing-agent"
