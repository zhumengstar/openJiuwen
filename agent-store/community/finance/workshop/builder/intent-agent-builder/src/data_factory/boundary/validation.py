"""Submit request validation and reject helpers."""

from __future__ import annotations

import csv
import json
import logging
from pathlib import Path
from typing import Any

import yaml

from data_factory.constants import (
    CATALOG_REQUIRED_FIELDS,
    DEFAULT_MODE,
    MODES_NEED_EMBEDDING,
    MODES_NEED_INSPECTION_LLM,
    MODES_NEED_SYNTHESIS_LLM,
    SAMPLE_REQUIRED_FIELDS,
    VALID_MODES,
    RejectCode,
)

logger = logging.getLogger(__name__)

UNUSED_CONFIG_BY_MODE: dict[str, set[str]] = {
    "full_pipeline": set(),
    "data_synthesis": {"inspection", "dedupe", "split", "similarity"},
    "data_inspection": {"synthesis", "dedupe", "split", "similarity"},
    "sample_dedupe": {"synthesis", "inspection", "split"},
    "dataset_split": {"synthesis", "inspection", "dedupe"},
}


class RejectError(Exception):
    def __init__(self, code: RejectCode, message: str) -> None:
        super().__init__(message)
        self.code = code.value
        self.message = message

    def as_dict(self) -> dict[str, Any]:
        return {"ok": False, "code": self.code, "message": self.message, "task_id": None}


def _load_structured(path: Path) -> Any:
    text = path.read_text(encoding="utf-8")
    if path.suffix.lower() in {".yaml", ".yml"}:
        return yaml.safe_load(text)
    if path.suffix.lower() == ".json":
        return json.loads(text)
    raise RejectError(RejectCode.UNREADABLE_INPUT, f"unsupported config format: {path}")


def _parse_config_value(value: Any, label: str) -> dict[str, Any]:
    if value is None:
        return {}
    if isinstance(value, dict):
        return value
    if isinstance(value, (str, Path)):
        path = Path(value)
        if not path.is_file():
            raise RejectError(RejectCode.MISSING_INPUT, f"missing {label}: {path}")
        try:
            data = _load_structured(path)
        except RejectError as exc:
            raise RejectError(RejectCode(exc.code), exc.message) from exc
        except Exception as exc:  # noqa: BLE001
            raise RejectError(RejectCode.UNREADABLE_INPUT, f"cannot parse {label}: {exc}") from exc
        if not isinstance(data, dict):
            raise RejectError(RejectCode.UNREADABLE_INPUT, f"{label} must be an object")
        return data
    raise RejectError(RejectCode.UNREADABLE_INPUT, f"{label} must be object or path")


def _read_tabular_headers_and_rows(path: Path) -> tuple[list[str], list[dict[str, Any]]]:
    suffix = path.suffix.lower()
    if suffix == ".csv":
        with path.open(newline="", encoding="utf-8-sig") as fh:
            reader = csv.DictReader(fh)
            if not reader.fieldnames:
                raise RejectError(RejectCode.MISSING_FIELD, f"empty header in {path}")
            rows = list(reader)
            return list(reader.fieldnames), rows
    if suffix == ".xlsx":
        try:
            from openpyxl import load_workbook
        except ImportError as exc:  # pragma: no cover
            raise RejectError(RejectCode.UNREADABLE_INPUT, "openpyxl required to read .xlsx") from exc
        try:
            wb = load_workbook(path, read_only=True, data_only=True)
            ws = wb.active
            rows_iter = ws.iter_rows(values_only=True)
            header_row = next(rows_iter, None)
            if not header_row:
                raise RejectError(RejectCode.MISSING_FIELD, f"empty sheet in {path}")
            headers = [str(h).strip() if h is not None else "" for h in header_row]
            rows: list[dict[str, Any]] = []
            for raw in rows_iter:
                if raw is None or all(c is None or str(c).strip() == "" for c in raw):
                    continue
                row = {header: ("" if raw[index] is None else raw[index]) for index, header in enumerate(headers)}
                rows.append(row)
            return headers, rows
        except RejectError as exc:
            raise RejectError(RejectCode(exc.code), exc.message) from exc
        except Exception as exc:  # noqa: BLE001
            raise RejectError(RejectCode.UNREADABLE_INPUT, f"cannot parse spreadsheet {path}: {exc}") from exc
    raise RejectError(RejectCode.UNREADABLE_INPUT, f"unsupported tabular format: {path}")


def _require_file(path_value: Any, label: str) -> Path:
    if not path_value:
        raise RejectError(RejectCode.MISSING_INPUT, f"missing required input: {label}")
    path = Path(str(path_value))
    if not path.is_file():
        raise RejectError(RejectCode.MISSING_INPUT, f"missing required input: {label}")
    return path


def _ensure_fields(headers: list[str], required: tuple[str, ...], label: str) -> None:
    missing = [f for f in required if f not in headers]
    if missing:
        raise RejectError(
            RejectCode.MISSING_FIELD,
            f"{label} missing fields: {', '.join(missing)}",
        )


def _nonempty_api_key(block: dict[str, Any], *path: str) -> bool:
    cur: Any = block
    for key in path:
        if not isinstance(cur, dict) or key not in cur:
            return False
        cur = cur[key]
    return isinstance(cur, str) and bool(cur.strip())


def _validate_xlsx_sample_table(path_value: Any, label: str, *, require_rows: bool = False) -> Path:
    sample_path = _require_file(path_value, label)
    if sample_path.suffix.lower() != ".xlsx":
        raise RejectError(RejectCode.UNREADABLE_INPUT, f"{label} must be .xlsx for 0.1.0")
    headers, rows = _read_tabular_headers_and_rows(sample_path)
    _ensure_fields(headers, SAMPLE_REQUIRED_FIELDS, label)
    if require_rows and not rows:
        raise RejectError(RejectCode.MISSING_FIELD, f"{label} has no data rows")
    return sample_path


def validate_submit(request: dict[str, Any]) -> dict[str, Any]:
    """Validate submit/sync request. Raises RejectError on failure.

    Returns normalized payload ready for orchestration.
    """
    mode = request.get("run_mode") or DEFAULT_MODE
    if mode not in VALID_MODES:
        raise RejectError(RejectCode.INVALID_MODE, f"invalid run_mode: {mode}")

    config = {
        "synthesis": _parse_config_value(request.get("synthesis_config"), "synthesis_config"),
        "inspection": _parse_config_value(request.get("inspection_config"), "inspection_config"),
        "dedupe": _parse_config_value(request.get("dedupe_config"), "dedupe_config"),
        "split": _parse_config_value(request.get("split_config"), "split_config"),
        "environment": _parse_config_value(request.get("environment_config"), "environment_config"),
        "similarity": _parse_config_value(request.get("similarity_config"), "similarity_config"),
    }

    for unused in UNUSED_CONFIG_BY_MODE.get(mode, set()):
        if config.get(unused):
            logger.warning("unused config block %s for mode %s; ignoring", unused, mode)

    inputs: dict[str, Any] = {}
    catalog_ref: str | None = None

    needs_catalog = mode in {
        "full_pipeline",
        "data_synthesis",
        "data_inspection",
    }
    if needs_catalog:
        catalog_path = _require_file(request.get("intent_catalog"), "intent_catalog")
        if catalog_path.suffix.lower() not in {".csv", ".xlsx"}:
            raise RejectError(
                RejectCode.UNREADABLE_INPUT,
                f"intent_catalog must be .csv or .xlsx: {catalog_path}",
            )
        headers, _rows = _read_tabular_headers_and_rows(catalog_path)
        _ensure_fields(headers, CATALOG_REQUIRED_FIELDS, "intent_catalog")
        catalog_ref = str(catalog_path)

    if mode == "data_inspection":
        inputs["sample_set"] = str(
            _validate_xlsx_sample_table(request.get("sample_set"), "sample_set", require_rows=True)
        )

    if mode == "sample_dedupe":
        inputs["sample_set"] = str(_validate_xlsx_sample_table(request.get("sample_set"), "sample_set"))

    if mode == "dataset_split":
        inputs["main_dataset"] = str(_validate_xlsx_sample_table(request.get("main_dataset"), "main_dataset"))

    env = config["environment"]
    if mode in MODES_NEED_SYNTHESIS_LLM and not _nonempty_api_key(env, "synthesis_llm", "api_key"):
        raise RejectError(RejectCode.CREDENTIAL_REQUIRED, "synthesis_llm.api_key is required")
    if mode in MODES_NEED_INSPECTION_LLM and not _nonempty_api_key(env, "inspection_llm", "api_key"):
        raise RejectError(RejectCode.CREDENTIAL_REQUIRED, "inspection_llm.api_key is required")

    need_embedding = mode in MODES_NEED_EMBEDDING
    if mode == "dataset_split":
        # L1 §2.1: similarity/embedding 按需 —— 仅开启划分且做相近同集合时需要
        need_embedding = bool((config.get("split") or {}).get("enabled", False))
    has_embedding_key = _nonempty_api_key(config["similarity"], "embedding", "api_key")
    has_similarity_key = _nonempty_api_key(config["similarity"], "api_key")
    has_embedding_credential = any((has_embedding_key, has_similarity_key))
    if need_embedding and not has_embedding_credential:
        raise RejectError(RejectCode.CREDENTIAL_REQUIRED, "similarity embedding api_key is required")

    return {
        "run_mode": mode,
        "config": config,
        "inputs": inputs,
        "intent_catalog_ref": catalog_ref,
    }
