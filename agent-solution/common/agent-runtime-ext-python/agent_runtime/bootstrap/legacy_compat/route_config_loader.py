# coding: utf-8

"""从配置文件加载路由配置。

**落装配层而非应用层**：读文件与解析 YAML 是框架能力，
内层零框架依赖是洋葱的分层约束。应用层拿到的是已经装好的配置对象。
"""
from __future__ import annotations

from pathlib import Path
from typing import Any, Optional

from agent_runtime.application.legacy_routing.profiles import (
    RouteConfig,
)


class RouteConfigLoader:
    """路由配置的装载。"""

    @staticmethod
    def load(config_path: str) -> RouteConfig:
        """按路径装载。**文件不存在时返回默认配置而不是报错**——

        路由配置是可选的，没有它时按内置默认判定，与存量一致。
        """
        path = Path(config_path)
        if not path.exists():
            return RouteConfig()
        import yaml  # noqa: PLC0415

        with open(path, encoding="utf-8") as handle:
            raw: dict[str, Any] = yaml.safe_load(handle) or {}
        return RouteConfig(**raw)


def load_route_config(config_path: Optional[str]) -> RouteConfig:
    """给分派器用的装载入口：没给路径就返回默认配置。"""
    return RouteConfigLoader.load(config_path) if config_path else RouteConfig()
