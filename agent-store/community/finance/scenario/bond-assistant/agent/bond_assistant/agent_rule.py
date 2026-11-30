"""加载 AgentRule.md 作为系统提示词。"""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path


@dataclass
class AgentRuleConfig:
    markdown_body: str = ""


def load_agent_rule(path: Path) -> AgentRuleConfig:
    if not path.is_file():
        raise FileNotFoundError(path)
    text = path.read_text(encoding="utf-8")
    body = text
    if text.startswith("---"):
        parts = text.split("---", 2)
        if len(parts) >= 3:
            body = parts[2].lstrip("\n")
    return AgentRuleConfig(markdown_body=body)
