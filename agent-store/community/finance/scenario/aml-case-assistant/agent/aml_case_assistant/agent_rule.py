from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path


@dataclass
class AgentRuleConfig:
    markdown_body: str


def load_agent_rule(path: Path) -> AgentRuleConfig:
    text = path.read_text(encoding="utf-8")
    if text.startswith("---"):
        parts = text.split("---", 2)
        return AgentRuleConfig(markdown_body=parts[2].strip() if len(parts) >= 3 else text)
    return AgentRuleConfig(markdown_body=text.strip())
