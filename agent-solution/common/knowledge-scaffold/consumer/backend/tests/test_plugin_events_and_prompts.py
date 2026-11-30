# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Plugin-declared event types and prompt fragments, with a synthetic plugin."""

from __future__ import annotations

import asyncio

import pytest
from agent.core.shared.prompting import build_main_system_prompt
from agent.runtime.contracts import RuntimeInvocationContext
from agent.runtime.event_types import AUTHORITATIVE_RESULT_EVENT
from agent.runtime.events import PublicEventDraft, RuntimeEvent
from agent.runtime.jiuwen_events import JiuwenRuntimeEventBridge
from agent.sub_agents.base import SubAgent
from internal_access import internal
from plugin_api.contracts import EventTypeSpec, PromptFragment
from plugin_api.extensions import PluginRegistry, install_plugin_registry
from pydantic import ValidationError

_EVENT_NAME = "synthetic.step.done"


class _Plugin:
    plugin_id = "synthetic"
    service_key = "SYNTHETIC_PLUGIN_SERVICE"

    def __init__(self, event_types=(), fragments=None):
        self._event_types = tuple(event_types)
        self._fragments = fragments

    @staticmethod
    def tool_providers():
        return ()

    @staticmethod
    def package_extensions():
        return ()

    def event_types(self):
        return self._event_types

    def prompt_fragments(self, context):
        if callable(self._fragments):
            return self._fragments(context)
        return self._fragments or ()


@pytest.fixture
def install():
    previous = install_plugin_registry(None)

    def _install(*plugins):
        install_plugin_registry(PluginRegistry(plugins))

    try:
        yield _install
    finally:
        install_plugin_registry(previous)


def _context(run_id):
    return RuntimeInvocationContext(
        run_id=run_id,
        session_id="session-plugin-events",
        turn_id=1,
        workspace_id="workspace-plugin-events",
        username="operator-plugin-events",
        query="synthetic request",
    )


def _runtime_event(event_type):
    return RuntimeEvent(event_type=event_type, status="running", run_id="run-plugin-events")


def _draft(event_type):
    return PublicEventDraft(event_type=event_type, status="running", run_id="run-plugin-events")


@pytest.mark.parametrize(
    "spec",
    (
        EventTypeSpec("other.step.done"),
        EventTypeSpec("synthetic.step.done", status="cancelled"),
        EventTypeSpec("synthetic"),
        EventTypeSpec("Synthetic.Step"),
        EventTypeSpec("synthetic.step.done", component="Bad-Component"),
    ),
    ids=("foreign-namespace", "terminal-status", "no-dot", "upper-case", "bad-component"),
)
def test_registry_rejects_invalid_event_declarations(spec):
    with pytest.raises(ValueError):
        PluginRegistry([_Plugin(event_types=(spec,))])


def test_registry_rejects_duplicate_event_types_and_core_namespaces():
    spec = EventTypeSpec(_EVENT_NAME)
    with pytest.raises(ValueError, match="declared twice"):
        PluginRegistry([_Plugin(event_types=(spec, spec))])

    class ToolNamespacePlugin(_Plugin):
        plugin_id = "tool"

    with pytest.raises(ValueError, match="core event namespace"):
        PluginRegistry([ToolNamespacePlugin(event_types=(EventTypeSpec("tool.extra"),))])


def test_registry_defaults_the_component_to_the_plugin_id():
    registry = PluginRegistry([_Plugin(event_types=(EventTypeSpec(_EVENT_NAME, status="completed"),))])

    assert registry.event_types[_EVENT_NAME] == EventTypeSpec(_EVENT_NAME, "completed", "synthetic")


def test_plugin_event_types_validate_only_while_the_plugin_is_registered(install):
    install()
    with pytest.raises(ValidationError):
        _runtime_event(_EVENT_NAME)
    with pytest.raises(ValidationError):
        _draft(_EVENT_NAME)

    install(_Plugin(event_types=(EventTypeSpec(_EVENT_NAME),)))

    assert _runtime_event(_EVENT_NAME).event_type == _EVENT_NAME
    assert _draft(_EVENT_NAME).event_type == _EVENT_NAME
    assert _runtime_event("token.delta").event_type == "token.delta"
    assert _runtime_event(AUTHORITATIVE_RESULT_EVENT).event_type == AUTHORITATIVE_RESULT_EVENT


def _bridge_events(event_types):
    async def exercise():
        bridge = JiuwenRuntimeEventBridge(_context("run-plugin-bridge"))
        for event_type in event_types:
            bridge.protocol_event(event_type, {"tool_name": "synthetic_card", "tool_call_id": "call-1"})
        bridge.protocol_event("tool.progress", {"tool_name": "synthetic_card", "tool_call_id": "call-1"})
        events = []
        while True:
            event = await asyncio.wait_for(bridge.get(), timeout=0.1)
            events.append(event)
            if event.event_type == "tool.progress":
                return events

    return asyncio.run(exercise())


def test_bridge_drops_unregistered_plugin_events(install):
    install()

    events = _bridge_events((_EVENT_NAME,))

    assert [event.event_type for event in events] == ["tool.progress"]


def test_bridge_publishes_registered_events_with_their_declared_status_and_component(install):
    install(_Plugin(event_types=(EventTypeSpec(_EVENT_NAME, status="completed", component="synthetic"),)))

    events = _bridge_events((_EVENT_NAME,))

    assert [event.event_type for event in events] == [_EVENT_NAME, "tool.progress"]
    assert events[0].status == "completed"
    assert events[0].source["component"] == "synthetic"
    assert events[0].span_key.startswith("synthetic:")
    assert events[1].span_key.startswith("tool:")


def _state(**extra):
    state = {
        "workspace_id": "workspace-plugin-prompt",
        "user_context": {"selected_ontology_id": "package-plugin-prompt", "selected_ontology_version": "1.0.0"},
        "messages": [],
    }
    state.update(extra)
    return state


def test_main_prompt_without_plugins_has_no_plugin_text(install, monkeypatch):
    install()
    monkeypatch.setattr("agent.core.shared.prompting.build_ontologies_section", lambda **_kwargs: "")

    prompt = build_main_system_prompt(_state())

    for token in ("solver", "Solver", "solve_", "{PLUGIN_"):
        assert token not in prompt


def test_main_prompt_receives_plugin_fragments_with_the_request_context(install, monkeypatch):
    seen = []

    def fragments(context):
        seen.append(context)
        return (
            PromptFragment("tool_rules", "- SYNTHETIC-RULE\n"),
            PromptFragment("not_a_slot", "IGNORED"),
        )

    install(_Plugin(fragments=fragments))
    monkeypatch.setattr("agent.core.shared.prompting.build_ontologies_section", lambda **_kwargs: "")

    prompt = build_main_system_prompt(_state(), include_orchestration=False)

    assert "- SYNTHETIC-RULE\n" in prompt
    assert "IGNORED" not in prompt
    assert seen[0].caller == "main"
    assert seen[0].workspace_id == "workspace-plugin-prompt"
    assert seen[0].package_id == "package-plugin-prompt"
    assert seen[0].include_orchestration is False


def test_a_failing_plugin_contributes_no_prompt_text(install, monkeypatch):
    def fragments(_context):
        raise RuntimeError("synthetic fragment failure")

    install(_Plugin(fragments=fragments))
    monkeypatch.setattr("agent.core.shared.prompting.build_ontologies_section", lambda **_kwargs: "")

    prompt = build_main_system_prompt(_state())

    assert "{PLUGIN_" not in prompt


def test_subagent_prompt_takes_only_subagent_fragments(install, monkeypatch):
    seen = []

    def fragments(context):
        seen.append(context)
        if context.caller == "subagent":
            return (PromptFragment("subagent_rules", "   SUBAGENT-RULE\n"),)
        return (PromptFragment("tool_rules", "- MAIN-RULE\n"),)

    install(_Plugin(fragments=fragments))
    monkeypatch.setattr("agent.sub_agents.base.build_ontologies_section", lambda **_kwargs: "")
    monkeypatch.setattr("agent.sub_agents.base.build_skills_section", lambda **_kwargs: "")

    prompt = internal(SubAgent).build_system_prompt(workspace_id="workspace-plugin-prompt")

    assert "   SUBAGENT-RULE\n2. Before executing" in prompt
    assert "MAIN-RULE" not in prompt
    # Sub-agents can neither pause for the user nor orchestrate.
    assert seen[0].allow_user_interaction is False
    assert seen[0].include_orchestration is False
    assert "{PLUGIN_" not in prompt


def test_subagent_prompt_without_plugins_drops_the_slot(install, monkeypatch):
    install()
    monkeypatch.setattr("agent.sub_agents.base.build_ontologies_section", lambda **_kwargs: "")
    monkeypatch.setattr("agent.sub_agents.base.build_skills_section", lambda **_kwargs: "")

    prompt = internal(SubAgent).build_system_prompt(workspace_id="workspace-plugin-prompt")

    assert "{PLUGIN_" not in prompt
    assert "approximated by a sub-agent.\n2. Before executing" in prompt
