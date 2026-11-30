from __future__ import annotations

from typing import Any

import pytest
from developer import (
    SYSTEM_PROMPT,
    DeveloperAgentRuntime,
    DeveloperSkillRegistry,
    DeveloperState,
    SkillName,
    SkillResult,
    SkillStatus,
)
from openjiuwen.core.runner import Runner
from openjiuwen.core.single_agent import ReActAgent, ReActAgentConfig


class Skill:
    def __init__(self, name: SkillName, missing: tuple[str, ...] = ()) -> None:
        self.name = name
        self.description = f"Execute {name.value}"
        self.input_schema = {
            "type": "object",
            "properties": {"value": {"type": "string"}},
            "required": ["value"],
            "additionalProperties": False,
        }
        self.missing = missing
        self.calls = 0

    def missing_inputs(self, state: Any) -> tuple[str, ...]:
        return self.missing

    async def invoke(self, state: Any) -> SkillResult:
        self.calls += 1
        return SkillResult(SkillStatus.SUCCESS, output=self.name.value)

    async def invoke_tool(self, **inputs: Any) -> SkillResult:
        self.calls += 1
        return SkillResult(SkillStatus.SUCCESS, output={"skill": self.name.value, **inputs})


def _runtime(**missing) -> DeveloperAgentRuntime:
    return DeveloperAgentRuntime(
        DeveloperSkillRegistry(tuple(Skill(name, missing.get(name.value, ())) for name in SkillName))
    )


def _state(**values: Any) -> DeveloperState:
    defaults = {
        "router_type": "vector_similarity",
        "mode": "gate_loop",
        "standard_intents_jsonl": '{"intent_name":"a","intent_description":"A"}',
    }
    return DeveloperState(**(defaults | values))


def test_registry_requires_all_three_skills_once() -> None:
    with pytest.raises(ValueError):
        DeveloperSkillRegistry((Skill(SkillName.CONFIGURE),))


def test_runtime_builds_real_react_agent_with_prompt_and_skills() -> None:
    runtime = _runtime()
    agent = runtime.create_react_agent()
    assert isinstance(agent, ReActAgent)
    assert agent.config.prompt_template == [{"role": "system", "content": SYSTEM_PROMPT}]
    assert {ability.name for ability in agent.ability_manager.list()} == {name.value for name in SkillName}


def test_runtime_preserves_model_config_but_forces_developer_prompt() -> None:
    runtime = _runtime()
    supplied = ReActAgentConfig(
        model_name="deployment-model",
        prompt_template=[{"role": "system", "content": "unsafe override"}],
    )
    agent = runtime.create_react_agent(supplied)
    assert agent.config.model_name == "deployment-model"
    assert agent.config.prompt_template == [{"role": "system", "content": SYSTEM_PROMPT}]


@pytest.mark.asyncio
async def test_registered_skill_is_directly_callable() -> None:
    agent = _runtime().create_react_agent()
    card = agent.ability_manager.get(SkillName.CONFIGURE.value)
    assert card is not None
    tool = Runner.resource_mgr.get_tool(card.id)
    assert tool is not None
    result = await tool.invoke({"value": "payload"})
    assert result == {
        "status": "SUCCESS",
        "output": {"skill": "configure_router", "value": "payload"},
        "missing_inputs": [],
        "error": None,
    }


@pytest.mark.parametrize(
    ("state", "missing"),
    [
        (DeveloperState(), ("router.type", "mode", "standard_intents.jsonl")),
        (_state(router_type=None), ("router.type",)),
    ],
)
def test_required_common_input_is_never_invented(state, missing) -> None:
    assert _runtime().next_action(state).missing_inputs == missing


def test_state_selects_configure_then_assemble_then_optimize() -> None:
    runtime = _runtime()
    assert runtime.next_action(_state()).skill is SkillName.CONFIGURE
    assert runtime.next_action(_state(router_config={})).skill is SkillName.ASSEMBLE
    assert (
        runtime.next_action(_state(router_config={}, artifact_path="artifact", evaluation_materials={})).skill
        is SkillName.OPTIMIZE
    )
    assert runtime.next_action(_state(router_config={}, artifact_path="artifact")).complete


@pytest.mark.asyncio
async def test_skill_prerequisite_returns_structured_needs_input() -> None:
    runtime = _runtime(configure_router=("knowledge_service.retrieval.endpoint",))
    result = await runtime.execute_next(_state())
    assert result.status is SkillStatus.NEEDS_INPUT
    assert result.missing_inputs == ("knowledge_service.retrieval.endpoint",)


def test_prompt_contains_enforceable_boundaries() -> None:
    for phrase in (
        "router.type",
        "Schemas",
        "read-only",
        "deterministic scripts",
        "${ENV_NAME}",
        "GATE, LOOP, NO_MATCH",
        "ERROR",
        "do not run evaluation",
        "do not call `assemble_artifact` to rebuild unchanged configuration",
    ):
        assert phrase in SYSTEM_PROMPT
