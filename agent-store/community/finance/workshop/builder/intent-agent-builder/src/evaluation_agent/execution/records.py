"""执行记录、进度事件与 Run 结果模型。

基础执行信息始终记录：样本与请求关联、最终响应（脱敏摘要）、耗时、错误分类。
三类结果（业务错误、技术失败、未执行）分别统计，不共用成功分母。
记录与事件不含完整 Query、Prompt、模型推理、凭据或服务端绝对路径。
"""

from __future__ import annotations

from enum import Enum
from typing import Literal

from finance_builder_base.contracts import ContractModel, ErrorDetail
from finance_builder_base.evaluation.models import EvaluationConclusion
from pydantic import Field


class ResultCategory(str, Enum):
    """样本结果分类：三类失败/未执行分别统计，不共用分母。"""

    EXECUTED = "executed"
    BUSINESS_ERROR = "business_error"
    TECHNICAL_FAILURE = "technical_failure"
    NOT_EXECUTED = "not_executed"


class ExecutionRecord(ContractModel):
    """逐样本基础执行信息（写入工作区 evaluations/ 的复核证据）。"""

    run_id: str = Field(min_length=1)
    testset_id: str = Field(min_length=1)
    sample_id: str = Field(min_length=1)
    context_id: str = Field(min_length=1)
    task_id: str | None = None
    category: ResultCategory
    matched: bool | None = None
    predicted_labels: tuple[str, ...] | None = None
    no_match: bool | None = None
    latency_ms: float = Field(ge=0)
    attempts: int = Field(ge=0)
    error: ErrorDetail | None = None
    response_excerpt: str = ""


class ProgressEvent(ContractModel):
    """本地聚合的进度事件：当前测试集、已完成/总量（不含样本文本内容）。"""

    kind: Literal["sample", "heartbeat"]
    run_id: str = Field(min_length=1)
    testset_id: str = Field(min_length=1)
    testset_completed: int = Field(ge=0)
    testset_total: int = Field(ge=0)
    run_completed: int = Field(ge=0)
    run_total: int = Field(ge=0)


class TestsetTally(ContractModel):
    """单测试集分类计数：三类结果分别统计，分母分离。"""

    testset_id: str = Field(min_length=1)
    total: int = Field(ge=0)
    executed: int = Field(ge=0)
    matched: int = Field(ge=0)
    mismatched: int = Field(ge=0)
    business_error: int = Field(ge=0)
    technical_failure: int = Field(ge=0)
    not_executed: int = Field(ge=0)


class RunOutcome(ContractModel):
    """一次 Evaluation Run 的执行结果。

    FEAT-002 字段（run_id 至 records_path）语义不变；FEAT-003 起在执行完成
    后增量填充指标/验收/报告产物字段（全部为 additive 可选字段）。
    """

    run_id: str = Field(min_length=1)
    snapshot_id: str = Field(min_length=1)
    cancelled: bool = False
    tallies: tuple[TestsetTally, ...]
    records: tuple[ExecutionRecord, ...]
    snapshot_path: str = Field(min_length=1)
    records_path: str = Field(min_length=1)
    # ---- FEAT-003 增量字段（报告产物与终态结论）----
    completed: bool | None = None
    conclusion: EvaluationConclusion | None = None
    result_path: str | None = None
    report_path: str | None = None
    report_summary_path: str | None = None
    final_text: str | None = None
