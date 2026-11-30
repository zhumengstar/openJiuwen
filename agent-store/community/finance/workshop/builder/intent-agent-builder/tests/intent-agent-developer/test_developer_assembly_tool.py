from __future__ import annotations

from pathlib import Path

import pytest
from developer import ArtifactAssemblySkill, SkillStatus


@pytest.mark.asyncio
async def test_assembly_skill_exposes_structured_tool_entry(tmp_path: Path) -> None:
    result = await ArtifactAssemblySkill().invoke_tool(
        template_root=str(tmp_path / "missing-template"),
        artifact_root=str(tmp_path / "artifacts"),
        configuration={
            "public_config": {},
            "standard_intents_jsonl": ('{"intent_name":"fund.info","intent_description":"Fund information"}'),
            "router_type": "vector_similarity",
            "contract_version": "1",
        },
    )
    assert result.status is SkillStatus.ERROR
    assert result.error == "template: required resource missing"
