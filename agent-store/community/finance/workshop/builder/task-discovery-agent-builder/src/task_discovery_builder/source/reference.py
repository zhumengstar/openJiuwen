"""Contract-consistent, deny-first adapter for sanitized JSON snapshots."""

from __future__ import annotations

import hashlib
from collections.abc import Iterable, Mapping
from typing import Any

from .models import (
    AccessContext,
    AuthorizationDecision,
    AuthorizedChangeSet,
    AuthorizedRecordEnvelope,
    ConnectorDefinition,
    EvidenceLocator,
    MappedField,
    MappingPreview,
    RejectedRecord,
    canonical_json,
    stable_id,
    access_scope_id,
)


class ReferenceSnapshotAdapter:
    """Read deterministic sanitized snapshots without claiming production status."""

    def __init__(
        self,
        definition: ConnectorDefinition,
        records: Iterable[Mapping[str, Any]],
    ):
        self.definition = definition
        self._records = tuple(dict(record) for record in records)

    def _is_authorized(
        self, record: Mapping[str, Any], context: AccessContext
    ) -> bool:
        principals = tuple(record.get(self.definition.principals_field, ()))
        purposes = tuple(record.get(self.definition.purposes_field, ()))
        return context.principal_id in principals and context.purpose in purposes

    def _mapped(
        self, record: Mapping[str, Any]
    ) -> tuple[dict[str, MappedField], tuple[str, ...]]:
        mapped: dict[str, MappedField] = {}
        missing: list[str] = []
        record_id = str(record.get("record_id", "unknown"))
        for rule in self.definition.mappings:
            if rule.source_field not in record or record[rule.source_field] is None:
                if rule.required:
                    missing.append(rule.standard_field)
                continue
            mapped[rule.standard_field] = MappedField(
                value=record[rule.source_field],
                source_field=rule.source_field,
                source_location=f"{record_id}.{rule.source_field}",
            )
        return mapped, tuple(sorted(missing))

    def preview(
        self, record: Mapping[str, Any], context: AccessContext
    ) -> MappingPreview:
        if not self._is_authorized(record, context):
            return MappingPreview(
                connector_id=self.definition.connector_id,
                granted=False,
                status="blocked",
                reason_code="source_authorization_denied",
            )
        mapped, missing = self._mapped(record)
        return MappingPreview(
            connector_id=self.definition.connector_id,
            granted=True,
            mapped_fields=mapped,
            missing_required=missing,
            status="blocked" if missing else "ready",
            reason_code="required_mapping_missing" if missing else "ok",
        )

    def read_changes(
        self, context: AccessContext, cursor: int = 0
    ) -> AuthorizedChangeSet:
        if cursor < 0 or cursor > len(self._records):
            raise ValueError("cursor is outside the snapshot")
        envelopes: list[AuthorizedRecordEnvelope] = []
        rejected: list[RejectedRecord] = []
        for record in self._records[cursor:]:
            record_id = str(record.get("record_id", "missing"))
            if not self._is_authorized(record, context):
                rejected.append(
                    RejectedRecord(
                        record_digest=stable_id(
                            "reject",
                            self.definition.connector_id,
                            record_id,
                        ),
                        reason_code="source_authorization_denied",
                    )
                )
                continue
            mapped, missing = self._mapped(record)
            source_version = str(record.get(self.definition.version_field, "")).strip()
            if missing or not source_version:
                rejected.append(
                    RejectedRecord(
                        record_digest=stable_id(
                            "reject",
                            self.definition.connector_id,
                            record_id,
                        ),
                        reason_code=(
                            "required_mapping_missing"
                            if missing
                            else "source_version_missing"
                        ),
                    )
                )
                continue
            values = {name: trace.value for name, trace in mapped.items()}
            business_key = str(values["workcase_key"])
            observed_at = str(values["observed_at"])
            infrastructure = {
                "record_id",
                "workcase_key",
                "observed_at",
                "effective_from",
                "effective_to",
            }
            payload = {
                name: value
                for name, value in values.items()
                if name not in infrastructure
            }
            content_digest = hashlib.sha256(
                canonical_json(payload).encode("utf-8")
            ).hexdigest()
            envelope_id = stable_id(
                "env",
                context.tenant_id,
                self.definition.connector_id,
                record_id,
                source_version,
            )
            visible_fields = tuple(sorted(payload))
            envelopes.append(
                AuthorizedRecordEnvelope(
                    envelope_id=envelope_id,
                    tenant_id=context.tenant_id,
                    access_scope=access_scope_id(context),
                    connector_id=self.definition.connector_id,
                    source_record_id=record_id,
                    source_kind=self.definition.source_kind,
                    source_version=source_version,
                    business_key=business_key,
                    locator=EvidenceLocator(
                        source_system=self.definition.connector_id,
                        record_id=record_id,
                        location=str(
                            record.get(self.definition.locator_field, record_id)
                        ),
                        source_version=source_version,
                    ),
                    effective_from=values.get("effective_from"),
                    effective_to=values.get("effective_to"),
                    observed_at=observed_at,
                    authorization=AuthorizationDecision(
                        granted=True,
                        decision_source="reference-snapshot-policy",
                        policy_version=context.policy_version,
                        visible_fields=visible_fields,
                        reason_code="granted",
                    ),
                    mapped_fields=mapped,
                    payload=payload,
                    content_digest=content_digest,
                    supersedes=record.get("supersedes"),
                    withdrawn=bool(record.get("withdrawn", False)),
                )
            )
        status = "completed"
        if self.definition.validation_errors():
            status = "blocked"
        return AuthorizedChangeSet(
            connector_id=self.definition.connector_id,
            cursor_before=cursor,
            cursor_after=len(self._records),
            envelopes=tuple(envelopes),
            rejected=tuple(rejected),
            status=status,
            reason_code=(
                "connector_validation_failed" if status == "blocked" else "ok"
            ),
        )
