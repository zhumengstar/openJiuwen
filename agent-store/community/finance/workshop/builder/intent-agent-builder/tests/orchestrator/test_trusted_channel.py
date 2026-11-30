"""受信通道（决策 2）集成测试：loopback 绑定 + 部署级共享 provisioning token。

覆盖第三轮复审要求的四类场景：

1. 用 Runtime adapter helper 生成的真实载荷（``space_id`` /
   ``metadata.workspace_root``）携带有效 token 端到端调 Orchestrator 通过——
   即评审要求的 Runtime→Orchestrator 真实载荷集成；
2. 无 token / 错 token 的 /query、A2A RPC、/reset_conversation 一律 401；
3. 非 loopback 绑定配置在加载校验期拒绝启动；
4. token 不出现在任何响应体与日志；token 未配置时 fail-closed（/health
   非 200，受信入口一律 503；/health 与 AgentCard 豁免路径仍可达）。
"""

from __future__ import annotations

import json
import logging
from ipaddress import IPv4Address
from urllib.parse import urlunsplit

import httpx
import pytest

from deployment.context.adapter import (
    inject_a2a_send,
    inject_agent_app_query,
    receive_builder_context,
)
from orchestrator.assembly import assemble
from orchestrator.config import (
    ConfigError,
    OrchestratorDeploymentConfig,
    load_deployment_config,
)
from tests.orchestrator.conftest import (
    PROVISIONING_TOKEN,
    RunningAssembly,
    a2a_send,
    trusted_headers,
    user_turns,
)


async def test_adapter_payloads_end_to_end_with_token(deployment_config, injected_credentials, workspace_factory):
    """① adapter helper 真实载荷（含受信开通字段）+ 有效 token → 端到端通过。"""
    workspace = workspace_factory("w-trusted-e2e")
    assembly = await assemble(deployment_config)
    context = receive_builder_context(
        session_id="bs-trusted-e2e",
        workspace_root=str(workspace),
        source="webui-backend",
    )
    async with RunningAssembly(assembly) as running:
        # AgentApp /query：space_id 携带工作区绝对路径（受信开通字段，声明例外）
        app_evidence = await inject_agent_app_query(
            running.app_base,
            context,
            "真实载荷端到端",
            agent="orchestrator",
            token=PROVISIONING_TOKEN,
        )
        assert app_evidence["observed_session"] == "bs-trusted-e2e"
        # A2A message/send：metadata.workspace_root 携带工作区绝对路径
        a2a_evidence = await inject_a2a_send(
            running.a2a_rpc_url,
            context,
            "真实载荷端到端",
            agent="orchestrator",
            token=PROVISIONING_TOKEN,
        )
        assert a2a_evidence["observed_session"] == "bs-trusted-e2e"
    # 受信开通字段绝不回显：应答证据不含宿主绝对路径
    assert str(workspace) not in json.dumps(app_evidence, ensure_ascii=False)
    assert str(workspace) not in json.dumps(a2a_evidence, ensure_ascii=False)
    # 两端调用真实到达业务实例并记录会话（FEAT-002 全量模型：两轮 user 消息）
    assert user_turns(assembly.instance.sessions["bs-trusted-e2e"]) == 2


async def test_missing_or_wrong_token_rejected(deployment_config, injected_credentials, workspace_factory):
    """② 无 token / 错 token：/query、A2A RPC、/reset_conversation 一律 401。"""
    workspace = workspace_factory("w-auth")
    assembly = await assemble(deployment_config)
    async with RunningAssembly(assembly) as running:
        async with httpx.AsyncClient() as client:
            for headers in ({}, {"Authorization": "Bearer wrong-token"}):
                # /query
                response = await client.post(
                    f"{running.app_base}/query",
                    json={
                        "messages": [{"role": "user", "content": "x"}],
                        "conversation_id": "bs-auth",
                        "space_id": str(workspace),
                    },
                    headers=headers,
                    timeout=5.0,
                )
                assert response.status_code == 401
                assert PROVISIONING_TOKEN not in response.text
                # A2A JSON-RPC
                response = await a2a_send(
                    client,
                    running.a2a_rpc_url,
                    "x",
                    "bs-auth",
                    workspace=workspace,
                    token=None if not headers else "wrong-token",
                )
                assert response.status_code == 401
                assert PROVISIONING_TOKEN not in response.text
                # /reset_conversation
                response = await client.post(
                    f"{running.app_base}/reset_conversation",
                    json={"conversation_id": "bs-auth"},
                    headers=headers,
                    timeout=5.0,
                )
                assert response.status_code == 401
        # 拒绝请求不得到达业务实例
        assert "bs-auth" not in assembly.instance.sessions
        assert assembly.instance.probe_log == []


def test_non_loopback_listen_rejected(deployment_dict):
    """③ 非 loopback 绑定地址在配置校验期拒绝启动。"""
    deployment_dict["listen"]["host"] = str(IPv4Address(0))
    with pytest.raises(ValueError, match="loopback"):
        OrchestratorDeploymentConfig.model_validate(deployment_dict)

    deployment_dict["listen"]["host"] = str(IPv4Address(0xC0A8010A))
    with pytest.raises(ValueError, match="loopback"):
        OrchestratorDeploymentConfig.model_validate(deployment_dict)


def test_non_loopback_a2a_interface_rejected(deployment_dict):
    """③ A2A 服务端地址同样强制 loopback。"""
    deployment_dict["a2a"]["interface_url"] = urlunsplit(("http", f"{IPv4Address(0)}:8095", "/a2a/jsonrpc/", "", ""))
    with pytest.raises(ValueError, match="loopback"):
        OrchestratorDeploymentConfig.model_validate(deployment_dict)


def test_non_loopback_config_file_rejected_at_load(deployment_dict, tmp_path):
    """③ 经 YAML 夹具加载时同样拒绝（进程入口路径），错误消息公共安全。"""
    import yaml

    deployment_dict["listen"]["host"] = str(IPv4Address(0))
    path = tmp_path / "bad.yaml"
    path.write_text(yaml.safe_dump(deployment_dict), encoding="utf-8")
    with pytest.raises(ConfigError) as excinfo:
        load_deployment_config(path)
    assert excinfo.value.detail.code == "orchestrator.config_invalid"


async def test_token_not_provisioned_fails_closed(
    deployment_config, injected_credentials, workspace_factory, monkeypatch
):
    """④ 前段：token 未配置时 fail-closed——/health 非 200，受信入口一律 503。"""
    from tests.orchestrator.conftest import PROVISIONING_TOKEN_ENV

    monkeypatch.delenv(PROVISIONING_TOKEN_ENV, raising=False)
    workspace = workspace_factory("w-fail-closed")
    assembly = await assemble(deployment_config)
    async with RunningAssembly(assembly) as running:
        async with httpx.AsyncClient() as client:
            # /health 豁免鉴权但报告未就绪
            health = await client.get(f"{running.app_base}/health", timeout=5.0)
            assert health.status_code == 503
            body = health.json()
            assert body["status"] == "not_ready"
            assert body["checks"]["trusted_channel"] == "token_not_configured"
            # 受信入口即使携带任意 token 也一律拒绝（视为未就绪）
            response = await client.post(
                f"{running.app_base}/query",
                json={
                    "messages": [{"role": "user", "content": "x"}],
                    "conversation_id": "bs-fail-closed",
                    "space_id": str(workspace),
                },
                headers={"Authorization": "Bearer anything"},
                timeout=5.0,
            )
            assert response.status_code == 503
            rpc = await a2a_send(
                client,
                running.a2a_rpc_url,
                "x",
                "bs-fail-closed",
                workspace=workspace,
            )
            assert rpc.status_code == 503
            # AgentCard 发现路由豁免（a2a-sdk 协议入口）
            card = await client.get(
                f"{running.a2a_rpc_url.rsplit('/a2a', 1)[0]}/.well-known/agent-card.json",
                timeout=5.0,
            )
            assert card.status_code == 200
    assert "bs-fail-closed" not in assembly.instance.sessions
    assert assembly.instance.probe_log == []


async def test_token_never_appears_in_responses_or_logs(running_assembly, workspace_factory, caplog):
    """④ 后段：token 不进入 /query SSE 块、A2A 响应、/health 与进程日志。"""
    workspace = workspace_factory("w-token-scan")
    with caplog.at_level(logging.DEBUG):
        chunks = []
        async with httpx.AsyncClient() as client:
            async with client.stream(
                "POST",
                f"{running_assembly.app_base}/query",
                json={
                    "messages": [{"role": "user", "content": "token 扫描探针"}],
                    "conversation_id": "bs-token-scan",
                    "space_id": str(workspace),
                },
                headers=trusted_headers(),
                timeout=10.0,
            ) as response:
                assert response.status_code == 200
                async for line in response.aiter_lines():
                    if line.startswith("data:"):
                        chunks.append(line)
            rpc = await a2a_send(
                client,
                running_assembly.a2a_rpc_url,
                "token 扫描探针",
                "bs-token-scan",
                workspace=workspace,
            )
            assert rpc.status_code == 200
            health = await client.get(f"{running_assembly.app_base}/health", timeout=5.0)
            assert health.status_code == 200
    assert PROVISIONING_TOKEN not in "".join(chunks)
    assert PROVISIONING_TOKEN not in rpc.text
    assert PROVISIONING_TOKEN not in health.text
    assert PROVISIONING_TOKEN not in caplog.text
