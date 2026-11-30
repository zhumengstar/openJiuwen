"""Deterministic catalog-to-data lineage and alignment contracts."""

from __future__ import annotations

import csv
import hashlib
import json
import re
import unicodedata
from collections.abc import Mapping
from datetime import UTC, datetime
from pathlib import Path
from typing import Any
from zipfile import BadZipFile

from openpyxl import load_workbook
from openpyxl.utils.exceptions import InvalidFileException

from data_factory.synthesis.catalog import load_intent_catalog

LINEAGE_SCHEMA_VERSION = "1.0"
LINEAGE_MANIFEST_NAME = "data_lineage_manifest.json"
ALIGNMENT_REPORT_NAME = "catalog_alignment_report.json"
ALIGNMENT_STATUSES = frozenset({"aligned", "affected", "unknown"})
_LABEL_FIELDS = (
    "intentlist",
    "expected_intents",
    "expected_intent",
    "intent_name",
    "intent",
    "label",
)


def sha256_file(path: str | Path) -> str:
    """Return the lowercase SHA-256 digest for one file."""

    digest = hashlib.sha256()
    with Path(path).open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _normalized_text(value: Any) -> str:
    return " ".join(unicodedata.normalize("NFKC", str(value or "")).split())


def catalog_identity(path: str | Path, *, locator: str = "") -> dict[str, Any]:
    """Build a stable identity from the catalog's public semantic fields."""

    source = Path(path)
    intents: list[dict[str, str]] = []
    for row in load_intent_catalog(source):
        name = _normalized_text(row.get("intent_name"))
        description = _normalized_text(row.get("intent_description"))
        canonical = json.dumps(
            {"intent_description": description, "intent_name": name},
            ensure_ascii=False,
            sort_keys=True,
            separators=(",", ":"),
        )
        intents.append(
            {
                "intent_name": name,
                "fingerprint": hashlib.sha256(canonical.encode("utf-8")).hexdigest(),
                "definition_fingerprint": hashlib.sha256(description.encode("utf-8")).hexdigest(),
            }
        )
    intents.sort(key=lambda item: (item["intent_name"], item["fingerprint"]))
    semantic = json.dumps(intents, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return {
        "locator": locator or source.name,
        "sha256": sha256_file(source),
        "semantic_digest": hashlib.sha256(semantic.encode("utf-8")).hexdigest(),
        "intent_count": len(intents),
        "intents": intents,
    }


def build_lineage_manifest(
    *,
    catalog_path: str | Path,
    catalog_locator: str,
    assets: Mapping[str, str | Path],
) -> dict[str, Any]:
    """Build the public lineage manifest without exposing host absolute paths."""

    asset_records = []
    for locator, path in sorted(assets.items()):
        asset_path = Path(path)
        if asset_path.is_file():
            asset_records.append(
                {
                    "locator": str(locator).replace("\\", "/"),
                    "sha256": sha256_file(asset_path),
                }
            )
    return {
        "schema_version": LINEAGE_SCHEMA_VERSION,
        "kind": "data_factory_lineage",
        "created_at": datetime.now(UTC).isoformat(),
        "source_catalog": catalog_identity(catalog_path, locator=catalog_locator),
        "assets": asset_records,
    }


def write_lineage_manifest(
    path: str | Path,
    *,
    catalog_path: str | Path,
    catalog_locator: str,
    assets: Mapping[str, str | Path],
) -> dict[str, Any]:
    """Write and return a lineage manifest."""

    manifest = build_lineage_manifest(
        catalog_path=catalog_path,
        catalog_locator=catalog_locator,
        assets=assets,
    )
    target = Path(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    return manifest


def _intent_map(identity: Mapping[str, Any]) -> dict[str, dict[str, str]]:
    records = identity.get("intents")
    if not isinstance(records, list):
        return {}
    return {
        str(item["intent_name"]): {
            "fingerprint": str(item.get("fingerprint") or ""),
            "definition_fingerprint": str(item.get("definition_fingerprint") or ""),
        }
        for item in records
        if isinstance(item, dict) and item.get("intent_name")
    }


def compare_catalog_lineage(
    *,
    catalog_path: str | Path,
    catalog_locator: str,
    manifest: Mapping[str, Any] | None,
    assets: Mapping[str, str | Path],
    accepted_catalog_sha256: str = "",
) -> dict[str, Any]:
    """Compare current files to lineage and return aligned/affected/unknown."""

    current = catalog_identity(catalog_path, locator=catalog_locator)
    report: dict[str, Any] = {
        "schema_version": LINEAGE_SCHEMA_VERSION,
        "kind": "catalog_alignment",
        "checked_at": datetime.now(UTC).isoformat(),
        "status": "unknown",
        "current_catalog": {key: current[key] for key in ("locator", "sha256", "semantic_digest", "intent_count")},
        "changes": {
            "added": [],
            "removed": [],
            "renamed": [],
            "definition_changed": [],
        },
        "issues": [],
    }
    expected = str(accepted_catalog_sha256 or "").casefold()
    if expected and current["sha256"] != expected:
        report["issues"].append("catalog_sha256_mismatches_ingestion_acceptance")
        return report
    if not isinstance(manifest, Mapping):
        report["issues"].append("lineage_manifest_missing")
        return report
    previous = manifest.get("source_catalog")
    recorded_assets = manifest.get("assets")
    if not isinstance(previous, Mapping) or not isinstance(recorded_assets, list):
        report["issues"].append("lineage_manifest_invalid")
        return report
    if not assets:
        report["issues"].append("data_asset_missing")
        return report

    recorded_by_locator: dict[str, str] = {}
    for item in recorded_assets:
        if not isinstance(item, Mapping):
            report["issues"].append("lineage_manifest_invalid")
            return report
        locator = str(item.get("locator") or "").replace("\\", "/")
        digest = str(item.get("sha256") or "").casefold()
        has_locator = bool(locator)
        has_digest = bool(digest)
        is_duplicate_locator = locator in recorded_by_locator
        if not all((has_locator, has_digest, not is_duplicate_locator)):
            report["issues"].append("lineage_manifest_invalid")
            return report
        recorded_by_locator[locator] = digest
    provided_assets = {str(locator).replace("\\", "/"): path for locator, path in assets.items()}
    missing_assets = sorted(set(recorded_by_locator) - set(provided_assets))
    if missing_assets:
        report["issues"].extend(f"manifest_asset_missing_from_request:{locator}" for locator in missing_assets)
        return report
    unrecorded_assets = sorted(set(provided_assets) - set(recorded_by_locator))
    if unrecorded_assets:
        report["issues"].extend(f"asset_not_recorded:{locator}" for locator in unrecorded_assets)
        return report
    for normalized, path in provided_assets.items():
        recorded_digest = recorded_by_locator.get(normalized)
        if not Path(path).is_file() or sha256_file(path) != recorded_digest:
            report["issues"].append(f"asset_sha256_mismatch:{normalized}")
            return report

    if previous.get("semantic_digest") == current["semantic_digest"]:
        report["status"] = "aligned"
        return report

    old = _intent_map(previous)
    new = _intent_map(current)
    added = sorted(set(new) - set(old))
    removed = sorted(set(old) - set(new))
    changed: list[str] = []
    for name in set(old) & set(new):
        if old[name]["fingerprint"] != new[name]["fingerprint"]:
            changed.append(name)
    changed.sort()
    # A rename is only asserted when an unchanged normalized description gives
    # one unambiguous removed-to-added match. Otherwise it remains add/remove.
    renamed: list[dict[str, str]] = []
    for old_name in list(removed):
        matches: list[str] = []
        old_fingerprint = old[old_name]["definition_fingerprint"]
        if old_fingerprint:
            for new_name in added:
                if old_fingerprint == new[new_name]["definition_fingerprint"]:
                    matches.append(new_name)
        if len(matches) == 1:
            new_name = matches[0]
            renamed.append({"from": old_name, "to": new_name})
            removed.remove(old_name)
            added.remove(new_name)
    report["status"] = "affected"
    report["changes"] = {
        "added": added,
        "removed": removed,
        "renamed": renamed,
        "definition_changed": changed,
    }
    return report


def _labels_from_value(value: Any) -> set[str]:
    if isinstance(value, list):
        return {_normalized_text(item) for item in value if _normalized_text(item)}
    if not isinstance(value, str):
        return {_normalized_text(value)} if _normalized_text(value) else set()
    text = value.strip()
    if text.startswith("["):
        try:
            parsed = json.loads(text)
        except json.JSONDecodeError:
            parsed = None
        if isinstance(parsed, list):
            return _labels_from_value(parsed)
    return {_normalized_text(item) for item in re.split(r"[,;|，；]", text) if _normalized_text(item)}


def _record_labels(record: Mapping[str, Any]) -> set[str]:
    labels: set[str] = set()
    for key in _LABEL_FIELDS:
        if key in record:
            labels.update(_labels_from_value(record[key]))
    return labels


def _has_supported_label_field(record: Mapping[str, Any]) -> bool:
    return any(key in record for key in _LABEL_FIELDS)


def _json_records(value: Any) -> list[Mapping[str, Any]]:
    if isinstance(value, list):
        return [item for item in value if isinstance(item, Mapping)]
    if not isinstance(value, Mapping):
        return []
    for key in ("samples", "records", "items", "data"):
        nested = value.get(key)
        if isinstance(nested, list):
            return [item for item in nested if isinstance(item, Mapping)]
    return [value]


def _load_labeled_asset_records(path: str | Path) -> list[Mapping[str, Any]] | None:
    """Load records only when the asset exposes one supported label schema."""

    source = Path(path)
    schema_recognized = False
    try:
        if source.suffix.casefold() == ".json":
            records = _json_records(json.loads(source.read_text(encoding="utf-8")))
        elif source.suffix.casefold() == ".jsonl":
            records = []
            for line in source.read_text(encoding="utf-8").splitlines():
                if not line.strip():
                    continue
                item = json.loads(line)
                if isinstance(item, Mapping):
                    records.append(item)
        elif source.suffix.casefold() == ".csv":
            with source.open("r", encoding="utf-8-sig", newline="") as stream:
                reader = csv.DictReader(stream)
                fields = set(reader.fieldnames or ())
                if not fields.intersection(_LABEL_FIELDS):
                    return None
                schema_recognized = True
                records = list(reader)
        elif source.suffix.casefold() == ".xlsx":
            workbook = load_workbook(source, read_only=True, data_only=True)
            try:
                rows = workbook.active.iter_rows(values_only=True)
                header = next(rows, None)
                if not header:
                    return None
                fields = [_normalized_text(value) if value is not None else "" for value in header]
                if not set(fields).intersection(_LABEL_FIELDS):
                    return None
                schema_recognized = True
                records = [
                    {field: (row[index] if index < len(row) else None) for index, field in enumerate(fields) if field}
                    for row in rows
                    if row and any(value not in (None, "") for value in row)
                ]
            finally:
                workbook.close()
        else:
            return None
    except (
        OSError,
        UnicodeError,
        json.JSONDecodeError,
        csv.Error,
        BadZipFile,
        InvalidFileException,
    ):
        return None
    if not records:
        return [] if schema_recognized else None
    if any(not _has_supported_label_field(record) for record in records):
        return None
    return records


def affected_asset_records(path: str | Path, affected_intents: set[str]) -> list[dict[str, Any]] | None:
    """Return normalized records that explicitly reference affected Intents.

    ``None`` means the asset cannot be inspected safely. Queries are never used
    to infer a label; the returned labels come only from supported schema fields.
    """

    records = _load_labeled_asset_records(path)
    if records is None:
        return None
    affected: list[dict[str, Any]] = []
    for index, record in enumerate(records, start=1):
        labels = _record_labels(record)
        if not labels.intersection(affected_intents):
            continue
        query = _normalized_text(record.get("query"))
        if not query:
            return None
        affected.append(
            {
                "row_id": _normalized_text(record.get("sample_id")) or str(index),
                "query": query,
                "context": _normalized_text(record.get("context")),
                "intentlist": sorted(labels),
                "raw": dict(record),
            }
        )
    return affected


def count_affected_asset_records(path: str | Path, affected_intents: set[str]) -> int | None:
    """Count records that explicitly reference affected Intent labels.

    ``None`` means the asset format cannot be inspected safely. This helper
    never asks a model to infer labels from query text.
    """

    records = affected_asset_records(path, affected_intents)
    if records is None:
        return None
    return len(records)


def assess_lineage_reconciliation(report: Mapping[str, Any], *, assets: Mapping[str, str | Path]) -> dict[str, Any]:
    """Decide whether an affected lineage can be safely rebound without edits.

    A definition-only change with no data record referencing that Intent does
    not affect the supplied asset. Any referenced record requires semantic
    revalidation; structural catalog changes are not silently treated as safe.
    """

    changes = report.get("changes")
    if report.get("status") != "affected" or not isinstance(changes, Mapping):
        return {
            "safe_to_rebind": False,
            "affected_intents": [],
            "affected_record_count": 0,
            "issues": ["affected_alignment_report_required"],
        }
    definition_changed = {
        _normalized_text(item) for item in changes.get("definition_changed", []) if _normalized_text(item)
    }
    structural = any(bool(changes.get(key)) for key in ("added", "removed", "renamed"))
    affected = set(definition_changed)
    for key in ("added", "removed"):
        for item in changes.get(key, []):
            label = _normalized_text(item)
            if label:
                affected.add(label)
    for rename in changes.get("renamed", []):
        if isinstance(rename, Mapping):
            for label in (
                _normalized_text(rename.get("from")),
                _normalized_text(rename.get("to")),
            ):
                if label:
                    affected.add(label)
    counts: dict[str, int] = {}
    issues: list[str] = []
    if not affected:
        issues.append("catalog_change_set_empty")
    for locator, path in assets.items():
        count = count_affected_asset_records(path, affected)
        if count is None:
            issues.append(f"asset_reconciliation_unsupported:{locator}")
        else:
            counts[str(locator).replace("\\", "/")] = count
    total = sum(counts.values())
    if structural:
        issues.append("structural_catalog_change_requires_data_update")
    if total:
        issues.append("affected_samples_require_semantic_revalidation")
    return {
        "safe_to_rebind": not issues,
        "affected_intents": sorted(affected),
        "affected_record_count": total,
        "asset_record_counts": counts,
        "issues": issues,
    }


def load_json_object(path: str | Path) -> dict[str, Any] | None:
    """Load a JSON object, returning None for absent/non-object content."""

    try:
        value = json.loads(Path(path).read_text(encoding="utf-8"))
    except (OSError, UnicodeError, json.JSONDecodeError):
        return None
    return value if isinstance(value, dict) else None


def accepted_catalog_digest(acceptance: Mapping[str, Any] | None) -> str:
    """Read the accepted formal catalog digest from known acceptance shapes."""

    if not isinstance(acceptance, Mapping):
        return ""
    formal = acceptance.get("formal_result")
    if isinstance(formal, Mapping) and formal.get("sha256"):
        return str(formal["sha256"])
    result = acceptance.get("result")
    if isinstance(result, Mapping):
        nested = result.get("acceptance")
        if isinstance(nested, Mapping):
            return accepted_catalog_digest(nested)
    return ""


def write_alignment_report(path: str | Path, report: Mapping[str, Any]) -> None:
    target = Path(path)
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(
        json.dumps(dict(report), ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
