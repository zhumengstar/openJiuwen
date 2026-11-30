"""运行记忆（FEAT-002）：同一次运行内跨轮持久，新运行重置。

记录已用话术序列（重复规避与 first/repeat 判定）、连续无命中计数（安全挂断
阈值）与观测画像标签（由命中意图累积，用于话术定向）。
"""

from __future__ import annotations

from dataclasses import dataclass, field


@dataclass
class RunMemory:
    """一次运行的对话记忆。"""

    said_scripts: list[str] = field(default_factory=list)
    consecutive_unmatched: int = 0
    profile_tags: list[str] = field(default_factory=list)

    def note_hit(self, profile_tag: str) -> None:
        """命中意图：重置连续无命中计数，累积观测画像（default 不入观测）。"""
        self.consecutive_unmatched = 0
        if profile_tag and profile_tag != "default" \
                and profile_tag not in self.profile_tags:
            self.profile_tags.append(profile_tag)

    def note_unmatched(self) -> None:
        self.consecutive_unmatched += 1

    def note_said(self, script_id: str) -> None:
        self.said_scripts.append(script_id)

    def last_script(self) -> str | None:
        return self.said_scripts[-1] if self.said_scripts else None

    def has_said_any(self) -> bool:
        return bool(self.said_scripts)

    def observed_tags(self) -> list[str]:
        return list(self.profile_tags)
