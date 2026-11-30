"""执行引擎：并发/超时/重试约束、三类错误分类、基础执行信息、进度与取消。

流程：探活确认转交入口就绪 → 写入快照 → 按测试集逐样本并发执行（上限默认 4、
单样本超时默认 60s、限流/网络类瞬时失败重试一次并退避）→ 基础执行信息落盘
（工作区安全路径）→ 本地聚合进度事件（样本完成 + 心跳，分钟级长任务持续产出）。

取消语义：停止调度新样本；活动中调用经 ``tasks/cancel`` 尽力停止并本地中止；
已完成结果全部保留；未调度样本记为"未执行"。
单样本技术失败后是否继续由执行约束（``continue_on_sample_failure``）决定。
"""

from __future__ import annotations

import asyncio
import json
import time
import uuid
from collections.abc import Callable
from pathlib import Path
from typing import Any, Literal

from finance_builder_base.contracts import ErrorDetail, sanitize_public_text
from finance_builder_base.evaluation.models import EvaluationCase, ExpectedKind
from finance_builder_base.runtime import resolve_workspace_path

from evaluation_agent.contracts import judge_match
from evaluation_agent.execution.finalize import finalize_run
from evaluation_agent.execution.records import (
    ExecutionRecord,
    ProgressEvent,
    ResultCategory,
    RunOutcome,
    TestsetTally,
)
from evaluation_agent.input.models import EvaluationSample, ExecutionConstraints
from evaluation_agent.input.snapshot import EvaluationSnapshot, TestsetSnapshot
from evaluation_agent.invoker.a2a_invoker import (
    A2ASampleInvoker,
    TargetBusinessError,
    TechnicalInvokerError,
    TransientInvokerError,
)

DEFAULT_HEARTBEAT_SECONDS = 5.0
SNAPSHOT_RELATIVE_PATH = "evaluations/{run_id}/snapshot.json"
RECORDS_RELATIVE_PATH = "evaluations/{run_id}/execution-records.jsonl"


def new_run_id() -> str:
    return uuid.uuid4().hex


class EvaluationRunEngine:
    """按固定快照逐样本执行评测的引擎。

    FEAT-002：样本执行、执行约束、错误分类、进度与取消；FEAT-003 起在执行
    完成后增量串联指标 → 验收 → 报告 → 自然语言终态（见 ``finalize_run``）。
    """

    def __init__(
        self,
        *,
        workspace_root: Path,
        run_id: str,
        invoker: A2ASampleInvoker,
        constraints: ExecutionConstraints,
        cancel_event: asyncio.Event | None = None,
        on_progress: Callable[[ProgressEvent], None] | None = None,
        heartbeat_seconds: float = DEFAULT_HEARTBEAT_SECONDS,
    ) -> None:
        self._workspace_root = workspace_root
        self._run_id = run_id
        self._invoker = invoker
        self._constraints = constraints
        self._cancel_event = cancel_event or asyncio.Event()
        self._on_progress = on_progress
        self._heartbeat_seconds = heartbeat_seconds
        self._records: list[ExecutionRecord] = []
        self._testset_completed: dict[str, int] = {}
        self._current_testset_id = ""
        self._current_testset_total = 0
        self._run_total = 0
        self._stop_scheduling = False
        self._active: dict[str, str | None] = {}
        self._sample_tasks: set[asyncio.Task] = set()
        self.records_file: Path | None = None

    @property
    def workspace_root(self):
        return self._workspace_root

    @property
    def records(self):
        return self._records

    @property
    def active(self):
        return self._active

    # -------------------------------------------------------------- 主流程

    async def run(self, snapshot: EvaluationSnapshot) -> RunOutcome:
        """执行整个 Run；入口未就绪时抛出 EntryNotReadyError（不执行任何样本）。"""
        await self._invoker.probe()
        self._run_total = sum(len(ts.testset.samples) for ts in snapshot.testsets)
        snapshot_path = SNAPSHOT_RELATIVE_PATH.format(run_id=self._run_id)
        records_path = RECORDS_RELATIVE_PATH.format(run_id=self._run_id)
        self._write_workspace_json(snapshot_path, snapshot.model_dump(mode="json"))
        self.records_file = self._prepare_workspace_file(records_path)

        done = asyncio.Event()
        watcher = asyncio.create_task(self._cancel_watcher())
        heartbeat = asyncio.create_task(self._heartbeat_loop(done))
        try:
            for testset in snapshot.testsets:
                if self._scheduling_halted:
                    self._skip_testset(testset)
                    continue
                await self._run_testset(testset)
        finally:
            done.set()
            watcher.cancel()
            heartbeat.cancel()
            for task in (watcher, heartbeat):
                try:
                    await task
                except (asyncio.CancelledError, Exception):  # noqa: BLE001
                    pass
            await self._invoker.aclose()

        records = tuple(self._records)
        outcome = RunOutcome(
            run_id=self._run_id,
            snapshot_id=snapshot.snapshot_id,
            cancelled=self._cancel_event.is_set(),
            tallies=tuple(self._tally(testset, records) for testset in snapshot.testsets),
            records=records,
            snapshot_path=snapshot_path,
            records_path=records_path,
        )
        # FEAT-003 增量接线：执行完成后串联指标 → 验收 → 报告 → 自然语言终态。
        return finalize_run(outcome=outcome, snapshot=snapshot, workspace_root=self._workspace_root)

    @property
    def _scheduling_halted(self) -> bool:
        return self._cancel_event.is_set() or self._stop_scheduling

    async def _run_testset(self, testset: TestsetSnapshot) -> None:
        """单个测试集单独执行：并发受上限约束，不与其他测试集混流。"""
        self._current_testset_id = testset.testset_id
        self._current_testset_total = len(testset.testset.samples)
        self._testset_completed.setdefault(testset.testset_id, 0)
        self._emit_progress("heartbeat")
        semaphore = asyncio.Semaphore(self._constraints.max_concurrency)
        tasks = [
            asyncio.create_task(
                self._execute_sample(testset, sample, semaphore),
                name=f"eval-sample:{testset.testset_id}:{sample.sample_id}",
            )
            for sample in testset.testset.samples
        ]
        # 句柄登记：取消时只中止本 Run 自己创建的任务，不扫描全局任务表
        # （同一进程内可能有其它并发 Run 的同名样本任务）。
        self._sample_tasks.update(tasks)
        await asyncio.gather(*tasks)
        self._sample_tasks.difference_update(tasks)

    # ------------------------------------------------------------ 样本执行

    async def _execute_sample(
        self,
        testset: TestsetSnapshot,
        sample: EvaluationSample,
        semaphore: asyncio.Semaphore,
    ) -> None:
        context_id = self._invoker.context_id_for(testset.testset_id, sample.sample_id)
        started = False
        try:
            if self._scheduling_halted:
                record = self._not_executed_record(testset, sample, context_id)
            else:
                async with semaphore:
                    if self._scheduling_halted:
                        record = self._not_executed_record(testset, sample, context_id)
                    else:
                        started = True
                        record = await self._invoke_sample(testset, sample, context_id)
        except asyncio.CancelledError:
            record = (
                self._failed_record(
                    testset,
                    sample,
                    context_id,
                    category=ResultCategory.TECHNICAL_FAILURE,
                    code="evaluation.sample_cancelled",
                    message="sample invocation was cancelled",
                    latency_ms=0.0,
                    attempts=0,
                )
                if started
                else self._not_executed_record(testset, sample, context_id)
            )
        self._append_record(record)

    async def _invoke_sample(
        self,
        testset: TestsetSnapshot,
        sample: EvaluationSample,
        context_id: str,
    ) -> ExecutionRecord:
        case = EvaluationCase(
            case_id=sample.sample_id,
            input={
                "query": sample.query,
                "context": [turn.model_dump(mode="json") for turn in sample.context],
            },
            expected=list(sample.expected_intents),
            expected_kind=ExpectedKind.CLOSED,
        )
        started_at = time.monotonic()
        attempts = 0
        self._active[context_id] = None
        try:
            for attempt in (1, 2):
                attempts = attempt
                try:
                    response = await asyncio.wait_for(
                        self._invoker.invoke(case, context_id=context_id),
                        timeout=self._constraints.sample_timeout_seconds,
                    )
                except TransientInvokerError as exc:
                    if attempt == 2:
                        return self._failed_record(
                            testset,
                            sample,
                            context_id,
                            category=ResultCategory.TECHNICAL_FAILURE,
                            code="evaluation.sample_transient_failure",
                            message=exc.reason,
                            latency_ms=self._elapsed_ms(started_at),
                            attempts=attempts,
                        )
                    await asyncio.sleep(self._constraints.transient_retry_backoff_seconds)
                    continue
                except TimeoutError:
                    return self._failed_record(
                        testset,
                        sample,
                        context_id,
                        category=ResultCategory.TECHNICAL_FAILURE,
                        code="evaluation.sample_timeout",
                        message="sample invocation exceeded the configured timeout",
                        latency_ms=self._elapsed_ms(started_at),
                        attempts=attempts,
                    )
                except TargetBusinessError as exc:
                    return self._failed_record(
                        testset,
                        sample,
                        context_id,
                        category=ResultCategory.BUSINESS_ERROR,
                        code="evaluation.sample_business_error",
                        message=exc.reason,
                        latency_ms=self._elapsed_ms(started_at),
                        attempts=attempts,
                    )
                except TechnicalInvokerError as exc:
                    return self._failed_record(
                        testset,
                        sample,
                        context_id,
                        category=ResultCategory.TECHNICAL_FAILURE,
                        code="evaluation.sample_technical_failure",
                        message=exc.reason,
                        latency_ms=self._elapsed_ms(started_at),
                        attempts=attempts,
                    )
                self._active[context_id] = response.task_id
                matched = judge_match(response.prediction, sample.expected_intents)
                return ExecutionRecord(
                    run_id=self._run_id,
                    testset_id=testset.testset_id,
                    sample_id=sample.sample_id,
                    context_id=context_id,
                    task_id=response.task_id,
                    category=ResultCategory.EXECUTED,
                    matched=matched,
                    predicted_labels=tuple(response.prediction.labels),
                    no_match=response.prediction.no_match,
                    latency_ms=self._elapsed_ms(started_at),
                    attempts=attempts,
                    response_excerpt=response.response_excerpt,
                )
            raise AssertionError("unreachable")  # pragma: no cover
        finally:
            self._active.pop(context_id, None)

    # -------------------------------------------------------------- 取消

    async def _cancel_watcher(self) -> None:
        """取消信号：活动中调用经 tasks/cancel 尽力停止，并本地中止本 Run 的样本任务。

        只取消本引擎登记的任务句柄，不扫描 ``asyncio.all_tasks()``——同一
        Evaluation 服务进程内可能存在其它并发 Run 的同名样本任务，全局扫描
        会误伤它们。
        """
        await self._cancel_event.wait()
        for context_id, task_id in list(self._active.items()):
            try:
                await self._invoker.cancel_sample(context_id=context_id, task_id=task_id)
            except Exception:  # noqa: BLE001 — 尽力停止
                pass
        for task in list(self._sample_tasks):
            # 中止仍在等待调度/执行中的样本任务（已完成任务 cancel 为空操作）。
            if not task.done():
                task.cancel()

    # -------------------------------------------------------------- 进度

    def _emit_progress(self, kind: Literal["sample", "heartbeat"]) -> None:
        if self._on_progress is None or not self._current_testset_id:
            return
        event = ProgressEvent(
            kind=kind,
            run_id=self._run_id,
            testset_id=self._current_testset_id,
            testset_completed=self._testset_completed.get(self._current_testset_id, 0),
            testset_total=self._current_testset_total,
            run_completed=len(self._records),
            run_total=self._run_total,
        )
        self._on_progress(event)

    async def _heartbeat_loop(self, done: asyncio.Event) -> None:
        """分钟级长任务持续产出进度：心跳间隔内即使没有样本完成也发事件。"""
        while not done.is_set():
            try:
                await asyncio.wait_for(done.wait(), timeout=self._heartbeat_seconds)
            except TimeoutError:
                self._emit_progress("heartbeat")

    # -------------------------------------------------------------- 记录

    @staticmethod
    def _elapsed_ms(started_at: float) -> float:
        return (time.monotonic() - started_at) * 1000.0

    def _not_executed_record(
        self, testset: TestsetSnapshot, sample: EvaluationSample, context_id: str
    ) -> ExecutionRecord:
        return ExecutionRecord(
            run_id=self._run_id,
            testset_id=testset.testset_id,
            sample_id=sample.sample_id,
            context_id=context_id,
            category=ResultCategory.NOT_EXECUTED,
            latency_ms=0.0,
            attempts=0,
        )

    def _failed_record(
        self,
        testset: TestsetSnapshot,
        sample: EvaluationSample,
        context_id: str,
        *,
        category: ResultCategory,
        code: str,
        message: str,
        latency_ms: float,
        attempts: int,
    ) -> ExecutionRecord:
        return ExecutionRecord(
            run_id=self._run_id,
            testset_id=testset.testset_id,
            sample_id=sample.sample_id,
            context_id=context_id,
            category=category,
            latency_ms=latency_ms,
            attempts=attempts,
            error=ErrorDetail(
                code=code,
                message=sanitize_public_text(message)[:200],
                retryable=False,
            ),
        )

    def _append_record(self, record: ExecutionRecord) -> None:
        self._records.append(record)
        self._testset_completed[record.testset_id] = self._testset_completed.get(record.testset_id, 0) + 1
        if record.category is ResultCategory.TECHNICAL_FAILURE and not self._constraints.continue_on_sample_failure:
            self._stop_scheduling = True
        if self.records_file is not None:
            with self.records_file.open("a", encoding="utf-8") as handle:
                handle.write(json.dumps(record.model_dump(mode="json"), ensure_ascii=False) + "\n")
        self._emit_progress("sample")

    def _skip_testset(self, testset: TestsetSnapshot) -> None:
        """停止调度后来不及开始的测试集：全部样本记为未执行。"""
        self._current_testset_id = testset.testset_id
        self._current_testset_total = len(testset.testset.samples)
        self._testset_completed.setdefault(testset.testset_id, 0)
        for sample in testset.testset.samples:
            context_id = self._invoker.context_id_for(testset.testset_id, sample.sample_id)
            self._append_record(self._not_executed_record(testset, sample, context_id))

    @staticmethod
    def _tally(self, testset: TestsetSnapshot, records: tuple[ExecutionRecord, ...]) -> TestsetTally:
        own = [record for record in records if record.testset_id == testset.testset_id]
        executed = [record for record in own if record.category is ResultCategory.EXECUTED]
        return TestsetTally(
            testset_id=testset.testset_id,
            total=len(own),
            executed=len(executed),
            matched=sum(1 for record in executed if record.matched is True),
            mismatched=sum(1 for record in executed if record.matched is False),
            business_error=sum(1 for record in own if record.category is ResultCategory.BUSINESS_ERROR),
            technical_failure=sum(1 for record in own if record.category is ResultCategory.TECHNICAL_FAILURE),
            not_executed=sum(1 for record in own if record.category is ResultCategory.NOT_EXECUTED),
        )

    # ------------------------------------------------------------ 工作区

    def _prepare_workspace_file(self, relative_path: str) -> Path:
        self._workspace_root.mkdir(parents=True, exist_ok=True)
        path = resolve_workspace_path(self._workspace_root, relative_path, must_exist=False)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("", encoding="utf-8")
        return path

    def _write_workspace_json(self, relative_path: str, payload: Any) -> None:
        path = self._prepare_workspace_file(relative_path)
        path.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
