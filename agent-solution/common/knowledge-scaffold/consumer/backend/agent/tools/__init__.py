# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Tools for LLM-based planning and execution.

This package resolves its public names lazily (PEP 562).  Importing every tool
module eagerly would close an import cycle: ``agent.script_execution`` needs
business-data helpers that live under this package, and the tool modules import
the execution core back.  ``agent.tools.registry`` imports the tool classes it
registers explicitly, so nothing depends on package-import side effects.
"""

from __future__ import annotations

import importlib
from typing import Any

# Public name -> "submodule:attribute" for the tool handlers and schemas.
_EXPORTS = {
    "BUSINESS_DATA_SEARCH_TOOL_SCHEMA": "business_data_search:BUSINESS_DATA_SEARCH_TOOL_SCHEMA",
    "EXECUTE_SCRIPT_TOOL_SCHEMA": "execute_script:EXECUTE_SCRIPT_TOOL_SCHEMA",
    "MEMORY_TOOL_SCHEMA": "memory:MEMORY_TOOL_SCHEMA",
    "ONTOLOGY_CONTEXT_TOOL_SCHEMA": "ontology_context:ONTOLOGY_CONTEXT_TOOL_SCHEMA",
    "REPORT_BUSINESS_CHECKPOINT_TOOL_SCHEMA": (
        "report_business_checkpoint:REPORT_BUSINESS_CHECKPOINT_TOOL_SCHEMA"
    ),
    "ReportBusinessCheckpointTool": "report_business_checkpoint:ReportBusinessCheckpointTool",
    "SKILL_TOOL_SCHEMA": "skill:SKILL_TOOL_SCHEMA",
    "SPAWN_SUB_AGENT_SCHEMA": "spawn_sub_agent:SPAWN_SUB_AGENT_SCHEMA",
    "WEB_SEARCH_TOOL_SCHEMA": "web_search_tool:WEB_SEARCH_TOOL_SCHEMA",
    "handle_business_data_search": "business_data_search:handle_business_data_search",
    "handle_execute_script": "execute_script:handle_execute_script",
    "handle_memory": "memory:handle_memory",
    "handle_ontology_context": "ontology_context:handle_ontology_context",
    "handle_skill": "skill:handle_skill",
    "handle_spawn_sub_agent_async": "spawn_sub_agent:handle_spawn_sub_agent_async",
    "handle_web_search": "web_search_tool:handle_web_search",
}

__all__ = sorted(_EXPORTS)


def __getattr__(name: str) -> Any:
    """Resolve a public tool name or a tool submodule on first use.

    A cyclical import through the native-async runtime (``agent.runtime.service``
    imports ``agent.tools.events``) can leave a submodule cached in
    ``sys.modules`` while this package is still initializing, so importlib skips
    binding the package attribute (for example ``agent.tools.execute_script``).
    Resolving on demand keeps dotted attribute access and monkeypatch targets
    resolvable regardless of import order.
    """
    target = _EXPORTS.get(name)
    if target is not None:
        module_name, attribute = target.split(":", 1)
        module = importlib.import_module("{}.{}".format(__name__, module_name))
        return getattr(module, attribute)
    if not name.startswith("_"):
        try:
            return importlib.import_module("{}.{}".format(__name__, name))
        except ImportError as exc:
            raise AttributeError(
                "module {!r} has no attribute {!r}".format(__name__, name)
            ) from exc
    raise AttributeError("module {!r} has no attribute {!r}".format(__name__, name))


def __dir__() -> list:
    return sorted(set(globals()) | set(_EXPORTS))
