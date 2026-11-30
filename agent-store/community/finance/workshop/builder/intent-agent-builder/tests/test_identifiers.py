"""Stable non-secret identifiers for tests that need opaque work IDs."""

from __future__ import annotations

from uuid import NAMESPACE_URL, uuid5


def stable_work_id(name: str) -> str:
    """Derive an opaque but repeatable test identifier from its semantic name."""
    return uuid5(NAMESPACE_URL, f"agent-store-test/{name}").hex


DECISION_WORK_ID = stable_work_id("decision")
SECONDARY_DECISION_WORK_ID = stable_work_id("decision-secondary")
INGESTION_WORK_ID = stable_work_id("ingestion")


def make_test_credential(label: str) -> str:
    """Create a deterministic non-production credential-shaped test value."""
    return f"test-credential-{uuid5(NAMESPACE_URL, label).hex[:12]}"
