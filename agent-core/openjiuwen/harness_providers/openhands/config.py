# coding: utf-8
# Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.

"""Provider-owned configuration for the OpenHands Software Agent SDK adapter."""

from __future__ import annotations

from dataclasses import dataclass, field, fields
from types import MappingProxyType
from typing import Mapping

from openjiuwen.harness_protocol import JsonObject
from openjiuwen.harness_providers.skills import SkillSource, normalize_skills


@dataclass(frozen=True, slots=True)
class OpenHandsHarnessConfig:
    """Configuration passed to OpenHands ``LLM``, ``Agent``, and ``Conversation``.

    The optional ``openhands.sdk`` dependency is never imported at module import
    time; it is lazily resolved inside ``_open_session`` during ``start()``.
    """

    model: str = "gpt-5.6"
    api_key: str | None = field(default=None, repr=False)
    base_url: str | None = None
    reasoning_effort: str | None = None
    max_output_tokens: int | None = None
    cwd: str | None = None
    max_iteration_per_run: int = 500
    max_budget_per_run: float | None = None
    stuck_detection: bool = True
    delete_on_close: bool = True
    tools: tuple[str, ...] = ()
    acp_command: tuple[str, ...] | None = None
    skills: tuple[SkillSource, ...] = ()
    skill_conflict: str = "skip"
    persistence_dir: str | None = None
    env: Mapping[str, str] = field(default_factory=dict, repr=False)
    event_buffer_capacity: int = 1024

    def __post_init__(self) -> None:
        object.__setattr__(self, "skills", normalize_skills(self.skills, self.skill_conflict))
        if not isinstance(self.model, str) or not self.model.strip():
            raise ValueError("OpenHands model must be a non-empty string")
        for name in ("api_key", "base_url", "reasoning_effort", "cwd", "persistence_dir"):
            val = getattr(self, name)
            if val is not None and not isinstance(val, str):
                raise TypeError(f"OpenHands {name} must be a string when provided")
        if self.max_output_tokens is not None:
            if isinstance(self.max_output_tokens, bool) or not isinstance(self.max_output_tokens, int):
                raise TypeError("OpenHands max_output_tokens must be an integer when provided")
            if self.max_output_tokens <= 0:
                raise ValueError("OpenHands max_output_tokens must be positive")
        if isinstance(self.max_iteration_per_run, bool) or not isinstance(self.max_iteration_per_run, int):
            raise TypeError("OpenHands max_iteration_per_run must be an integer")
        if self.max_iteration_per_run <= 0:
            raise ValueError("OpenHands max_iteration_per_run must be positive")
        if self.max_budget_per_run is not None:
            if isinstance(self.max_budget_per_run, bool) or not isinstance(self.max_budget_per_run, (int, float)):
                raise TypeError("OpenHands max_budget_per_run must be numeric when provided")
            if self.max_budget_per_run <= 0:
                raise ValueError("OpenHands max_budget_per_run must be positive")
        if isinstance(self.event_buffer_capacity, bool) or not isinstance(self.event_buffer_capacity, int):
            raise TypeError("OpenHands event_buffer_capacity must be an integer")
        if self.event_buffer_capacity <= 0:
            raise ValueError("OpenHands event_buffer_capacity must be positive")
        if not isinstance(self.tools, (list, tuple)) or any(not isinstance(t, str) or not t for t in self.tools):
            raise TypeError("OpenHands tools must be an array of non-empty tool names")
        object.__setattr__(self, "tools", tuple(self.tools))
        if self.acp_command is not None:
            if not isinstance(self.acp_command, (list, tuple)) or not self.acp_command:
                raise ValueError("OpenHands acp_command must be a non-empty array of strings")
            if any(not isinstance(part, str) or not part for part in self.acp_command):
                raise ValueError("OpenHands acp_command entries must be non-empty strings")
            object.__setattr__(self, "acp_command", tuple(self.acp_command))
        if not isinstance(self.env, Mapping):
            raise TypeError("OpenHands env must be an object")
        if any(not isinstance(k, str) or not isinstance(v, str) for k, v in self.env.items()):
            raise TypeError("OpenHands env must map strings to strings")
        object.__setattr__(self, "env", MappingProxyType(dict(self.env)))

    @classmethod
    def from_mapping(cls, config: JsonObject) -> "OpenHandsHarnessConfig":
        """Validate a provider SPI mapping without importing ``openhands.sdk``."""
        values = dict(config)
        known = {item.name for item in fields(cls)}
        unknown = sorted(set(values) - known)
        if unknown:
            raise ValueError(f"unknown OpenHands configuration fields: {', '.join(unknown)}")
        if "env" in values and values["env"] is not None:
            if not isinstance(values["env"], Mapping):
                raise TypeError("OpenHands env must be an object")
            values["env"] = dict(values["env"])
        for list_field in ("tools", "acp_command"):
            if list_field in values and values[list_field] is not None:
                if not isinstance(values[list_field], (list, tuple)):
                    raise TypeError(f"OpenHands {list_field} must be an array")
                values[list_field] = tuple(values[list_field])
        return cls(**values)  # type: ignore[arg-type]


__all__ = ["OpenHandsHarnessConfig"]
