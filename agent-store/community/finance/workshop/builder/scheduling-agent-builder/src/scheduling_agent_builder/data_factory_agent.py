"""In-process Data Factory provider with progress and cooperative cancellation."""

from __future__ import annotations

import asyncio
from collections.abc import Callable
from pathlib import Path
from threading import Lock

from finance_builder_base.data_factory import ProcessingResult, ProcessingStatus

from .data_factory import SchedulingDataDelivery, SchedulingDataProgress, SchedulingGenerationRequest
from .data_factory_delivery import DELIVERY_PIPELINE_STEPS, DeliveryWork, build_delivery_pipeline
from .data_factory_pipeline import CASE_PIPELINE_STEPS, build_case_pipeline

ProgressCallback = Callable[[SchedulingDataProgress], None]


class SchedulingDataFactoryProvider:
    """Execute deterministic units while preserving cancellation boundaries."""

    def __init__(self, workspace_root: Path) -> None:
        self._workspace_root = workspace_root
        self._cancelled: set[tuple[str, str]] = set()
        self._lock = Lock()

    def cancel(self, builder_task_id: str, generation_id: str) -> None:
        with self._lock:
            self._cancelled.add((builder_task_id, generation_id))

    async def generate(
        self,
        request: SchedulingGenerationRequest,
        *,
        on_progress: ProgressCallback | None = None,
    ) -> SchedulingDataDelivery:
        key = (request.builder_task_id, request.generation_id)
        total = len(CASE_PIPELINE_STEPS) + len(DELIVERY_PIPELINE_STEPS)
        value: object = request
        case_pipeline = build_case_pipeline()
        for index, stage in enumerate(CASE_PIPELINE_STEPS):
            if self._is_cancelled(key):
                return self._cancelled_delivery(request, index, total, on_progress)
            self._progress(request, stage, index, total, on_progress)
            result = case_pipeline.run(request.spec, value, steps=(stage,))
            if result.status is not ProcessingStatus.COMPLETED:
                return self._failed_delivery(request, result)
            value = result.output
            await asyncio.sleep(0)

        cases = value
        if not isinstance(cases, tuple):
            raise RuntimeError("case pipeline did not produce a tuple of cases")
        value = DeliveryWork(request=request, cases=cases, original_count=len(cases))
        delivery_pipeline = build_delivery_pipeline(self._workspace_root)
        for offset, stage in enumerate(DELIVERY_PIPELINE_STEPS, start=len(CASE_PIPELINE_STEPS)):
            if self._is_cancelled(key):
                return self._cancelled_delivery(request, offset, total, on_progress)
            self._progress(request, stage, offset, total, on_progress)
            result = delivery_pipeline.run(request.spec, value, steps=(stage,))
            if result.status is not ProcessingStatus.COMPLETED:
                return self._failed_delivery(request, result)
            value = result.output
            await asyncio.sleep(0)
        if not isinstance(value, SchedulingDataDelivery):
            raise RuntimeError("delivery pipeline did not produce SchedulingDataDelivery")
        self._progress(request, "completed", total, total, on_progress)
        return value

    def _is_cancelled(self, key: tuple[str, str]) -> bool:
        with self._lock:
            return key in self._cancelled

    @staticmethod
    def _progress(
        request: SchedulingGenerationRequest,
        stage: str,
        completed: int,
        total: int,
        callback: ProgressCallback | None,
    ) -> None:
        if callback is not None:
            callback(
                SchedulingDataProgress(
                    builder_task_id=request.builder_task_id,
                    generation_id=request.generation_id,
                    stage=stage,
                    completed=completed,
                    total=total,
                )
            )

    def _cancelled_delivery(
        self,
        request: SchedulingGenerationRequest,
        completed: int,
        total: int,
        callback: ProgressCallback | None,
    ) -> SchedulingDataDelivery:
        self._progress(request, "cancelled", completed, total, callback)
        return SchedulingDataDelivery(
            delivery_id=f"delivery-{request.generation_id}",
            builder_task_id=request.builder_task_id,
            generation_id=request.generation_id,
            status="cancelled",
            seed=request.spec.seed,
        )

    @staticmethod
    def _failed_delivery(
        request: SchedulingGenerationRequest,
        result: ProcessingResult[object],
    ) -> SchedulingDataDelivery:
        return SchedulingDataDelivery(
            delivery_id=f"delivery-{request.generation_id}",
            builder_task_id=request.builder_task_id,
            generation_id=request.generation_id,
            status=result.status,
            seed=request.spec.seed,
            issues=result.issues,
        )


__all__ = ["SchedulingDataFactoryProvider"]
