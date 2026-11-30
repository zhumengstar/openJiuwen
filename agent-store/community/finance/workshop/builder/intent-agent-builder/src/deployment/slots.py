"""五槽位装配注册：四个现存 Agent 的薄适配（T002）。

薄适配原则：不改任何 Agent 的业务代码，只消费各自既有的装配/进程入口——

- ``evaluation``：复用 ``python -m evaluation_agent --config <yaml>`` 进程入口；
  适配器把统一配置派生出 Evaluation 最小夹具 YAML（写入该槽位状态目录）。
  AgentApp 监听 ``port``，A2A 服务端按确定性规则派生 ``port + 1``。
- ``data-factory``：复用 ``python -m data_factory --serve-a2a`` 进程入口，
  A2A（含 AgentCard）监听 ``port``。
- ``intent-ingestion`` / ``intent-agent-developer``：A2A 服务端薄绑定自
  Orchestrator FEAT-005 起交付（``runtime/a2a_binding.py`` /
  ``developer/a2a_binding.py``，工厂→AgentApp 绑定→A2AServer 装配）；
  进程入口 ``python -m intent_ingestion.runtime.a2a_binding`` /
  ``python -m developer.a2a_binding`` 在独立进程内并列承载 AgentApp
  （监听 ``port``）与 A2A 服务端（按确定性规则派生 ``port + 1``）。
- ``orchestrator``：复用 ``python -m orchestrator --config <yaml>`` 进程入口
  （Orchestrator FEAT-001 交付）；适配器把统一配置派生出 Orchestrator 最小
  夹具 YAML（写入该槽位状态目录）。AgentApp 监听 ``port``（对外 /query 入口），
  A2A 服务端按确定性规则派生 ``port + 1``（仅契约验证）。受信通道 provisioning
  token 在派生夹具时生成，仅经环境变量注入子进程（决策 2）。
"""

from __future__ import annotations

import importlib.util
import os
import secrets
from dataclasses import dataclass, field
from pathlib import Path
from typing import Protocol

import yaml

from deployment.config import (
    SLOT_DATA_FACTORY,
    SLOT_EVALUATION,
    SLOT_INTENT_AGENT_DEVELOPER,
    SLOT_INTENT_INGESTION,
    SLOT_ORCHESTRATOR,
    AgentSlotConfig,
    DeploymentConfig,
)
from transport_policy import loopback_service_url

ENDPOINT_AGENT_APP = "agent_app"
ENDPOINT_A2A = "a2a"

# 探测形态（VER-003）：每类入口对应 probe 模块的一个最小契约探测。
PROBE_HEALTH = "agent_app_health"
PROBE_SESSION = "agent_app_session"
PROBE_QUERY = "agent_app_query"
PROBE_A2A_CARD = "a2a_agent_card"
PROBE_A2A_RPC = "a2a_jsonrpc"

# Intent Ingestion 的模型设置经部署环境注入（非凭据项 + 凭据 api_key 走占位）。
ENV_LLM_PROVIDER = "BUILDER_LLM_PROVIDER"
ENV_LLM_MODEL = "BUILDER_LLM_MODEL"
ENV_LLM_API_BASE = "BUILDER_LLM_API_BASE"
ENV_LLM_VERIFY_SSL = "BUILDER_LLM_VERIFY_SSL"
ENV_LLM_SSL_CERT = "BUILDER_LLM_SSL_CERT"

# 通用运行器子进程的基础环境增量。
_RUNNER_ENV = {"PYTHONUTF8": "1", "PYTHONDONTWRITEBYTECODE": "1"}

# ``LaunchPlan.env`` 不能保存凭据值。需要将统一部署凭据映射到下游进程
# 特有变量时，使用这一标记引用父进程环境中的变量，由 ``subprocess_environ``
# 在真正拉起进程时解析。
_ENV_VALUE_REF_PREFIX = "__env_ref__:"

# Orchestrator 受信通道 provisioning token 的环境变量名（决策 2）；
# 值由 OrchestratorAdapter 在派生夹具时生成，只经环境变量注入子进程。
ENV_ORCHESTRATOR_PROVISIONING_TOKEN = "ORCHESTRATOR_PROVISIONING_TOKEN"


@dataclass(frozen=True, slots=True)
class Endpoint:
    """槽位的一个静态监听端点。"""

    kind: str  # ENDPOINT_AGENT_APP / ENDPOINT_A2A
    host: str
    port: int

    @property
    def base_url(self) -> str:
        return loopback_service_url(self.host, self.port)


@dataclass(frozen=True, slots=True)
class LaunchPlan:
    """一个槽位的独立进程启动计划。

    argv 与派生配置不含任何凭据值；唯一的例外通道是 ``env``——部署级共享
    provisioning token（决策 2）按进程注入语义经环境变量传给子进程，与
    凭据占位（值在部署环境中已存在）一样绝不进入 argv、YAML 或报告序列化。
    """

    slot: str
    argv: tuple[str, ...]
    env: dict[str, str] = field(default_factory=dict)
    endpoints: tuple[Endpoint, ...] = ()
    ready_url: str = ""
    probes: tuple[str, ...] = ()


class SlotAdapter(Protocol):
    """槽位薄适配协议：端点推导、依赖检查、启动计划。"""

    name: str

    @staticmethod
    def endpoints(slot: AgentSlotConfig) -> tuple[Endpoint, ...]:
        """该槽位将绑定的全部端点（含派生端点，供端口冲突检测）。"""
        ...

    @staticmethod
    def missing_dependencies(self, config: DeploymentConfig, environ: dict[str, str]) -> list[str]:
        """缺失依赖的公共安全描述（只含包名/环境变量名，绝不含值）。"""
        ...

    @staticmethod
    def build_launch(self, slot: AgentSlotConfig, config: DeploymentConfig, *, python: str) -> LaunchPlan:
        """生成启动计划；可在槽位状态目录写派生配置（不含凭据值）。"""
        ...


def _missing_modules(*modules: str) -> list[str]:
    return [f"python package '{m}' is not importable" for m in modules if importlib.util.find_spec(m) is None]


def _state_dir(config: DeploymentConfig, slot_name: str) -> Path:
    return Path(config.state_root) / slot_name


def _workspace_dir(config: DeploymentConfig, slot_name: str) -> Path:
    return Path(config.workspace_root) / slot_name


class EvaluationAdapter:
    """Evaluation Agent 薄适配（FEAT-001 装配规范：AgentApp + A2A 并列）。"""

    name = SLOT_EVALUATION

    @staticmethod
    def endpoints(slot: AgentSlotConfig) -> tuple[Endpoint, ...]:
        return (
            Endpoint(ENDPOINT_AGENT_APP, slot.host, slot.port),
            Endpoint(ENDPOINT_A2A, slot.host, slot.port + 1),
        )

    @staticmethod
    def missing_dependencies(self, config: DeploymentConfig, environ: dict[str, str]) -> list[str]:
        return _missing_modules("evaluation_agent", "uvicorn", "fastapi", "a2a")

    def build_launch(self, slot: AgentSlotConfig, config: DeploymentConfig, *, python: str) -> LaunchPlan:
        state_dir = _state_dir(config, self.name)
        state_dir.mkdir(parents=True, exist_ok=True)
        app_ep, a2a_ep = self.endpoints(slot)
        derived = {
            "agent": {
                "id": "evaluation-agent",
                "name": "evaluation-agent",
                "version": "0.1.1",
            },
            "listen": {"host": app_ep.host, "port": app_ep.port},
            "a2a": {"interface_url": f"{a2a_ep.base_url}/a2a/jsonrpc/"},
            "persistence": {
                "state_root": str(state_dir),
                "checkpointer_type": "persistence",
                "db_type": "sqlite",
            },
            "workspace_root": str(_workspace_dir(config, self.name)),
            "credentials": {
                name: {"env": spec.env, "required": spec.required} for name, spec in config.credentials.items()
            },
        }
        derived_path = state_dir / "deployment.derived.yaml"
        derived_path.write_text(yaml.safe_dump(derived, allow_unicode=True), encoding="utf-8")
        return LaunchPlan(
            slot=self.name,
            argv=(python, "-m", "evaluation_agent", "--config", str(derived_path)),
            env=dict(_RUNNER_ENV),
            endpoints=self.endpoints(slot),
            ready_url=f"{app_ep.base_url}/health",
            probes=(PROBE_HEALTH, PROBE_SESSION, PROBE_QUERY, PROBE_A2A_CARD, PROBE_A2A_RPC),
        )


class OrchestratorAdapter:
    """Orchestrator 薄适配（FEAT-001 装配规范：AgentApp /query 对外 + A2A 契约验证）。

    受信通道（决策 2）：派生夹具时生成部署级共享 provisioning token，仅经
    环境变量注入子进程（``launch.env``，与 Runtime 拉起语义一致）；派生 YAML
    只记录环境变量名，绝不记录 token 值。
    """

    name = SLOT_ORCHESTRATOR

    @staticmethod
    def endpoints(slot: AgentSlotConfig) -> tuple[Endpoint, ...]:
        return (
            Endpoint(ENDPOINT_AGENT_APP, slot.host, slot.port),
            Endpoint(ENDPOINT_A2A, slot.host, slot.port + 1),
        )

    @staticmethod
    def missing_dependencies(self, config: DeploymentConfig, environ: dict[str, str]) -> list[str]:
        return _missing_modules("orchestrator", "uvicorn", "fastapi", "a2a")

    def build_launch(self, slot: AgentSlotConfig, config: DeploymentConfig, *, python: str) -> LaunchPlan:
        state_dir = _state_dir(config, self.name)
        state_dir.mkdir(parents=True, exist_ok=True)
        app_ep, a2a_ep = self.endpoints(slot)
        provisioning_token = secrets.token_hex(32)
        derived = {
            "agent": {
                "id": "orchestrator",
                "name": "orchestrator",
                "version": "0.1.1",
            },
            "listen": {"host": app_ep.host, "port": app_ep.port},
            "a2a": {"interface_url": f"{a2a_ep.base_url}/a2a/jsonrpc/"},
            "trusted_channel": {"token_env": ENV_ORCHESTRATOR_PROVISIONING_TOKEN},
            "persistence": {
                "state_root": str(state_dir),
                "checkpointer_type": "persistence",
                "db_type": "sqlite",
            },
            "workspace_root": str(_workspace_dir(config, self.name)),
            "credentials": {
                name: {"env": spec.env, "required": spec.required} for name, spec in config.credentials.items()
            },
        }
        derived_path = state_dir / "deployment.derived.yaml"
        derived_path.write_text(yaml.safe_dump(derived, allow_unicode=True), encoding="utf-8")
        return LaunchPlan(
            slot=self.name,
            argv=(python, "-m", "orchestrator", "--config", str(derived_path)),
            env={
                **_RUNNER_ENV,
                # provisioning token 只经环境变量注入（进程拉起语义），
                # 不进入 argv、派生 YAML 或报告序列化。
                ENV_ORCHESTRATOR_PROVISIONING_TOKEN: provisioning_token,
            },
            endpoints=self.endpoints(slot),
            ready_url=f"{app_ep.base_url}/health",
            probes=(PROBE_HEALTH, PROBE_SESSION, PROBE_QUERY, PROBE_A2A_CARD, PROBE_A2A_RPC),
        )


class DataFactoryAdapter:
    """Data Factory Agent 薄适配（并列暴露 AgentApp 与 ``--serve-a2a``）。"""

    name = SLOT_DATA_FACTORY

    @staticmethod
    def endpoints(slot: AgentSlotConfig) -> tuple[Endpoint, ...]:
        return (
            Endpoint(ENDPOINT_A2A, slot.host, slot.port),
            Endpoint(ENDPOINT_AGENT_APP, slot.host, slot.port + 1),
        )

    @staticmethod
    def missing_dependencies(self, config: DeploymentConfig, environ: dict[str, str]) -> list[str]:
        return _missing_modules("data_factory", "a2a", "fastapi", "uvicorn")

    def build_launch(self, slot: AgentSlotConfig, config: DeploymentConfig, *, python: str) -> LaunchPlan:
        state_dir = _state_dir(config, self.name)
        state_dir.mkdir(parents=True, exist_ok=True)
        a2a_ep, agent_app_ep = self.endpoints(slot)
        credential_spec = config.credentials.get("llm_api_key")
        derived = {
            "server": {"host": a2a_ep.host, "port": a2a_ep.port},
            "checkpointer": {
                "type": "persistence",
                "db_path": str(state_dir / "checkpointer.sqlite3"),
            },
            # Data Factory consumes workspace-path references produced by the
            # Orchestrator for the shared Builder Session.  Its persistent
            # state stays slot-local, while its file resolver must see that
            # shared workspace rather than an agent-private child directory.
            "workspace": {"root": str(Path(config.workspace_root))},
        }
        derived_path = state_dir / "deployment.derived.yaml"
        derived_path.write_text(yaml.safe_dump(derived, allow_unicode=True), encoding="utf-8")
        env = dict(_RUNNER_ENV)
        if credential_spec is not None:
            env["DF_AGENT_LLM_API_KEY"] = f"{_ENV_VALUE_REF_PREFIX}{credential_spec.env}"
        return LaunchPlan(
            slot=self.name,
            argv=(
                python,
                "-m",
                "data_factory",
                "--serve-a2a",
                "--config",
                str(derived_path),
                "--host",
                a2a_ep.host,
                "--port",
                str(a2a_ep.port),
                "--agentapp-port",
                str(agent_app_ep.port),
            ),
            env=env,
            endpoints=self.endpoints(slot),
            ready_url=f"{a2a_ep.base_url}/.well-known/agent-card.json",
            probes=(PROBE_A2A_CARD, PROBE_A2A_RPC),
        )


class IntentIngestionAdapter:
    """Intent Ingestion 薄适配（FEAT-005 A2A 薄绑定进程入口，AgentApp + A2A 并列）。

    A2A 端点按确定性规则派生 ``port + 1``（与 evaluation/orchestrator 槽位
    同一约定）；凭据环境变量名只进入 argv（值由子进程从部署环境读取）。
    """

    name = SLOT_INTENT_INGESTION

    @staticmethod
    def endpoints(slot: AgentSlotConfig) -> tuple[Endpoint, ...]:
        return (
            Endpoint(ENDPOINT_AGENT_APP, slot.host, slot.port),
            Endpoint(ENDPOINT_A2A, slot.host, slot.port + 1),
        )

    @staticmethod
    def missing_dependencies(self, config: DeploymentConfig, environ: dict[str, str]) -> list[str]:
        missing = _missing_modules("intent_ingestion", "openjiuwen", "openjiuwen_runtime", "uvicorn", "a2a")
        for env_name in (ENV_LLM_MODEL, ENV_LLM_API_BASE):
            if not environ.get(env_name):
                missing.append(f"environment variable {env_name} is not set")
        return missing

    def build_launch(self, slot: AgentSlotConfig, config: DeploymentConfig, *, python: str) -> LaunchPlan:
        app_ep, a2a_ep = self.endpoints(slot)
        state_dir = _state_dir(config, self.name)
        state_dir.mkdir(parents=True, exist_ok=True)
        argv: list[str] = [
            python,
            "-m",
            "intent_ingestion.runtime.a2a_binding",
            "--host",
            app_ep.host,
            "--port",
            str(app_ep.port),
            "--a2a-port",
            str(a2a_ep.port),
            "--state-root",
            str(state_dir),
            "--material-root",
            str(Path(config.workspace_root)),
        ]
        credential_spec = config.credentials.get("llm_api_key")
        if credential_spec is not None:
            argv += ["--api-key-env", credential_spec.env]
        return LaunchPlan(
            slot=self.name,
            argv=tuple(argv),
            env=dict(_RUNNER_ENV),
            endpoints=self.endpoints(slot),
            ready_url=f"{app_ep.base_url}/health",
            probes=(PROBE_HEALTH, PROBE_SESSION, PROBE_A2A_CARD, PROBE_A2A_RPC),
        )


class IntentAgentDeveloperAdapter:
    """Intent Agent Developer 薄适配（FEAT-005 A2A 薄绑定进程入口，并列形态同上）。"""

    name = SLOT_INTENT_AGENT_DEVELOPER

    @staticmethod
    def endpoints(slot: AgentSlotConfig) -> tuple[Endpoint, ...]:
        return (
            Endpoint(ENDPOINT_AGENT_APP, slot.host, slot.port),
            Endpoint(ENDPOINT_A2A, slot.host, slot.port + 1),
        )

    @staticmethod
    def missing_dependencies(self, config: DeploymentConfig, environ: dict[str, str]) -> list[str]:
        return _missing_modules("developer", "intent_agent", "openjiuwen_runtime", "uvicorn", "a2a")

    def build_launch(self, slot: AgentSlotConfig, config: DeploymentConfig, *, python: str) -> LaunchPlan:
        app_ep, a2a_ep = self.endpoints(slot)
        argv: list[str] = [
            python,
            "-m",
            "developer.a2a_binding",
            "--host",
            app_ep.host,
            "--port",
            str(app_ep.port),
            "--a2a-port",
            str(a2a_ep.port),
        ]
        credential_spec = config.credentials.get("llm_api_key")
        if credential_spec is not None:
            argv += ["--api-key-env", credential_spec.env]
        return LaunchPlan(
            slot=self.name,
            argv=tuple(argv),
            env=dict(_RUNNER_ENV),
            endpoints=self.endpoints(slot),
            ready_url=f"{app_ep.base_url}/health",
            probes=(PROBE_HEALTH, PROBE_SESSION, PROBE_A2A_CARD, PROBE_A2A_RPC),
        )


#: 已注册适配器：五个常驻 Agent。Orchestrator 经 FEAT-001 交付后接入；
#: 未注册适配器的槽位配置了即 SlotNotImplemented，绝不注册占位实现。
ADAPTERS: dict[str, SlotAdapter] = {
    SLOT_ORCHESTRATOR: OrchestratorAdapter(),
    SLOT_EVALUATION: EvaluationAdapter(),
    SLOT_DATA_FACTORY: DataFactoryAdapter(),
    SLOT_INTENT_INGESTION: IntentIngestionAdapter(),
    SLOT_INTENT_AGENT_DEVELOPER: IntentAgentDeveloperAdapter(),
}


def materialize_argv(launch: LaunchPlan, config_path: str | Path) -> tuple[str, ...]:
    """把启动计划中的 ``%CONFIG%`` 占位替换为统一配置路径。"""
    return tuple(str(config_path) if part == "%CONFIG%" else part for part in launch.argv)


def subprocess_environ(launch: LaunchPlan, *, base: dict[str, str] | None = None) -> dict[str, str]:
    """子进程环境：继承当前环境（含 PYTHONPATH 与凭据占位指向的变量）+ 适配器增量。"""
    env = dict(os.environ if base is None else base)
    for name, value in launch.env.items():
        if value.startswith(_ENV_VALUE_REF_PREFIX):
            source_name = value.removeprefix(_ENV_VALUE_REF_PREFIX)
            source_value = env.get(source_name)
            if source_value:
                env[name] = source_value
            else:
                env.pop(name, None)
            continue
        env[name] = value
    env.setdefault("PYTHONUTF8", "1")
    return env
