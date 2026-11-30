# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Shared prompt construction helpers for loop backends."""

from __future__ import annotations

from collections.abc import Mapping
from typing import Any

from agent.prompts.universal import build_lang_instruction, build_universal_system_prompt
from utils.lang import detect_language
from ontology.ontologies import build_ontologies_section
from plugin_api.contracts import PromptContext
from plugin_api.extensions import get_plugin_registry
from utils.skills import build_skills_section
from utils.logging import get_logger
from workspace.workspaces import get_current_workspace_runtime_config, get_workspace_runtime_config
from .interaction_policy import user_interaction_supported_from_state
from .ontology_context import active_ontology_id_from_state, active_ontology_version_from_state
from .history_context import detached_history_context

logger = get_logger("agent.prompting")


def _resolve_lang_config(workspace_id: str | None) -> Mapping[str, Any] | None:
    """Return the workspace language policy, or ``None`` when it cannot be read."""
    try:
        runtime_config = (
            get_workspace_runtime_config(workspace_id)
            if workspace_id
            else get_current_workspace_runtime_config()
        )
    except Exception as exc:
        logger.warning("Unable to resolve runtime language configuration: %s", exc, exc_info=True)
        return None
    lang_config = runtime_config.get("lang") if isinstance(runtime_config, Mapping) else None
    return lang_config if isinstance(lang_config, Mapping) else {}


def _detect_state_language(state: Mapping[str, Any], *, default_lang: Any = None) -> str | None:
    """Resolve this turn's language once and cache the answer on the state."""
    if isinstance(state, Mapping) and "_lang_detected" in state:
        cached = state.get("_lang_detected")
        return str(cached) if cached else None

    explicit_lang = state.get("user_lang") if isinstance(state, Mapping) else None
    try:
        detected = detect_language(
            state.get("user_request", "") if isinstance(state, Mapping) else "",
            lang=explicit_lang,
            default_lang=default_lang,
        )
    except Exception as exc:
        # Detection is a heuristic, so it is allowed to fail; an explicitly
        # requested language still pins the answer.
        logger.warning("Unable to detect the request language: %s", exc, exc_info=True)
        detected = explicit_lang

    if isinstance(state, dict):
        state["_lang_detected"] = detected
    return str(detected) if detected else None


def _resolve_lang_instruction(state: Mapping[str, Any], workspace_id: str | None) -> str | None:
    """Build the language pin, degrading to plain detection instead of dropping it.

    An unreadable workspace config used to leave the prompt with no language
    section at all, which is exactly the case where the model answers in
    whatever language its training favours. Only an explicit ``enabled: false``
    means the operator wants no pin.
    """
    lang_config = _resolve_lang_config(workspace_id)
    if lang_config is not None and not lang_config.get("enabled"):
        return None
    default_lang = lang_config.get("default") if lang_config else None
    return build_lang_instruction(_detect_state_language(state, default_lang=default_lang))


def plugin_prompt_sections(context: PromptContext) -> dict[str, str]:
    """Prompt text contributed by registered plugins, keyed by slot."""

    return get_plugin_registry().prompt_sections(context)


def build_main_system_prompt(state: Mapping[str, Any], *, include_orchestration: bool = True) -> str:
    workspace_id = str(state.get("workspace_id") or "").strip() or None
    package_id = active_ontology_id_from_state(state)
    allow_user_interaction = user_interaction_supported_from_state(state)

    memory_parts = (detached_history_context(state), state.get("memory_context"))
    memory_context = "\n\n".join(part for part in memory_parts if isinstance(part, str) and part.strip())
    return build_universal_system_prompt(
        ontologies_section=build_ontologies_section(
            selected_ontology_id=package_id,
            workspace_id=workspace_id,
        ),
        skills_section=(build_skills_section(workspace_id=workspace_id) if workspace_id else build_skills_section()),
        memory_context=memory_context,
        include_orchestration=include_orchestration,
        lang_instruction=_resolve_lang_instruction(state, workspace_id),
        allow_user_interaction=allow_user_interaction,
        plugin_sections=plugin_prompt_sections(
            PromptContext(
                caller="main",
                workspace_id=workspace_id,
                package_id=package_id,
                package_revision=active_ontology_version_from_state(state),
                include_orchestration=include_orchestration,
                allow_user_interaction=allow_user_interaction,
            )
        ),
    )
