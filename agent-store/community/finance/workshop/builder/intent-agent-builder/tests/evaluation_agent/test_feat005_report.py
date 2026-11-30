"""FEAT-005：finalize/report 的开关接线与产物契约。"""

from __future__ import annotations

import json

from evaluation_agent.execution import (
    ExecutionRecord,
    ResultCategory,
    RunOutcome,
)
from evaluation_agent.execution import (
    TestsetTally as EvaluationTestsetTally,
)
from evaluation_agent.execution.finalize import finalize_run
from evaluation_agent.input.models import (
    AcceptanceRuleSet,
    AgentUnderTest,
    AnalysisSwitches,
    EvaluationSample,
    ExecutionConstraints,
    IntentCatalog,
    IntentDefinition,
    MaterialSource,
    MetricCondition,
)
from evaluation_agent.input.models import (
    TestSet as EvaluationTestSet,
)
from evaluation_agent.input.snapshot import (
    EvaluationSnapshot,
)
from evaluation_agent.input.snapshot import (
    TestsetSnapshot as EvaluationTestsetSnapshot,
)


def _snapshot(*, enabled: bool) -> EvaluationSnapshot:
    testset = EvaluationTestsetSnapshot(
        testset_id="ts-report",
        version="v1",
        digest="0" * 64,
        testset=EvaluationTestSet(
            testset_id="ts-report",
            version="v1",
            samples=(
                EvaluationSample(sample_id="s1", query="secret one", expected_intents=("A",)),
                EvaluationSample(sample_id="s2", query="secret two", expected_intents=("A",)),
            ),
        ),
    )
    return EvaluationSnapshot(
        snapshot_id=f"snapshot-{'on' if enabled else 'off'}",
        agent=AgentUnderTest(
            agent_id="intent-agent",
            source=MaterialSource(kind="workspace-path", locator="agents/intent-agent"),
        ),
        target_endpoint="http://127.0.0.1:9999",
        testsets=(testset,),
        intent_catalog=IntentCatalog(version="v1", intents=(IntentDefinition(name="A"), IntentDefinition(name="B"))),
        intent_catalog_digest="1" * 64,
        rules=AcceptanceRuleSet(
            conditions=(MetricCondition(testset_id="ts-report", metric="accuracy", operator=">=", threshold=0.5),)
        ),
        switches=AnalysisSwitches(badcase_analysis=enabled),
        constraints=ExecutionConstraints(),
    )


def _outcome(snapshot: EvaluationSnapshot, *, run_id: str) -> RunOutcome:
    records = (
        ExecutionRecord(
            run_id=run_id,
            testset_id="ts-report",
            sample_id="s1",
            context_id="ctx-1",
            category=ResultCategory.EXECUTED,
            matched=True,
            predicted_labels=("A",),
            no_match=False,
            latency_ms=1.0,
            attempts=1,
        ),
        ExecutionRecord(
            run_id=run_id,
            testset_id="ts-report",
            sample_id="s2",
            context_id="ctx-2",
            category=ResultCategory.EXECUTED,
            matched=False,
            predicted_labels=("B",),
            no_match=False,
            latency_ms=1.0,
            attempts=1,
        ),
    )
    return RunOutcome(
        run_id=run_id,
        snapshot_id=snapshot.snapshot_id,
        tallies=(
            EvaluationTestsetTally(
                testset_id="ts-report",
                total=2,
                executed=2,
                matched=1,
                mismatched=1,
                business_error=0,
                technical_failure=0,
                not_executed=0,
            ),
        ),
        records=records,
        snapshot_path=f"evaluations/{run_id}/snapshot.json",
        records_path=f"evaluations/{run_id}/records.jsonl",
    )


def test_enabled_analysis_is_written_to_summary_and_markdown(tmp_path):
    snapshot = _snapshot(enabled=True)
    outcome = finalize_run(
        outcome=_outcome(snapshot, run_id="run-analysis-on"),
        snapshot=snapshot,
        workspace_root=tmp_path,
    )

    summary = json.loads((tmp_path / outcome.report_summary_path).read_text(encoding="utf-8"))
    report = (tmp_path / outcome.report_path).read_text(encoding="utf-8")
    analysis = summary["badcase_analysis"]["testsets"][0]
    assert analysis["error_distribution"]["wrong_route"] == 1
    assert analysis["confusion_pairs"] == [{"expected_intent": "A", "predicted_intent": "B", "count": 1}]
    assert "## Bad Case 类别级分析" in report
    assert "A → B：1" in report
    assert "FEAT-005" not in report


def test_disabled_analysis_is_completely_omitted(tmp_path):
    snapshot = _snapshot(enabled=False)
    outcome = finalize_run(
        outcome=_outcome(snapshot, run_id="run-analysis-off"),
        snapshot=snapshot,
        workspace_root=tmp_path,
    )

    summary = json.loads((tmp_path / outcome.report_summary_path).read_text(encoding="utf-8"))
    report = (tmp_path / outcome.report_path).read_text(encoding="utf-8")
    assert "badcase_analysis" not in summary
    assert "Bad Case" not in report
    assert "FEAT-005" not in report
    assert "历史比较" in report
    assert "## 指标" in report
    assert "## 验收规则与结论" in report
