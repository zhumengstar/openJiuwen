"""FEAT-003 增量接线：执行完成后串联指标 → 验收 → 报告 → 自然语言终态。

遵循 base ``EvaluationEngine`` 的固定循环语义（执行 → 指标 → 验收 → 报告），
在 FEAT-002 执行引擎产出 ``RunOutcome`` 之后追加收尾步骤；不改变 FEAT-002
已验证的样本执行、取消与记录语义（增量字段全部为 additive）。
"""

from __future__ import annotations

from pathlib import Path

from evaluation_agent.acceptance import evaluate_acceptance
from evaluation_agent.analysis import compute_badcase_analysis
from evaluation_agent.execution.records import RunOutcome
from evaluation_agent.input.snapshot import EvaluationSnapshot
from evaluation_agent.metrics import compute_run_metrics
from evaluation_agent.report import build_final_text, write_run_reports
from evaluation_agent.report.writer import WriteRunReportsInput


def finalize_run(
    *,
    outcome: RunOutcome,
    snapshot: EvaluationSnapshot,
    workspace_root: Path,
) -> RunOutcome:
    """指标 → 验收 → Result/Report 落盘 → 自然语言终态，回填到 RunOutcome。"""
    testset_metrics = compute_run_metrics(snapshot, outcome.records)
    acceptance = evaluate_acceptance(snapshot.rules, testset_metrics, cancelled=outcome.cancelled)
    badcase_analysis = (
        compute_badcase_analysis(snapshot, outcome.records) if snapshot.switches.badcase_analysis else None
    )
    artifacts = write_run_reports(
        WriteRunReportsInput(
            workspace_root,
            outcome,
            snapshot,
            testset_metrics,
            acceptance,
            badcase_analysis=badcase_analysis,
        )
    )

    final_text = build_final_text(
        run_id=outcome.run_id,
        cancelled=outcome.cancelled,
        testset_metrics=testset_metrics,
        acceptance=acceptance,
        result_path=artifacts.result_path,
        report_path=artifacts.report_path,
    )
    return outcome.model_copy(
        update={
            "completed": acceptance.completed,
            "conclusion": acceptance.conclusion,
            "result_path": artifacts.result_path,
            "report_path": artifacts.report_path,
            "report_summary_path": artifacts.report_summary_path,
            "final_text": final_text,
        }
    )
