"""Per-task runtime state shared with openjiuwen Workflow nodes.

Stage nodes do not hard-code the next stage; the Workflow graph owns edges.
Reserved fields support a future synth↔inspect loop without reshaping nodes.
"""

from __future__ import annotations

import threading
from dataclasses import dataclass, field
from typing import Any

from data_factory.context import TaskContext

_lock = threading.RLock()
_RUNTIMES: dict[str, WorkflowRuntime] = {}


@dataclass
class WorkflowRuntime:
    ctx: TaskContext
    issues: list[dict[str, Any]] = field(default_factory=list)
    stop_downstream: bool = False
    cancelled: bool = False
    error: BaseException | None = None
    # Reserved for post-V0 synth↔inspect loop (unused in V0 DAG).
    iteration: int = 0
    max_iterations: int = 1
    engine: str = "openjiuwen.workflow"


def register_runtime(rt: WorkflowRuntime) -> None:
    with _lock:
        _RUNTIMES[rt.ctx.task_id] = rt


def get_runtime(task_id: str) -> WorkflowRuntime:
    with _lock:
        rt = _RUNTIMES.get(task_id)
    if rt is None:
        raise KeyError(f"workflow runtime not found for task_id={task_id}")
    return rt


def pop_runtime(task_id: str) -> WorkflowRuntime | None:
    with _lock:
        return _RUNTIMES.pop(task_id, None)
