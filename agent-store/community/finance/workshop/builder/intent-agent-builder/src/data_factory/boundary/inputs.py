"""Classify Agent Message workspace paths / File Parts (L1 §2.3, L2 §6.5).

Intent catalog, sample set, and dataset are distinct inputs. A single
``workspace_paths[0]`` must not stand in for all of them.
"""

from __future__ import annotations

from pathlib import Path

from data_factory.boundary.agent_message import AgentMessage

_CATALOG_HINTS = ("intent", "catalog", "requirement", "清单")
_SAMPLE_HINTS = ("sample", "qualified", "candidate", "样本")
_DATASET_HINTS = ("dataset", "main_dataset", "数据集")
_LINEAGE_HINTS = ("data_lineage_manifest", "lineage-manifest")
_ACCEPTANCE_HINTS = ("acceptance", "验收")
_ALIGNMENT_REPORT_HINTS = ("catalog_alignment_report", "alignment-report")
LINEAGE_OPERATION_INSPECT = "inspect_lineage"
LINEAGE_OPERATION_RECONCILE = "reconcile_affected_data"
LINEAGE_OPERATIONS = frozenset({LINEAGE_OPERATION_INSPECT, LINEAGE_OPERATION_RECONCILE})
DIAGNOSIS_OPERATION_WRONG_ROUTES = "diagnose_wrong_routes"
DIAGNOSIS_OPERATIONS = frozenset({DIAGNOSIS_OPERATION_WRONG_ROUTES})


def _norm(path: str) -> str:
    return path.replace("\\", "/").lower()


def path_matches(path: str, hints: tuple[str, ...]) -> bool:
    if not path:
        return False
    return any(h in _norm(path) for h in hints)


def _file_part_workspace_path(filename: str) -> str:
    return f"inputs/{Path(filename).name}"


def catalog_path(message: AgentMessage) -> str | None:
    for path in message.workspace_paths:
        if path_matches(path, _CATALOG_HINTS):
            return path
    for part in message.file_parts:
        if part.filename and path_matches(part.filename, _CATALOG_HINTS):
            return _file_part_workspace_path(part.filename)
    non_data = [p for p in message.workspace_paths if p and not path_matches(p, _SAMPLE_HINTS + _DATASET_HINTS)]
    if len(non_data) == 1:
        return non_data[0]
    return None


def sample_path(message: AgentMessage) -> str | None:
    for path in message.workspace_paths:
        if path_matches(path, _SAMPLE_HINTS):
            return path
    for part in message.file_parts:
        if part.filename and path_matches(part.filename, _SAMPLE_HINTS):
            return _file_part_workspace_path(part.filename)
    return None


def dataset_path(message: AgentMessage) -> str | None:
    for path in message.workspace_paths:
        if path_matches(path, _DATASET_HINTS):
            return path
    for part in message.file_parts:
        if part.filename and path_matches(part.filename, _DATASET_HINTS):
            return _file_part_workspace_path(part.filename)
    return sample_path(message)


def lineage_manifest_path(message: AgentMessage) -> str | None:
    """Return an explicitly named Data Factory lineage manifest."""

    for path in message.workspace_paths:
        if path_matches(path, _LINEAGE_HINTS):
            return path
    for part in message.file_parts:
        if part.filename and path_matches(part.filename, _LINEAGE_HINTS):
            return _file_part_workspace_path(part.filename)
    return None


def acceptance_path(message: AgentMessage) -> str | None:
    """Return an Ingestion acceptance artifact when one is supplied."""

    for path in message.workspace_paths:
        if path_matches(path, _ACCEPTANCE_HINTS):
            return path
    for part in message.file_parts:
        if part.filename and path_matches(part.filename, _ACCEPTANCE_HINTS):
            return _file_part_workspace_path(part.filename)
    return None


def alignment_report_path(message: AgentMessage) -> str | None:
    """Return a previous alignment report supplied as control evidence."""

    for path in message.workspace_paths:
        if path_matches(path, _ALIGNMENT_REPORT_HINTS):
            return path
    for part in message.file_parts:
        if part.filename and path_matches(part.filename, _ALIGNMENT_REPORT_HINTS):
            return _file_part_workspace_path(part.filename)
    return None


def lineage_asset_paths(message: AgentMessage) -> list[str]:
    """Return referenced data assets, excluding catalog/control artifacts."""

    excluded: set[str] = set()
    for item in (
        catalog_path(message),
        lineage_manifest_path(message),
        acceptance_path(message),
    ):
        if item:
            excluded.add(item)

    asset_paths: list[str] = []
    for path in message.workspace_paths:
        is_data_asset = path not in excluded
        is_control_artifact = path_matches(path, _ALIGNMENT_REPORT_HINTS)
        if is_data_asset and not is_control_artifact:
            asset_paths.append(path)
    return asset_paths


def lineage_operation(message: AgentMessage) -> str | None:
    """Return one validated structured lineage operation, when supplied."""

    value = str((message.data_part or {}).get("lineage_operation") or "").strip()
    return value if value in LINEAGE_OPERATIONS else None


def diagnosis_operation(message: AgentMessage) -> str | None:
    """Return one validated structured diagnosis operation, when supplied."""

    value = str((message.data_part or {}).get("diagnosis_operation") or "").strip()
    return value if value in DIAGNOSIS_OPERATIONS else None


def is_wrong_route_diagnosis_request(message: AgentMessage) -> bool:
    """Recognize the explicit deterministic wrong-route diagnosis operation."""

    return diagnosis_operation(message) == DIAGNOSIS_OPERATION_WRONG_ROUTES


def is_lineage_check_request(message: AgentMessage) -> bool:
    """Recognize the explicit, deterministic catalog-data alignment command."""

    operation = lineage_operation(message)
    if operation is not None:
        return operation == LINEAGE_OPERATION_INSPECT and catalog_path(message) is not None

    text = _norm(message.natural_language)
    lineage_markers = (
        "目录—数据对齐",
        "目录-数据对齐",
        "目录与数据对齐",
        "目录数据对齐",
        "inspect lineage",
        "check lineage",
        "lineage check",
    )
    requested = False
    for marker in lineage_markers:
        if marker in text:
            requested = True
            break
    return requested and catalog_path(message) is not None


def is_lineage_reconcile_request(message: AgentMessage) -> bool:
    """Recognize the structured affected-data reconciliation operation."""

    return lineage_operation(message) == LINEAGE_OPERATION_RECONCILE and catalog_path(message) is not None


def data_part_has_catalog(data_part: dict | None) -> bool:
    keys = {str(k).lower() for k in (data_part or {})}
    return bool(keys & {"intent_catalog", "intentlist", "intent_name", "intent_description"})


def has_catalog(message: AgentMessage) -> bool:
    if catalog_path(message):
        return True
    return data_part_has_catalog(message.data_part)


def has_sample(message: AgentMessage) -> bool:
    return sample_path(message) is not None


def has_dataset(message: AgentMessage) -> bool:
    return dataset_path(message) is not None
