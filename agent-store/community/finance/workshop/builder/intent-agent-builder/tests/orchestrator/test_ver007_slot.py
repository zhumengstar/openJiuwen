"""VER-007：Runtime FEAT-001 的 Orchestrator 槽位由 SlotNotImplemented 转为可装配并就绪。"""

from __future__ import annotations

from pathlib import Path

import httpx
import yaml

from deployment.assembly import (
    STATUS_PLANNED,
    STATUS_READY,
    plan_deployment,
    start_slots,
)
from deployment.config import DeploymentConfig, load_deployment_config
from deployment.slots import (
    ADAPTERS,
    ENDPOINT_A2A,
    ENDPOINT_AGENT_APP,
    OrchestratorAdapter,
)
from tests.deployment.conftest import (
    SECRET_VALUE,
    child_environ,
    make_deployment_dict,
)


def test_ver_007_orchestrator_slot_registered_and_planned(tmp_path):
    """VER-007 装配期：槽位已注册适配器，装配计划为 planned 而非 SlotNotImplemented。"""
    adapter = ADAPTERS.get("orchestrator")
    assert isinstance(adapter, OrchestratorAdapter)

    config = DeploymentConfig.model_validate(make_deployment_dict(tmp_path / "state", tmp_path / "workspace"))
    report = plan_deployment(config, environ=child_environ())
    slot = report.slots["orchestrator"]
    assert slot.status == STATUS_PLANNED, f"orchestrator 槽位未转正: {slot.error}"
    assert slot.error is None

    launch = slot.launch
    assert launch is not None
    # 复用 orchestrator 包进程入口（薄适配，不侵入业务代码）
    assert launch.argv[1:3] == ("-m", "orchestrator")
    assert launch.argv[3] == "--config"
    endpoints = {ep.kind: ep for ep in launch.endpoints}
    assert set(endpoints) == {ENDPOINT_AGENT_APP, ENDPOINT_A2A}
    # A2A 端点按确定性规则派生 port + 1
    assert endpoints[ENDPOINT_A2A].port == endpoints[ENDPOINT_AGENT_APP].port + 1
    assert launch.ready_url == f"{endpoints[ENDPOINT_AGENT_APP].base_url}/health"
    assert set(launch.probes) == {
        "agent_app_health",
        "agent_app_session",
        "agent_app_query",
        "a2a_agent_card",
        "a2a_jsonrpc",
    }


def test_ver_007_derived_config_is_public_safe_and_persistent(tmp_path):
    """VER-007 派生配置：独立状态目录 + 持久化 Checkpointer；凭据只有环境变量名。"""
    config = DeploymentConfig.model_validate(make_deployment_dict(tmp_path / "state", tmp_path / "workspace"))
    report = plan_deployment(config, environ=child_environ())
    launch = report.slots["orchestrator"].launch
    assert launch is not None

    derived_path = launch.argv[4]
    raw = yaml.safe_load(Path(derived_path).read_text(encoding="utf-8"))
    assert raw["agent"]["id"] == "orchestrator"
    assert raw["persistence"]["checkpointer_type"] == "persistence"
    assert raw["persistence"]["db_type"] == "sqlite"
    # 独立存储目录：持久化状态根目录下的 orchestrator 子目录
    assert raw["persistence"]["state_root"].replace("\\", "/").endswith("/state/orchestrator")
    assert raw["credentials"]["llm_api_key"]["env"] == "BUILDER_DEPLOYMENT_TEST_LLM_API_KEY"
    # 受信通道（决策 2）：派生配置只声明 token 环境变量名，loopback 绑定
    assert raw["trusted_channel"]["token_env"] == "ORCHESTRATOR_PROVISIONING_TOKEN"
    assert raw["listen"]["host"] == "127.0.0.1"
    # provisioning token 只经环境变量注入子进程，绝不进入 argv 或派生 YAML
    token = launch.env["ORCHESTRATOR_PROVISIONING_TOKEN"]
    assert token
    assert token not in yaml.safe_dump(raw)
    assert token not in " ".join(launch.argv)
    # 派生配置绝不携带凭据值
    assert SECRET_VALUE not in yaml.safe_dump(raw)


def test_ver_007_orchestrator_slot_starts_and_becomes_ready(tmp_path):
    """VER-007 启动检查：真实子进程启动后就绪（ready 而非 SlotNotImplemented）。"""
    config_path = tmp_path / "deployment.yaml"
    config_path.write_text(
        yaml.safe_dump(
            make_deployment_dict(tmp_path / "state", tmp_path / "workspace"),
            allow_unicode=True,
        ),
        encoding="utf-8",
    )
    config = load_deployment_config(config_path)
    environ = child_environ()
    report = plan_deployment(config, environ=environ)
    assert report.slots["orchestrator"].status == STATUS_PLANNED

    report = start_slots(
        report,
        config,
        config_path=config_path,
        environ=environ,
        timeout_per_slot=90.0,
        slots=["orchestrator"],
    )
    slot = report.slots["orchestrator"]
    try:
        assert slot.status == STATUS_READY, f"orchestrator 槽位未就绪: {slot.error}"
        assert slot.runtime is not None
        assert slot.runtime.process.poll() is None, "orchestrator 进程已退出"
        # 就绪语义真实生效：/health 200 且聚合检查全部 ok（含受信通道 token 就绪）
        assert slot.launch is not None
        response = httpx.get(slot.launch.ready_url, timeout=5.0)
        assert response.status_code == 200
        body = response.json()
        assert body["status"] == "healthy"
        assert body["checks"] == {
            "process": "ok",
            "persistence": "ok",
            "trusted_channel": "ok",
        }
    finally:
        if slot.runtime is not None:
            slot.runtime.stop()
