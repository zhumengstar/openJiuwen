from __future__ import annotations

import json
from collections.abc import AsyncGenerator
from pathlib import Path
from typing import Any

from ib_disclosure_assistant.config import get_settings
from ib_disclosure_assistant.skill_runtime import extract_payload, route_skill, run_skill
from ib_disclosure_assistant.workshop_loader import get_loaded_workshop


def _pack_dir() -> Path:
    loaded = get_loaded_workshop()
    if loaded.skill_dirs:
        return loaded.skill_dirs[0].parent
    finance = Path(__file__).resolve().parents[4]
    return finance / "workshop" / "skills" / get_settings().skill_pack


async def run_disclosure_pipeline(query: str, conv_id: str) -> AsyncGenerator[dict[str, Any], None]:
    loaded = get_loaded_workshop()
    yield {"type": "conversation_start", "content": ""}
    skill_id = route_skill(query, loaded.skills)
    yield {"type": "plan", "content": json.dumps({"skill": skill_id}, ensure_ascii=False)}
    payload = extract_payload(query, skill_id)
    result = run_skill(_pack_dir(), skill_id, payload)
    text = json.dumps(result, ensure_ascii=False, indent=2)
    yield {"type": "final_answer_chunk", "content": text}
    yield {"type": "final_answer_end", "content": text}
    yield {"type": "conversation_end", "content": ""}
    _ = conv_id
