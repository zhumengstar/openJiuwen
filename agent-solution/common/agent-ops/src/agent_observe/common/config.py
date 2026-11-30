"""配置加载：settings.yaml + 环境变量（OBSERVE_ 前缀，__ 分隔嵌套）。

优先级（高 → 低）：显式入参 > 环境变量 > .env > settings.yaml > 密钥文件。
配置文件路径可用 OBSERVE_CONFIG_FILE 指定，默认为仓库内 configs/settings.yaml；
指定的配置文件不存在时立即抛出配置错误，不做静默回退。
"""

from __future__ import annotations

import logging
import os
import re
from functools import lru_cache
from pathlib import Path
from typing import Any, ClassVar, Literal

import yaml
from pydantic import (
    BaseModel,
    ConfigDict,
    Field,
    ValidationError,
    field_validator,
    model_validator,
)
from pydantic_settings import BaseSettings, PydanticBaseSettingsSource, SettingsConfigDict

from .errors import ErrorCode, ObserveError

PROJECT_ROOT = Path(__file__).resolve().parents[3]
DEFAULT_CONFIG_PATH = PROJECT_ROOT / "configs" / "settings.yaml"
ENV_CONFIG_PATH = "OBSERVE_CONFIG_FILE"

_IDENTIFIER = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")
_MASK = "***"


def _mask(value: Any) -> str:
    """非空密钥统一替换为 ***，空值保持空串。"""

    return _MASK if value else ""


def config_path() -> Path:
    raw = os.environ.get(ENV_CONFIG_PATH)
    return Path(raw).expanduser().resolve() if raw else DEFAULT_CONFIG_PATH


class _YamlSettingsSource(PydanticBaseSettingsSource):
    """把 YAML 文件作为一层配置源接入 pydantic-settings。"""

    def __init__(self, settings_cls: type[BaseSettings], path: Path) -> None:
        super().__init__(settings_cls)
        self.path = path
        self._data = self._read(path)

    @staticmethod
    def _read(path: Path) -> dict[str, Any]:
        if not path.exists():
            raise ObserveError(
                ErrorCode.CONFIG_NOT_FOUND,
                f"配置文件不存在: {path}",
                detail={"path": str(path), "env": ENV_CONFIG_PATH},
            )
        try:
            with path.open("r", encoding="utf-8") as fp:
                data = yaml.safe_load(fp)
        except yaml.YAMLError as exc:
            raise ObserveError(
                ErrorCode.CONFIG_INVALID,
                f"配置文件解析失败: {path}",
                detail={"path": str(path), "reason": str(exc)},
            ) from exc
        if data is None:
            return {}
        if not isinstance(data, dict):
            raise ObserveError(
                ErrorCode.CONFIG_INVALID,
                f"配置文件根节点必须是映射: {path}",
                detail={"path": str(path)},
            )
        return data

    def get_field_value(self, field: Any, field_name: str) -> tuple[Any, str, bool]:
        return self._data.get(field_name), field_name, False

    def __call__(self) -> dict[str, Any]:
        return self._data


class DataSourceSettings(BaseModel):
    """单个数据源（ClickHouse / Doris / MySQL / PostgreSQL / GaussDB）连接参数。"""

    model_config = ConfigDict(extra="ignore")

    SECRET_FIELDS: ClassVar[frozenset[str]] = frozenset({"password"})

    name: str = ""
    dialect: Literal["clickhouse", "doris", "mysql", "postgresql", "gaussdb"]
    host: str = "127.0.0.1"
    port: int = Field(default=8123, ge=1, le=65535)
    username: str = "default"
    password: str = Field(default="", repr=False)
    database: str = "agent_observe"
    pool_size: int = Field(default=8, ge=1, le=64)
    connect_timeout: float = Field(default=5.0, gt=0)
    query_timeout: float = Field(default=30.0, gt=0)
    connect_retries: int = Field(default=2, ge=0, le=10)
    acquire_timeout: float = Field(default=5.0, gt=0)
    extra: dict[str, Any] = Field(default_factory=dict)


class StorageSettings(BaseModel):
    """存储层配置集合。"""

    model_config = ConfigDict(extra="ignore")

    default_source: str = "clickhouse"
    table_prefix: str = "obs_"
    ttl_days: int = Field(default=7, ge=1)
    datasources: dict[str, DataSourceSettings] = Field(default_factory=dict)

    @field_validator("table_prefix")
    @classmethod
    def _check_prefix(cls, value: str) -> str:
        if value and not _IDENTIFIER.match(value):
            raise ValueError("table_prefix 只能是字母、数字、下划线，且不能以数字开头")
        return value

    @model_validator(mode="after")
    def _check_default_source(self) -> "StorageSettings":
        if self.datasources and self.default_source not in self.datasources:
            raise ValueError(
                f"default_source 未在 datasources 中定义: {self.default_source}"
            )
        return self

    def datasource(self, name: str | None = None) -> DataSourceSettings:
        key = name or self.default_source
        if key not in self.datasources:
            raise ObserveError(
                ErrorCode.CONFIG_NOT_FOUND,
                f"未配置数据源: {key}",
                detail={"available": sorted(self.datasources)},
            )
        ds = self.datasources[key]
        return ds if ds.name else ds.model_copy(update={"name": key})


class LLMSettings(BaseModel):
    model_config = ConfigDict(extra="ignore")

    SECRET_FIELDS: ClassVar[frozenset[str]] = frozenset({"api_key"})

    base_url: str = ""
    api_key: str = Field(default="", repr=False)
    model: str = ""
    timeout: float = Field(default=60.0, gt=0)


_SECRET_KEYS = DataSourceSettings.SECRET_FIELDS | LLMSettings.SECRET_FIELDS
_FREEFORM_KEYS = frozenset({"extra"})


def _mask_tree(value: Any, *, freeform: bool = False) -> Any:
    """按字段名递归脱敏：密钥字段与自由字段（extra）内的值统一替换为 ***。"""

    if isinstance(value, dict):
        return {
            key: (
                _mask(item)
                if freeform or key in _SECRET_KEYS
                else _mask_tree(item, freeform=key in _FREEFORM_KEYS)
            )
            for key, item in value.items()
        }
    if isinstance(value, list):
        return [_mask(item) if freeform else _mask_tree(item) for item in value]
    return _mask(value) if freeform else value


class ServerSettings(BaseModel):
    model_config = ConfigDict(extra="ignore")

    host: str = "0.0.0.0"
    port: int = Field(default=8080, ge=1, le=65535)
    api_prefix: str = "/api/v1"


class LoggingSettings(BaseModel):
    model_config = ConfigDict(extra="ignore")

    level: str = "INFO"
    format: Literal["json", "text"] = "json"

    @field_validator("level")
    @classmethod
    def _check_level(cls, value: str) -> str:
        normalized = value.strip().upper()
        if not isinstance(logging.getLevelName(normalized), int):
            raise ValueError(f"非法日志级别: {value}")
        return normalized


class Settings(BaseSettings):
    """平台总配置。"""

    model_config = SettingsConfigDict(
        env_prefix="OBSERVE_",
        env_nested_delimiter="__",
        case_sensitive=False,
        extra="ignore",
    )

    env: str = "dev"
    storage: StorageSettings = Field(default_factory=StorageSettings)
    llm: LLMSettings = Field(default_factory=LLMSettings)
    server: ServerSettings = Field(default_factory=ServerSettings)
    logging: LoggingSettings = Field(default_factory=LoggingSettings)

    @classmethod
    def settings_customise_sources(
        cls,
        settings_cls: type[BaseSettings],
        init_settings: PydanticBaseSettingsSource,
        env_settings: PydanticBaseSettingsSource,
        dotenv_settings: PydanticBaseSettingsSource,
        file_secret_settings: PydanticBaseSettingsSource,
    ) -> tuple[PydanticBaseSettingsSource, ...]:
        return (
            init_settings,
            env_settings,
            dotenv_settings,
            _YamlSettingsSource(settings_cls, config_path()),
            file_secret_settings,
        )

    @property
    def datasource(self) -> DataSourceSettings:
        return self.storage.datasource()

    def snapshot(self) -> dict[str, Any]:
        """脱敏后的配置快照，可安全写入日志/健康检查。"""

        return _mask_tree(self.model_dump(mode="json"))


@lru_cache(maxsize=1)
def load_settings() -> Settings:
    """进程内单例；测试需重置时调用 load_settings.cache_clear()。"""

    try:
        return Settings()
    except ObserveError:
        raise
    except ValidationError as exc:
        errors = [
            {
                "loc": ".".join(str(item) for item in err.get("loc", ())),
                "type": err.get("type", ""),
                "msg": err.get("msg", ""),
            }
            for err in exc.errors(include_url=False)
        ]
        raise ObserveError(
            ErrorCode.CONFIG_INVALID,
            "配置校验失败",
            detail={"path": str(config_path()), "errors": errors},
        ) from exc


__all__ = [
    "DEFAULT_CONFIG_PATH",
    "ENV_CONFIG_PATH",
    "DataSourceSettings",
    "LLMSettings",
    "LoggingSettings",
    "PROJECT_ROOT",
    "ServerSettings",
    "Settings",
    "StorageSettings",
    "config_path",
    "load_settings",
]
