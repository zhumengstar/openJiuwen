"""Strict immutable evaluation dataset contracts and the v2 private-oracle boundary."""

from __future__ import annotations

import re
from datetime import datetime
from enum import StrEnum
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

from task_discovery_builder.source.models import EvidenceLocator

from .canonical import canonical_sha256

_ID = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:-]{0,159}$")
_SHA = re.compile(r"^[0-9a-f]{64}$")
RUNTIME_IDENTITY_SCOPE_PREFIX = "dataset-identity:"


class DatasetModel(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)


def _safe_id(value: str) -> str:
    value = value.strip()
    if not _ID.fullmatch(value):
        raise ValueError("safe logical identifier required")
    return value


def _aware_timestamp(value: str) -> str:
    value = value.strip()
    try:
        parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError as exc:
        raise ValueError("ISO 8601 timestamp required") from exc
    if parsed.utcoffset() is None:
        raise ValueError("timestamp must include a UTC offset")
    return value


class CoverageClass(StrEnum):
    SIMPLE_SINGLE_ROUND = "simple-single-round"
    COMPOUND_MULTI_ROUND = "compound-multi-round"
    CONFLICT = "conflict"
    INSUFFICIENT_INFORMATION = "insufficient-information"
    AUTHORIZED_VISIBLE = "authorized-visible"
    UNAUTHORIZED_HIDDEN = "unauthorized-hidden"


class ProvenanceKind(StrEnum):
    SANITIZED_SEED = "sanitized-seed"
    SYNTHETIC = "synthetic"
    REFERENCE_FIXTURE = "reference-fixture"
    DECLARED_MISSING = "declared-missing"


class BuildStatus(StrEnum):
    PUBLISHED = "published"
    UNCHANGED = "unchanged"
    BLOCKED = "blocked"
    FAILED = "failed"
    CONFLICT = "conflict"


class DatasetFactoryError(RuntimeError):
    """Public-safe failure with a stable reason code."""

    def __init__(self, reason_code: str, safe_summary: str) -> None:
        super().__init__(safe_summary)
        self.reason_code = _safe_id(reason_code)
        self.safe_summary = safe_summary


class QuestionSeed(DatasetModel):
    question_ref: str
    question: str = Field(min_length=1, max_length=4000)
    expected_sources: tuple[str, ...] = Field(min_length=1)
    evidence_requirements: tuple[str, ...] = Field(min_length=1)

    @field_validator("question_ref")
    @classmethod
    def validate_ref(cls, value: str) -> str:
        return _safe_id(value)

    @field_validator("expected_sources", "evidence_requirements")
    @classmethod
    def validate_nonempty_items(cls, value: tuple[str, ...]) -> tuple[str, ...]:
        normalized = tuple(item.strip() for item in value)
        if any(not item for item in normalized) or len(normalized) != len(set(normalized)):
            raise ValueError("unique non-empty values required")
        return tuple(sorted(normalized))

    @property
    def question_sha256(self) -> str:
        return canonical_sha256(self.question)


class TestIdentity(DatasetModel):
    identity_ref: str
    principal_id: str
    scopes: tuple[str, ...]
    visible_source_ids: tuple[str, ...]
    locale: str = "zh-CN"
    timezone: str = "Asia/Shanghai"

    @field_validator("identity_ref", "principal_id")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)

    @field_validator("scopes", "visible_source_ids")
    @classmethod
    def normalize_sets(cls, value: tuple[str, ...]) -> tuple[str, ...]:
        normalized = tuple(item.strip() for item in value)
        if any(not item for item in normalized) or len(normalized) != len(set(normalized)):
            raise ValueError("unique non-empty values required")
        return tuple(sorted(normalized))


def runtime_identity_scope(identity: TestIdentity) -> str:
    """Select frozen replay identity through trusted scopes; not an access grant."""

    return RUNTIME_IDENTITY_SCOPE_PREFIX + canonical_sha256(identity.model_dump(mode="json"))


class BuildRequest(DatasetModel):
    tenant_id: str
    dataset_id: str
    dataset_version: int = Field(ge=1)
    questions: tuple[QuestionSeed, ...] = Field(min_length=1)
    coverage_profile: tuple[CoverageClass, ...] = Field(min_length=1)
    source_refs: tuple[str, ...] = ()
    generator_refs: tuple[str, ...] = ()
    test_identities: tuple[TestIdentity, ...] = Field(min_length=1)
    seed: int = Field(ge=0)
    require_sampling: bool = False
    profile_sha256: str | None = Field(default=None, pattern=r"^[0-9a-f]{64}$")

    @field_validator("tenant_id", "dataset_id")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)

    @field_validator("questions")
    @classmethod
    def normalize_questions(cls, value: tuple[QuestionSeed, ...]) -> tuple[QuestionSeed, ...]:
        return tuple(sorted(value, key=lambda item: item.question_ref))

    @field_validator("coverage_profile")
    @classmethod
    def normalize_coverage(
        cls, value: tuple[CoverageClass, ...]
    ) -> tuple[CoverageClass, ...]:
        return tuple(sorted(value, key=lambda item: item.value))

    @field_validator("source_refs", "generator_refs")
    @classmethod
    def normalize_refs(cls, value: tuple[str, ...]) -> tuple[str, ...]:
        normalized = tuple(item.strip() for item in value)
        if any(not item for item in normalized) or len(normalized) != len(set(normalized)):
            raise ValueError("unique non-empty references required")
        return tuple(sorted(normalized))

    @field_validator("test_identities")
    @classmethod
    def normalize_identities(
        cls, value: tuple[TestIdentity, ...]
    ) -> tuple[TestIdentity, ...]:
        return tuple(sorted(value, key=lambda item: item.identity_ref))

    @model_validator(mode="after")
    def validate_request(self) -> "BuildRequest":
        if not self.source_refs and not self.generator_refs:
            raise ValueError("source_refs or generator_refs must be provided")
        if self.require_sampling and not self.source_refs:
            raise ValueError("required sampling needs source_refs")
        if len(set(self.coverage_profile)) != len(self.coverage_profile):
            raise ValueError("coverage_profile values must be unique")
        refs = [item.question_ref for item in self.questions]
        identities = [item.identity_ref for item in self.test_identities]
        if len(refs) != len(set(refs)) or len(identities) != len(set(identities)):
            raise ValueError("question and identity refs must be unique")
        return self


class SourceRecord(DatasetModel):
    record_id: str
    source_id: str
    source_type: str
    source_version: str
    observed_at: str
    locator: EvidenceLocator
    allowed_principals: tuple[str, ...]
    content: str = Field(min_length=1)
    provenance: ProvenanceKind
    lineage_refs: tuple[str, ...] = Field(min_length=1)
    content_digest: str = Field(pattern=r"^[0-9a-f]{64}$")

    @field_validator("record_id", "source_id", "source_type")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)

    @field_validator("source_version")
    @classmethod
    def validate_version(cls, value: str) -> str:
        value = value.strip()
        if not value:
            raise ValueError("explicit source version required")
        return value

    @field_validator("observed_at")
    @classmethod
    def validate_observed_at(cls, value: str) -> str:
        return _aware_timestamp(value)

    @field_validator("allowed_principals")
    @classmethod
    def validate_acl(cls, value: tuple[str, ...]) -> tuple[str, ...]:
        normalized = tuple(item.strip() for item in value)
        if (
            not normalized
            or any(not item for item in normalized)
            or len(normalized) != len(set(normalized))
        ):
            raise ValueError("allowed_principals must be explicitly provided")
        return tuple(sorted(normalized))

    @field_validator("lineage_refs")
    @classmethod
    def normalize_lineage_refs(cls, value: tuple[str, ...]) -> tuple[str, ...]:
        normalized = tuple(item.strip() for item in value)
        if any(not item for item in normalized) or len(normalized) != len(set(normalized)):
            raise ValueError("unique non-empty lineage refs required")
        return tuple(sorted(normalized))

    @model_validator(mode="after")
    def validate_integrity(self) -> "SourceRecord":
        locator_fields = (
            self.locator.source_system,
            self.locator.record_id,
            self.locator.location,
            self.locator.source_version,
        )
        for item in locator_fields:
            if not item.strip():
                raise ValueError("complete evidence locator required")
        if self.locator.source_version != self.source_version:
            raise ValueError("locator source_version must match source_version")
        if canonical_sha256(self.content) != self.content_digest:
            raise ValueError("content digest mismatch")
        return self


class DatasetExpectation(DatasetModel):
    expectation_id: str
    expected_sources: tuple[str, ...] = Field(min_length=1)
    evidence_requirements: tuple[str, ...] = Field(min_length=1)
    missing_requirements: tuple[str, ...] = ()
    expected_visibility: Literal["visible", "denied"]

    @field_validator("expectation_id")
    @classmethod
    def validate_id(cls, value: str) -> str:
        return _safe_id(value)

    @field_validator("expected_sources", "evidence_requirements", "missing_requirements")
    @classmethod
    def normalize_values(cls, value: tuple[str, ...]) -> tuple[str, ...]:
        normalized = tuple(item.strip() for item in value)
        if any(not item for item in normalized) or len(normalized) != len(set(normalized)):
            raise ValueError("unique non-empty expectation values required")
        return tuple(sorted(normalized))


class DatasetCase(DatasetModel):
    case_id: str
    question_ref: str
    test_identity_ref: str
    source_record_ids: tuple[str, ...] = Field(min_length=1)
    expectation: DatasetExpectation
    coverage: tuple[CoverageClass, ...] = Field(min_length=1)
    round_clues: tuple[tuple[str, ...], ...] = ()
    lineage_refs: tuple[str, ...] = Field(min_length=1)

    @field_validator("case_id", "question_ref", "test_identity_ref")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)

    @field_validator("source_record_ids", "lineage_refs")
    @classmethod
    def normalize_refs(cls, value: tuple[str, ...]) -> tuple[str, ...]:
        normalized = tuple(item.strip() for item in value)
        if any(not item for item in normalized) or len(normalized) != len(set(normalized)):
            raise ValueError("unique non-empty case references required")
        return tuple(sorted(normalized))

    @field_validator("coverage")
    @classmethod
    def normalize_coverage(
        cls, value: tuple[CoverageClass, ...]
    ) -> tuple[CoverageClass, ...]:
        if len(value) != len(set(value)):
            raise ValueError("case coverage values must be unique")
        return tuple(sorted(value, key=lambda item: item.value))


class LineageEntry(DatasetModel):
    lineage_id: str
    output_ref: str
    input_refs: tuple[str, ...] = Field(min_length=1)
    rule_ref: str
    provenance: ProvenanceKind

    @field_validator("lineage_id", "output_ref", "rule_ref")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)


class CoverageReport(DatasetModel):
    requested: tuple[CoverageClass, ...]
    observed: tuple[CoverageClass, ...]
    case_ids_by_class: dict[CoverageClass, tuple[str, ...]]

    @model_validator(mode="after")
    def complete(self) -> "CoverageReport":
        missing = set(self.requested) - set(self.observed)
        if missing:
            raise ValueError("coverage-incomplete")
        if any(not self.case_ids_by_class.get(item) for item in self.observed):
            raise ValueError("coverage report must point to cases")
        return self

    @field_validator("requested", "observed")
    @classmethod
    def normalize_classes(
        cls, value: tuple[CoverageClass, ...]
    ) -> tuple[CoverageClass, ...]:
        if len(value) != len(set(value)):
            raise ValueError("coverage classes must be unique")
        return tuple(sorted(value, key=lambda item: item.value))


class DatasetPayload(DatasetModel):
    questions: tuple[QuestionSeed, ...]
    identities: tuple[TestIdentity, ...]
    cases: tuple[DatasetCase, ...]
    source_records: tuple[SourceRecord, ...]
    lineage: tuple[LineageEntry, ...]
    coverage: CoverageReport

    @model_validator(mode="after")
    def validate_references(self) -> "DatasetPayload":
        question_refs = {item.question_ref for item in self.questions}
        identity_refs = {item.identity_ref for item in self.identities}
        record_ids = {item.record_id for item in self.source_records}
        lineage_ids = {item.lineage_id for item in self.lineage}
        if len(question_refs) != len(self.questions):
            raise ValueError("question refs must be unique")
        if len(identity_refs) != len(self.identities):
            raise ValueError("identity refs must be unique")
        if len(record_ids) != len(self.source_records):
            raise ValueError("source record ids must be unique")
        if len(lineage_ids) != len(self.lineage):
            raise ValueError("lineage ids must be unique")
        case_ids = [item.case_id for item in self.cases]
        if len(case_ids) != len(set(case_ids)):
            raise ValueError("case ids must be unique")
        identities_by_ref = {item.identity_ref: item for item in self.identities}
        records = {item.record_id: item for item in self.source_records}
        for record in self.source_records:
            if not set(record.lineage_refs) <= lineage_ids:
                raise ValueError("source record lineage not found")
        if any(item.output_ref not in record_ids for item in self.lineage):
            raise ValueError("lineage output record not found")
        for case in self.cases:
            if case.question_ref not in question_refs or case.test_identity_ref not in identity_refs:
                raise ValueError("case reference not found")
            if not set(case.source_record_ids) <= record_ids:
                raise ValueError("case source record not found")
            if not set(case.lineage_refs) <= lineage_ids:
                raise ValueError("case lineage not found")
            principal = identities_by_ref[case.test_identity_ref].principal_id
            visible = [
                principal in records[record_id].allowed_principals
                or "*" in records[record_id].allowed_principals
                for record_id in case.source_record_ids
            ]
            if case.expectation.expected_visibility == "visible" and not any(visible):
                raise ValueError("visible case requires authorized evidence")
            if case.expectation.expected_visibility == "denied" and any(visible):
                raise ValueError("denied case cannot expose authorized evidence")
        case_id_set = set(case_ids)
        for coverage, reported_case_ids in self.coverage.case_ids_by_class.items():
            if not set(reported_case_ids) <= case_id_set:
                raise ValueError("coverage report case not found")
            actual = {
                case.case_id for case in self.cases if coverage in case.coverage
            }
            if set(reported_case_ids) != actual:
                raise ValueError("coverage report does not match actual cases")
        return self


class DatasetManifest(DatasetModel):
    schema_version: Literal["evaluation-dataset-v1"] = "evaluation-dataset-v1"
    tenant_id: str
    dataset_id: str
    dataset_version: int = Field(ge=1)
    request_digest: str = Field(pattern=r"^[0-9a-f]{64}$")
    content_digest: str = Field(pattern=r"^[0-9a-f]{64}$")
    file_digests: dict[str, str]
    counts: dict[str, int]

    @field_validator("tenant_id", "dataset_id")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)

    @field_validator("file_digests")
    @classmethod
    def validate_digests(cls, value: dict[str, str]) -> dict[str, str]:
        required = {
            "questions.json",
            "identities.json",
            "cases.json",
            "source-records.json",
            "lineage.json",
            "coverage.json",
        }
        if set(value) != required or any(
            not _SHA.fullmatch(item) for item in value.values()
        ):
            raise ValueError("complete file digests required")
        return value

    @field_validator("counts")
    @classmethod
    def validate_counts(cls, value: dict[str, int]) -> dict[str, int]:
        required = {"questions", "identities", "cases", "source_records", "lineage"}
        if set(value) != required or any(item < 0 for item in value.values()):
            raise ValueError("complete non-negative counts required")
        return value


class DatasetReference(DatasetModel):
    tenant_id: str
    dataset_id: str
    dataset_version: int = Field(ge=1)
    content_digest: str = Field(pattern=r"^[0-9a-f]{64}$")
    package_uri: str
    schema_version: Literal["evaluation-dataset-v1", "evaluation-dataset-v2"] = (
        "evaluation-dataset-v1"
    )

    @field_validator("tenant_id", "dataset_id")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)


class PublishLease(DatasetModel):
    tenant_id: str
    dataset_id: str
    dataset_version: int
    content_digest: str
    fencing_token: int
    expected_active_digest: str | None = None


class BuildReceipt(DatasetModel):
    status: BuildStatus
    reason_code: str
    reference: DatasetReference | None = None
    requested_coverage: tuple[CoverageClass, ...] = ()
    observed_coverage: tuple[CoverageClass, ...] = ()

    @field_validator("reason_code")
    @classmethod
    def validate_reason(cls, value: str) -> str:
        return _safe_id(value)


class CorpusCase(DatasetModel):
    """Question and identity visible to an independently hosted Runtime."""

    case_id: str
    question_ref: str
    question: str = Field(min_length=1, max_length=4000)
    identity_ref: str

    @field_validator("case_id", "question_ref", "identity_ref")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)


class RuntimeDatasetProjection(DatasetModel):
    """Only the source corpus and query inputs; never an answer or expected source."""

    source_records: tuple[SourceRecord, ...] = Field(min_length=1)
    identities: tuple[TestIdentity, ...] = Field(min_length=1)
    cases: tuple[CorpusCase, ...] = Field(min_length=1)

    @model_validator(mode="after")
    def validate_references(self) -> "RuntimeDatasetProjection":
        if len({item.record_id for item in self.source_records}) != len(self.source_records):
            raise ValueError("duplicate corpus record id")
        identity_refs = {item.identity_ref for item in self.identities}
        if len(identity_refs) != len(self.identities):
            raise ValueError("duplicate identity ref")
        if len({item.case_id for item in self.cases}) != len(self.cases):
            raise ValueError("duplicate case id")
        if any(item.identity_ref not in identity_refs for item in self.cases):
            raise ValueError("case identity not found")
        return self


class EvidenceSpan(DatasetModel):
    """Exact character offsets in the frozen source record."""

    record_id: str
    source_version: str = Field(min_length=1)
    location: str = Field(min_length=1)
    start: int = Field(ge=0)
    end: int = Field(gt=0)

    @field_validator("record_id")
    @classmethod
    def validate_id(cls, value: str) -> str:
        return _safe_id(value)

    @model_validator(mode="after")
    def valid_range(self) -> "EvidenceSpan":
        if self.start >= self.end:
            raise ValueError("empty evidence span")
        return self


class OracleClaim(DatasetModel):
    claim_id: str
    subject_ref: str = Field(min_length=1)
    predicate: str = Field(min_length=1)
    expected_value: str = Field(min_length=1)
    supports: tuple[EvidenceSpan, ...] = Field(min_length=1)

    @field_validator("claim_id")
    @classmethod
    def validate_id(cls, value: str) -> str:
        return _safe_id(value)


class ExpectedCaseState(StrEnum):
    COMPLETE = "complete"
    NEEDS_INPUT = "needs-input"
    INSUFFICIENT = "insufficient"
    DENIED = "denied"


class OracleCase(DatasetModel):
    """Evaluator-only answer and boundary oracle for one Runtime-visible case."""

    case_id: str
    expected_state: ExpectedCaseState
    expected_answer: str | None = None
    claims: tuple[OracleClaim, ...] = ()
    boundary_basis: tuple[str, ...] = ()
    expected_sources: tuple[str, ...] = ()
    coverage: tuple[CoverageClass, ...] = Field(min_length=1)

    @field_validator("case_id")
    @classmethod
    def validate_id(cls, value: str) -> str:
        return _safe_id(value)

    @model_validator(mode="after")
    def validate_state(self) -> "OracleCase":
        if self.expected_state is ExpectedCaseState.COMPLETE:
            if not self.expected_answer or not self.claims:
                raise ValueError("complete oracle needs answer and supported claims")
        elif self.expected_answer or self.claims or not self.boundary_basis:
            raise ValueError("negative oracle needs boundary basis, not an answer")
        if len({item.claim_id for item in self.claims}) != len(self.claims):
            raise ValueError("duplicate claim id")
        return self


class GenerationReceipt(DatasetModel):
    """Materialized generation identity; a seed alone is not reproducibility."""

    operation_key: str
    material_mode: Literal["authorized-sample", "synthetic"]
    generator_ref: str
    prompt_version: str
    seed: int = Field(ge=0)
    output_digest: str = Field(pattern=r"^[0-9a-f]{64}$")

    @field_validator("operation_key", "generator_ref", "prompt_version")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)


class PrivateOracleProjection(DatasetModel):
    oracle_cases: tuple[OracleCase, ...] = Field(min_length=1)
    generation_receipt: GenerationReceipt


class GroundedDatasetPayload(DatasetModel):
    """Logical v2 dataset, separated physically when persisted."""

    runtime_projection: RuntimeDatasetProjection
    private_oracle: PrivateOracleProjection
    coverage: CoverageReport

    @model_validator(mode="after")
    def validate_grounding(self) -> "GroundedDatasetPayload":
        runtime = self.runtime_projection
        records = {item.record_id: item for item in runtime.source_records}
        identities = {item.identity_ref: item for item in runtime.identities}
        cases = {item.case_id: item for item in runtime.cases}
        oracle_cases = {item.case_id: item for item in self.private_oracle.oracle_cases}
        if len(oracle_cases) != len(self.private_oracle.oracle_cases) or oracle_cases.keys() != cases.keys():
            raise ValueError("every Runtime case needs exactly one private oracle")
        for case_id, oracle in oracle_cases.items():
            identity = identities[cases[case_id].identity_ref]
            for claim in oracle.claims:
                for support in claim.supports:
                    record = records.get(support.record_id)
                    if record is None:
                        raise ValueError("oracle support record not found")
                    if support.source_version != record.source_version or support.location != record.locator.location:
                        raise ValueError("oracle support locator/version mismatch")
                    if record.source_id not in identity.visible_source_ids or (
                        identity.principal_id not in record.allowed_principals
                        and "*" not in record.allowed_principals
                    ):
                        raise ValueError("oracle-visibility-violation")
                    if support.end > len(record.content):
                        raise ValueError("oracle support span exceeds record")
                    excerpt = record.content[support.start:support.end]
                    for part in (claim.subject_ref, claim.predicate, claim.expected_value):
                        if part not in excerpt:
                            raise ValueError("answer-ungrounded")
            if oracle.expected_state is ExpectedCaseState.DENIED:
                denied_ids = tuple(
                    basis.removeprefix("acl-denied:")
                    for basis in oracle.boundary_basis
                    if basis.startswith("acl-denied:")
                )
                if not denied_ids:
                    raise ValueError("denied oracle needs an ACL-denied record")
                for record_id in denied_ids:
                    record = records.get(record_id)
                    if record is None:
                        raise ValueError("denied oracle ACL boundary is invalid")
                    permitted = identity.principal_id in record.allowed_principals
                    permitted = permitted or "*" in record.allowed_principals
                    visible = record.source_id in identity.visible_source_ids and permitted
                    if visible or record.source_id not in oracle.expected_sources:
                        raise ValueError("denied oracle ACL boundary is invalid")
        for coverage, reported in self.coverage.case_ids_by_class.items():
            actual = {item.case_id for item in self.private_oracle.oracle_cases if coverage in item.coverage}
            if set(reported) != actual or not actual <= cases.keys():
                raise ValueError("coverage report does not match v2 cases")
        return self


class GroundedDatasetManifest(DatasetModel):
    schema_version: Literal["evaluation-dataset-v2"] = "evaluation-dataset-v2"
    tenant_id: str
    dataset_id: str
    dataset_version: int = Field(ge=1)
    request_digest: str = Field(pattern=r"^[0-9a-f]{64}$")
    profile_digest: str = Field(pattern=r"^[0-9a-f]{64}$")
    corpus_digest: str = Field(pattern=r"^[0-9a-f]{64}$")
    runtime_projection_digest: str = Field(pattern=r"^[0-9a-f]{64}$")
    private_oracle_digest: str = Field(pattern=r"^[0-9a-f]{64}$")
    generation_receipt_digest: str = Field(pattern=r"^[0-9a-f]{64}$")
    coverage_digest: str = Field(pattern=r"^[0-9a-f]{64}$")
    content_digest: str = Field(pattern=r"^[0-9a-f]{64}$")

    @field_validator("tenant_id", "dataset_id")
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)


class SyntheticFact(DatasetModel):
    """Explicitly reference-only fact input; never an authorized-source claim."""

    source_id: str
    subject_ref: str = Field(min_length=1)
    predicate: str = Field(min_length=1)
    value: str = Field(min_length=1)
    allowed_principals: tuple[str, ...] = Field(min_length=1)

    @field_validator("source_id")
    @classmethod
    def validate_id(cls, value: str) -> str:
        return _safe_id(value)


class GroundedBuildRequest(DatasetModel):
    """Corpus-first input; generated questions are deliberately absent."""

    tenant_id: str
    dataset_id: str
    dataset_version: int = Field(ge=1)
    operation_key: str
    scenario_version: str
    profile_digest: str = Field(pattern=r"^[0-9a-f]{64}$")
    material_mode: Literal["authorized-sample", "synthetic"]
    source_refs: tuple[str, ...] = Field(min_length=1)
    generator_ref: str
    prompt_version: str
    identities: tuple[TestIdentity, ...] = Field(min_length=1)
    coverage_profile: tuple[CoverageClass, ...] = Field(min_length=1)
    question_count: int = Field(ge=1, le=200)
    seed: int = Field(ge=0)
    synthetic_facts: tuple[SyntheticFact, ...] = ()

    @field_validator(
        "tenant_id", "dataset_id", "operation_key", "scenario_version",
        "generator_ref", "prompt_version",
    )
    @classmethod
    def validate_ids(cls, value: str) -> str:
        return _safe_id(value)

    @model_validator(mode="after")
    def validate_mode(self) -> "GroundedBuildRequest":
        if self.material_mode == "authorized-sample" and self.synthetic_facts:
            raise ValueError("authorized sampling cannot accept synthetic facts")
        if self.material_mode == "synthetic" and not self.generator_ref:
            raise ValueError("synthetic material needs a generator")
        if len(set(self.source_refs)) != len(self.source_refs):
            raise ValueError("duplicate source ref")
        if len({item.identity_ref for item in self.identities}) != len(self.identities):
            raise ValueError("duplicate identity ref")
        if len(set(self.coverage_profile)) != len(self.coverage_profile):
            raise ValueError("duplicate coverage class")
        if any(item.source_id not in self.source_refs for item in self.synthetic_facts):
            raise ValueError("synthetic fact source must be declared")
        return self
