"""Delivery projection (FEAT-006): mode paths + report minimums."""

from __future__ import annotations

from pathlib import Path
from typing import Any

from openpyxl import load_workbook

# Always required artifact keys per mode (after a completed run that reached the stage).
REQUIRED_KEYS: dict[str, list[str]] = {
    "data_synthesis": [
        "candidate_samples",
        "synthesis_report",
        "data_lineage_manifest",
    ],
    "data_inspection": ["qualified_samples", "inspection_report"],
    "sample_dedupe": ["main_dataset", "dedupe_report"],
    "dataset_split": ["main_dataset", "split_report"],
    "full_pipeline": [
        "candidate_samples",
        "synthesis_report",
        "data_lineage_manifest",
        "qualified_samples",
        "inspection_report",
        "main_dataset",
        "dedupe_report",
        "split_report",
    ],
}

# Present only when split enabled and feasible
OPTIONAL_SPLIT_KEYS = ["train_dataset", "val_dataset", "test_dataset"]

BUSINESS_ISSUE_KINDS = frozenset(
    {
        "synthesis_shortfall",
        "inspection_empty_qualified",
        "split_ratio_infeasible",
    }
)


def _sheet_headers(path: Path, sheet: str) -> list[str]:
    wb = load_workbook(path, read_only=True, data_only=True)
    if sheet not in wb.sheetnames:
        return []
    ws = wb[sheet]
    row = next(ws.iter_rows(values_only=True), None)
    if not row:
        return []
    return [str(c).strip() if c is not None else "" for c in row]


def _summary_fields(path: Path) -> dict[str, str]:
    wb = load_workbook(path, read_only=True, data_only=True)
    if "summary" not in wb.sheetnames:
        return {}
    ws = wb["summary"]
    rows = list(ws.iter_rows(values_only=True))
    if not rows:
        return {}
    out: dict[str, str] = {}
    header = [str(c) if c is not None else "" for c in rows[0]]
    if header[:2] == ["field", "value"]:
        for r in rows[1:]:
            if r and r[0] is not None:
                out[str(r[0])] = "" if r[1] is None else str(r[1])
    return out


def validate_report_minimums(artifacts: dict[str, str]) -> dict[str, Any]:
    """Return {ok, checks: [{artifact, ok, detail}]} for present report artifacts."""
    checks: list[dict[str, Any]] = []

    insp = artifacts.get("inspection_report")
    if insp and Path(insp).is_file():
        fail_h = _sheet_headers(Path(insp), "failures")
        need = {"row_id", "stage", "reason_code"}
        ok = need.issubset(set(fail_h))
        fields = _summary_fields(Path(insp))
        has_counts = "qualified_count" in fields and "failed_count" in fields
        # also accept reason_code summary sheet plus counts in summary field/value
        wb = load_workbook(insp, read_only=True, data_only=True)
        has_reason_summary = "summary" in wb.sheetnames
        checks.append(
            {
                "artifact": "inspection_report",
                "ok": ok and has_reason_summary and has_counts,
                "detail": {
                    "failure_headers": fail_h,
                    "has_counts": has_counts,
                },
            }
        )

    dedupe = artifacts.get("dedupe_report")
    if dedupe and Path(dedupe).is_file():
        same_h = _sheet_headers(Path(dedupe), "same_intent")
        cross_h = _sheet_headers(Path(dedupe), "cross_intent")
        fields = _summary_fields(Path(dedupe))
        ok = (
            {"kept", "dropped", "reason"}.issubset(set(same_h))
            and {"sample_a", "sample_b"}.issubset(set(cross_h))
            and "input_count" in fields
            and "kept_count" in fields
        )
        checks.append(
            {
                "artifact": "dedupe_report",
                "ok": ok,
                "detail": {"same": same_h, "cross": cross_h, "summary": fields},
            }
        )

    split = artifacts.get("split_report")
    if split and Path(split).is_file():
        fields = _summary_fields(Path(split))
        need_fields = {"enabled", "feasible", "reason"}
        ok = need_fields.issubset(set(fields.keys()))
        checks.append(
            {
                "artifact": "split_report",
                "ok": ok,
                "detail": {"summary": fields},
            }
        )

    synth = artifacts.get("synthesis_report")
    if synth and Path(synth).is_file():
        headers = _sheet_headers(Path(synth), "per_intent")
        need = {"intent_name", "target_count", "generated_count", "delivered_count"}
        ok = need.issubset(set(headers))
        checks.append(
            {
                "artifact": "synthesis_report",
                "ok": ok,
                "detail": {"headers": headers},
            }
        )

    return {
        "ok": all(c["ok"] for c in checks) if checks else True,
        "checks": checks,
    }


def required_keys_for_mode(run_mode: str, *, artifacts: dict[str, str], issues: list[dict[str, Any]]) -> list[str]:
    """Adjust full_pipeline required set when early-stopped on empty qualified."""
    keys = list(REQUIRED_KEYS.get(run_mode, []))
    if run_mode == "full_pipeline":
        kinds = {i.get("kind") for i in issues}
        if "inspection_empty_qualified" in kinds:
            # downstream skipped
            keys = [
                "candidate_samples",
                "synthesis_report",
                "qualified_samples",
                "inspection_report",
            ]
    return keys


def project_delivery(
    *,
    run_mode: str,
    artifacts: dict[str, str],
    issues: list[dict[str, Any]] | None = None,
) -> dict[str, Any]:
    issues = list(issues or [])
    required = required_keys_for_mode(run_mode, artifacts=artifacts, issues=issues)
    paths: dict[str, str] = {}
    missing: list[str] = []
    for key in required:
        path = artifacts.get(key)
        if path and Path(path).is_file():
            paths[key] = path
        else:
            missing.append(key)

    optional: dict[str, str] = {}
    for key in OPTIONAL_SPLIT_KEYS:
        path = artifacts.get(key)
        if path and Path(path).is_file():
            optional[key] = path
            paths[key] = path

    # include any other known report/dataset keys that exist
    recognized_output_suffixes = (
        "_report",
        "_manifest",
        "_dataset",
        "_samples",
    )
    for key, path in artifacts.items():
        is_new_path = key not in paths
        has_path = bool(path)
        is_existing_file = Path(path).is_file() if has_path else False
        if all((is_new_path, has_path, is_existing_file)):
            if key.endswith(recognized_output_suffixes):
                paths[key] = path

    report_check = validate_report_minimums(artifacts)
    unknown_issues = [i for i in issues if i.get("kind") not in BUSINESS_ISSUE_KINDS]

    return {
        "run_mode": run_mode,
        "paths": paths,
        "missing_required": missing,
        "optional_split_paths": optional,
        "reports_ok": report_check["ok"],
        "report_checks": report_check["checks"],
        "business_issue_kinds": [i.get("kind") for i in issues],
        "unknown_issue_kinds": [i.get("kind") for i in unknown_issues],
    }
