"""Evaluation Result/Report 写入（FEAT-003 T003）。

产物布局（多次 Run 写入独立子目录，互不覆盖）：

- Result：``evaluations/{run_id}/result.jsonl``——逐样本结果行（kind=sample）
  + 汇总行（kind=summary：指标、生效规则、各条件判断、整体结论、完成度）；
- Report：``reports/{run_id}/report.md``（Markdown）与
  ``reports/{run_id}/summary.json``（附属 JSON 摘要）。

脱敏纪律：只记录样本标识、真实与预测标签、指标、错误分类与脱敏证据；不写
完整 Query、用户原文、Prompt 或模型内部推理；不提供完整样本文本导出能力；
产物中不出现服务端绝对路径（动态文本一律经 ``sanitize_public_text``）。
Bad Case 类别级分析仅在显式开关开启时输出；历史比较仍保留后续版本说明。
"""

from __future__ import annotations

import json
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from finance_builder_base.contracts import ContractModel, sanitize_public_text
from finance_builder_base.runtime import resolve_workspace_path
from pydantic import Field

from evaluation_agent.acceptance import AcceptanceOutcome
from evaluation_agent.analysis import BadCaseAnalysis
from evaluation_agent.execution.records import (
    ExecutionRecord,
    ResultCategory,
    RunOutcome,
)
from evaluation_agent.input.snapshot import EvaluationSnapshot
from evaluation_agent.metrics import TestsetMetrics
from evaluation_agent.report.text import CONCLUSION_LABELS, format_metric_value

RESULT_RELATIVE_PATH = "evaluations/{run_id}/result.jsonl"
REPORT_RELATIVE_PATH = "reports/{run_id}/report.md"
REPORT_SUMMARY_RELATIVE_PATH = "reports/{run_id}/summary.json"

HISTORY_PLACEHOLDER = "历史比较：由后续版本（FEAT-007）提供，本期不产出该章节内容。"


class ReportArtifacts(ContractModel):
    """一次 Run 的报告产物（工作区相对路径）。"""

    result_path: str = Field(min_length=1)
    report_path: str = Field(min_length=1)
    report_summary_path: str = Field(min_length=1)


def _write_workspace_text(workspace_root: Path, relative_path: str, content: str) -> None:
    workspace_root.mkdir(parents=True, exist_ok=True)
    path = resolve_workspace_path(workspace_root, relative_path, must_exist=False)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")


def _write_workspace_json(workspace_root: Path, relative_path: str, payload: Any) -> None:
    _write_workspace_text(
        workspace_root,
        relative_path,
        json.dumps(payload, ensure_ascii=False, indent=2) + "\n",
    )


def _public(value: str) -> str:
    return sanitize_public_text(value)


def _serialized_metrics(
    testset_metrics: tuple[TestsetMetrics, ...],
) -> list[dict[str, Any]]:
    """Flatten per-testset metrics without a nested comprehension."""
    serialized: list[dict[str, Any]] = []
    for testset in testset_metrics:
        for metric in testset.metrics:
            serialized.append(metric.model_dump(mode="json"))
    return serialized


# ------------------------------------------------------------------ Result


def _sample_line(record: ExecutionRecord, expected_intents: tuple[str, ...]) -> dict[str, Any]:
    """逐样本结果行：样本标识、真实与预测标签、分类与脱敏错误（无原文）。"""
    line: dict[str, Any] = {
        "kind": "sample",
        "run_id": record.run_id,
        "testset_id": record.testset_id,
        "sample_id": record.sample_id,
        "category": record.category.value,
        "matched": record.matched,
        "expected_intents": list(expected_intents),
        "predicted_labels": (list(record.predicted_labels) if record.predicted_labels is not None else None),
        "no_match": record.no_match,
        "latency_ms": record.latency_ms,
        "attempts": record.attempts,
        "error": None,
    }
    if record.error is not None:
        line["error"] = {
            "code": record.error.code,
            "message": _public(record.error.message),
        }
    return line


def _summary_line(
    outcome: RunOutcome,
    testset_metrics: tuple[TestsetMetrics, ...],
    acceptance: AcceptanceOutcome,
) -> dict[str, Any]:
    return {
        "kind": "summary",
        "run_id": outcome.run_id,
        "snapshot_id": outcome.snapshot_id,
        "cancelled": outcome.cancelled,
        "completed": acceptance.completed,
        "completion_note": acceptance.completion_note,
        "conclusion": acceptance.conclusion.value,
        "testsets": [
            {
                "testset_id": testset.testset_id,
                "total": testset.total,
                "executed": testset.executed,
                "matched": testset.matched,
                "mismatched": testset.mismatched,
                "business_error": testset.business_error,
                "technical_failure": testset.technical_failure,
                "not_executed": testset.not_executed,
            }
            for testset in testset_metrics
        ],
        "metrics": _serialized_metrics(testset_metrics),
        "rules_trace": acceptance.rules_trace.model_dump(mode="json"),
        "condition_judgments": [judgment.model_dump(mode="json") for judgment in acceptance.condition_judgments],
    }


def write_result(
    workspace_root: Path,
    outcome: RunOutcome,
    snapshot: EvaluationSnapshot,
    testset_metrics: tuple[TestsetMetrics, ...],
    acceptance: AcceptanceOutcome,
) -> str:
    """写 Evaluation Result（JSONL：逐样本结果 + 汇总段），返回相对路径。"""
    # sample_id 仅在单个测试集内唯一：真实标签一律以 (testset_id, sample_id)
    # 复合键查找，避免跨测试集复用同一 sample_id 时互相覆盖。
    expected_by_sample: dict[tuple[str, str], tuple[str, ...]] = {}
    for testset in snapshot.testsets:
        for sample in testset.testset.samples:
            expected_by_sample[(testset.testset_id, sample.sample_id)] = sample.expected_intents
    lines = [
        _sample_line(record, expected_by_sample.get((record.testset_id, record.sample_id), ()))
        for record in outcome.records
    ]
    lines.append(_summary_line(outcome, testset_metrics, acceptance))
    relative_path = RESULT_RELATIVE_PATH.format(run_id=outcome.run_id)
    content = "".join(json.dumps(line, ensure_ascii=False) + "\n" for line in lines)
    _write_workspace_text(workspace_root, relative_path, content)
    return relative_path


# ------------------------------------------------------------------ Report


def _anomaly_lines(outcome: RunOutcome, category: ResultCategory) -> list[str]:
    lines = []
    for record in outcome.records:
        if record.category is not category:
            continue
        code = record.error.code if record.error is not None else "unknown"
        lines.append(f"  - {record.testset_id}/{record.sample_id}（{code}）")
    return lines


def _unexecuted_lines(outcome: RunOutcome) -> list[str]:
    return [
        f"  - {record.testset_id}/{record.sample_id}"
        for record in outcome.records
        if record.category is ResultCategory.NOT_EXECUTED
    ]


def _render_report_markdown(
    outcome: RunOutcome,
    snapshot: EvaluationSnapshot,
    testset_metrics: tuple[TestsetMetrics, ...],
    acceptance: AcceptanceOutcome,
    badcase_analysis: BadCaseAnalysis | None = None,
) -> str:
    agent = snapshot.agent
    conclusion_label = CONCLUSION_LABELS[acceptance.conclusion]
    lines: list[str] = [
        f"# Evaluation Report（run_id={outcome.run_id}）",
        "",
        "## 身份",
        "",
        f"- 待测 Agent：{_public(agent.agent_id)}"
        f"（来源：{agent.source.kind} {_public(agent.source.locator or agent.source.name or '')}）",
        f"- 输入快照：{outcome.snapshot_id}",
        f"- 标准 Intent 清单摘要：sha256:{snapshot.intent_catalog_digest[:16]}",
        "- 测试集：",
    ]
    for testset in snapshot.testsets:
        lines.append(
            f"  - {testset.testset_id}（版本 {_public(testset.version)}，"
            f"摘要 sha256:{testset.digest[:16]}，样本 {len(testset.testset.samples)} 个）"
        )

    status = "已完成" if acceptance.completed else ("未完成（已取消）" if outcome.cancelled else "未完成（未执行完）")
    lines += [
        "",
        "## 完成度",
        "",
        f"- 评测技术状态：{status}" + ("；“未达标”为业务结论，不属于执行级技术失败" if acceptance.completed else ""),
        f"- 完成度说明：{acceptance.completion_note}",
        "- 逐测试集：",
    ]
    for testset in testset_metrics:
        lines.append(
            f"  - {testset.testset_id}：已执行 {testset.executed}/{testset.total}"
            f"（业务错误 {testset.business_error}，技术失败 {testset.technical_failure}，"
            f"未执行 {testset.not_executed}）"
        )
    if not acceptance.completed:
        lines.append("- 部分指标仅供参考，与完整结论明确区分；未完成 Run 不得判为达标。")

    lines += ["", "## 指标（含分母，展示位 4 位小数）", ""]
    for testset in testset_metrics:
        lines += [
            f"### 测试集 {testset.testset_id}",
            "",
            "| 指标 | 数值 | 分子 | 分母 | 说明 |",
            "| --- | --- | --- | --- | --- |",
        ]
        for metric in testset.metrics:
            note = metric.reason or ""
            lines.append(
                f"| {metric.name} | {format_metric_value(metric.value)} "
                f"| {metric.numerator} | {metric.denominator} | {note} |"
            )
        lines.append("")

    trace = acceptance.rules_trace
    adjustment = f"有（任务规则版本 {trace.task_adjustment_version}）" if trace.task_adjusted else "无（使用默认规则）"
    lines += [
        "## 验收规则与结论",
        "",
        f"- 默认规则版本：{trace.default_version}",
        f"- 任务级调整：{adjustment}",
        f"- 最终生效规则：版本 {trace.effective.version}，组合逻辑 {trace.effective.logic}",
        "- 逐条件判断：",
    ]
    for judgment in acceptance.condition_judgments:
        condition = f"{judgment.testset_id}.{judgment.metric} {judgment.operator.value} {judgment.threshold}"
        if judgment.result is None:
            verdict = f"无法判定（{judgment.reason or '被引用指标不可计算'}）"
            value = "不可计算"
        else:
            verdict = "满足" if judgment.result else "不满足"
            value = format_metric_value(judgment.metric_value)
        lines.append(f"  - {condition}：指标值 {value} → {verdict}")
    lines += ["", f"- 整体结论：**{conclusion_label}**", ""]

    lines += ["## 异常与未执行项", ""]
    for label, category in (
        ("业务错误", ResultCategory.BUSINESS_ERROR),
        ("技术失败", ResultCategory.TECHNICAL_FAILURE),
    ):
        anomalies = _anomaly_lines(outcome, category)
        lines.append(f"- {label}（{len(anomalies)}）：")
        lines.extend(anomalies or ["  - 无"])
    unexecuted = _unexecuted_lines(outcome)
    lines.append(f"- 未执行（{len(unexecuted)}）：")
    lines.extend(unexecuted or ["  - 无"])

    if badcase_analysis is not None:
        lines += ["", "## Bad Case 类别级分析", ""]
        for testset in badcase_analysis.testsets:
            lines += [f"### 测试集 {_public(testset.testset_id)}", ""]
            lines += [
                "| Intent | TP | FP | FN | Precision | Recall | F1 | 错误数 | 说明 |",
                "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |",
            ]
            for intent in testset.intents:
                reasons: list[str] = []
                for reason in (
                    intent.precision_reason,
                    intent.recall_reason,
                    intent.f1_reason,
                ):
                    if reason is not None:
                        reasons.append(reason)
                note = "；".join(reasons)
                lines.append(
                    f"| {_public(intent.intent)} | {intent.true_positive} "
                    f"| {intent.false_positive} | {intent.false_negative} "
                    f"| {format_metric_value(intent.precision)} "
                    f"| {format_metric_value(intent.recall)} "
                    f"| {format_metric_value(intent.f1)} | {intent.error_count} "
                    f"| {_public(note)} |"
                )
            if not testset.intents:
                lines.append(
                    "| 无类别证据 | 0 | 0 | 0 | 不可计算 | 不可计算 | 不可计算 | 0 | 没有已执行的类别标签证据 |"
                )
            lines += ["", "- 有向混淆对："]
            lines.extend(
                [
                    f"  - {_public(pair.expected_intent)} → {_public(pair.predicted_intent)}：{pair.count}"
                    for pair in testset.confusion_pairs
                ]
                or ["  - 无"]
            )
            distribution = testset.error_distribution
            lines += [
                "- 错误分布：",
                f"  - no_match：{distribution.no_match}",
                f"  - wrong_route：{distribution.wrong_route}",
                f"  - business_error：{distribution.business_error}",
                f"  - technical_failure：{distribution.technical_failure}",
                "",
            ]

    lines += [
        "",
        "## 历史比较说明",
        "",
        f"- {HISTORY_PLACEHOLDER}",
        "",
    ]
    return _public("\n".join(lines))


@dataclass
class SummaryPayloadInput:
    outcome: object
    snapshot: object
    testset_metrics: object
    acceptance: object
    result_path: str
    report_path: str
    badcase_analysis: object = None


@dataclass
class WriteReportInput:
    workspace_root: object
    outcome: object
    snapshot: object
    testset_metrics: object
    acceptance: object
    result_path: object
    badcase_analysis: object = None


@dataclass
class WriteRunReportsInput:
    workspace_root: object
    outcome: object
    snapshot: object
    testset_metrics: object
    acceptance: object
    badcase_analysis: object = None


def _summary_payload(inp: SummaryPayloadInput) -> dict[str, Any]:
    outcome = inp.outcome
    snapshot = inp.snapshot
    testset_metrics = inp.testset_metrics
    acceptance = inp.acceptance
    result_path = inp.result_path
    report_path = inp.report_path
    badcase_analysis = inp.badcase_analysis
    payload = {
        "run_id": outcome.run_id,
        "snapshot_id": outcome.snapshot_id,
        "agent": {
            "agent_id": snapshot.agent.agent_id,
            "source": snapshot.agent.source.model_dump(mode="json"),
        },
        "testsets": [
            {
                "testset_id": testset.testset_id,
                "version": testset.version,
                "digest": testset.digest,
            }
            for testset in snapshot.testsets
        ],
        "intent_catalog_digest": snapshot.intent_catalog_digest,
        "cancelled": outcome.cancelled,
        "completed": acceptance.completed,
        "completion_note": acceptance.completion_note,
        "conclusion": acceptance.conclusion.value,
        "metrics": _serialized_metrics(testset_metrics),
        "rules_trace": acceptance.rules_trace.model_dump(mode="json"),
        "condition_judgments": [judgment.model_dump(mode="json") for judgment in acceptance.condition_judgments],
        "anomalies": {
            "business_error": [
                f"{record.testset_id}/{record.sample_id}"
                for record in outcome.records
                if record.category is ResultCategory.BUSINESS_ERROR
            ],
            "technical_failure": [
                f"{record.testset_id}/{record.sample_id}"
                for record in outcome.records
                if record.category is ResultCategory.TECHNICAL_FAILURE
            ],
        },
        "not_executed": [
            f"{record.testset_id}/{record.sample_id}"
            for record in outcome.records
            if record.category is ResultCategory.NOT_EXECUTED
        ],
        "result_path": result_path,
        "report_path": report_path,
    }
    if badcase_analysis is not None:
        payload["badcase_analysis"] = badcase_analysis.model_dump(mode="json")
    return payload


def write_report(inp: WriteReportInput) -> tuple[str, str]:
    """写 Evaluation Report（Markdown + 附属 JSON 摘要），返回相对路径对。"""
    workspace_root = inp.workspace_root
    outcome = inp.outcome
    snapshot = inp.snapshot
    testset_metrics = inp.testset_metrics
    acceptance = inp.acceptance
    result_path = inp.result_path
    badcase_analysis = inp.badcase_analysis
    report_path = REPORT_RELATIVE_PATH.format(run_id=outcome.run_id)
    summary_path = REPORT_SUMMARY_RELATIVE_PATH.format(run_id=outcome.run_id)
    markdown = _render_report_markdown(outcome, snapshot, testset_metrics, acceptance, badcase_analysis)
    _write_workspace_text(workspace_root, report_path, markdown)
    _write_workspace_json(
        workspace_root,
        summary_path,
        _summary_payload(
            SummaryPayloadInput(
                outcome,
                snapshot,
                testset_metrics,
                acceptance,
                result_path,
                report_path,
                badcase_analysis,
            )
        ),
    )
    return report_path, summary_path


def write_run_reports(inp: WriteRunReportsInput) -> ReportArtifacts:
    """写 Result 与 Report 全部产物（独立 Run 子目录）。"""
    workspace_root = inp.workspace_root
    outcome = inp.outcome
    snapshot = inp.snapshot
    testset_metrics = inp.testset_metrics
    acceptance = inp.acceptance
    badcase_analysis = inp.badcase_analysis
    result_path = write_result(workspace_root, outcome, snapshot, testset_metrics, acceptance)
    report_path, summary_path = write_report(
        WriteReportInput(
            workspace_root,
            outcome,
            snapshot,
            testset_metrics,
            acceptance,
            result_path,
            badcase_analysis,
        )
    )
    return ReportArtifacts(
        result_path=result_path,
        report_path=report_path,
        report_summary_path=summary_path,
    )
