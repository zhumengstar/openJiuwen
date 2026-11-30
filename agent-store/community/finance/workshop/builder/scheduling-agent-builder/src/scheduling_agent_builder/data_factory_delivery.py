"""Quality, isolation split and atomic delivery for Scheduling cases."""

from __future__ import annotations

import json
import os
import re
import shutil
from dataclasses import dataclass
from hashlib import sha256
from pathlib import Path
from typing import Any

from finance_builder_base.contracts import ErrorDetail, ResourceKind, ResourceRef
from finance_builder_base.data_factory import (
    DeliveryPackage,
    ProcessingPipeline,
    ProcessingResult,
    ProcessingStatus,
)
from finance_builder_base.runtime import io_path

from .data_factory import (
    DatasetPartition,
    SchedulingDataDelivery,
    SchedulingEvaluationCase,
    SchedulingGenerationRequest,
)
from .data_factory_pipeline import generate_scheduling_cases

DELIVERY_PIPELINE_STEPS = ("quality", "dedupe", "split", "package")
_SAFE_ID = re.compile(r"^[a-zA-Z0-9][a-zA-Z0-9._-]{0,199}$")


@dataclass(frozen=True, slots=True)
class DeliveryWork:
    request: SchedulingGenerationRequest
    cases: tuple[SchedulingEvaluationCase, ...]
    original_count: int


@dataclass(frozen=True, slots=True)
class SplitWork:
    request: SchedulingGenerationRequest
    tuning: tuple[SchedulingEvaluationCase, ...]
    validation: tuple[SchedulingEvaluationCase, ...]
    canary: tuple[SchedulingEvaluationCase, ...]
    original_count: int


def _failed(
    code: str,
    field: str,
    message: str,
    *,
    retryable: bool = False,
) -> ProcessingResult[Any]:
    return ProcessingResult(
        status=ProcessingStatus.FAILED,
        issues=(
            ErrorDetail(
                code=code,
                field=field,
                message=message,
                retryable=retryable,
            ),
        ),
    )


def _canonical(value: Any) -> bytes:
    if hasattr(value, "model_dump"):
        value = value.model_dump(mode="json")
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")


def _semantic_key(case: SchedulingEvaluationCase) -> str:
    payload = {
        "scenario": case.extension.scenario.value,
        "identity_ref": case.extension.identity_ref,
        "turns": [" ".join(turn.lower().split()) for turn in case.input.turns],
        "facts": case.expected.facts,
    }
    return sha256(_canonical(payload)).hexdigest()


def _isolation_key(case: SchedulingEvaluationCase) -> str:
    payload = {
        "semantic_family_id": case.extension.semantic_family_id,
        "fixture_signature": [
            {"action": action.action.value, "data": action.data}
            for action in (*case.extension.preconditions, *case.extension.cleanup)
        ],
    }
    return sha256(_canonical(payload)).hexdigest()


def _with_partition(
    case: SchedulingEvaluationCase,
    partition: DatasetPartition,
) -> SchedulingEvaluationCase:
    extension = case.extension.model_copy(update={"partition": partition})
    return case.model_copy(update={"extension": extension})


class QualityUnit:
    name = "quality"

    @staticmethod
    def process(value: Any, spec: Any) -> ProcessingResult[DeliveryWork]:
        if not isinstance(value, DeliveryWork):
            return _failed(
                "scheduling.data.invalid_pipeline_input", "pipeline", "quality received an invalid input type"
            )
        if not value.cases:
            return _failed("scheduling.data.quality_failed", "cases", "case collection is empty")
        present = {case.extension.scenario for case in value.cases}
        missing = set(value.request.extension.coverage_targets) - present
        if missing:
            names = ", ".join(sorted(item.value for item in missing))
            return _failed(
                "scheduling.data.quality_failed", "coverage_targets", f"scenario coverage is missing: {names}"
            )
        return ProcessingResult.completed(value)


class DedupeUnit:
    name = "dedupe"

    @staticmethod
    def process(value: Any, spec: Any) -> ProcessingResult[DeliveryWork]:
        if not isinstance(value, DeliveryWork):
            return _failed(
                "scheduling.data.invalid_pipeline_input", "pipeline", "dedupe received an invalid input type"
            )
        unique: dict[str, SchedulingEvaluationCase] = {}
        for case in value.cases:
            unique.setdefault(_semantic_key(case), case)
        return ProcessingResult.completed(DeliveryWork(value.request, tuple(unique.values()), value.original_count))


class SplitUnit:
    name = "split"

    @staticmethod
    def process(value: Any, spec: Any) -> ProcessingResult[SplitWork]:
        if not isinstance(value, DeliveryWork):
            return _failed("scheduling.data.invalid_pipeline_input", "pipeline", "split received an invalid input type")
        groups: dict[str, list[SchedulingEvaluationCase]] = {}
        for case in value.cases:
            groups.setdefault(_isolation_key(case), []).append(case)
        ordered = sorted(groups.items())
        tuning: list[SchedulingEvaluationCase] = []
        validation: list[SchedulingEvaluationCase] = []
        canary: list[SchedulingEvaluationCase] = []
        partitions = (
            (DatasetPartition.TUNING, tuning),
            (DatasetPartition.BLIND_VALIDATION, validation),
            (DatasetPartition.CANARY, canary),
        )
        active_partitions = partitions if len(ordered) >= 3 else partitions[:2]
        offset = (value.request.spec.seed or 0) % len(active_partitions)
        by_scenario: dict[str, list[tuple[str, list[SchedulingEvaluationCase]]]] = {}
        for key, cases in ordered:
            scenario = cases[0].extension.scenario.value
            by_scenario.setdefault(scenario, []).append((key, cases))
        global_index = 0
        for scenario in sorted(by_scenario):
            scenario_groups = by_scenario[scenario]
            for scenario_index, (_, cases) in enumerate(scenario_groups):
                index = scenario_index if len(scenario_groups) >= len(active_partitions) else global_index
                partition, target = active_partitions[(index + offset) % len(active_partitions)]
                target.extend(_with_partition(case, partition) for case in cases)
                global_index += 1
        has_multiple_groups = len(ordered) > 1
        has_tuning_partition = bool(tuning)
        has_validation_partition = bool(validation)
        has_incomplete_split = not has_tuning_partition or not has_validation_partition
        if has_multiple_groups and has_incomplete_split:
            return _failed("scheduling.data.quality_failed", "split", "isolated split could not create both partitions")
        return ProcessingResult.completed(
            SplitWork(
                value.request,
                tuple(tuning),
                tuple(validation),
                tuple(canary),
                value.original_count,
            )
        )


class PackageUnit:
    name = "package"

    def __init__(self, workspace_root: Path) -> None:
        self._root = workspace_root.resolve()

    def process(self, value: Any, spec: Any) -> ProcessingResult[SchedulingDataDelivery]:
        if not isinstance(value, SplitWork):
            return _failed(
                "scheduling.data.invalid_pipeline_input", "pipeline", "package received an invalid input type"
            )
        request = value.request
        delivery_id = f"delivery-{request.generation_id}"
        if not _SAFE_ID.fullmatch(delivery_id):
            return _failed(
                "scheduling.data.invalid_request", "generation_id", "generation id is not safe for delivery storage"
            )
        relative_dir = Path("data") / "deliveries" / delivery_id
        final_dir = self._root / relative_dir
        staging_dir = final_dir.with_name(f"{final_dir.name}.staging")
        final_io = io_path(final_dir)
        staging_io = io_path(staging_dir)
        input_hash = sha256(_canonical(request)).hexdigest()
        existing = final_io / "delivery.json"
        if existing.is_file():
            try:
                delivery = SchedulingDataDelivery.model_validate_json(existing.read_text(encoding="utf-8"))
            except (OSError, ValueError):
                return _failed("scheduling.data.delivery_failed", "delivery_id", "existing delivery is invalid")
            if delivery.input_sha256 != input_hash:
                return _failed(
                    "scheduling.data.delivery_failed", "generation_id", "generation id already has different input"
                )
            return ProcessingResult.completed(delivery)
        if staging_io.exists():
            shutil.rmtree(staging_io)
        stage = "create staging directory"
        try:
            staging_io.mkdir(parents=True)
            tuning_bytes = self._jsonl(value.tuning)
            validation_bytes = self._jsonl(value.validation)
            canary_bytes = self._jsonl(value.canary)
            stage = "write case partitions"
            (staging_io / "tuning-cases.jsonl").write_bytes(tuning_bytes)
            (staging_io / "validation-cases.jsonl").write_bytes(validation_bytes)
            (staging_io / "canary-cases.jsonl").write_bytes(canary_bytes)
            all_cases = (*value.tuning, *value.validation, *value.canary)
            coverage: dict[str, int] = {}
            for case in all_cases:
                name = case.extension.scenario.value
                coverage[name] = coverage.get(name, 0) + 1
            content_hash = sha256(
                tuning_bytes + b"\n--blind-validation--\n" + validation_bytes + b"\n--canary--\n" + canary_bytes
            ).hexdigest()
            quality = {
                "schema_version": "1.0",
                "original_count": value.original_count,
                "delivered_count": len(all_cases),
                "deduplicated_count": value.original_count - len(all_cases),
                "coverage": coverage,
                "split": {
                    "tuning": len(value.tuning),
                    "blind_validation": len(value.validation),
                    "canary": len(value.canary),
                },
                "content_sha256": content_hash,
            }
            (staging_io / "quality-report.json").write_bytes(_canonical(quality))
            manifest = {
                "contract_version": "scheduling-data-factory/v1",
                "delivery_id": delivery_id,
                "builder_task_id": request.builder_task_id,
                "generation_id": request.generation_id,
                "input_sha256": input_hash,
                "content_sha256": content_hash,
                "seed": request.spec.seed,
                "generator_version": "verification-rules-v2",
                "verification_version": "scheduling-verification/v1",
                "partition_audience": {
                    "tuning": "developer-and-evaluation",
                    "blind-validation": "evaluation-only",
                    "canary": "evaluation-only",
                },
            }
            (staging_io / "manifest.json").write_bytes(_canonical(manifest))
            resource_filenames = (
                ("tuning", "tuning-cases.jsonl"),
                ("validation", "validation-cases.jsonl"),
                ("canary", "canary-cases.jsonl"),
                ("quality", "quality-report.json"),
                ("manifest", "manifest.json"),
            )
            refs: dict[str, ResourceRef] = {}
            for name, filename in resource_filenames:
                refs[name] = ResourceRef(
                    kind=ResourceKind.WORKSPACE_PATH,
                    locator=(relative_dir / filename).as_posix(),
                )
            delivery = SchedulingDataDelivery(
                delivery_id=delivery_id,
                builder_task_id=request.builder_task_id,
                generation_id=request.generation_id,
                status=ProcessingStatus.COMPLETED,
                package=DeliveryPackage(
                    task_id=request.builder_task_id, resources=tuple(refs.values()), item_count=len(all_cases)
                ),
                tuning_cases_ref=refs["tuning"],
                validation_cases_ref=refs["validation"],
                canary_cases_ref=refs["canary"],
                quality_report_ref=refs["quality"],
                manifest_ref=refs["manifest"],
                case_count=len(all_cases),
                coverage=coverage,
                seed=request.spec.seed,
                input_sha256=input_hash,
                content_sha256=content_hash,
                generator_version="verification-rules-v2",
            )
            (staging_io / "delivery.json").write_text(delivery.model_dump_json(), encoding="utf-8")
            stage = "publish delivery"
            os.replace(staging_io, final_io)
            return ProcessingResult.completed(delivery)
        except OSError as exc:
            if staging_io.exists():
                shutil.rmtree(staging_io, ignore_errors=True)
            error_number = getattr(exc, "winerror", None) or exc.errno
            diagnostic = f" during {stage}"
            if error_number is not None:
                diagnostic += f" (OS error {error_number})"
            return _failed(
                "scheduling.data.delivery_failed",
                "delivery",
                f"delivery could not be written{diagnostic}",
                retryable=True,
            )

    @staticmethod
    def _jsonl(cases: tuple[SchedulingEvaluationCase, ...]) -> bytes:
        return b"\n".join(_canonical(case) for case in cases) + (b"\n" if cases else b"")


def build_delivery_pipeline(workspace_root: Path) -> ProcessingPipeline:
    return ProcessingPipeline((QualityUnit(), DedupeUnit(), SplitUnit(), PackageUnit(workspace_root)))


def create_data_delivery(
    request: SchedulingGenerationRequest, workspace_root: Path
) -> ProcessingResult[SchedulingDataDelivery]:
    generated = generate_scheduling_cases(request)
    if generated.status is not ProcessingStatus.COMPLETED or generated.output is None:
        return ProcessingResult(status=generated.status, issues=generated.issues)
    work = DeliveryWork(request=request, cases=generated.output, original_count=len(generated.output))
    return build_delivery_pipeline(workspace_root).run(request.spec, work, steps=DELIVERY_PIPELINE_STEPS)


__all__ = ["DELIVERY_PIPELINE_STEPS", "build_delivery_pipeline", "create_data_delivery"]
