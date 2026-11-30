"""Minimal domain records for FEAT-001."""

from __future__ import annotations

from dataclasses import asdict, dataclass
from typing import Any


def _required(data: dict[str, Any], key: str) -> Any:
    try:
        return data[key]
    except KeyError as exc:
        raise ValueError(f"missing required field: {key}") from exc


@dataclass(frozen=True, slots=True)
class IntentRecord:
    """One Intent row after file-format normalization."""

    intent_name: str
    intent_description: str
    layer: str

    def to_dict(self) -> dict[str, str]:
        return asdict(self)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> IntentRecord:
        return cls(
            intent_name=str(_required(data, "intent_name")),
            intent_description=str(_required(data, "intent_description")),
            layer=str(_required(data, "layer")),
        )


@dataclass(frozen=True, slots=True)
class TaskRecord:
    """The first persisted snapshot of an Intent ingestion task."""

    work_id: str
    status: str
    materials: dict[str, dict[str, str]]
    input_version_ref: str
    completeness_summary: dict[str, Any]
    task_description: str | None
    created_at: str
    current_input_version: int = 1
    current_baseline: int = 1
    stop_reason: str | None = None
    updated_at: str | None = None

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> TaskRecord:
        materials: dict[str, dict[str, str]] = {}
        for name, details in dict(_required(data, "materials")).items():
            normalized_details: dict[str, str] = {}
            for key, value in details.items():
                normalized_details[str(key)] = str(value)
            materials[str(name)] = normalized_details

        return cls(
            work_id=str(_required(data, "work_id")),
            status=str(_required(data, "status")),
            materials=materials,
            input_version_ref=str(_required(data, "input_version_ref")),
            completeness_summary=dict(_required(data, "completeness_summary")),
            task_description=(None if data.get("task_description") is None else str(data.get("task_description"))),
            created_at=str(_required(data, "created_at")),
            current_input_version=int(data.get("current_input_version", 1)),
            current_baseline=int(data.get("current_baseline", 1)),
            stop_reason=(None if data.get("stop_reason") is None else str(data.get("stop_reason"))),
            updated_at=(None if data.get("updated_at") is None else str(data.get("updated_at"))),
        )


@dataclass(frozen=True, slots=True)
class InputVersion:
    """One immutable normalized Intent snapshot."""

    version: int
    intent_ref: str
    parent_version: int | None
    created_at: str

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> InputVersion:
        return cls(
            version=int(_required(data, "version")),
            intent_ref=str(_required(data, "intent_ref")),
            parent_version=(None if data.get("parent_version") is None else int(data.get("parent_version"))),
            created_at=str(_required(data, "created_at")),
        )


@dataclass(frozen=True, slots=True)
class AcceptanceBaseline:
    """The Layer principles and Agent configuration used for a review."""

    version: int
    layer_principles_ref: str
    agent_config_ref: str
    parent_baseline: int | None
    created_at: str

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> AcceptanceBaseline:
        return cls(
            version=int(_required(data, "version")),
            layer_principles_ref=str(_required(data, "layer_principles_ref")),
            agent_config_ref=str(_required(data, "agent_config_ref")),
            parent_baseline=(None if data.get("parent_baseline") is None else int(data.get("parent_baseline"))),
            created_at=str(_required(data, "created_at")),
        )


@dataclass(frozen=True, slots=True)
class ReviewRound:
    """A persisted check result bound to one input and one baseline."""

    round_number: int
    input_version: int
    baseline: int
    status: str
    result: dict[str, Any]
    created_at: str

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> ReviewRound:
        return cls(
            round_number=int(_required(data, "round_number")),
            input_version=int(_required(data, "input_version")),
            baseline=int(_required(data, "baseline")),
            status=str(_required(data, "status")),
            result=dict(_required(data, "result")),
            created_at=str(_required(data, "created_at")),
        )


@dataclass(frozen=True, slots=True)
class UserDecision:
    """A user judgement or supplemental note bound to current evidence."""

    decision_id: str
    finding_id: str | None
    decision: str
    note: str
    input_version: int
    baseline: int
    created_at: str

    def __post_init__(self) -> None:
        if self.decision not in {"confirm", "reject", "note"}:
            raise ValueError("decision must be confirm, reject, or note")
        if self.decision != "note" and not self.finding_id:
            raise ValueError("confirm or reject decision requires a finding_id")
        if not self.note.strip():
            raise ValueError("decision note must be non-empty")

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> UserDecision:
        return cls(
            decision_id=str(_required(data, "decision_id")),
            finding_id=(None if data.get("finding_id") is None else str(data.get("finding_id"))),
            decision=str(_required(data, "decision")),
            note=str(_required(data, "note")),
            input_version=int(_required(data, "input_version")),
            baseline=int(_required(data, "baseline")),
            created_at=str(_required(data, "created_at")),
        )


@dataclass(frozen=True, slots=True)
class TaskState:
    """Complete recoverable state returned by resume operations."""

    task: TaskRecord
    input_versions: tuple[InputVersion, ...]
    baselines: tuple[AcceptanceBaseline, ...]
    review_rounds: tuple[ReviewRound, ...]
    decisions: tuple[UserDecision, ...]


@dataclass(frozen=True, slots=True)
class InputIssue(Exception):
    """A user-actionable material or task lookup problem."""

    material: str
    location: str
    reason: str
    action: str

    def __post_init__(self) -> None:
        Exception.__init__(self, self.reason)

    def to_dict(self) -> dict[str, str]:
        return asdict(self)
