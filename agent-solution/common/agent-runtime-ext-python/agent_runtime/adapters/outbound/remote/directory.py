# coding: utf-8

"""远端 Agent 本地目录（FEAT-004 §2/§5.1.1：Card 拉取结果为准、sticky 标识、不可达降级）。

目录以 Card 拉取结果为准：可达时记录 skills；**不可达时按故障降级维护，不得以过期/手工构造的
Card 冒充可用远端**（FEAT-004 §5 红线）。框架中立表示（skills 存为 dict 列表），Card 拉取的
a2a-sdk 绑定在拉取组件内、不入本目录。
"""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Optional


@dataclass
class RemoteAgentEntry:
    """远端 Agent 目录项。skills 来自 Card 拉取（可用时）；不可用则降级、skills 不冒充。"""

    agent_id: str
    url: str
    skills: list[dict] = field(default_factory=list)  # Card 拉取的 skills（框架中立）
    available: bool = True
    name: str = ""  # Card 的 name/description；description 是工具描述在技能都没有描述时的回落（§4.1）
    description: str = ""


class RemoteAgentDirectory:
    """本地远端 Agent 目录（单实例内存；sticky by agent_id）。"""

    def __init__(self) -> None:
        self._entries: dict[str, RemoteAgentEntry] = {}

    def mark_available(
        self, agent_id: str, url: str, skills: list[dict], *, name: str = "", description: str = ""
    ) -> None:
        """Card 拉取成功 → 记录/刷新可用项（skills/name/description 以拉取结果为准）。"""
        self._entries[agent_id] = RemoteAgentEntry(
            agent_id=agent_id, url=url, skills=list(skills), available=True,
            name=name, description=description,
        )

    def mark_unavailable(self, agent_id: str) -> None:
        """远端不可达 → 降级：保留标识但置不可用、清空 skills（不冒充可用）。"""
        entry = self._entries.get(agent_id)
        if entry is not None:
            entry.available = False
            entry.skills = []  # 不冒充可用（name/description 保留作诊断标识，不生成工具）
        else:
            self._entries[agent_id] = RemoteAgentEntry(agent_id=agent_id, url="", available=False)

    def get(self, agent_id: str) -> Optional[RemoteAgentEntry]:
        return self._entries.get(agent_id)

    def available_entries(self) -> list[RemoteAgentEntry]:
        return [e for e in self._entries.values() if e.available]
