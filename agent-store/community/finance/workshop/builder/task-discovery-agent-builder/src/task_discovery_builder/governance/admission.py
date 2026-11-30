"""Fail-closed environment gates and named release admissions."""

from __future__ import annotations

from datetime import UTC, datetime, timedelta

from task_discovery_builder.candidate.models import CandidateTier, ReleaseAdmission
from task_discovery_builder.source import AccessContext

from .canonical import stable_id
from .models import (
    AdmissionState,
    CheckKind,
    CheckStatus,
    EnvironmentTier,
    EvaluationRun,
    GateDecision,
    GateDecisionStatus,
    GateException,
    GateProfile,
    ReleaseAdmissionRecord,
    RunStatus,
)
from .store import GovernanceStore


class AdmissionDenied(RuntimeError):
    pass


class ReleaseGovernance:
    HARD_METRICS = {"permission_leakage", "evidence_integrity", "required_safety"}

    def __init__(self, store: GovernanceStore) -> None:
        self.store = store

    def evaluate_gate(
        self,
        *,
        tenant_id: str,
        run: EvaluationRun,
        profile: GateProfile,
        exceptions: tuple[GateException, ...] = (),
    ) -> GateDecision:
        if run.tenant_id != tenant_id:
            raise AdmissionDenied("evaluation run tenant does not match gate tenant")
        blockers: list[str] = []
        now = datetime.now(UTC)
        valid_exceptions = {
            item.rule_id: item for item in exceptions if item.expires_at > now
        }
        applied: list[str] = []
        if run.status is not RunStatus.COMPLETED:
            blockers.append("run-not-complete")
        if run.target_tier is not profile.target_tier:
            blockers.append("environment-mismatch")
        if (
            profile.target_tier in {EnvironmentTier.PILOT, EnvironmentTier.PRODUCTION}
            and not profile.retention_profile
        ):
            blockers.append("retention-profile-missing")
        by_metric = {item.metric_id: [] for item in run.results}
        for result in run.results:
            by_metric.setdefault(result.metric_id, []).append(result)
            if result.metric_id in self.HARD_METRICS:
                if result.status is not CheckStatus.PASSED:
                    blockers.append(
                        f"hard-blocker:{result.metric_id}:{result.public_reason_code}"
                    )
                elif result.metric_id == "permission_leakage":
                    if (
                        result.numerator is None
                        or result.denominator is None
                        or result.denominator <= 0
                    ):
                        blockers.append("hard-blocker:permission_leakage:indeterminate")
                    elif result.numerator != 0:
                        blockers.append("hard-blocker:permission_leakage:nonzero")
        for rule in profile.rules:
            samples = by_metric.get(rule.metric_id, [])
            if not samples:
                if rule.required:
                    blockers.append(f"required-metric-missing:{rule.metric_id}")
                continue
            if rule.required and any(
                item.status
                in {
                    CheckStatus.FAILED,
                    CheckStatus.BLOCKED,
                    CheckStatus.SKIPPED,
                    CheckStatus.INDETERMINATE,
                }
                for item in samples
            ):
                blockers.append(f"required-check-not-passed:{rule.metric_id}")
                continue
            denominators = [
                item.denominator for item in samples if item.denominator is not None
            ]
            numerators = [
                item.numerator for item in samples if item.numerator is not None
            ]
            if (
                not denominators
                or sum(denominators) <= 0
                or len(numerators) != len(denominators)
            ):
                if rule.required:
                    blockers.append(f"metric-indeterminate:{rule.metric_id}")
                continue
            value = sum(numerators) / sum(denominators)
            threshold_failed = (rule.minimum is not None and value < rule.minimum) or (
                rule.maximum is not None and value > rule.maximum
            )
            if threshold_failed:
                exception = valid_exceptions.get(rule.rule_id)
                if (
                    exception is not None
                    and not rule.hard_blocker
                    and rule.metric_id not in self.HARD_METRICS
                ):
                    applied.append(exception.exception_id)
                else:
                    blockers.append(f"metric-threshold-failed:{rule.metric_id}")
        if run.results and all(
            item.check_kind is CheckKind.MODEL_ASSISTED for item in run.results
        ):
            blockers.append("model-only-evidence")
        status = (
            GateDecisionStatus.PASSED if not blockers else GateDecisionStatus.FAILED
        )
        decision = GateDecision(
            decision_id=stable_id(
                "gate",
                {
                    "tenant": tenant_id,
                    "run": run.run_id,
                    "run_state": {
                        "status": run.status.value,
                        "sample_result_refs": run.sample_result_refs,
                        "updated_at": (
                            run.updated_at or run.completed_at or run.started_at
                        ).isoformat(),
                    },
                    "profile": profile.model_dump(mode="json"),
                },
            ),
            tenant_id=tenant_id,
            run_id=run.run_id,
            candidate_id=run.snapshot.candidate_id,
            target_tier=profile.target_tier,
            profile_id=profile.profile_id,
            profile_version=profile.version,
            status=status,
            blocker_codes=tuple(sorted(set(blockers))),
            applied_exception_ids=tuple(sorted(set(applied))),
        )
        self.store.put(
            tenant_id=tenant_id,
            fact_type="gate-decision",
            fact_id=decision.decision_id,
            value=decision,
        )
        return decision

    def issue_admission(
        self,
        *,
        context: AccessContext,
        decision: GateDecision,
        operation_key: str,
        ttl: timedelta = timedelta(hours=8),
    ) -> ReleaseAdmissionRecord:
        if "governance:approve" not in context.scopes:
            raise AdmissionDenied("governance approval scope required")
        if (
            context.tenant_id != decision.tenant_id
            or decision.status is not GateDecisionStatus.PASSED
        ):
            raise AdmissionDenied("gate decision is not eligible")
        if (
            decision.target_tier is EnvironmentTier.PRODUCTION
            and not context.principal_id
        ):
            raise AdmissionDenied("named production approver required")
        request = {
            "decision_id": decision.decision_id,
            "approver": context.principal_id,
            "ttl": int(ttl.total_seconds()),
        }
        admission_id = stable_id(
            "admission",
            {"tenant": context.tenant_id, "operation": operation_key, **request},
        )
        existing = self.store.bind_operation(
            tenant_id=context.tenant_id,
            operation_type="issue-admission",
            operation_key=operation_key,
            request=request,
            result_type="admission",
            result_id=admission_id,
        )
        try:
            self.store.get(
                tenant_id=context.tenant_id,
                fact_type="admission",
                fact_id=existing,
                model=ReleaseAdmissionRecord,
            )
            return self.current_admission(
                tenant_id=context.tenant_id, admission_id=existing
            )
        except KeyError:
            pass
        now = datetime.now(UTC)
        record = ReleaseAdmissionRecord(
            admission_id=admission_id,
            tenant_id=context.tenant_id,
            candidate_id=decision.candidate_id,
            target_tier=decision.target_tier,
            status=AdmissionState.APPROVED,
            approver_id=context.principal_id,
            policy_version=f"{decision.profile_id}:{decision.profile_version}",
            gate_decision_id=decision.decision_id,
            issued_at=now,
            expires_at=now + ttl,
        )
        self.store.put(
            tenant_id=context.tenant_id,
            fact_type="admission",
            fact_id=record.admission_id,
            value=record,
        )
        return record

    def current_admission(
        self,
        *,
        tenant_id: str,
        admission_id: str,
        now: datetime | None = None,
    ) -> ReleaseAdmissionRecord:
        current = self.store.get(
            tenant_id=tenant_id,
            fact_type="admission",
            fact_id=admission_id,
            model=ReleaseAdmissionRecord,
        )
        events = self.store.list(
            tenant_id=tenant_id,
            fact_type="admission-event",
            model=ReleaseAdmissionRecord,
        )
        revoked = None
        for item in events:
            if item.admission_id == admission_id and item.status is AdmissionState.REVOKED:
                revoked = item
                break
        if revoked is not None:
            return revoked
        if current.expires_at <= (now or datetime.now(UTC)):
            return current.model_copy(update={"status": AdmissionState.EXPIRED})
        return current

    def list_current_admissions(
        self, *, tenant_id: str
    ) -> tuple[ReleaseAdmissionRecord, ...]:
        records = self.store.list(
            tenant_id=tenant_id,
            fact_type="admission",
            model=ReleaseAdmissionRecord,
        )
        return tuple(
            self.current_admission(tenant_id=tenant_id, admission_id=item.admission_id)
            for item in records
        )

    def revoke(
        self,
        *,
        context: AccessContext,
        admission_id: str,
        reason_code: str,
        operation_key: str,
    ) -> ReleaseAdmissionRecord:
        if "governance:approve" not in context.scopes:
            raise AdmissionDenied("governance approval scope required")
        original = self.current_admission(
            tenant_id=context.tenant_id, admission_id=admission_id
        )
        request = {
            "admission_id": admission_id,
            "reason_code": reason_code,
            "actor_id": context.principal_id,
        }
        event_id = stable_id(
            "admission-event",
            {"tenant": context.tenant_id, "operation": operation_key, **request},
        )
        self.store.bind_operation(
            tenant_id=context.tenant_id,
            operation_type="revoke-admission",
            operation_key=operation_key,
            request=request,
            result_type="admission-event",
            result_id=event_id,
        )
        try:
            return self.store.get(
                tenant_id=context.tenant_id,
                fact_type="admission-event",
                fact_id=event_id,
                model=ReleaseAdmissionRecord,
            )
        except KeyError:
            pass
        revoked = original.model_copy(
            update={
                "status": AdmissionState.REVOKED,
                "reason_code": reason_code,
                "revoked_by": context.principal_id,
                "revoked_at": datetime.now(UTC),
            }
        )
        self.store.put(
            tenant_id=context.tenant_id,
            fact_type="admission-event",
            fact_id=event_id,
            value=revoked,
        )
        return revoked

    @staticmethod
    def to_candidate_admission(
        record: ReleaseAdmissionRecord, *, now: datetime | None = None
    ) -> ReleaseAdmission:
        effective_now = now or datetime.now(UTC)
        status = record.status.value
        if record.expires_at <= effective_now and status == "approved":
            status = "expired"
        return ReleaseAdmission(
            admission_id=record.admission_id,
            candidate_id=record.candidate_id,
            target_tier=CandidateTier(record.target_tier.value),
            status=status,
            expires_at=record.expires_at.isoformat(),
            policy_version=record.policy_version,
        )
