"""Shared enums and constants for Data Factory Agent."""

from __future__ import annotations

from enum import Enum


class RunMode(str, Enum):
    FULL_PIPELINE = "full_pipeline"
    DATA_SYNTHESIS = "data_synthesis"
    DATA_INSPECTION = "data_inspection"
    SAMPLE_DEDUPE = "sample_dedupe"
    DATASET_SPLIT = "dataset_split"


VALID_MODES = {m.value for m in RunMode}
DEFAULT_MODE = RunMode.FULL_PIPELINE.value

DEFAULT_SYNC_TIMEOUT_SEC = 300
DEFAULT_TASK_RETENTION_HOURS = 24


class RejectCode(str, Enum):
    INVALID_MODE = "INVALID_MODE"
    MISSING_INPUT = "MISSING_INPUT"
    UNREADABLE_INPUT = "UNREADABLE_INPUT"
    MISSING_FIELD = "MISSING_FIELD"
    CREDENTIAL_REQUIRED = "CREDENTIAL_REQUIRED"


class TaskStatus(str, Enum):
    RUNNING = "running"
    COMPLETED = "completed"


class TaskResult(str, Enum):
    SUCCESS = "success"
    COMPLETED_WITH_ISSUES = "completed_with_issues"
    CANCELLED = "cancelled"
    FAILED = "failed"


# Modes that always need synthesis / inspection LLM at entry.
MODES_NEED_SYNTHESIS_LLM = {RunMode.FULL_PIPELINE.value, RunMode.DATA_SYNTHESIS.value}
MODES_NEED_INSPECTION_LLM = {RunMode.FULL_PIPELINE.value, RunMode.DATA_INSPECTION.value}
# Embedding always required for these modes (similarity runs unconditionally).
MODES_NEED_EMBEDDING = {
    RunMode.FULL_PIPELINE.value,
    RunMode.SAMPLE_DEDUPE.value,
}
# dataset_split: embedding required only when split.enabled=true (L1 §2.1 按需)

CATALOG_REQUIRED_FIELDS = ("intent_name", "intent_description")
SAMPLE_REQUIRED_FIELDS = ("query", "context", "intentlist")
