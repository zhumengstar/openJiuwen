# -*- coding: utf-8 -*-
"""PBA 后端配置（REQ-0070/0081：端口8010、模式开关、密钥不入源码）。"""
from __future__ import annotations

import os
import secrets
from pathlib import Path

from pydantic import BaseModel, Field

PROJECT_ROOT = Path(__file__).resolve().parents[2]
BACKEND_PORT = 8010
FRONTEND_PORT = 5180

# 四种数据来源模式 + 两种模型运行模式（规格§3.5）
DATA_MODES = ("mock", "reference", "snapshot", "real")
MODEL_MODES = ("mock_llm", "real_llm")


class Settings(BaseModel):
    """全局配置。real 模式未配置必须显式不可用，不静默回退 mock。"""

    env: str = Field(default="development")
    port: int = Field(default=BACKEND_PORT)
    database_url: str = Field(default=f"sqlite:///{(PROJECT_ROOT / 'backend' / 'pba.db').as_posix()}")
    schema_version: str = Field(default="pba-schema-1")

    data_mode: str = Field(default="mock")
    model_mode: str = Field(default="mock_llm")

    jwt_secret: str = Field(default="")
    jwt_algorithm: str = Field(default="HS256")
    session_ttl_seconds: int = Field(default=8 * 3600)

    # real 模式凭据（环境变量注入，永不写源码）
    real_llm_api_key: str = Field(default="")
    real_llm_base_url: str = Field(default="")
    real_llm_model: str = Field(default="")
    real_llm_provider: str = Field(default="__YOUR_LLM_PROVIDER__")  # 由部署环境显式配置，源码不写死厂商名

    @classmethod
    def from_env(cls) -> "Settings":
        s = cls(
            env=os.getenv("PBA_ENV", "development"),
            database_url=os.getenv(
                "PBA_DATABASE_URL", f"sqlite:///{(PROJECT_ROOT / 'backend' / 'pba.db').as_posix()}"
            ),
            data_mode=os.getenv("PBA_DATA_MODE", "mock"),
            model_mode=os.getenv("PBA_MODEL_MODE", "mock_llm"),
            jwt_secret=os.getenv("PBA_JWT_SECRET", ""),
            real_llm_api_key=os.getenv("PBA_REAL_LLM_API_KEY", ""),
            real_llm_base_url=os.getenv("PBA_REAL_LLM_BASE_URL", ""),
            real_llm_model=os.getenv("PBA_REAL_LLM_MODEL", ""),
            real_llm_provider=os.getenv("PBA_REAL_LLM_PROVIDER", "__YOUR_LLM_PROVIDER__"),
        )
        if s.data_mode not in DATA_MODES:
            raise ValueError(f"data_mode 必须是 {DATA_MODES}，当前 {s.data_mode}")
        if s.model_mode not in MODEL_MODES:
            raise ValueError(f"model_mode 必须是 {MODEL_MODES}，当前 {s.model_mode}")
        return s

    def ensure_jwt_secret(self) -> str:
        """JWT 密钥：环境变量优先，否则本地生成持久化（不入 git）。"""
        if self.jwt_secret:
            return self.jwt_secret
        secret_file = PROJECT_ROOT / ".secrets" / "jwt_secret"
        secret_file.parent.mkdir(exist_ok=True)
        if secret_file.exists():
            self.jwt_secret = secret_file.read_text(encoding="utf-8").strip()
        else:
            self.jwt_secret = secrets.token_hex(32)
            secret_file.write_text(self.jwt_secret, encoding="utf-8")
        return self.jwt_secret

    def real_llm_available(self) -> bool:
        """real_llm 未配置必须显式不可用（REQ-0070）。"""
        return bool(self.real_llm_api_key and self.real_llm_base_url and self.real_llm_model)


def get_settings() -> Settings:
    return _SETTINGS


_SETTINGS = Settings.from_env()
