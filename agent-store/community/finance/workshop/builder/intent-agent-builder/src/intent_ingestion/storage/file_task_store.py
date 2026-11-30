"""File-backed storage for Intent Ingestion tasks and review evidence."""

from __future__ import annotations

import csv
import json
import os
import re
import shutil
import threading
from collections.abc import Mapping, Sequence
from dataclasses import replace
from hashlib import sha256
from pathlib import Path
from uuid import uuid4

from openpyxl import Workbook

from ..models import (
    AcceptanceBaseline,
    InputIssue,
    InputVersion,
    IntentRecord,
    ReviewRound,
    TaskRecord,
    TaskState,
    UserDecision,
)
from ..revision import CatalogRevisionAudit

_WORK_ID = re.compile(r"^[0-9a-f]{32}$")


def _material_reference(
    materials: dict[str, dict[str, str]],
    material_name: str,
) -> str:
    try:
        material = materials[material_name]
        if "stored_reference" in material:
            return material["stored_reference"]
        return material["reference"]
    except KeyError as exc:
        raise ValueError(f"missing material reference: {material_name}") from exc


class FileTaskStore:
    """Create tasks and read their immutable input materials."""

    _locks_guard = threading.Lock()
    _task_locks: dict[tuple[str, str], threading.RLock] = {}

    def __init__(self, storage_root: str | Path) -> None:
        self._tasks_root = (Path(storage_root) / "tasks").resolve()

    def _task_lock(self, work_id: str) -> threading.RLock:
        key = (str(self._tasks_root), work_id)
        with self._locks_guard:
            return self._task_locks.setdefault(key, threading.RLock())

    def create(
        self,
        task: TaskRecord,
        intents: Sequence[IntentRecord],
        optional_materials: Mapping[str, Path],
    ) -> None:
        task_dir = self._task_dir(task.work_id)
        try:
            task_dir.mkdir(parents=True, exist_ok=False)
            (task_dir / "task.json").write_text(
                json.dumps(task.to_dict(), ensure_ascii=False, indent=2) + "\n",
                encoding="utf-8",
            )
            with (task_dir / "intents.jsonl").open("w", encoding="utf-8") as handle:
                for intent in intents:
                    handle.write(json.dumps(intent.to_dict(), ensure_ascii=False) + "\n")
            if optional_materials:
                materials_dir = task_dir / "materials"
                materials_dir.mkdir()
                for target_name, source in optional_materials.items():
                    shutil.copyfile(source, materials_dir / target_name)
            self._initialize_state(task)
        except OSError as exc:
            raise InputIssue(
                material="task",
                location=str(task_dir),
                reason=f"task cannot be saved: {exc}",
                action="check the configured storage directory and try again",
            ) from exc

    def get(self, work_id: str) -> TaskRecord:
        task_file = self._task_dir(work_id) / "task.json"
        if not task_file.is_file():
            raise InputIssue(
                material="work_id",
                location=work_id,
                reason="task was not found",
                action="check the work_id and query again",
            )
        try:
            data = json.loads(task_file.read_text(encoding="utf-8"))
            return TaskRecord.from_dict(data)
        except (
            OSError,
            KeyError,
            TypeError,
            AttributeError,
            ValueError,
        ) as exc:
            raise InputIssue(
                material="work_id",
                location=work_id,
                reason="task record cannot be read",
                action="report the task as unreadable; do not create a replacement task",
            ) from exc

    def get_intents(self, work_id: str) -> list[IntentRecord]:
        """Read the normalized Intent snapshot created with the task."""

        task = self.get(work_id)
        version_file = self._task_dir(work_id) / "versions" / f"v{task.current_input_version:03d}" / "intents.jsonl"
        intent_file = version_file if version_file.is_file() else self._task_dir(work_id) / "intents.jsonl"
        try:
            records: list[IntentRecord] = []
            with intent_file.open("r", encoding="utf-8") as handle:
                for line_number, line in enumerate(handle, start=1):
                    if not line.strip():
                        continue
                    try:
                        records.append(IntentRecord.from_dict(json.loads(line)))
                    except (
                        KeyError,
                        TypeError,
                        ValueError,
                    ) as exc:
                        raise InputIssue(
                            material="intent_list",
                            location=f"{intent_file}:{line_number}",
                            reason="stored Intent row cannot be read",
                            action="report the task input as unreadable; do not edit the snapshot",
                        ) from exc
            return records
        except (OSError, UnicodeError) as exc:
            raise InputIssue(
                material="intent_list",
                location=str(intent_file),
                reason="stored Intent list cannot be read",
                action="report the task input as unreadable; do not edit the snapshot",
            ) from exc

    def resume(self, work_id: str) -> TaskState:
        """Load complete state, lazily adapting a FEAT-001 task to version 1."""

        task = self.get(work_id)
        self._initialize_state(task)
        task_dir = self._task_dir(work_id)
        try:
            versions = tuple(
                InputVersion.from_dict(json.loads(path.read_text(encoding="utf-8")))
                for path in sorted(task_dir.glob("versions/v*/version.json"))
            )
            baselines = tuple(
                AcceptanceBaseline.from_dict(json.loads(path.read_text(encoding="utf-8")))
                for path in sorted(task_dir.glob("baselines/b*/baseline.json"))
            )
            rounds = tuple(
                ReviewRound.from_dict(json.loads(path.read_text(encoding="utf-8")))
                for path in sorted(task_dir.glob("rounds/r*.json"))
            )
            decisions_file = task_dir / "decisions" / "decisions.json"
            decisions = (
                tuple(UserDecision.from_dict(item) for item in json.loads(decisions_file.read_text(encoding="utf-8")))
                if decisions_file.is_file()
                else ()
            )
            current_ref = next(
                (item.intent_ref for item in versions if item.version == task.current_input_version),
                task.input_version_ref,
            )
            normalized_task = replace(task, input_version_ref=current_ref)
            return TaskState(normalized_task, versions, baselines, rounds, decisions)
        except (
            OSError,
            KeyError,
            TypeError,
            ValueError,
        ) as exc:
            raise InputIssue(
                material="work_id",
                location=work_id,
                reason="task state cannot be restored",
                action="report the task as unreadable; do not create a replacement task",
            ) from exc

    def add_revision(
        self,
        task: TaskRecord,
        intents: Sequence[IntentRecord],
        *,
        materials: dict[str, dict[str, str]],
        optional_materials: Mapping[str, Path],
        baseline_changed: bool,
        updated_at: str,
        expected_input_version: int | None = None,
        expected_baseline: int | None = None,
    ) -> TaskState:
        """Serialize one task revision inside the current process."""

        with self._task_lock(task.work_id):
            persisted = self.resume(task.work_id).task
            input_version_mismatch = (
                expected_input_version is not None and persisted.current_input_version != expected_input_version
            )
            baseline_mismatch = expected_baseline is not None and persisted.current_baseline != expected_baseline
            if input_version_mismatch or baseline_mismatch:
                raise InputIssue(
                    material="catalog_revision",
                    location=task.work_id,
                    reason="revision proposal targets a stale task snapshot",
                    action="review current findings and generate a new proposal",
                )
            return self._add_revision_locked(
                task,
                intents,
                materials=materials,
                optional_materials=optional_materials,
                baseline_changed=baseline_changed,
                updated_at=updated_at,
            )

    def _add_revision_locked(
        self,
        task: TaskRecord,
        intents: Sequence[IntentRecord],
        *,
        materials: dict[str, dict[str, str]],
        optional_materials: Mapping[str, Path],
        baseline_changed: bool,
        updated_at: str,
    ) -> TaskState:
        """Persist immutable revision material before advancing task pointers."""

        persisted = self.resume(task.work_id).task
        task = replace(
            task,
            status=persisted.status,
            input_version_ref=persisted.input_version_ref,
            current_input_version=persisted.current_input_version,
            current_baseline=persisted.current_baseline,
            stop_reason=persisted.stop_reason,
            updated_at=persisted.updated_at,
        )
        if task.status == "stopped":
            raise InputIssue(
                material="work_id",
                location=task.work_id,
                reason="stopped task cannot accept a new revision",
                action="create a new task to continue this work",
            )
        task_dir = self._task_dir(task.work_id)
        next_version = task.current_input_version + 1
        version_dir = task_dir / "versions" / f"v{next_version:03d}"
        try:
            if version_dir.exists():
                version_dir.replace(version_dir.with_name(f"{version_dir.name}.orphan-{uuid4().hex[:8]}"))
            version_dir.mkdir(parents=True, exist_ok=False)
            self._write_intents_atomic(version_dir / "intents.jsonl", intents)
            version = InputVersion(
                next_version,
                f"tasks/{task.work_id}/versions/v{next_version:03d}/intents.jsonl",
                task.current_input_version,
                updated_at,
            )
            self._write_json_atomic(version_dir / "version.json", version.to_dict())

            if optional_materials:
                materials_dir = task_dir / "materials"
                materials_dir.mkdir(exist_ok=True)
                for target_name, source in optional_materials.items():
                    shutil.copyfile(source, materials_dir / target_name)

            next_baseline = task.current_baseline
            if baseline_changed:
                next_baseline += 1
                baseline = AcceptanceBaseline(
                    next_baseline,
                    _material_reference(materials, "layer_principles"),
                    _material_reference(materials, "agent_config"),
                    task.current_baseline,
                    updated_at,
                )
                baseline_dir = task_dir / "baselines" / f"b{next_baseline:03d}"
                if baseline_dir.exists():
                    baseline_dir.replace(baseline_dir.with_name(f"{baseline_dir.name}.orphan-{uuid4().hex[:8]}"))
                baseline_dir.mkdir(parents=True, exist_ok=False)
                self._write_json_atomic(
                    baseline_dir / "baseline.json",
                    baseline.to_dict(),
                )

            updated = replace(
                task,
                status="active",
                materials=materials,
                input_version_ref=version.intent_ref,
                current_input_version=next_version,
                current_baseline=next_baseline,
                updated_at=updated_at,
            )
            self._write_json_atomic(task_dir / "task.json", updated.to_dict())
            return self.resume(task.work_id)
        except (OSError, ValueError) as exc:
            raise InputIssue(
                material="intent_list",
                location=str(version_dir),
                reason="revision cannot be saved",
                action="check storage and retry; the current task pointer was not advanced",
            ) from exc

    def add_round(
        self,
        work_id: str,
        *,
        status: str,
        result: dict[str, object],
        created_at: str,
    ) -> ReviewRound:
        """Serialize one task review round inside the current process."""

        with self._task_lock(work_id):
            return self._add_round_locked(
                work_id,
                status=status,
                result=result,
                created_at=created_at,
            )

    def _add_round_locked(
        self,
        work_id: str,
        *,
        status: str,
        result: dict[str, object],
        created_at: str,
    ) -> ReviewRound:
        """Persist one result bound to the current input and baseline."""

        state = self.resume(work_id)
        if state.task.status == "stopped":
            raise InputIssue(
                material="work_id",
                location=work_id,
                reason="stopped task cannot run a new review round",
                action="create a new task to continue this work",
            )
        round_record = ReviewRound(
            len(state.review_rounds) + 1,
            state.task.current_input_version,
            state.task.current_baseline,
            status,
            dict(result),
            created_at,
        )
        path = self._task_dir(work_id) / "rounds" / f"r{round_record.round_number:03d}.json"
        path.parent.mkdir(exist_ok=True)
        self._write_json_atomic(path, round_record.to_dict())
        updated_task = replace(
            state.task,
            status="active",
            updated_at=created_at,
        )
        self._write_json_atomic(
            self._task_dir(work_id) / "task.json",
            updated_task.to_dict(),
        )
        return round_record

    def save_revision_audit(
        self,
        work_id: str,
        audit: CatalogRevisionAudit,
    ) -> None:
        """Persist one immutable revision attempt without advancing the task."""

        with self._task_lock(work_id):
            self.resume(work_id)
            path = self._task_dir(work_id) / "revisions" / f"{audit.attempt_id}.json"
            if path.exists():
                raise InputIssue(
                    material="catalog_revision",
                    location=audit.attempt_id,
                    reason="revision attempt has already been recorded",
                    action="generate a new revision attempt",
                )
            path.parent.mkdir(exist_ok=True)
            self._write_json_atomic(path, audit.to_dict())

    def add_decisions(
        self,
        work_id: str,
        decisions: Sequence[UserDecision],
    ) -> TaskState:
        """Atomically append several user decisions or supplemental notes."""

        with self._task_lock(work_id):
            return self._add_decisions_locked(work_id, decisions)

    def _add_decisions_locked(
        self,
        work_id: str,
        decisions: Sequence[UserDecision],
    ) -> TaskState:
        """Append a validated decision batch while holding the task write lock."""

        state = self.resume(work_id)
        if state.task.status == "stopped":
            raise InputIssue(
                material="work_id",
                location=work_id,
                reason="stopped task cannot accept decisions",
                action="create a new task to continue this work",
            )
        for decision in decisions:
            if (
                decision.input_version != state.task.current_input_version
                or decision.baseline != state.task.current_baseline
            ):
                raise InputIssue(
                    material="decision",
                    location=decision.decision_id,
                    reason="decision does not match the current input and baseline",
                    action="review the current findings and submit the decision again",
                )
        path = self._task_dir(work_id) / "decisions" / "decisions.json"
        path.parent.mkdir(exist_ok=True)
        payload = [item.to_dict() for item in state.decisions] + [decision.to_dict() for decision in decisions]
        self._write_json_atomic(path, payload)
        return self.resume(work_id)

    def add_decision(self, work_id: str, decision: UserDecision) -> TaskState:
        """Atomically append one user decision or supplemental note."""

        with self._task_lock(work_id):
            return self._add_decision_locked(work_id, decision)

    def _add_decision_locked(
        self,
        work_id: str,
        decision: UserDecision,
    ) -> TaskState:
        """Append one decision while holding the task write lock."""

        state = self.resume(work_id)
        if state.task.status == "stopped":
            raise InputIssue(
                material="work_id",
                location=work_id,
                reason="stopped task cannot accept a decision",
                action="create a new task to continue this work",
            )
        if (
            decision.input_version != state.task.current_input_version
            or decision.baseline != state.task.current_baseline
        ):
            raise InputIssue(
                material="decision",
                location=decision.decision_id,
                reason="decision does not match the current input and baseline",
                action="review the current findings and submit the decision again",
            )
        path = self._task_dir(work_id) / "decisions" / "decisions.json"
        path.parent.mkdir(exist_ok=True)
        payload = [item.to_dict() for item in state.decisions] + [decision.to_dict()]
        self._write_json_atomic(path, payload)
        return self.resume(work_id)

    def stop(self, work_id: str, reason: str, *, updated_at: str) -> TaskState:
        """Stop a task without deleting any persisted material."""

        with self._task_lock(work_id):
            return self._stop_locked(work_id, reason, updated_at=updated_at)

    def _stop_locked(
        self,
        work_id: str,
        reason: str,
        *,
        updated_at: str,
    ) -> TaskState:
        """Stop a task while holding the task write lock."""

        task = self.get(work_id)
        updated = replace(
            task,
            status="stopped",
            stop_reason=reason,
            updated_at=updated_at,
        )
        self._write_json_atomic(
            self._task_dir(work_id) / "task.json",
            updated.to_dict(),
        )
        return self.resume(work_id)

    def save_formal_result(
        self,
        work_id: str,
        *,
        input_version: int,
        baseline: int,
        output_format: str,
        report: dict[str, object] | None,
    ) -> tuple[str, str, str | None]:
        """Write the current passed Intent list and an optional report."""

        with self._task_lock(work_id):
            return self._save_formal_result_locked(
                work_id,
                input_version=input_version,
                baseline=baseline,
                output_format=output_format,
                report=report,
            )

    def read_formal_result(self, reference: str) -> bytes:
        """Read one formal-result file without escaping private task storage."""

        candidate = (self._tasks_root.parent / Path(reference)).resolve()
        if self._tasks_root != candidate and self._tasks_root not in candidate.parents:
            raise InputIssue(
                material="formal_result",
                location="result reference",
                reason="formal result reference is outside task storage",
                action="request the current formal result again",
            )
        if not candidate.is_file():
            raise InputIssue(
                material="formal_result",
                location="result reference",
                reason="formal result file does not exist",
                action="request the current formal result again",
            )
        return candidate.read_bytes()

    def _save_formal_result_locked(
        self,
        work_id: str,
        *,
        input_version: int,
        baseline: int,
        output_format: str,
        report: dict[str, object] | None,
    ) -> tuple[str, str, str | None]:
        """Write a formal result while holding the task write lock."""

        state = self.resume(work_id)
        if input_version != state.task.current_input_version or baseline != state.task.current_baseline:
            raise InputIssue(
                material="acceptance_result",
                location=work_id,
                reason="result does not match the current input and baseline",
                action="aggregate the current task state again",
            )
        if output_format not in {"csv", "xlsx"}:
            raise InputIssue(
                material="output_format",
                location=output_format,
                reason="formal result format must be csv or xlsx",
                action="use the format of the current Intent input",
            )

        result_dir = self._task_dir(work_id) / "results" / f"v{input_version:03d}-b{baseline:03d}"
        result_dir.mkdir(parents=True, exist_ok=True)
        intent_path = result_dir / f"intents.{output_format}"
        intents = self.get_intents(work_id)
        if output_format == "csv":
            temporary = intent_path.with_name(f".{intent_path.name}.{uuid4().hex}.tmp")
            try:
                with temporary.open("w", encoding="utf-8-sig", newline="") as handle:
                    writer = csv.writer(handle)
                    writer.writerow(("intent_name", "intent_description", "layer"))
                    writer.writerows((item.intent_name, item.intent_description, item.layer) for item in intents)
                os.replace(temporary, intent_path)
            finally:
                if temporary.exists():
                    temporary.unlink()
        else:
            temporary = intent_path.with_name(f".{intent_path.name}.{uuid4().hex}.tmp")
            workbook = Workbook()
            worksheet = workbook.active
            worksheet.title = str(state.task.completeness_summary.get("worksheet", "Intents"))
            worksheet.append(("intent_name", "intent_description", "layer"))
            for item in intents:
                worksheet.append((item.intent_name, item.intent_description, item.layer))
            try:
                workbook.save(temporary)
                os.replace(temporary, intent_path)
            finally:
                workbook.close()
                if temporary.exists():
                    temporary.unlink()

        report_path: Path | None = None
        if report is not None:
            report_path = result_dir / "acceptance-report.json"
            self._write_json_atomic(report_path, report)
        relative_intent = intent_path.relative_to(self._tasks_root.parent).as_posix()
        relative_report = (
            report_path.relative_to(self._tasks_root.parent).as_posix() if report_path is not None else None
        )
        digest = sha256(intent_path.read_bytes()).hexdigest()
        return relative_intent, digest, relative_report

    def get_text_material(self, work_id: str, material: str) -> tuple[str, str]:
        """Read one user-provided text material referenced by the task."""

        task = self.get(work_id)
        details = task.materials.get(material)
        if details is None or details.get("source") != "user_provided":
            raise InputIssue(
                material=material,
                location=work_id,
                reason="task does not contain a user-provided material",
                action="use the default material or create a task with this material",
            )
        stored_reference = details.get("stored_reference")
        expected_prefix = f"tasks/{work_id}/materials/"
        if not stored_reference or not stored_reference.replace("\\", "/").startswith(expected_prefix):
            raise InputIssue(
                material=material,
                location=work_id,
                reason="stored material reference is invalid",
                action="report the task record as unreadable; do not follow the reference",
            )
        relative_name = stored_reference.replace("\\", "/")[len(expected_prefix):]
        has_relative_name = bool(relative_name)
        contains_posix_separator = "/" in relative_name
        contains_windows_separator = "\\" in relative_name
        if not all((has_relative_name, not contains_posix_separator, not contains_windows_separator)):
            raise InputIssue(
                material=material,
                location=stored_reference,
                reason="stored material reference is invalid",
                action="report the task record as unreadable; do not follow the reference",
            )
        material_file = self._task_dir(work_id) / "materials" / relative_name
        try:
            return material_file.read_text(encoding="utf-8"), str(material_file)
        except (OSError, UnicodeError) as exc:
            raise InputIssue(
                material=material,
                location=str(material_file),
                reason="stored material cannot be read",
                action="report the task material as unreadable and provide it again in a new task",
            ) from exc

    def _task_dir(self, work_id: str) -> Path:
        if not _WORK_ID.fullmatch(work_id):
            raise InputIssue(
                material="work_id",
                location=work_id,
                reason="work_id has an invalid format",
                action="use the work_id returned by create_task",
            )
        return self._tasks_root / work_id

    def _initialize_state(self, task: TaskRecord) -> None:
        task_dir = self._task_dir(task.work_id)
        version_dir = task_dir / "versions" / "v001"
        baseline_dir = task_dir / "baselines" / "b001"
        rounds_dir = task_dir / "rounds"
        if (version_dir / "version.json").is_file() and (baseline_dir / "baseline.json").is_file():
            rounds_dir.mkdir(exist_ok=True)
            return
        try:
            version_dir.mkdir(parents=True, exist_ok=True)
            intents_target = version_dir / "intents.jsonl"
            if not intents_target.is_file():
                shutil.copyfile(task_dir / "intents.jsonl", intents_target)
            version = InputVersion(
                1,
                f"tasks/{task.work_id}/versions/v001/intents.jsonl",
                None,
                task.created_at,
            )
            self._write_json_atomic(version_dir / "version.json", version.to_dict())

            baseline_dir.mkdir(parents=True, exist_ok=True)
            principles = task.materials["layer_principles"]
            config = task.materials["agent_config"]
            baseline = AcceptanceBaseline(
                1,
                principles.get("stored_reference", principles["reference"]),
                config.get("stored_reference", config["reference"]),
                None,
                task.created_at,
            )
            self._write_json_atomic(
                baseline_dir / "baseline.json",
                baseline.to_dict(),
            )
            rounds_dir.mkdir(exist_ok=True)
        except (OSError, KeyError, ValueError) as exc:
            raise InputIssue(
                material="work_id",
                location=task.work_id,
                reason="task state cannot be initialized",
                action="report the task as unreadable; do not create a replacement task",
            ) from exc

    @staticmethod
    def _write_json_atomic(path: Path, payload: object) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        temporary = path.with_name(f".{path.name}.{uuid4().hex}.tmp")
        try:
            temporary.write_text(
                json.dumps(payload, ensure_ascii=False, indent=2) + "\n",
                encoding="utf-8",
            )
            os.replace(temporary, path)
        finally:
            if temporary.exists():
                temporary.unlink()

    @staticmethod
    def _write_intents_atomic(
        path: Path,
        intents: Sequence[IntentRecord],
    ) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        temporary = path.with_name(f".{path.name}.{uuid4().hex}.tmp")
        try:
            with temporary.open("w", encoding="utf-8") as handle:
                for intent in intents:
                    handle.write(json.dumps(intent.to_dict(), ensure_ascii=False) + "\n")
            os.replace(temporary, path)
        finally:
            if temporary.exists():
                temporary.unlink()
