"""VER-003：凭据进程注入与泄露扫描的契约测试。"""

from __future__ import annotations

import json
import logging

import httpx
import pytest

from orchestrator.assembly import assemble
from orchestrator.config import ConfigError, inject_credentials
from tests.orchestrator.conftest import (
    CREDENTIAL_ENV,
    SECRET_VALUE,
    a2a_send,
    post_query,
)


async def test_ver_003_credentials_injected_from_process_env(running_assembly):
    """VER-003：凭据在进程启动（装配）时从环境变量注入，业务实例可取用。"""
    vault = running_assembly.assembly.instance.credentials
    assert vault.get("llm_api_key") == SECRET_VALUE
    assert vault.names() == ["llm_api_key"]
    # repr/str 永不泄露凭据值
    assert SECRET_VALUE not in repr(vault)
    assert SECRET_VALUE not in str(vault)


async def test_ver_003_secret_absent_from_agent_messages_and_logs(running_assembly, workspace_factory, caplog):
    """VER-003：Agent Message（/query 与 A2A 响应）与日志均不含凭据。"""
    workspace = workspace_factory("w-secret")
    with caplog.at_level(logging.DEBUG):
        chunks = await post_query(running_assembly.app_base, "bs-secret", "凭据扫描探针", workspace=workspace)
        async with httpx.AsyncClient() as client:
            response = await a2a_send(
                client,
                running_assembly.a2a_rpc_url,
                "凭据扫描探针",
                "bs-secret",
                workspace=workspace,
            )

    query_wire = json.dumps(chunks, ensure_ascii=False)
    a2a_wire = json.dumps(response.json(), ensure_ascii=False)
    assert response.status_code == 200
    for channel, wire in {
        "agent-app-query": query_wire,
        "a2a-message": a2a_wire,
        "logs": caplog.text,
    }.items():
        assert SECRET_VALUE not in wire, f"凭据泄露于 {channel}"
        assert CREDENTIAL_ENV not in wire, f"凭据环境变量名泄露于 {channel}"


async def test_ver_003_missing_required_credential_fails_injection(deployment_config, monkeypatch):
    """VER-003 边界：必填凭据未注入时启动装配显式失败（不反问索要）。"""
    monkeypatch.delenv(CREDENTIAL_ENV, raising=False)
    with pytest.raises(ConfigError) as excinfo:
        await assemble(deployment_config)
    detail = excinfo.value.detail
    assert detail.code == "orchestrator.credential_missing"
    assert detail.field == "llm_api_key"
    # 错误消息不得携带任何凭据材料或环境变量名
    assert CREDENTIAL_ENV not in detail.message
    assert SECRET_VALUE not in detail.message


def test_ver_003_inject_credentials_reads_declared_env(deployment_config, monkeypatch):
    """凭据只从部署配置声明的环境变量读取，未声明的环境变量不进入 Vault。"""
    monkeypatch.setenv(CREDENTIAL_ENV, SECRET_VALUE)
    monkeypatch.setenv("UNRELATED_SECRET", "should-not-be-loaded")
    vault = inject_credentials(deployment_config.credentials)
    assert vault.get("llm_api_key") == SECRET_VALUE
    assert "UNRELATED_SECRET" not in vault.values_snapshot()
