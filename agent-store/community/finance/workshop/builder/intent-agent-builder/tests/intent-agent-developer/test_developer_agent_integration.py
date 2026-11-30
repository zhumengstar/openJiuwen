from __future__ import annotations

from pathlib import Path

import pytest
from developer import (
    SkillName,
    create_developer_agent,
)
from openjiuwen.core.runner import Runner
from openjiuwen.core.single_agent import ReActAgent


def _agent() -> ReActAgent:
    return create_developer_agent(Path(__file__).parents[2])


@pytest.mark.asyncio
async def test_real_agent_binds_and_invokes_all_concrete_skills(tmp_path: Path) -> None:
    agent = _agent()
    assert isinstance(agent, ReActAgent)
    assert {ability.name for ability in agent.ability_manager.list()} == {name.value for name in SkillName}

    payloads = {
        SkillName.CONFIGURE: {
            "router_type": "unknown",
            "mode": "gate",
            "standard_intents_jsonl": ('{"intent_name":"fund.info","intent_description":"Fund information"}'),
            "supplied_config": {},
        },
        SkillName.ASSEMBLE: {
            "template_root": str(tmp_path / "missing-template"),
            "artifact_root": str(tmp_path / "artifacts"),
            "configuration": {
                "public_config": {},
                "standard_intents_jsonl": ('{"intent_name":"fund.info","intent_description":"Fund information"}'),
                "router_type": "vector_similarity",
                "contract_version": "1",
            },
        },
        SkillName.OPTIMIZE: {
            "baseline_artifact": str(tmp_path / "missing-baseline"),
            "artifact_root": str(tmp_path / "artifacts"),
            "template_root": str(tmp_path / "template"),
            "findings": [],
        },
    }
    for name, payload in payloads.items():
        card = agent.ability_manager.get(name.value)
        assert card is not None
        tool = Runner.resource_mgr.get_tool(card.id)
        assert tool is not None
        result = await tool.invoke(payload)
        assert result["status"] == "ERROR"
        assert result["error"]
