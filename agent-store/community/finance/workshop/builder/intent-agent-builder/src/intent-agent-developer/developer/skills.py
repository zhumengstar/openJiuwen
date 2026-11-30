"""Structured Skill contracts and mandatory registry."""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass
from enum import StrEnum
from types import MappingProxyType
from typing import Any, Protocol


class SkillName(StrEnum):
    CONFIGURE = "configure_router"
    ASSEMBLE = "assemble_artifact"
    OPTIMIZE = "optimize_config"


class SkillStatus(StrEnum):
    SUCCESS = "SUCCESS"
    NEEDS_INPUT = "NEEDS_INPUT"
    ERROR = "ERROR"


@dataclass(frozen=True, slots=True)
class SkillResult:
    status: SkillStatus
    output: Any = None
    missing_inputs: tuple[str, ...] = ()
    error: str | None = None

    def __post_init__(self) -> None:
        if self.status is SkillStatus.NEEDS_INPUT and not self.missing_inputs:
            raise ValueError("NEEDS_INPUT requires missing_inputs")
        if self.status is SkillStatus.ERROR and not self.error:
            raise ValueError("ERROR requires a safe error")


class DeveloperSkill(Protocol):
    """One independently callable Developer ability."""

    name: SkillName
    description: str
    input_schema: Mapping[str, Any]

    def missing_inputs(self, state: Any) -> tuple[str, ...]:
        ...

    async def invoke(self, state: Any) -> SkillResult:
        ...

    async def invoke_tool(self, **inputs: Any) -> SkillResult:
        ...


class DeveloperSkillRegistry:
    def __init__(self, skills: tuple[DeveloperSkill, ...]) -> None:
        registered = {skill.name: skill for skill in skills}
        required = set(SkillName)
        if set(registered) != required or len(registered) != len(skills):
            raise ValueError("exactly configure, assemble, and optimize Skills are required")
        self._skills = MappingProxyType(registered)

    def get(self, name: SkillName) -> DeveloperSkill:
        return self._skills[name]

    @property
    def names(self) -> tuple[SkillName, ...]:
        return tuple(self._skills)

    @property
    def skills(self) -> tuple[DeveloperSkill, ...]:
        return tuple(self._skills.values())
