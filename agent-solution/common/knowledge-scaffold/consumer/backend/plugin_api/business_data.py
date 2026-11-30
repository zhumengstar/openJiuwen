# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Business-data access available to plugins."""

from __future__ import annotations

from typing import Any

from agent.tools.business_data.providers.graph.backends.base import GraphBackendError
from agent.tools.business_data.resolver import BusinessDataConnectionError
from agent.tools.business_data.script_env import SCRIPT_BUSINESS_DATA_CONNECTION_ENV
from agent.tools.business_data.effective_connection import build_effective_connection


def resolve_business_data_source(*args: Any, **kwargs: Any) -> Any:
    from agent.tools.business_data import resolver

    return resolver.resolve_business_data_source(*args, **kwargs)


def serialize_script_business_data_connection(*args: Any, **kwargs: Any) -> Any:
    from agent.tools.business_data import script_env

    return script_env.serialize_script_business_data_connection(*args, **kwargs)


def build_graph_scope(*args: Any, **kwargs: Any) -> Any:
    from agent.tools.business_data.providers.graph import scope

    return scope.build_graph_scope(*args, **kwargs)


def open_neo4j_graph_backend(*args: Any, **kwargs: Any) -> Any:
    from agent.tools.business_data.providers.graph.backends import neo4j

    return neo4j.Neo4jGraphBackend(*args, **kwargs)


__all__ = [
    "SCRIPT_BUSINESS_DATA_CONNECTION_ENV",
    "BusinessDataConnectionError",
    "GraphBackendError",
    "build_effective_connection",
    "build_graph_scope",
    "open_neo4j_graph_backend",
    "resolve_business_data_source",
    "serialize_script_business_data_connection",
]
