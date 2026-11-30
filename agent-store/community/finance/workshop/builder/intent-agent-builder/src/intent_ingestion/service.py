"""Business methods for creating and querying an ingestion task."""

from __future__ import annotations

import json
from collections.abc import Mapping, Sequence
from dataclasses import asdict, dataclass, replace
from datetime import UTC, datetime
from pathlib import Path
from typing import Any
from uuid import uuid4

from .feedback import FeedbackResult, SuggestionPort, build_feedback
from .ingestion import read_intent_list, validate_optional_material
from .intelligence import CandidateDiscoveryPort, CatalogRevisionPort, ConflictReviewPort
from .models import InputIssue, IntentRecord, TaskRecord, TaskState, UserDecision
from .principles import (
    load_default_layer_principles,
    parse_layer_principles,
)
from .reporting import (
    AcceptanceResult,
    FormalResultRef,
    aggregate_acceptance,
)
from .revision import (
    CatalogRevisionAudit,
    CatalogRevisionProposal,
    apply_catalog_revision,
)
from .storage import FileTaskStore
from .validation import StructureCheckResult, check_intent_structure
from .validation.semantic import (
    SemanticCandidate,
    SemanticCheckResult,
)
from .validation.semantic import (
    check_semantic_conflicts as run_semantic_check,
)

DEFAULT_LAYER_PRINCIPLES = "builtin://intent-ingestion/layer-principles/0.1.0"
DEFAULT_AGENT_CONFIG = "builtin://intent-ingestion/agent-config/0.1.0"
DIAGNOSTIC_EVIDENCE_SCHEMA = "intent-ingestion-diagnostic-evidence/v1"
_DIAGNOSTIC_CONFLICT_TYPES = {
    "synonym_or_duplicate",
    "description_boundary_overlap",
    "layer_or_dimension_mismatch",
}


@dataclass(frozen=True, slots=True)
class ReviewRoundResult:
    """One coherent review round built from the same structure and semantics."""

    task: TaskRecord
    structure: StructureCheckResult
    semantic: SemanticCheckResult
    feedback: FeedbackResult
    acceptance: AcceptanceResult

    def to_dict(self) -> dict[str, object]:
        structure = asdict(self.structure)
        structure["passed"] = self.structure.passed
        return {
            "task": self.task.to_dict(),
            "structure": structure,
            "semantic": self.semantic.to_dict(),
            "feedback": self.feedback.to_dict(),
            "acceptance": self.acceptance.to_dict(),
        }


@dataclass(frozen=True, slots=True)
class CatalogRevisionResult:
    """One accepted proposal plus the complete review of its new version."""

    proposal: CatalogRevisionProposal
    review: ReviewRoundResult

    def to_dict(self) -> dict[str, object]:
        return {
            "proposal": self.proposal.to_dict(),
            "review": self.review.to_dict(),
        }


class IntentIngestionService:
    """Business API for creating tasks and checking Intent structure."""

    def __init__(
        self,
        storage_root: str | Path,
        *,
        candidate_discovery: CandidateDiscoveryPort | None = None,
        conflict_reviewer: ConflictReviewPort | None = None,
        suggestion_provider: SuggestionPort | None = None,
        catalog_reviser: CatalogRevisionPort | None = None,
    ) -> None:
        self._store = FileTaskStore(storage_root)
        self._candidate_discovery = candidate_discovery
        self._conflict_reviewer = conflict_reviewer
        self._suggestion_provider = suggestion_provider
        self._catalog_reviser = catalog_reviser

    def create_task(
        self,
        intent_list: str | Path,
        *,
        layer_principles: str | Path | None = None,
        agent_config: str | Path | None = None,
        diagnostic_evidence: str | Path | None = None,
        task_description: str | None = None,
    ) -> TaskRecord:
        intents, completeness = read_intent_list(intent_list)
        work_id = uuid4().hex
        optional_materials: dict[str, Path] = {}

        materials: dict[str, dict[str, str]] = {
            "intent_list": {
                "source": "user_provided",
                "reference": str(Path(intent_list)),
                "stored_reference": f"tasks/{work_id}/intents.jsonl",
            }
        }

        if layer_principles is None:
            materials["layer_principles"] = {
                "source": "default",
                "reference": DEFAULT_LAYER_PRINCIPLES,
            }
        else:
            path = validate_optional_material(
                layer_principles,
                material="layer_principles",
                allowed_suffixes={".md"},
            )
            target = "layer-principles.md"
            optional_materials[target] = path
            materials["layer_principles"] = {
                "source": "user_provided",
                "reference": str(path),
                "stored_reference": f"tasks/{work_id}/materials/{target}",
            }

        if agent_config is None:
            materials["agent_config"] = {
                "source": "default",
                "reference": DEFAULT_AGENT_CONFIG,
            }
        else:
            path = validate_optional_material(
                agent_config,
                material="agent_config",
                allowed_suffixes={".yaml", ".yml"},
            )
            _validate_agent_config(path)
            target = f"agent-config{path.suffix.lower()}"
            optional_materials[target] = path
            materials["agent_config"] = {
                "source": "user_provided",
                "reference": str(path),
                "stored_reference": f"tasks/{work_id}/materials/{target}",
            }

        if diagnostic_evidence is not None:
            path = validate_optional_material(
                diagnostic_evidence,
                material="diagnostic_evidence",
                allowed_suffixes={".json"},
            )
            _load_diagnostic_candidates(path.read_text(encoding="utf-8"), intents, path)
            target = "diagnostic-evidence.json"
            optional_materials[target] = path
            materials["diagnostic_evidence"] = {
                "source": "user_provided",
                "reference": str(path),
                "stored_reference": f"tasks/{work_id}/materials/{target}",
            }

        description = task_description.strip() if task_description is not None and task_description.strip() else None
        task = TaskRecord(
            work_id=work_id,
            status="created",
            materials=materials,
            input_version_ref=f"tasks/{work_id}/intents.jsonl",
            completeness_summary=completeness,
            task_description=description,
            created_at=datetime.now(UTC).isoformat(),
        )
        self._store.create(task, intents, optional_materials)
        return task

    def get_task(self, work_id: str) -> TaskRecord:
        return self._store.get(work_id)

    def check_structure(self, work_id: str) -> StructureCheckResult:
        """Check the saved Intent snapshot against its effective Layer principles."""

        principles = self._load_principles(work_id)
        return check_intent_structure(
            self._store.get_intents(work_id),
            principles,
        )

    def _load_principles(self, work_id: str):
        task = self._store.get(work_id)
        material = task.materials["layer_principles"]
        if material["source"] == "default":
            principles = load_default_layer_principles()
        else:
            text, source = self._store.get_text_material(
                work_id,
                "layer_principles",
            )
            principles = parse_layer_principles(text, source=source)
        return principles

    async def check_semantic_conflicts(self, work_id: str) -> SemanticCheckResult:
        """Discover and strictly review semantic conflicts for the whole task."""

        state = self._store.resume(work_id)
        if state.task.status == "stopped":
            raise InputIssue(
                material="work_id",
                location=work_id,
                reason="stopped task cannot run a new review round",
                action="create a new task to continue this work",
            )
        structure = self.check_structure(work_id)
        result = await self._evaluate_semantics(work_id, structure)
        self._store.add_round(
            work_id,
            status=result.status,
            result={
                "structure": {
                    "passed": structure.passed,
                    "findings": [asdict(item) for item in structure.findings],
                },
                "semantic": result.to_dict(),
            },
            created_at=_utc_now(),
        )
        return result

    async def run_review_round(
        self,
        work_id: str,
        *,
        review_targets: Sequence[Mapping[str, Any]] | None = None,
    ) -> ReviewRoundResult:
        """Run, persist, explain, and aggregate one internally consistent round."""

        state = self._store.resume(work_id)
        if state.task.status == "stopped":
            raise InputIssue(
                material="work_id",
                location=work_id,
                reason="stopped task cannot run a new review round",
                action="create a new task to continue this work",
            )
        structure = self.check_structure(work_id)
        targeted_candidates = self._targeted_review_candidates(
            work_id,
            review_targets,
        )
        semantic = await self._evaluate_semantics(
            work_id,
            structure,
            additional_diagnostic_candidates=targeted_candidates,
        )
        feedback = await build_feedback(
            structure.findings,
            semantic.findings,
            suggestion_port=self._suggestion_provider,
        )
        self._store.add_round(
            work_id,
            status=semantic.status,
            result={
                "structure": {
                    "passed": structure.passed,
                    "findings": [asdict(item) for item in structure.findings],
                },
                "semantic": semantic.to_dict(),
                "feedback": feedback.to_dict(),
            },
            created_at=_utc_now(),
        )
        current = self._store.resume(work_id)
        return ReviewRoundResult(
            task=current.task,
            structure=structure,
            semantic=semantic,
            feedback=feedback,
            acceptance=aggregate_acceptance(current),
        )

    async def explain_findings(
        self,
        work_id: str,
        finding_ids: list[str] | tuple[str, ...] | None = None,
    ) -> FeedbackResult:
        """Return feedback saved with the latest current review round."""

        state = self._store.resume(work_id)
        current_rounds = []
        for item in state.review_rounds:
            matches_input_version = item.input_version == state.task.current_input_version
            matches_baseline = item.baseline == state.task.current_baseline
            has_feedback = isinstance(item.result.get("feedback"), dict)
            if all((matches_input_version, matches_baseline, has_feedback)):
                current_rounds.append(item)
        if not current_rounds:
            raise InputIssue(
                material="review_round",
                location=work_id,
                reason="current input has no saved review feedback",
                action="run a review round before requesting findings",
            )
        latest = max(current_rounds, key=lambda item: item.round_number)
        feedback = FeedbackResult.from_dict(dict(latest.result["feedback"]))
        if finding_ids is None:
            return feedback
        requested = set(finding_ids)
        available = {item.finding_id for item in feedback.items}
        unknown = requested - available
        if unknown:
            raise InputIssue(
                material="finding_ids",
                location=work_id,
                reason=f"unknown finding IDs: {', '.join(sorted(unknown))}",
                action="use a finding_id returned by explain_findings",
            )
        return FeedbackResult(tuple(item for item in feedback.items if item.finding_id in requested))

    def resume_task(self, work_id: str) -> TaskState:
        """Restore a task from local files without relying on process memory."""

        return self._store.resume(work_id)

    async def submit_revision(
        self,
        work_id: str,
        intent_list: str | Path,
        *,
        layer_principles: str | Path | None = None,
        agent_config: str | Path | None = None,
        diagnostic_evidence: str | Path | None = None,
        confirm_baseline_change: bool = False,
    ) -> TaskState:
        """Preserve the original revision API while using the coherent round."""

        await self.run_revision_round(
            work_id,
            intent_list,
            layer_principles=layer_principles,
            agent_config=agent_config,
            diagnostic_evidence=diagnostic_evidence,
            confirm_baseline_change=confirm_baseline_change,
        )
        return self._store.resume(work_id)

    async def run_revision_round(
        self,
        work_id: str,
        intent_list: str | Path,
        *,
        layer_principles: str | Path | None = None,
        agent_config: str | Path | None = None,
        diagnostic_evidence: str | Path | None = None,
        confirm_baseline_change: bool = False,
    ) -> ReviewRoundResult:
        """Save one complete revision and return its coherent review result."""

        self._save_revision(
            work_id,
            intent_list,
            layer_principles=layer_principles,
            agent_config=agent_config,
            diagnostic_evidence=diagnostic_evidence,
            confirm_baseline_change=confirm_baseline_change,
        )
        return await self.run_review_round(work_id)

    def _save_revision(
        self,
        work_id: str,
        intent_list: str | Path,
        *,
        layer_principles: str | Path | None = None,
        agent_config: str | Path | None = None,
        diagnostic_evidence: str | Path | None = None,
        confirm_baseline_change: bool = False,
    ) -> TaskState:
        """Persist a complete revision without starting a review round."""

        task = self._store.get(work_id)
        intents, completeness = read_intent_list(intent_list)
        task = replace(task, completeness_summary=completeness)
        next_version = task.current_input_version + 1
        materials = {name: dict(details) for name, details in task.materials.items()}
        optional_materials: dict[str, Path] = {}
        baseline_changed = layer_principles is not None or agent_config is not None
        if baseline_changed and not confirm_baseline_change:
            raise InputIssue(
                material="acceptance_baseline",
                location=work_id,
                reason="Layer principles or Agent configuration change requires confirmation",
                action="set confirm_baseline_change=True after reviewing the new baseline",
            )
        if layer_principles is not None:
            source = validate_optional_material(
                layer_principles,
                material="layer_principles",
                allowed_suffixes={".md"},
            )
            parse_layer_principles(
                source.read_text(encoding="utf-8"),
                source=str(source),
            )
            target = f"v{next_version:03d}-layer-principles.md"
            optional_materials[target] = source
            materials["layer_principles"] = {
                "source": "user_provided",
                "reference": str(source),
                "stored_reference": f"tasks/{work_id}/materials/{target}",
            }
        if agent_config is not None:
            source = validate_optional_material(
                agent_config,
                material="agent_config",
                allowed_suffixes={".yaml", ".yml"},
            )
            _validate_agent_config(source)
            target = f"v{next_version:03d}-agent-config{source.suffix.lower()}"
            optional_materials[target] = source
            materials["agent_config"] = {
                "source": "user_provided",
                "reference": str(source),
                "stored_reference": f"tasks/{work_id}/materials/{target}",
            }
        if diagnostic_evidence is not None:
            source = validate_optional_material(
                diagnostic_evidence,
                material="diagnostic_evidence",
                allowed_suffixes={".json"},
            )
            _load_diagnostic_candidates(source.read_text(encoding="utf-8"), intents, source)
            target = f"v{next_version:03d}-diagnostic-evidence.json"
            optional_materials[target] = source
            materials["diagnostic_evidence"] = {
                "source": "user_provided",
                "reference": str(source),
                "stored_reference": f"tasks/{work_id}/materials/{target}",
            }
        return self._store.add_revision(
            task,
            intents,
            materials=materials,
            optional_materials=optional_materials,
            baseline_changed=baseline_changed,
            updated_at=_utc_now(),
        )

    async def record_decisions(
        self,
        work_id: str,
        *,
        decisions: Sequence[Mapping[str, Any]],
        fallback_note: str = "",
    ) -> TaskState:
        """Register several user judgements in one atomic batch.

        每项形状与单条裁决一致（finding_id + decision，可选 note）；缺省 note 用
        fallback_note 兜底。先整体校验再一次性落盘：任一项非法则整批不持久化。
        """
        state = self._store.resume(work_id)
        feedback = await self.explain_findings(work_id)
        current = {item.finding_id for item in feedback.items}
        prepared: list[UserDecision] = []
        seen_finding_ids: set[str] = set()
        for index, raw in enumerate(decisions):
            finding_id = raw.get("finding_id")
            decision = str(raw.get("decision") or "").strip()
            note = str(raw.get("note") or fallback_note or "").strip()
            try:
                record = UserDecision(
                    decision_id=uuid4().hex,
                    finding_id=finding_id,
                    decision=decision,
                    note=note,
                    input_version=state.task.current_input_version,
                    baseline=state.task.current_baseline,
                    created_at=_utc_now(),
                )
            except ValueError as exc:
                raise InputIssue(
                    material="decisions",
                    location=work_id,
                    reason=f"decision item {index}: {exc}",
                    action="provide confirm/reject with a finding_id for each item",
                ) from exc
            if record.decision != "note":
                if record.finding_id in seen_finding_ids:
                    raise InputIssue(
                        material="decisions",
                        location=record.finding_id or "",
                        reason=f"decision item {index}: duplicate finding_id in one batch",
                        action="submit one decision per finding",
                    )
                seen_finding_ids.add(record.finding_id)
            if record.decision == "note" and record.finding_id:
                # 与单条通道（!47）对称：绑定 note 只能不带 finding_id
                raise InputIssue(
                    material="decisions",
                    location=record.finding_id,
                    reason="note must not be bound to a finding_id",
                    action="omit finding_id when adding a supplemental note",
                )
            if record.decision != "note" and record.finding_id not in current:
                raise InputIssue(
                    material="decisions",
                    location=record.finding_id or "",
                    reason=f"decision item {index}: decision cannot be linked to a current finding",
                    action="use finding_id values returned for the current input version",
                )
            prepared.append(record)
        if not prepared:
            raise InputIssue(
                material="decisions",
                location=work_id,
                reason="decisions batch is empty",
                action="supply at least one decision item",
            )
        return self._store.add_decisions(work_id, prepared)

    async def record_decision(
        self,
        work_id: str,
        *,
        decision: str,
        note: str,
        finding_id: str | None = None,
    ) -> TaskState:
        """Persist a judgement tied to current evidence, or an unbound note."""

        state = self._store.resume(work_id)
        if decision != "note":
            feedback = await self.explain_findings(work_id)
            if finding_id not in {item.finding_id for item in feedback.items}:
                raise InputIssue(
                    material="finding_id",
                    location=finding_id or "",
                    reason="decision cannot be linked to a current finding",
                    action="use a finding_id returned for the current input version",
                )
        try:
            record = UserDecision(
                decision_id=uuid4().hex,
                finding_id=finding_id,
                decision=decision,
                note=note.strip(),
                input_version=state.task.current_input_version,
                baseline=state.task.current_baseline,
                created_at=_utc_now(),
            )
        except ValueError as exc:
            raise InputIssue(
                material="decision",
                location=work_id,
                reason=str(exc),
                action="provide confirm/reject with a finding_id, or note with text",
            ) from exc
        return self._store.add_decision(work_id, record)

    async def revise_confirmed_findings(
        self,
        work_id: str,
        *,
        finding_ids: Sequence[str] | None = None,
    ) -> CatalogRevisionResult:
        """Generate, constrain, persist, and re-review one catalog revision."""

        if self._catalog_reviser is None:
            raise InputIssue(
                material="catalog_revision",
                location=work_id,
                reason="catalog revision capability is not configured",
                action="configure a catalog revision provider and retry",
            )
        state = self._store.resume(work_id)
        if state.task.status == "stopped":
            raise InputIssue(
                material="work_id",
                location=work_id,
                reason="stopped task cannot create a catalog revision",
                action="create a new task to continue this work",
            )
        feedback = await self.explain_findings(work_id)
        available = {item.finding_id: item for item in feedback.items if item.status != "not_conflict"}
        latest_decisions: dict[str, UserDecision] = {}
        for item in state.decisions:
            is_current_decision = all(
                (
                    bool(item.finding_id),
                    item.decision != "note",
                    item.input_version == state.task.current_input_version,
                    item.baseline == state.task.current_baseline,
                )
            )
            if is_current_decision:
                latest_decisions[item.finding_id] = item
        confirmed = {
            finding_id
            for finding_id, decision in latest_decisions.items()
            if decision.decision == "confirm" and finding_id in available
        }
        selected = confirmed if finding_ids is None else set(finding_ids)
        if not selected or not selected.issubset(confirmed):
            raise InputIssue(
                material="finding_ids",
                location=work_id,
                reason="catalog revision requires current confirmed findings",
                action="confirm each current finding before requesting revision",
            )
        selected_feedback = tuple(
            replace(
                available[finding_id],
                evidence=(
                    *available[finding_id].evidence,
                    "Confirmed user decision: " + latest_decisions[finding_id].note,
                ),
            )
            for finding_id in sorted(selected)
        )
        source_version = state.task.current_input_version
        source_baseline = state.task.current_baseline
        finding_ids_for_audit = tuple(item.finding_id for item in selected_feedback)
        attempt_created_at = _utc_now()
        try:
            proposal = await self._catalog_reviser.propose(
                self._store.get_intents(work_id),
                selected_feedback,
                source_version=source_version,
                source_baseline=source_baseline,
            )
        except Exception as exc:
            if isinstance(exc, InputIssue):
                failure_reason = exc.reason
            elif isinstance(exc, ValueError):
                failure_reason = str(exc).strip() or "revision provider did not produce a valid proposal"
            else:
                failure_reason = f"revision provider failed with {type(exc).__name__}"
            self._store.save_revision_audit(
                work_id,
                CatalogRevisionAudit(
                    attempt_id=uuid4().hex,
                    source_version=source_version,
                    source_baseline=source_baseline,
                    finding_ids=finding_ids_for_audit,
                    status="failed",
                    failure_reason=failure_reason,
                    proposal=None,
                    created_at=attempt_created_at,
                ),
            )
            if isinstance(exc, InputIssue):
                raise
            if not isinstance(exc, ValueError):
                raise
            raise InputIssue(
                material="catalog_revision",
                location=work_id,
                reason=failure_reason,
                action="review the confirmed findings and request a new proposal",
            ) from exc

        try:
            if proposal.source_version != source_version or proposal.source_baseline != source_baseline:
                raise ValueError("revision proposal targets a stale task snapshot")
            revised = apply_catalog_revision(
                self._store.get_intents(work_id),
                proposal,
                {item.finding_id: item for item in selected_feedback},
            )
            structure = check_intent_structure(
                revised,
                self._load_principles(work_id),
            )
            if not structure.passed:
                raise ValueError("revision proposal fails the Layer structure rules")
            # A revision immediately reuses every current review material.  Validate
            # those materials against the proposed complete catalog before advancing
            # the immutable-version pointer; otherwise a predictable input error
            # would leave a new version without the promised review round.
            self._diagnostic_candidates_for_intents(work_id, revised)
        except (InputIssue, ValueError) as exc:
            failure_reason = (
                exc.reason if isinstance(exc, InputIssue) else str(exc).strip()
            ) or "revision proposal failed deterministic validation"
            self._store.save_revision_audit(
                work_id,
                CatalogRevisionAudit(
                    attempt_id=proposal.proposal_id,
                    source_version=source_version,
                    source_baseline=source_baseline,
                    finding_ids=finding_ids_for_audit,
                    status="rejected",
                    failure_reason=failure_reason,
                    proposal=proposal,
                    created_at=attempt_created_at,
                ),
            )
            if isinstance(exc, InputIssue):
                raise
            raise InputIssue(
                material="catalog_revision",
                location=work_id,
                reason=failure_reason,
                action="review the confirmed findings and request a new proposal",
            ) from exc

        self._store.save_revision_audit(
            work_id,
            CatalogRevisionAudit(
                attempt_id=proposal.proposal_id,
                source_version=source_version,
                source_baseline=source_baseline,
                finding_ids=finding_ids_for_audit,
                status="accepted",
                failure_reason="",
                proposal=proposal,
                created_at=attempt_created_at,
            ),
        )
        summary = dict(state.task.completeness_summary)
        summary["row_count"] = len(revised)
        self._store.add_revision(
            replace(state.task, completeness_summary=summary),
            revised,
            materials={name: dict(details) for name, details in state.task.materials.items()},
            optional_materials={},
            baseline_changed=False,
            updated_at=_utc_now(),
            expected_input_version=proposal.source_version,
            expected_baseline=proposal.source_baseline,
        )
        review = await self.run_review_round(work_id)
        return CatalogRevisionResult(proposal=proposal, review=review)

    def stop_task(self, work_id: str, reason: str) -> TaskState:
        """Stop a task while preserving all current versions and results."""

        cleaned = reason.strip()
        if not cleaned:
            raise InputIssue(
                material="stop_reason",
                location=work_id,
                reason="stop reason is empty",
                action="provide a short reason for stopping the task",
            )
        return self._store.stop(work_id, cleaned, updated_at=_utc_now())

    def get_acceptance_result(
        self,
        work_id: str,
        *,
        include_report: bool = False,
    ) -> AcceptanceResult:
        """Aggregate current evidence and save formal files only after passing."""

        state = self._store.resume(work_id)
        result = aggregate_acceptance(state)
        if result.conclusion != "passed":
            return result

        output_format = str(state.task.completeness_summary.get("format", "")).lower()
        current_rounds = []
        for item in state.review_rounds:
            if item.input_version == result.input_version and item.baseline == result.baseline:
                current_rounds.append(item)
        latest_round = max(current_rounds, key=lambda item: item.round_number)
        round_structure = dict(latest_round.result.get("structure", {}))
        round_semantic = dict(latest_round.result.get("semantic", {}))
        report = (
            {
                "input_version": result.input_version,
                "baseline": result.baseline,
                "run_status": result.run_status,
                "conclusion": result.conclusion,
                "reason": result.reason,
                "check_scope": {
                    "structure": {
                        "passed": bool(round_structure.get("passed", False)),
                        "finding_count": len(round_structure.get("findings", ())),
                        "intent_count": int(state.task.completeness_summary.get("row_count", 0)),
                    },
                    "candidate_coverage": dict(round_semantic.get("candidate_coverage", {})),
                    "review_coverage": dict(round_semantic.get("review_coverage", {})),
                },
                "active_findings": list(result.active_findings),
                "resolved_findings": list(result.resolved_findings),
            }
            if include_report
            else None
        )
        intent_ref, digest, report_ref = self._store.save_formal_result(
            work_id,
            input_version=result.input_version,
            baseline=result.baseline,
            output_format=output_format,
            report=report,
        )
        return result.with_formal_result(
            FormalResultRef(
                intent_list=intent_ref,
                output_format=output_format,
                sha256=digest,
                report=report_ref,
            )
        )

    def read_formal_result(self, reference: str) -> bytes:
        """Read a previously emitted formal-result file for Runtime handover."""

        return self._store.read_formal_result(reference)

    async def _evaluate_semantics(
        self,
        work_id: str,
        structure: StructureCheckResult,
        *,
        additional_diagnostic_candidates: Sequence[SemanticCandidate] = (),
    ) -> SemanticCheckResult:
        intents = self._store.get_intents(work_id)
        diagnostic_candidates = (
            *additional_diagnostic_candidates,
            *self._diagnostic_candidates_for_intents(work_id, intents),
        )
        return await run_semantic_check(
            intents,
            structure,
            self._candidate_discovery,
            self._conflict_reviewer,
            diagnostic_candidates=diagnostic_candidates,
        )

    def _targeted_review_candidates(
        self,
        work_id: str,
        review_targets: Sequence[Mapping[str, Any]] | None,
    ) -> tuple[SemanticCandidate, ...]:
        """Turn explicit current-catalog pairs into non-verdict review evidence."""

        if review_targets is None:
            return ()
        is_scalar_or_mapping = isinstance(review_targets, (str, bytes, Mapping))
        is_sequence = isinstance(review_targets, Sequence)
        has_targets = bool(review_targets)
        if any((is_scalar_or_mapping, not is_sequence, not has_targets)):
            raise InputIssue(
                material="review_targets",
                location="request",
                reason="review_targets must be a non-empty list",
                action="provide Intent-name pairs and one boundary rule per pair",
            )
        intents = self._store.get_intents(work_id)
        by_name: dict[str, list[IntentRecord]] = {}
        for intent in intents:
            by_name.setdefault(intent.intent_name, []).append(intent)
        candidates: list[SemanticCandidate] = []
        seen_pairs: set[tuple[str, str]] = set()
        for index, target in enumerate(review_targets):
            if not isinstance(target, Mapping):
                raise _review_target_issue(index, "target must be an object")
            raw_names = target.get("intent_names")
            if not isinstance(raw_names, (list, tuple)) or len(raw_names) != 2:
                raise _review_target_issue(index, "intent_names must contain exactly two names")
            names = tuple(str(name).strip() for name in raw_names)
            if any(not name for name in names) or len(set(names)) != 2:
                raise _review_target_issue(index, "intent_names must contain two distinct non-empty names")
            matched: list[IntentRecord] = []
            for name in names:
                matches = by_name.get(name, [])
                if len(matches) != 1:
                    reason = f"Intent name {name!r} is unknown" if not matches else f"Intent name {name!r} is ambiguous"
                    raise _review_target_issue(index, reason)
                matched.append(matches[0])
            boundary_rule = str(target.get("boundary_rule") or "").strip()
            if not boundary_rule or len(boundary_rule) > 2000:
                raise _review_target_issue(index, "boundary_rule must contain 1 to 2000 characters")
            paths = (matched[0].layer, matched[1].layer)
            pair_key = tuple(sorted(paths))
            if pair_key in seen_pairs:
                raise _review_target_issue(index, "target duplicates an earlier pair")
            seen_pairs.add(pair_key)
            candidates.append(
                SemanticCandidate(
                    intent_paths=paths,
                    conflict_type="description_boundary_overlap",
                    evidence=(f"Targeted review boundary evidence: {boundary_rule}",),
                )
            )
        return tuple(candidates)

    def _diagnostic_candidates_for_intents(
        self,
        work_id: str,
        intents: Sequence[IntentRecord],
    ) -> tuple[SemanticCandidate, ...]:
        """Validate and load optional diagnostic evidence for one catalog."""

        task = self._store.get(work_id)
        if "diagnostic_evidence" not in task.materials:
            return ()
        text, source = self._store.get_text_material(work_id, "diagnostic_evidence")
        return _load_diagnostic_candidates(text, intents, source)


def _utc_now() -> str:
    return datetime.now(UTC).isoformat()


def _review_target_issue(index: int, reason: str) -> InputIssue:
    return InputIssue(
        material="review_targets",
        location=f"request.review_targets[{index}]",
        reason=reason,
        action="provide two exact current-catalog Intent names and a boundary rule",
    )


def _load_diagnostic_candidates(
    text: str,
    intents: Sequence[IntentRecord],
    source: str | Path,
) -> tuple[SemanticCandidate, ...]:
    """Parse the narrow optional diagnostic-evidence contract."""

    try:
        payload = json.loads(text)
    except ValueError as exc:
        raise _diagnostic_issue(source, "file must contain valid JSON") from exc
    if not isinstance(payload, dict) or payload.get("schema") != DIAGNOSTIC_EVIDENCE_SCHEMA:
        raise _diagnostic_issue(source, f"schema must be {DIAGNOSTIC_EVIDENCE_SCHEMA}")
    raw_candidates = payload.get("candidates")
    if not isinstance(raw_candidates, list) or not raw_candidates:
        raise _diagnostic_issue(source, "candidates must be a non-empty list")

    known_paths = {item.layer for item in intents}
    candidates: list[SemanticCandidate] = []
    seen: set[tuple[str, str]] = set()
    for index, raw in enumerate(raw_candidates):
        if not isinstance(raw, dict):
            raise _diagnostic_issue(source, f"candidates[{index}] must be an object")
        paths = raw.get("intent_paths")
        if not isinstance(paths, list) or len(paths) != 2:
            raise _diagnostic_issue(
                source,
                f"candidates[{index}].intent_paths must contain two paths",
            )
        exact_paths = tuple(str(path).strip() for path in paths)
        key = tuple(sorted(exact_paths))
        if not all(exact_paths) or len(set(exact_paths)) != 2:
            raise _diagnostic_issue(source, f"candidates[{index}] paths must be distinct")
        if not set(exact_paths).issubset(known_paths):
            raise _diagnostic_issue(
                source,
                f"candidates[{index}] references an unknown Intent path",
            )
        if key in seen:
            raise _diagnostic_issue(source, f"candidates[{index}] duplicates a pair")
        conflict_type = str(raw.get("conflict_type", "")).strip()
        if conflict_type not in _DIAGNOSTIC_CONFLICT_TYPES:
            raise _diagnostic_issue(
                source,
                f"candidates[{index}].conflict_type is unsupported",
            )
        raw_evidence = raw.get("evidence")
        evidence = (
            tuple(str(item).strip() for item in raw_evidence if str(item).strip())
            if isinstance(raw_evidence, list)
            else ()
        )
        if not evidence:
            raise _diagnostic_issue(source, f"candidates[{index}].evidence must be non-empty")
        candidates.append(SemanticCandidate((exact_paths[0], exact_paths[1]), conflict_type, evidence))
        seen.add(key)
    return tuple(candidates)


def _diagnostic_issue(source: str | Path, reason: str) -> InputIssue:
    return InputIssue(
        material="diagnostic_evidence",
        location=str(source),
        reason=reason,
        action="provide a valid Intent Ingestion diagnostic evidence JSON file",
    )


def _validate_agent_config(path: Path) -> None:
    """Validate the deliberately small 0.1.0 Agent configuration contract."""

    values: dict[str, str] = {}
    for line_number, raw_line in enumerate(
        path.read_text(encoding="utf-8").splitlines(),
        start=1,
    ):
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        if ":" not in line:
            raise InputIssue(
                material="agent_config",
                location=f"{path}:{line_number}",
                reason="configuration line must use 'name: value'",
                action="use output_format: same_as_input",
            )
        name, value = (part.strip() for part in line.split(":", 1))
        value = value.strip("\"'")
        has_name = bool(name)
        has_value = bool(value)
        is_duplicate_name = name in values
        if not all((has_name, has_value, not is_duplicate_name)):
            raise InputIssue(
                material="agent_config",
                location=f"{path}:{line_number}",
                reason="configuration name and value must be unique and non-empty",
                action="use one output_format: same_as_input entry",
            )
        values[name] = value

    supported = {
        "output_format": "same_as_input",
    }
    unknown = sorted(set(values) - set(supported))
    if unknown:
        raise InputIssue(
            material="agent_config",
            location=str(path),
            reason=f"unsupported configuration: {', '.join(unknown)}",
            action="remove unsupported entries",
        )
    if not values:
        raise InputIssue(
            material="agent_config",
            location=str(path),
            reason="configuration does not contain a supported entry",
            action="set output_format: same_as_input",
        )
    for name, value in values.items():
        expected = supported.get(name)
        if value != expected:
            raise InputIssue(
                material="agent_config",
                location=str(path),
                reason=f"{name} must be {expected}",
                action=f"set {name}: {expected}",
            )
