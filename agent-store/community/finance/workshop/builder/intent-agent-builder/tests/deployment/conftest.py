"""Runtime 部署装配契约测试公共夹具。

以真实子进程（``python -m ...``）验证 VER-001~004；进程 PYTHONPATH 显式
指向 src 与 base/src，凭据经环境变量注入（值绝不进入 YAML 与错误消息）。
"""

from __future__ import annotations

import os
import socket
from pathlib import Path
from typing import Any

import pytest
import yaml

SECRET_VALUE = "__YOUR_API_KEY__"
CREDENTIAL_ENV = "BUILDER_DEPLOYMENT_TEST_LLM_API_KEY"

AGENT_ROOT = Path(__file__).resolve().parents[2]
SRC_ROOTS = (
    AGENT_ROOT / "src",
    AGENT_ROOT.parent / "base" / "src",
    AGENT_ROOT / "src" / "intent-agent-developer",
)

EXAMPLE_YAML = Path(__file__).resolve().parent / "fixtures" / "deployment.example.yaml"


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


def _port_free(port: int) -> bool:
    """以绑定判定端口空闲（本机对关闭端口的 connect 判定不可靠）。"""
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        try:
            sock.bind(("127.0.0.1", port))
        except OSError:
            return False
    return True


def free_port_with_next() -> int:
    """返回 p 且 p+1 也未被占用（Evaluation 槽位派生 A2A 端口用）。"""
    for _ in range(50):
        port = free_port()
        if port + 1 > 65535:
            continue
        if _port_free(port + 1):
            return port
    raise RuntimeError("no free port pair available")


def make_deployment_dict(state_root: Path, workspace_root: Path) -> dict[str, Any]:
    """五槽位齐备的合法配置（各槽位独立空闲端口，派生 A2A 端口互斥）。

    Orchestrator、Evaluation、Intent Ingestion 与 Intent Agent Developer 的
    A2A 端点按 port+1 派生；free_port 返回后套接字即释放，port+1 可能被
    后续分配抢走，故统一经保留集分配。
    """
    reserved: set[int] = set()

    def unique_port(*, with_next: bool = False) -> int:
        for _ in range(50):
            port = free_port()
            candidates = {port, port + 1} if with_next else {port}
            if port + 1 > 65535 or reserved & candidates:
                continue
            if with_next and not _port_free(port + 1):
                continue
            reserved.update(candidates)
            return port
        raise RuntimeError("no free port available")

    return {
        "state_root": str(state_root),
        "workspace_root": str(workspace_root),
        "credentials": {
            "llm_api_key": {"env": CREDENTIAL_ENV, "required": True},
        },
        "agents": {
            "orchestrator": {
                "module": "builder_orchestrator",
                "host": "127.0.0.1",
                "port": unique_port(with_next=True),
            },
            "intent-ingestion": {
                "module": "intent_ingestion",
                "host": "127.0.0.1",
                "port": unique_port(with_next=True),
            },
            "data-factory": {
                "module": "data_factory",
                "host": "127.0.0.1",
                "port": unique_port(with_next=True),
            },
            "intent-agent-developer": {
                "module": "developer",
                "host": "127.0.0.1",
                "port": unique_port(with_next=True),
            },
            "evaluation": {
                "module": "evaluation_agent",
                "host": "127.0.0.1",
                "port": unique_port(with_next=True),
            },
        },
    }


@pytest.fixture()
def deployment_dict(tmp_path: Path) -> dict[str, Any]:
    return make_deployment_dict(tmp_path / "state", tmp_path / "workspace")


@pytest.fixture()
def deployment_yaml(tmp_path: Path, deployment_dict: dict[str, Any]) -> Path:
    path = tmp_path / "deployment.yaml"
    path.write_text(yaml.safe_dump(deployment_dict, allow_unicode=True), encoding="utf-8")
    return path


def child_environ() -> dict[str, str]:
    """子进程环境：显式 PYTHONPATH + 凭据/模型设置注入。"""
    env = dict(os.environ)
    pythonpath = os.pathsep.join(str(p) for p in SRC_ROOTS)
    existing = env.get("PYTHONPATH")
    env["PYTHONPATH"] = f"{pythonpath}{os.pathsep}{existing}" if existing else pythonpath
    env[CREDENTIAL_ENV] = SECRET_VALUE
    env["BUILDER_LLM_MODEL"] = "deployment-test-model"
    env["BUILDER_LLM_API_BASE"] = "http://127.0.0.1:9/v1"
    env["PYTHONUTF8"] = "1"
    env["PYTHONDONTWRITEBYTECODE"] = "1"
    return env
