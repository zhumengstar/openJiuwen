"""待测 Agent 执行：逐样本调用、执行约束、错误分类、进度与取消。"""

from evaluation_agent.execution.engine import (
    DEFAULT_HEARTBEAT_SECONDS,
    RECORDS_RELATIVE_PATH,
    SNAPSHOT_RELATIVE_PATH,
    EvaluationRunEngine,
    new_run_id,
)
from evaluation_agent.execution.finalize import finalize_run
from evaluation_agent.execution.records import (
    ExecutionRecord,
    ProgressEvent,
    ResultCategory,
    RunOutcome,
    TestsetTally,
)

__all__ = [
    "DEFAULT_HEARTBEAT_SECONDS",
    "RECORDS_RELATIVE_PATH",
    "SNAPSHOT_RELATIVE_PATH",
    "EvaluationRunEngine",
    "ExecutionRecord",
    "ProgressEvent",
    "ResultCategory",
    "RunOutcome",
    "TestsetTally",
    "finalize_run",
    "new_run_id",
]
