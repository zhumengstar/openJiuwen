# coding: utf-8

"""存量 `orchestrator.route.route_dispatcher` 的兼容外观。

**只补一处接线**：存量的分派器自己按路径读配置文件；我方把读文件归到装配层
（内层零框架依赖）。故此处把装载器接上，其余方法逐字转发。
"""
from __future__ import annotations

from typing import Optional

from agent_runtime.application.legacy_routing.dispatcher import (
    RouteDispatcher as _RouteDispatcher,
)
from agent_runtime.application.legacy_routing.profiles import RouteConfig
from agent_runtime.application.legacy_routing.task_state import TaskStateManager
from agent_runtime.bootstrap.legacy_compat.route_config_loader import load_route_config


class RouteDispatcher(_RouteDispatcher):
    """我方分派器 + 存量的按路径装载入口。"""

    def __init__(
        self,
        state_mgr: TaskStateManager,
        config: Optional[RouteConfig] = None,
        config_path: Optional[str] = None,
        local_agent_names: Optional[list[str]] = None,
    ) -> None:
        super().__init__(
            state_mgr,
            config=config or load_route_config(config_path),
            local_agent_names=local_agent_names,
        )

    def load_config(self, config_path: str) -> dict[str, str]:
        """按路径换配置。装载在此处完成，判定仍在应用层。"""
        return self.apply_config(load_route_config(config_path))


__all__ = ["RouteDispatcher"]
