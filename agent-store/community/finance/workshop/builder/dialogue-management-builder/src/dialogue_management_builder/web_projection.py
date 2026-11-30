"""v2 网页边界：显式命令校验和实际运行状态投影。"""

from __future__ import annotations

from typing import Literal
from pydantic import BaseModel, ConfigDict, Field

from .session_service import SessionService


class CreateSessionCommand(BaseModel):
    model_config = ConfigDict(extra="forbid")
    scenario_id: str = Field(min_length=1, max_length=120)
    mode: Literal["strict", "autonomous"]


class TurnCommand(BaseModel):
    model_config = ConfigDict(extra="forbid")
    operation_id: str = Field(pattern=r"^[A-Za-z0-9_-]{3,128}$")
    expected_revision: int = Field(strict=True, ge=0)
    utterance: str = Field(strict=True, min_length=1, max_length=4000)


class WebProjection:
    def __init__(self, service: SessionService):
        self.service = service

    def scenarios(self) -> dict:
        return {
            "scenarios": [
                {
                    "scenario_id": s["scenario_id"],
                    "title": s["title"],
                    "description": s["description"],
                    "version": s["version"],
                    "data_marker": s["data_marker"],
                }
                for s in self.service.scenarios.values()
            ],
            "model": {
                "configured": self.service.model is not None,
                "name": self.service.model.model if self.service.model else None,
            },
            "scope": "reference-synthetic-single-process",
        }

    def get(self, session_id: str) -> dict:
        return self.service.store.get(session_id).model_dump(mode="json")

    def sessions(self) -> dict:
        return {"sessions": self.service.store.list()}

    def create(self, payload: dict) -> dict:
        command = CreateSessionCommand.model_validate(payload)
        return self.service.create(command.scenario_id, command.mode)

    def turn(self, session_id: str, payload: dict) -> dict:
        command = TurnCommand.model_validate(payload)
        return self.service.turn(session_id, **command.model_dump())
