"""Evaluation Report 自然语言最终结论（FEAT-003 T003）。

终态文本只含结论、关键指标、未执行项与 Result/Report 的工作区相对路径；
不含服务端绝对路径、完整 Query、用户原文、Prompt 或模型推理。指标展示
保留 4 位小数；不可计算的指标标注原因，不以零值呈现。
"""

from __future__ import annotations

from finance_builder_base.contracts import sanitize_public_text
from finance_builder_base.evaluation.models import EvaluationConclusion

from evaluation_agent.acceptance import AcceptanceOutcome
from evaluation_agent.metrics import TestsetMetrics

CONCLUSION_LABELS = {
    EvaluationConclusion.PASSED: "达标",
    EvaluationConclusion.FAILED: "未达标",
    EvaluationConclusion.INDETERMINATE: "无法判定",
    EvaluationConclusion.CANCELLED: "无法判定（Run 已取消）",
}


def format_metric_value(value: float | None) -> str:
    """指标展示位固定 4 位小数；不可计算不伪装成数值。"""
    return "不可计算" if value is None else f"{value:.4f}"


def build_final_text(
    *,
    run_id: str,
    cancelled: bool,
    testset_metrics: tuple[TestsetMetrics, ...],
    acceptance: AcceptanceOutcome,
    result_path: str,
    report_path: str,
) -> str:
    """组装自然语言最终结论（公共安全文本）。"""
    conclusion_label = CONCLUSION_LABELS[acceptance.conclusion]
    if acceptance.completed:
        lines = [f"评测已完成（run_id={run_id}）。整体结论：{conclusion_label}。"]
    else:
        state = "已取消" if cancelled else "未执行完"
        lines = [
            f"评测未完成（run_id={run_id}，{state}）。整体结论：{conclusion_label}；"
            "以下部分指标仅供参考，不构成完整结论。",
        ]

    lines.append("关键指标：")
    for testset in testset_metrics:
        parts = []
        for metric in testset.metrics:
            rendered = format_metric_value(metric.value)
            if metric.value is None and metric.reason:
                rendered = f"{rendered}（{metric.reason}）"
            else:
                rendered = f"{rendered}（{metric.numerator}/{metric.denominator}）"
            parts.append(f"{metric.name} {rendered}")
        lines.append(f"- 测试集 {testset.testset_id}：" + "、".join(parts) + "。")

    unexecuted = [
        f"测试集 {testset.testset_id} {testset.not_executed} 个样本未执行"
        for testset in testset_metrics
        if testset.not_executed
    ]
    if unexecuted:
        lines.append("未执行项：" + "；".join(unexecuted) + "。")
    else:
        lines.append("未执行项：无。")

    lines.append(f"Evaluation Result：{result_path}；Evaluation Report：{report_path}。")
    return sanitize_public_text("\n".join(lines))
