# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Event types and prompt text the solver plugin contributes to the host."""

from __future__ import annotations

import asyncio

import pytest
from agent.core.shared.prompting import build_main_system_prompt
from agent.prompts.universal import build_universal_system_prompt
from agent.runtime.contracts import RuntimeInvocationContext
from agent.runtime.events import RuntimeEvent
from agent.runtime.jiuwen_events import JiuwenRuntimeEventBridge
from agent.sub_agents.base import SubAgent
from internal_access import internal
from plugin_api.contracts import PromptContext
from plugin_api.extensions import PluginRegistry, install_plugin_registry
from pydantic import ValidationError
from solver_coordination.host_contributions import SOLVER_EVENT_TYPES, solver_prompt_fragments
from solver_coordination.plugin import SolverRuntimePlugin

_SOLVER_TOOL_NAME = "solve_synthetic_route_aaaaaaaa"
_PUBLIC_EVENTS = (
    ("solver.input.awaiting_confirmation", "awaiting_input"),
    ("solver.progress", "running"),
    ("solver.verification.completed", "completed"),
    ("solver.verification.rejected", "failed"),
    ("solver.result.authoritative", "completed"),
)


@pytest.fixture
def solver_registry():
    previous = install_plugin_registry(PluginRegistry([SolverRuntimePlugin()]))
    try:
        yield
    finally:
        install_plugin_registry(previous)


@pytest.fixture
def empty_registry():
    previous = install_plugin_registry(PluginRegistry())
    try:
        yield
    finally:
        install_plugin_registry(previous)


def _context(run_id):
    return RuntimeInvocationContext(
        run_id=run_id,
        session_id="session-solver",
        turn_id=1,
        workspace_id="workspace-solver",
        username="operator-solver",
        query="synthetic route plan",
    )


def test_solver_declares_the_public_event_names_the_frontend_renders():
    declared = [(spec.name, spec.status, spec.component) for spec in SOLVER_EVENT_TYPES]

    assert declared == [(name, status, "solver") for name, status in _PUBLIC_EVENTS]


@pytest.mark.usefixtures("solver_registry")
def test_solver_protocol_events_keep_existing_public_event_names():
    async def exercise():
        bridge = JiuwenRuntimeEventBridge(_context("run-solver-events"))
        for event_type, _status in _PUBLIC_EVENTS:
            bridge.protocol_event(
                event_type,
                {
                    "tool_name": _SOLVER_TOOL_NAME,
                    "tool_call_id": "call-solver",
                    "authoritative": event_type == "solver.result.authoritative",
                },
            )
        events = []
        for _item in _PUBLIC_EVENTS:
            events.append(await asyncio.wait_for(bridge.get(), timeout=0.1))
        return events

    events = asyncio.run(exercise())

    assert [(event.event_type, event.status) for event in events] == list(_PUBLIC_EVENTS)
    assert all(event.source["component"] == "solver" for event in events)
    assert all(event.span_key.startswith("solver:") for event in events)


@pytest.mark.usefixtures("empty_registry")
def test_solver_event_names_do_not_exist_without_the_plugin():
    with pytest.raises(ValidationError):
        RuntimeEvent(event_type="solver.progress", status="running", run_id="run-without-solver")


def _sections(caller="main"):
    sections = {}
    for fragment in solver_prompt_fragments(PromptContext(caller=caller)):
        sections[fragment.slot] = fragment.text
    return sections


def test_solver_rules_reach_the_main_prompt_through_its_slots():
    prompt = build_universal_system_prompt(plugin_sections=_sections())

    assert "plus lightweight `solver_summary` when available" in prompt
    assert "2. Check `solver_summary` first for a `solver_workflow`, then `script_catalog`" in prompt
    assert "**Solver-backed (`solver_workflow`)** — before the modes below" in prompt
    assert "solve_<operation>_<digest>" in prompt
    assert "Never call `request_user_interaction` for an optional Solver ToolCard property" in prompt
    assert "omit it and invoke the Solver ToolCard" in prompt
    assert "run the package's check operations on that plan instead of solving again" in prompt
    assert "Only a result with `authoritative=true` may be used as a business answer" in prompt
    assert "shows an authoritative Solver result to the user verbatim" in prompt
    assert "carry it out in the same turn once the result arrives" in prompt
    assert "verified feasible is not the same as proven optimal" in prompt
    assert "must not calculate, estimate, or reconstruct a numeric solution" in prompt
    assert "Provider-managed facts are never user inputs" in prompt
    assert "knowledge_package_solver_contract_incompatible" in prompt
    assert "If no Solver ToolCard is exposed for a `solver_workflow` operation" in prompt
    assert "compatibility `solve` card" not in prompt
    assert "{PLUGIN_" not in prompt


def test_solver_text_is_placed_where_the_core_prompt_used_to_carry_it():
    for include_orchestration in (True, False):
        prompt = build_universal_system_prompt(
            include_orchestration=include_orchestration,
            plugin_sections=_sections(),
        )

        modes_at = prompt.index("Then decide HOW the operation will run:\n**Solver-backed")
        assert modes_at < prompt.index("(a) **Script-backed")
        assert prompt.index("the sole missing-input authority") < modes_at
        generic_rule_at = prompt.index("its result may only come from that card")
        assert generic_rule_at < prompt.index("For a `solver_workflow`, use only the exact Solver ToolCard")


def test_subagent_receives_only_the_hand_back_rule():
    sections = _sections("subagent")

    assert set(sections) == {"subagent_rules"}
    assert "Solver ToolCards are main-agent only" in sections["subagent_rules"]


@pytest.mark.usefixtures("solver_registry")
def test_registered_solver_plugin_feeds_main_and_subagent_prompts(monkeypatch):
    monkeypatch.setattr("agent.core.shared.prompting.build_ontologies_section", lambda **_kwargs: "")
    monkeypatch.setattr("agent.sub_agents.base.build_ontologies_section", lambda **_kwargs: "")
    monkeypatch.setattr("agent.sub_agents.base.build_skills_section", lambda **_kwargs: "")

    main_prompt = build_main_system_prompt({"workspace_id": "workspace-solver", "messages": []})
    subagent_prompt = internal(SubAgent).build_system_prompt(workspace_id="workspace-solver")

    assert "solve_<operation>_<digest>" in main_prompt
    assert "appears in root `solver_summary`, stop and report that the parent" in subagent_prompt
    assert "solve_<operation>_<digest>" not in subagent_prompt
