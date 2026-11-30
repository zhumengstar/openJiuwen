"""应用配置与版本身份（单一来源）。

单一应用版本源；`/api/status` 暴露 app/build/commit/schema/derivation 与 SDK 版本/模式非敏感摘要。
端口建议前 25173 / 后 28010 可配置。
"""

from __future__ import annotations

import os
from functools import lru_cache
from pathlib import Path

from pydantic import model_validator
from pydantic_settings import BaseSettings, SettingsConfigDict

# --- 单一版本身份源 -------------------------------------------------------- #
APP_VERSION = "2.6.0"
# 版本身份说明：
# - APP_VERSION：应用语义版本；
# - SCHEMA_VERSION：数据库结构版本，迁移脚本须与之对齐；
# - DERIVATION_VERSION：派生算法版本，变更时需按新版本重算派生数据；
# - BUILD_ID：当前构建标识，经 /api/status 暴露，用于运行态与版本清单对账；
# - 配置项增删须同步版本清单与环境导出，避免启动时版本不匹配。

BUILD_ID = "2.6.0-20261031"
SOURCE_COMMIT = "unversioned"  # 独立导出包不复带上游提交号，部署时按实际提交覆盖
SCHEMA_VERSION = 7
DERIVATION_VERSION = 1
DEFAULT_MODEL_NAME = "__YOUR_MODEL_ID__"  # 部署时经 CDP_LLM_MODEL 注入；不据名称假定可用

PROJECT_ROOT = Path(__file__).resolve().parent.parent


def _is_placeholder(value: str) -> bool:
    """部署注入占位符判定（如 __YOUR_LLM_PROVIDER__）；空/纯空白同视为未配置。

    占位符只表示"部署方需经环境变量注入"，不是可用取值——校验方据此走
    规则降级，避免把占位串当真实凭据/协议标识传给下游 SDK。
    """
    text = value.strip()
    return not text or (text.startswith("__") and text.endswith("__"))


class Settings(BaseSettings):
    """运行配置。所有敏感项来自环境变量，不写入代码/文档/仓库。

    恢复文件导出的键名即真实环境变量名
    （CDP_ENABLE_BACKGROUND_WORKER/CDP_TRACING_MODE 与字段名对齐）；
    历史别名 CDP_TRACING 由兼容别名显式映射（validation_alias 只在
    主名缺失时生效——先按字段名读 CDP_TRACING_MODE，无再回退
    CP_TRACING 旧名，不做静默双名并存）。
    """

    model_config = SettingsConfigDict(env_prefix="CDP_", extra="ignore")

    # 数据库
    db_url: str = f"sqlite:///{(PROJECT_ROOT / 'var' / 'cp.db').as_posix()}"

    # 认证（默认值只是占位符，不是可用凭据；实际值由环境变量注入）
    demo_password: str = "__YOUR_PASSWORD__"  # 由 CDP_DEMO_PASSWORD 注入
    jwt_secret: str = "__YOUR_JWT_SECRET__"  # 由 CDP_JWT_SECRET 注入；server_mode 拒绝占位值
    jwt_ttl_seconds: int = 8 * 3600

    # 模型（外部模型出域需单独授权；未配置则规则降级）
    llm_api_key: str = ""
    llm_base_url: str = ""
    llm_model: str = DEFAULT_MODEL_NAME
    # 模型总线协议标识（SDK ModelClientConfig.client_provider），由部署方按
    # 实际网关协议经 CDP_LLM_CLIENT_PROVIDER 注入；不在代码中写死厂商名。
    llm_client_provider: str = "__YOUR_LLM_PROVIDER__"
    # 治理主张核验 SLA（小时）——与行动 SLA 分开
    claim_sla_hours: int = 48
    llm_timeout_seconds: float = 30.0

    # Agent 运行整次时限：10×8 子轮次不能
    # 累计成小时——整次 run 到点即终态并释放；取消宽限用于把终态落库。
    # 数值可配置，不是原规格既有值；实现须实际遵守，不接受"每个子调用各自
    # 重启总计时"。
    agent_run_deadline_seconds: float = 120.0
    agent_run_cancel_grace_seconds: float = 5.0
    # 单 ReActAgent 回退路径的技能正文预算：超过时整包省略并显式
    # 声明，绝不按字符截断正文。
    agent_fallback_skill_budget_chars: int = 24000

    # 记忆（默认 shadow；主读需显式授权与验收）
    memory_mode: str = "shadow"  # disabled | shadow | main_read
    memory_org: str = "cdp"
    # 持久后端：真实持久库与审计路径可配置；空=默认进程内栈）
    memory_kv_path: str = ""  # SQLite KV 真源落盘路径，如 var/agent_memory.db
    memory_audit_path: str = ""  # 记忆审计 SQLite 落盘路径，如 var/agent_memory_audit.db

    # 运行
    as_of_clock: str = ""  # 非空则冻结业务时间（ISO8601），用于确定性测试/演示
    cors_origins: str = "http://localhost:25173,http://127.0.0.1:25173"
    # A2A Agent Card 中声明的外部可达基址（生产部署经 CDP_PUBLIC_BASE_URL 注入）
    public_base_url: str = "http://127.0.0.1:28030"
    # 后台 worker/边界扫描：默认开启；测试用 CDP_ENABLE_BACKGROUND_WORKER=0 关闭）
    # 环境变量名与字段名对齐（CDP_ENABLE_BACKGROUND_WORKER）。
    enable_background_worker: bool = True
    # 可选链路追踪：默认 noop 不采集不导出；
    # "local"=进程内捕获器（父子 span 关联验证/测试）；不接外部导出器。
    # 真实环境变量名 CDP_TRACING_MODE（与字段名对齐）；
    # 历史文档/脚本用 CDP_TRACING 的由下面 validator 显式兼容
    # （主名优先，别名仅在主名缺失时生效）。
    tracing_mode: str = "noop"  # noop | local
    # 服务器模式：非本地开发部署置 1，拒绝开发默认 secret/口令
    server_mode: bool = False

    _DEV_DEFAULT_JWT_SECRET = "__YOUR_JWT_SECRET__"
    _DEV_DEFAULT_PASSWORD = "__YOUR_PASSWORD__"

    @model_validator(mode="before")
    @classmethod
    def _compat_legacy_env_names(cls, data: dict) -> dict:
        """历史别名显式兼容——CDP_TRACING（历史文档/脚本
        用名）在主名 CDP_TRACING_MODE 缺失时映射到 tracing_mode。

        主名优先：两个名字同时存在时按主名（不做静默双名并存）；不迁移
        敏感项；extra="ignore" 不吞别名（显式映射可审计）。
        """
        if isinstance(data, dict):
            legacy = os.environ.get("CDP_TRACING")
            main = os.environ.get("CDP_TRACING_MODE")
            if legacy is not None and main is None and "tracing_mode" not in data:
                data["tracing_mode"] = legacy
        return data

    def validate_server_mode(self) -> None:
        """服务器模式
        拒绝空/纯空白/开发默认凭据，启动前 fail-fast。

        - 空或纯空白 jwt_secret/demo_password 视为未显式配置（实证：空口令
          登录 200 发令牌、空密钥允许启动后正常登录 500）；
        - 代码开发默认值同样拒绝；
        - 错误信息只说明哪个配置无效，不回显配置值本身。
        """
        if not self.server_mode:
            return
        problems: list[str] = []
        if not self.jwt_secret.strip():
            problems.append("jwt_secret is empty/blank")
        elif self.jwt_secret == self._DEV_DEFAULT_JWT_SECRET:
            problems.append("jwt_secret is dev default")
        if not self.demo_password.strip():
            problems.append("demo_password is empty/blank")
        elif self.demo_password == self._DEV_DEFAULT_PASSWORD:
            problems.append("demo_password is dev default")
        if problems:
            raise RuntimeError(f"server_mode rejected invalid credentials: {'; '.join(problems)}")

    def llm_config_problem(self) -> str:
        """真实模型配置显式校验。

        有 key 但无 base_url 属无效组合——实证（configuration_probe）：
        空 base 时 SDK DeepAgent 与 ReActAgent 构造即 ValidationError（现服两入口
        立即失败）；且 SDK/客户端缺省会采用自身默认目的地，不能向未授权第三方
        地址试发客户数据。返回非空问题描述供调用方给出可理解错误；空串=配置
        完整（不代表网关可达，健康仍由真实采样推导）。

        模型总线协议标识（client_provider）同理：SDK 构造期即校验其合法性，占位
        值/空值会抛 MODEL_PROVIDER_INVALID。因此有 key 而 provider 未注入时按
        "配置不完整"降级到规则路径，不把本地占位符当可用协议标识传入 SDK。
        """
        if not self.llm_api_key:
            return ""  # 未配置：规则降级路径（不是无效组合）
        if _is_placeholder(self.llm_client_provider):
            return (
                "llm_api_key is set but llm_client_provider is not configured "
                "(placeholder/blank would fail SDK ModelClientConfig validation)"
            )
        if not self.llm_base_url.strip():
            return (
                "llm_api_key is set but llm_base_url is empty "
                "(SDK constructors fail and default destinations are not authorized)"
            )
        return ""

    @property
    def db_path(self) -> Path | None:
        if self.db_url.startswith("sqlite:///"):
            return Path(self.db_url.removeprefix("sqlite:///"))
        return None


@lru_cache
def get_settings() -> Settings:
    return Settings()


def env_flag(name: str, default: bool = False) -> bool:
    raw = os.getenv(name)
    if raw is None:
        return default
    return raw.strip().lower() in {"1", "true", "yes", "on"}
