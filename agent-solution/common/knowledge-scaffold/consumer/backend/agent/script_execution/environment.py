# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Execution environment facts shared by every script entry.

The agent tool and the direct/deterministic branch must inject exactly the same
backend paths and business-data connection material into a child process.  The
direct branch previously reached into ``agent.tools.execute_script`` for these
names; owning them here keeps that knowledge in the execution core instead of in
one of its adapters.
"""

from __future__ import annotations

from dataclasses import replace
from pathlib import Path
from typing import Dict, Optional

from agent.tools.business_data import effective_connection as effective_connection_module
from agent.tools.business_data import resolver as resolver_module
from agent.tools.business_data import script_env as script_env_module
from utils.logging import get_logger

logger = get_logger("script_execution.environment")

# agent/script_execution/environment.py -> parents[2] == backend/
BACKEND_DIR = Path(__file__).resolve().parents[2]

WORKSPACE_PROVIDER_DATA_ACCESS = "workspace_provider"
BUSINESS_DATA_CONNECTION_UNAVAILABLE_CODE = "BUSINESS_DATA_CONNECTION_UNAVAILABLE"
BUSINESS_DATA_CONNECTION_UNAVAILABLE_ERROR = ("Error: [{}] Required business data connection is unavailable.").format(
    BUSINESS_DATA_CONNECTION_UNAVAILABLE_CODE
)


def build_script_env_overrides(
    *,
    workspace_id: Optional[str],
    ontology_id: str,
    required: bool = False,
) -> Dict[str, str]:
    """Build the environment overrides that connect a script to business data.

    Both entries inject exactly these facts, so the resolution lives here rather
    than in either adapter.
    """
    if not workspace_id:
        if required:
            raise resolver_module.BusinessDataConnectionError("Required business data connection is unavailable.")
        return {}
    try:
        connection = resolver_module.resolve_business_data_source(
            workspace_id=workspace_id,
            ontology_id=ontology_id,
        )
        connection_config = dict(connection.config)
        graph_workspace_id = str(connection_config.get("workspace_value") or workspace_id or "").strip()
        graph_ontology_id = str(connection_config.get("ontology_value") or ontology_id or "").strip()
        effective_connection = effective_connection_module.build_effective_connection(connection)
        effective_connection = replace(
            effective_connection,
            options={
                **effective_connection.options,
                "workspace_id": graph_workspace_id,
                "ontology_id": graph_ontology_id,
            },
        )
        return {
            script_env_module.SCRIPT_BUSINESS_DATA_CONNECTION_ENV: (
                script_env_module.serialize_script_business_data_connection(
                    connection=effective_connection,
                )
            )
        }
    except Exception as exc:
        if not required and isinstance(exc, resolver_module.BusinessDataConnectionError):
            return {}
        if required:
            logger.warning(
                "Required script business data connection is unavailable: error_type=%s",
                type(exc).__name__,
            )
            raise resolver_module.BusinessDataConnectionError(
                "Required business data connection is unavailable."
            ) from exc
        raise
