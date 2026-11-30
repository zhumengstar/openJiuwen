from __future__ import annotations

from pathlib import Path

import pytest
from developer import RouterConfigurationSkill, SkillStatus
from intent_agent.descriptor import RouterDescriptorRegistry

ROUTER_ROOT = (
    Path(__file__).parents[2] / "src" / "intent-agent-developer" / "intent_agent" / "routers" / "vector_similarity"
)


@pytest.mark.asyncio
async def test_configuration_skill_exposes_structured_tool_entry() -> None:
    skill = RouterConfigurationSkill(RouterDescriptorRegistry.discover(ROUTER_ROOT.parent))
    result = await skill.invoke_tool(
        router_type="unknown",
        mode="gate",
        standard_intents_jsonl=('{"intent_name":"fund.info","intent_description":"Fund information"}'),
        supplied_config={},
    )
    assert result.status is SkillStatus.ERROR
    assert result.error and result.error.startswith("router.type:")


def test_configuration_tool_schema_exposes_registered_router_and_modes() -> None:
    skill = RouterConfigurationSkill(RouterDescriptorRegistry.discover(ROUTER_ROOT.parent))

    properties = skill.input_schema["properties"]
    assert properties["router_type"]["enum"] == ["vector_similarity"]
    assert properties["mode"]["enum"] == ["GATE", "LOOP", "GATE_LOOP"]
    assert "baseline_artifact" in properties
    assert "router_type" not in skill.input_schema["required"]
    assert "mode" not in skill.input_schema["required"]
