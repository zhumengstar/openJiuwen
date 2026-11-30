"""通用运行器：``python -m deployment <slot> --config <yaml>``。

承载没有独立进程入口、既有形态为 AgentApp 服务化绑定的槽位
（intent-ingestion、intent-agent-developer）：在独立进程内复用各 Agent
既有的工厂与绑定（薄适配，不改业务代码），按统一配置的静态地址以
uvicorn 承载 AgentApp。

凭据与模型设置只从环境变量读取；缺失时以公共安全消息退出（不含任何值）。
"""

from __future__ import annotations

import argparse
import asyncio
import logging
import os
from pathlib import Path

from finance_builder_base.contracts import ErrorDetail

from deployment.config import (
    SLOT_INTENT_AGENT_DEVELOPER,
    SLOT_INTENT_INGESTION,
    AgentSlotConfig,
    DeploymentConfig,
    load_deployment_config,
    resolve_credential_env,
)
from deployment.errors import DeploymentConfigError
from deployment.slots import (
    ENV_LLM_API_BASE,
    ENV_LLM_MODEL,
    ENV_LLM_PROVIDER,
    ENV_LLM_SSL_CERT,
    ENV_LLM_VERIFY_SSL,
)

EXIT_CONFIG_ERROR = 2
EXIT_DEPENDENCY_MISSING = 3

LOGGER = logging.getLogger(__name__)


def _fail(code: int, message: str) -> int:
    LOGGER.error("deployment runner: %s", message)
    return code


def _slot_or_fail(config: DeploymentConfig, slot_name: str) -> AgentSlotConfig:
    slot = config.agents.get(slot_name)
    if slot is None:
        raise DeploymentConfigError(
            ErrorDetail(
                code="deployment.slot_missing",
                message="agent slot is not declared in the deployment config",
                field=f"agents.{slot_name}",
            )
        )
    return slot


async def _serve(app: object, slot: AgentSlotConfig) -> None:
    import uvicorn

    server = uvicorn.Server(
        uvicorn.Config(
            app.app,  # type: ignore[attr-defined]
            host=slot.host,
            port=slot.port,
            log_level="warning",
        )
    )
    await server.serve()


def _run_intent_ingestion(config: DeploymentConfig, slot: AgentSlotConfig) -> int:
    try:
        from intent_ingestion.runtime.binding import create_runtime_app
        from intent_ingestion.runtime.factory import (
            ModelSettings,
            create_intent_ingestion_agent,
        )
    except ImportError:
        return _fail(EXIT_DEPENDENCY_MISSING, "intent_ingestion package is not importable")

    missing = [name for name in (ENV_LLM_PROVIDER, ENV_LLM_MODEL, ENV_LLM_API_BASE) if not os.environ.get(name)]
    if missing:
        return _fail(
            EXIT_DEPENDENCY_MISSING,
            "required model settings are not injected: " + ", ".join(missing),
        )
    api_key = ""
    credential_spec = config.credentials.get("llm_api_key")
    if credential_spec is not None:
        try:
            api_key = resolve_credential_env("llm_api_key", credential_spec) or ""
        except DeploymentConfigError as exc:
            return _fail(EXIT_DEPENDENCY_MISSING, str(exc))

    settings = ModelSettings(
        provider=os.environ[ENV_LLM_PROVIDER],
        model=os.environ[ENV_LLM_MODEL],
        api_base=os.environ[ENV_LLM_API_BASE],
        api_key=api_key,
        verify_ssl=os.environ.get(ENV_LLM_VERIFY_SSL, "false").lower() == "true",
        ssl_cert=os.environ.get(ENV_LLM_SSL_CERT) or None,
    )
    agent = create_intent_ingestion_agent(
        Path(config.state_root) / SLOT_INTENT_INGESTION,
        Path(config.workspace_root),
        settings,
    )
    app = create_runtime_app(agent)
    asyncio.run(_serve(app, slot))
    return 0


def _developer_template_root() -> Path | None:
    """从已安装的 intent_agent 包推导 Developer 工厂所需的 template_root。"""
    try:
        import intent_agent
    except ImportError:
        return None
    package_dir = Path(intent_agent.__file__).resolve().parent
    # 既有布局：<template_root>/src/intent-agent-developer/intent_agent
    candidate = package_dir.parent.parent.parent
    expected = candidate / "src" / "intent-agent-developer" / "intent_agent"
    if expected.resolve() == package_dir:
        return candidate
    return None


def _run_intent_agent_developer(config: DeploymentConfig, slot: AgentSlotConfig) -> int:
    try:
        from developer import create_developer_agent, create_runtime_app
    except ImportError:
        return _fail(EXIT_DEPENDENCY_MISSING, "developer package is not importable")
    template_root = _developer_template_root()
    if template_root is None:
        return _fail(
            EXIT_DEPENDENCY_MISSING,
            "intent_agent package layout is not compatible with the developer factory",
        )
    agent = create_developer_agent(template_root)
    app = create_runtime_app(agent)
    asyncio.run(_serve(app, slot))
    return 0


_RUNNERS = {
    SLOT_INTENT_INGESTION: _run_intent_ingestion,
    SLOT_INTENT_AGENT_DEVELOPER: _run_intent_agent_developer,
}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="python -m deployment")
    parser.add_argument("slot", choices=sorted(_RUNNERS))
    parser.add_argument("--config", required=True, help="统一部署配置 YAML 路径")
    args = parser.parse_args(argv)
    try:
        config = load_deployment_config(args.config)
        slot = _slot_or_fail(config, args.slot)
    except DeploymentConfigError as exc:
        return _fail(EXIT_CONFIG_ERROR, str(exc))
    return _RUNNERS[args.slot](config, slot)


if __name__ == "__main__":
    raise SystemExit(main())
