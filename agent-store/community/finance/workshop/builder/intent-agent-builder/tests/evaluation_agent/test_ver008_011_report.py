"""VER-008~011：Result/Report 落盘、脱敏、未完成 Run 与自然语言终态（FEAT-003 T003/T004）。"""

from __future__ import annotations

import asyncio
import json
import re
import time

from finance_builder_base.evaluation.models import EvaluationConclusion

from evaluation_agent.execution import EvaluationRunEngine, ResultCategory
from evaluation_agent.input import build_snapshot, validate_evaluation_task
from evaluation_agent.invoker import A2ASampleInvoker
from tests.evaluation_agent.fake_target import FakeTargetAgent
from tests.evaluation_agent.feat002_helpers import (
    make_sample,
    make_task_input,
    write_catalog,
    write_testset,
)

FAST = {
    "max_concurrency": 4,
    "sample_timeout_seconds": 5.0,
    "transient_retry_backoff_seconds": 0.05,
}

REDACTION_QUERY = "redaction-report-regression-marker"


def _samples() -> list[dict]:
    return [
        make_sample("s-ok", f"MARK-OK {REDACTION_QUERY}", ["账单查询"]),
        make_sample("s-miss", "MARK-MISS 转账", ["转账"]),
        make_sample("s-nm", "MARK-NM 无关", ["NO_MATCH"]),
        make_sample("s-biz", "MARK-BIZ 业务失败", ["账单查询"]),
    ]


def _behaviors() -> dict:
    return {
        "MARK-OK": {"type": "labels", "labels": ["账单查询"]},
        "MARK-MISS": {"type": "labels", "labels": ["余额查询"]},
        "MARK-NM": {"type": "no_match"},
        "MARK-BIZ": {"type": "fail_task"},
    }


async def _run(
    tmp_path,
    fake,
    samples,
    *,
    run_id,
    constraints=None,
    cancel_event=None,
    events=None,
    heartbeat=5.0,
    acceptance_rules=None,
):
    catalog = write_catalog(tmp_path)
    locator = write_testset(tmp_path, f"ts-{run_id}.json", samples, testset_id="ts-1")
    task = make_task_input(
        fake.rpc_url,
        [locator],
        catalog,
        constraints=constraints or FAST,
        acceptance_rules=acceptance_rules,
    )
    snapshot = await build_snapshot(validate_evaluation_task(task), tmp_path)
    engine = EvaluationRunEngine(
        workspace_root=tmp_path,
        run_id=run_id,
        invoker=A2ASampleInvoker(endpoint_url=fake.rpc_url, run_id=run_id),
        constraints=snapshot.constraints,
        cancel_event=cancel_event,
        on_progress=events.append if events is not None else None,
        heartbeat_seconds=heartbeat,
    )
    return await engine.run(snapshot)


def _read_artifacts(tmp_path, outcome):
    result_text = (tmp_path / outcome.result_path).read_text(encoding="utf-8")
    report_text = (tmp_path / outcome.report_path).read_text(encoding="utf-8")
    summary = json.loads((tmp_path / outcome.report_summary_path).read_text(encoding="utf-8"))
    lines = [json.loads(line) for line in result_text.strip().splitlines()]
    samples = [line for line in lines if line["kind"] == "sample"]
    summary_line = next(line for line in lines if line["kind"] == "summary")
    return result_text, report_text, summary, samples, summary_line


# ------------------------------------------------------------------ VER-008


async def test_ver_008_result_and_report_locations_and_multi_run_isolation(tmp_path):
    """VER-008：Result 写 evaluations/、Report 写 reports/；多 Run 子目录独立。"""
    async with FakeTargetAgent(_behaviors()) as fake:
        outcome_1 = await _run(tmp_path, fake, _samples(), run_id="run-r1")
        outcome_2 = await _run(tmp_path, fake, _samples(), run_id="run-r2")

    assert outcome_1.result_path == "evaluations/run-r1/result.jsonl"
    assert outcome_1.report_path == "reports/run-r1/report.md"
    assert outcome_1.report_summary_path == "reports/run-r1/summary.json"
    for relative in (outcome_1.result_path, outcome_1.report_path, outcome_1.report_summary_path):
        assert (tmp_path / relative).is_file(), relative
    # 多次 Run 独立子目录：两个 Run 的产物互不覆盖。
    assert outcome_2.result_path == "evaluations/run-r2/result.jsonl"
    assert (tmp_path / "evaluations/run-r1/result.jsonl").is_file()
    assert (tmp_path / "reports/run-r2/report.md").is_file()
    text_1 = (tmp_path / outcome_1.result_path).read_text(encoding="utf-8")
    text_2 = (tmp_path / outcome_2.result_path).read_text(encoding="utf-8")
    assert "run-r1" in text_1 and "run-r2" not in text_1
    assert "run-r2" in text_2 and "run-r1" not in text_2

    # Result：逐样本结果 + 汇总段（指标、生效规则、各条件判断、整体结论）。
    _, report_text, summary, samples, summary_line = _read_artifacts(tmp_path, outcome_1)
    assert len(samples) == 4
    assert summary_line["conclusion"] == EvaluationConclusion.FAILED.value
    assert summary_line["completed"] is True
    metric_names = {metric["name"] for metric in summary_line["metrics"]}
    assert metric_names == {"coverage", "accuracy", "precision", "recall", "f1"}
    assert all("denominator" in metric for metric in summary_line["metrics"])
    assert summary_line["rules_trace"]["effective"]["version"]
    assert len(summary_line["condition_judgments"]) == 1

    # Report：待测 Agent 与测试集身份、指标分母、异常与未执行项。
    assert "intent-agent-1" in report_text
    assert "ts-1" in report_text and "v1" in report_text
    assert "| accuracy | 0.6667 | 2 | 3 |" in report_text
    assert "业务错误（1）" in report_text and "s-biz" in report_text
    assert "未执行（0）" in report_text
    assert summary["agent"]["agent_id"] == "intent-agent-1"
    assert summary["testsets"][0]["testset_id"] == "ts-1"
    # Bad Case 默认关闭时完全省略；历史比较仍保留后续版本说明。
    assert "Bad Case" not in report_text and "FEAT-005" not in report_text
    assert "历史比较" in report_text and "本期不产出该章节内容" in report_text


async def test_ver_008_rules_trace_in_report_with_task_adjustment(tmp_path):
    """VER-008/007：报告留痕默认规则版本、任务级调整与最终生效规则。"""
    rules = {
        "version": "task-2.1",
        "logic": "all",
        "conditions": [{"testset_id": "ts-1", "metric": "accuracy", "operator": ">=", "threshold": 0.5}],
    }
    async with FakeTargetAgent(_behaviors()) as fake:
        outcome = await _run(tmp_path, fake, _samples(), run_id="run-trace", acceptance_rules=rules)
    _, report_text, summary, _, summary_line = _read_artifacts(tmp_path, outcome)
    trace = summary_line["rules_trace"]
    assert trace["default_version"] == "default-1.0"
    assert trace["task_adjusted"] is True
    assert trace["task_adjustment_version"] == "task-2.1"
    assert trace["effective"]["version"] == "task-2.1"
    assert "默认规则版本：default-1.0" in report_text
    assert "任务级调整：有（任务规则版本 task-2.1）" in report_text
    assert summary["rules_trace"]["effective"]["conditions"][0]["threshold"] == 0.5
    assert outcome.conclusion is EvaluationConclusion.PASSED


# ------------------------------------------------------------------ VER-009


async def test_ver_009_artifacts_carry_no_query_prompt_or_absolute_path(tmp_path):
    """VER-009：Result/Report 无完整 Query、用户原文、Prompt、模型推理、绝对路径。"""
    async with FakeTargetAgent(_behaviors()) as fake:
        outcome = await _run(tmp_path, fake, _samples(), run_id="run-privacy")
    result_text, report_text, summary, samples, _ = _read_artifacts(tmp_path, outcome)
    summary_text = json.dumps(summary, ensure_ascii=False)

    for surface in (result_text, report_text, summary_text):
        assert REDACTION_QUERY not in surface
        assert "sk-" not in surface
        assert str(tmp_path) not in surface
        assert not re.search(r"[A-Za-z]:[\\/]", surface), "服务端绝对路径不得出现"
        assert "Prompt" not in surface and "prompt" not in surface
    # 不提供完整样本文本导出：逐样本行只有标识/标签/分类，无 query/context 字段。
    for line in samples:
        assert "query" not in line and "context" not in line
        assert set(line) <= {
            "kind",
            "run_id",
            "testset_id",
            "sample_id",
            "category",
            "matched",
            "expected_intents",
            "predicted_labels",
            "no_match",
            "latency_ms",
            "attempts",
            "error",
        }


# ------------------------------------------------------------------ VER-010


async def test_ver_010_cancelled_run_marks_completion_and_never_passes(tmp_path):
    """VER-010（取消）：部分指标可展示但标注完成度，结论绝不为"达标"。"""
    samples = [make_sample(f"s{i}", f"MARK-X{i} 查账单", ["账单查询"]) for i in range(6)]
    behaviors = {f"MARK-X{i}": {"type": "slow", "sleep": 2.0, "labels": ["账单查询"]} for i in range(6)}
    constraints = {**FAST, "max_concurrency": 2}
    cancel_event = asyncio.Event()
    events: list = []
    async with FakeTargetAgent(behaviors) as fake:
        catalog = write_catalog(tmp_path)
        locator = write_testset(tmp_path, "ts-cancel.json", samples, testset_id="ts-1")
        task = make_task_input(fake.rpc_url, [locator], catalog, constraints=constraints)
        snapshot = await build_snapshot(validate_evaluation_task(task), tmp_path)
        engine = EvaluationRunEngine(
            workspace_root=tmp_path,
            run_id="run-cancel",
            invoker=A2ASampleInvoker(endpoint_url=fake.rpc_url, run_id="run-cancel"),
            constraints=snapshot.constraints,
            cancel_event=cancel_event,
            on_progress=events.append,
            heartbeat_seconds=0.2,
        )
        run_task = asyncio.create_task(engine.run(snapshot))
        deadline = time.monotonic() + 15.0
        while time.monotonic() < deadline:
            if len(fake.requests) >= 4 and any(e.run_completed >= 2 for e in events):
                break
            await asyncio.sleep(0.05)
        else:
            run_task.cancel()
            raise AssertionError("取消场景未建立（前 2 完成 + 后 2 在调）")
        cancel_event.set()
        outcome = await asyncio.wait_for(run_task, timeout=20.0)

    assert outcome.cancelled is True
    assert outcome.completed is False
    # 未完成 Run 结论为"无法判定/已取消"，绝不为"达标"。
    assert outcome.conclusion is not EvaluationConclusion.PASSED
    assert outcome.conclusion in (EvaluationConclusion.INDETERMINATE, EvaluationConclusion.CANCELLED)

    result_text, report_text, summary, samples_out, summary_line = _read_artifacts(tmp_path, outcome)
    # 完成度标注：已执行/未执行范围明确。
    assert summary_line["completed"] is False
    assert summary_line["testsets"][0]["not_executed"] == 2
    assert summary_line["testsets"][0]["executed"] == 2
    assert "未完成（已取消）" in report_text
    assert "未执行（2）" in report_text
    assert "部分指标仅供参考" in report_text
    # 部分指标可展示：已执行 2 个样本的准确率可计算。
    accuracy = next(m for m in summary_line["metrics"] if m["name"] == "accuracy")
    assert accuracy["value"] == 1.0 and accuracy["denominator"] == 2
    not_executed = [line for line in samples_out if line["category"] == ResultCategory.NOT_EXECUTED.value]
    assert len(not_executed) == 2
    assert summary["conclusion"] != EvaluationConclusion.PASSED.value
    # 取消不删除已写部分结果。
    assert (tmp_path / outcome.records_path).is_file()
    assert (tmp_path / outcome.result_path).is_file()


async def test_ver_010_technical_failure_incomplete_run_indeterminate(tmp_path):
    """VER-010（技术失败中断）：未完成范围标注，结论为"无法判定"非"达标"。"""
    samples = [
        make_sample("s-fail", "MARK-FAIL 持续限流", ["账单查询"]),
        make_sample("s-later-1", "MARK-L1 查账单", ["账单查询"]),
        make_sample("s-later-2", "MARK-L2 查账单", ["账单查询"]),
    ]
    behaviors = {
        "MARK-FAIL": {"type": "ratelimit", "times": 9, "labels": ["账单查询"]},
        "MARK-L1": {"type": "labels", "labels": ["账单查询"]},
        "MARK-L2": {"type": "labels", "labels": ["账单查询"]},
    }
    constraints = {
        **FAST,
        "max_concurrency": 1,
        "continue_on_sample_failure": False,
    }
    async with FakeTargetAgent(behaviors) as fake:
        outcome = await _run(tmp_path, fake, samples, run_id="run-incomplete", constraints=constraints)

    assert outcome.cancelled is False
    assert outcome.completed is False
    assert outcome.conclusion is EvaluationConclusion.INDETERMINATE
    assert outcome.conclusion is not EvaluationConclusion.PASSED

    _, report_text, _, samples_out, summary_line = _read_artifacts(tmp_path, outcome)
    categories = {line["sample_id"]: line["category"] for line in samples_out}
    assert categories["s-fail"] == ResultCategory.TECHNICAL_FAILURE.value
    assert categories["s-later-1"] == ResultCategory.NOT_EXECUTED.value
    assert categories["s-later-2"] == ResultCategory.NOT_EXECUTED.value
    assert summary_line["testsets"][0]["not_executed"] == 2
    assert "未完成（未执行完）" in report_text
    assert "技术失败（1）" in report_text and "未执行（2）" in report_text
    assert "无法判定" in report_text


# ------------------------------------------------------------------ VER-011


async def test_ver_011_final_text_has_conclusion_metrics_paths_no_absolute(tmp_path):
    """VER-011：自然语言终态含结论、关键指标、未执行项与相对路径，无绝对路径。"""
    async with FakeTargetAgent(_behaviors()) as fake:
        outcome = await _run(tmp_path, fake, _samples(), run_id="run-final")
    text = outcome.final_text
    assert text, "终态必须产出自然语言结论"
    # 结论与关键指标（4 位小数展示位）。
    assert "整体结论：未达标" in text
    assert "accuracy 0.6667（2/3）" in text
    assert re.search(r"coverage 0\.7500（3/4）", text)
    # 未执行项与两个产物的工作区相对路径。
    assert "未执行项：无" in text
    assert "evaluations/run-final/result.jsonl" in text
    assert "reports/run-final/report.md" in text
    # 不含服务端绝对路径与敏感内容。
    assert str(tmp_path) not in text
    assert not re.search(r"[A-Za-z]:[\\/]", text)
    assert REDACTION_QUERY not in text


async def test_ver_011_final_text_for_cancelled_run_lists_unexecuted(tmp_path):
    """VER-011（未完成）：终态说明无法判定结论与未执行项，路径仍为相对路径。"""
    samples = [make_sample(f"s{i}", f"MARK-Y{i} 查账单", ["账单查询"]) for i in range(4)]
    behaviors = {f"MARK-Y{i}": {"type": "slow", "sleep": 2.0, "labels": ["账单查询"]} for i in range(4)}
    constraints = {**FAST, "max_concurrency": 1}
    cancel_event = asyncio.Event()
    events: list = []
    async with FakeTargetAgent(behaviors) as fake:
        catalog = write_catalog(tmp_path)
        locator = write_testset(tmp_path, "ts-c2.json", samples, testset_id="ts-1")
        task = make_task_input(fake.rpc_url, [locator], catalog, constraints=constraints)
        snapshot = await build_snapshot(validate_evaluation_task(task), tmp_path)
        engine = EvaluationRunEngine(
            workspace_root=tmp_path,
            run_id="run-cancel-text",
            invoker=A2ASampleInvoker(endpoint_url=fake.rpc_url, run_id="run-cancel-text"),
            constraints=snapshot.constraints,
            cancel_event=cancel_event,
            on_progress=events.append,
            heartbeat_seconds=0.2,
        )
        run_task = asyncio.create_task(engine.run(snapshot))
        deadline = time.monotonic() + 15.0
        while time.monotonic() < deadline:
            if any(e.run_completed >= 1 for e in events) and len(fake.requests) >= 2:
                break
            await asyncio.sleep(0.05)
        else:
            run_task.cancel()
            raise AssertionError("取消场景未建立")
        cancel_event.set()
        outcome = await asyncio.wait_for(run_task, timeout=20.0)

    text = outcome.final_text
    assert "无法判定" in text
    assert "达标。" not in text and "整体结论：达标" not in text
    assert "个样本未执行" in text
    assert "evaluations/run-cancel-text/result.jsonl" in text
    assert "reports/run-cancel-text/report.md" in text
    assert not re.search(r"[A-Za-z]:[\\/]", text)
