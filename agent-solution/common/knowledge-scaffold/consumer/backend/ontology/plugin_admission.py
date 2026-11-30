# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Per-version plugin admission: run, persist, judge freshness and summarize.

Plugin extensions admit a package revision only at admission points (import,
online edit, version switch, enable, skill-evolution overwrite, staged apply
and preflight when the stored record is stale).  The outcome is stored per
version under ``<workspace>/runtime/plugin-admission/<ontology_id>/<version>.json``
so read paths (list, session selection, manifest loads, cards) never run
plugin code.  The record lives outside ``versions/<v>/`` on purpose: the
deterministic lock hashes every file there, and the package root is rewritten
by version migration.
"""

from __future__ import annotations

import json
import logging
import os
import re
import shutil
import threading
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from types import MappingProxyType
from typing import Any, Mapping, Optional

import yaml

from ontology.operation_execution import (
    canonical_json_bytes,
    declared_extension_operations,
    sha256_bytes,
)
from plugin_api.contracts import (
    OPERATION_AVAILABLE,
    OPERATION_CONTRACT_INVALID,
    AdmissionIssue,
    AdmissionResult,
    OperationAdmission,
    PackageSecurityError,
)

logger = logging.getLogger(__name__)

ADMISSION_SCHEMA = "plugin-admission.v1"
ADMISSION_DIR_NAME = "plugin-admission"
ADMISSION_TRIGGERS = frozenset(
    {"import", "edit", "upload", "staged_apply", "overwrite", "activate", "enable", "preflight"}
)
# Code for the operations of an extension whose re-admission found unsafe
# content after the package was already installed (for example a plugin
# enabled after a plugin-less import).  The Run continues for the rest.
ADMISSION_REJECTED_CODE = "capability_admission_rejected"
# The extension itself failed (an exception that is not a finding).  The
# record is stale on purpose so the next admission point retries.
ADMISSION_FAILED_CODE = "capability_admission_failed"
# The extension returned an AdmissionResult without this declared operation.
NOT_ADMITTED_CODE = "capability_not_admitted"
OPERATION_REJECTED = "rejected"
OPERATION_FAILED = "admission_failed"
EXTENSION_OK = "ok"
EXTENSION_PARTIAL = "partial"
EXTENSION_FAILED = "failed"

FRESH = "fresh"
STALE = "stale"
MISSING = "missing"

# Reason precedence for the package list, most important first.
REASON_NOT_REGISTERED = "capability_not_registered"
REASON_SECURITY_REJECTED = "security_rejected"
REASON_ADMISSION_FAILED = "admission_failed"
REASON_CONTRACT_INVALID = "contract_invalid"
REASON_WORKSPACE_NOT_READY = "workspace_not_ready"
REASON_STALE = "stale"
REASON_PENDING = "pending"
REASON_PRECEDENCE = (
    REASON_NOT_REGISTERED,
    REASON_SECURITY_REJECTED,
    REASON_ADMISSION_FAILED,
    REASON_CONTRACT_INVALID,
    REASON_WORKSPACE_NOT_READY,
    REASON_STALE,
    REASON_PENDING,
)
_STALE_REASON_TEXT = "插件已更新，待重新校验"
_CONTENT_CHANGED_REASON_TEXT = "知识包内容已变化，待重新校验"
_ADMISSION_FAILED_REASON_TEXT = "插件校验未完成，待重试"
# Freshness reasons caused by the package content rather than the plugin.
_CONTENT_STALE_REASONS = frozenset({"content_revision", "source_signature"})
_PENDING_REASON_TEXT = "插件校验待执行"
_NOT_READY_REASON_TEXT = "插件运行条件未就绪"
# Same alphabet as ontology ids and versions; keeps record paths inside the root.
_SAFE_NAME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]*$")


@dataclass(frozen=True)
class ExtensionAdmission:
    """One extension's admission outcome, in the stored record's shape."""

    extension_id: str
    execution_modes: tuple[str, ...]
    validator_version: str
    plugin_version: str
    status: str
    operations: Mapping[str, Mapping[str, Any]] = field(default_factory=dict)
    package_issues: tuple[Mapping[str, Any], ...] = ()
    crashed: bool = False

    @property
    def result_digest(self) -> str:
        payload = {"operations": _plain(self.operations), "package_issues": _plain(self.package_issues)}
        return sha256_bytes(canonical_json_bytes(payload))

    def to_payload(self) -> dict[str, Any]:
        return {
            "execution_modes": list(self.execution_modes),
            "validator_version": self.validator_version,
            "plugin_version": self.plugin_version,
            "status": self.status,
            "result_digest": self.result_digest,
            "package_issues": _plain(self.package_issues),
            "operations": _plain(self.operations),
            "crashed": self.crashed,
        }


@dataclass(frozen=True)
class PackageAdmission:
    """Admission of one package revision by every registered extension."""

    declared: Mapping[str, str] = field(default_factory=dict)
    extensions: Mapping[str, ExtensionAdmission] = field(default_factory=dict)
    unregistered_modes: tuple[str, ...] = ()

    def to_payload(self) -> dict[str, Any]:
        extensions: dict[str, Any] = {}
        for extension_id in sorted(self.extensions):
            extensions[extension_id] = self.extensions[extension_id].to_payload()
        return {
            "declared": dict(sorted(self.declared.items())),
            "extensions": extensions,
            "unregistered_modes": list(self.unregistered_modes),
        }

    def unavailable_operations(self) -> dict[str, dict[str, str]]:
        return unavailable_operations(self.to_payload())


@dataclass(frozen=True)
class AdmissionFreshness:
    state: str
    reason: str = ""


# Running admission -----------------------------------------------------------


def run_admission(
    root: Path,
    manifest: Optional[Mapping[str, Any]] = None,
    *,
    registry: Any = None,
    reject_security: bool = True,
) -> PackageAdmission:
    """Ask every registered extension to admit the revision at ``root``.

    ``PackageSecurityError`` (or a plain ``ValueError`` from an older plugin)
    propagates when ``reject_security`` is true; otherwise that extension's
    operations are recorded as rejected.  Contract problems never raise.
    """

    package_root = Path(root)
    if manifest is None:
        manifest = _read_manifest(package_root)
    # Only 0.2 revisions declare plugin-owned operations; a v0.1 revision may
    # not even carry its own manifest.
    if manifest is None or str(manifest.get("schema_version") or "").strip() != "0.2":
        return PackageAdmission()
    if registry is None:
        from plugin_api.extensions import get_plugin_registry

        registry = get_plugin_registry()
    declared = declared_extension_operations(package_root)
    plugin_versions = _plugin_versions(registry)
    extensions: dict[str, ExtensionAdmission] = {}
    registered_modes: set[str] = set()
    for extension in registry.package_extensions:
        modes = _extension_modes(extension)
        registered_modes.update(modes)
        admission = _admit_with_extension(
            extension,
            package_root,
            manifest,
            declared=declared,
            plugin_version=plugin_versions.get(id(extension), ""),
            reject_security=reject_security,
        )
        extensions[admission.extension_id] = admission
    unregistered = sorted(set(declared.values()) - registered_modes)
    return PackageAdmission(
        declared=MappingProxyType(dict(declared)),
        extensions=MappingProxyType(extensions),
        unregistered_modes=tuple(unregistered),
    )


def _admit_with_extension(
    extension: Any,
    root: Path,
    manifest: Mapping[str, Any],
    *,
    declared: Mapping[str, str],
    plugin_version: str,
    reject_security: bool,
) -> ExtensionAdmission:
    extension_id = str(getattr(extension, "extension_id", "") or "extension")
    modes = _extension_modes(extension)
    validator_version = str(getattr(extension, "validator_version", "") or "")
    owned = _owned_operations(declared, modes)
    rejected = True
    crashed = False
    result = None
    try:
        result = extension.admit(root, manifest)
        rejected = False
    except PackageSecurityError:
        if reject_security:
            raise
        logger.warning("Extension %s rejected a package revision at re-admission", extension_id)
    except ValueError as exc:
        # Older plugins reject a revision with a plain ValueError.
        if reject_security:
            raise PackageSecurityError(str(exc), code="package_admission_rejected") from exc
        logger.warning("Extension %s rejected a package revision at re-admission", extension_id)
    except Exception:
        logger.exception("Extension %s admission failed; its operations are unavailable", extension_id)
        crashed = True
    if crashed:
        operations = _failed_operations(owned)
        issues: list[dict[str, Any]] = []
        status = EXTENSION_FAILED
    elif rejected:
        operations = _rejected_operations(owned)
        issues = []
        status = EXTENSION_FAILED
    else:
        operations = _reported_operations(result, owned)
        issues = _reported_issues(result)
        _apply_package_issues(operations, issues, owned)
        if isinstance(result, AdmissionResult):
            _mark_unreported(operations, owned)
        status = _extension_status(operations, issues)
    return ExtensionAdmission(
        extension_id=extension_id,
        execution_modes=tuple(sorted(modes)),
        validator_version=validator_version,
        plugin_version=plugin_version,
        status=status,
        operations=MappingProxyType(operations),
        package_issues=tuple(issues),
        crashed=crashed,
    )


def _extension_modes(extension: Any) -> frozenset[str]:
    modes: set[str] = set()
    for mode in getattr(extension, "execution_modes", ()) or ():
        if str(mode or "").strip():
            modes.add(str(mode).strip())
    return frozenset(modes)


def _owned_operations(declared: Mapping[str, str], modes: frozenset[str]) -> dict[str, str]:
    owned: dict[str, str] = {}
    for operation_key, mode in declared.items():
        if mode in modes:
            owned[operation_key] = mode
    return owned


def _plugin_versions(registry: Any) -> dict[int, str]:
    versions: dict[int, str] = {}
    for plugin in getattr(registry, "plugins", ()) or ():
        version = str(getattr(plugin, "plugin_version", "") or "")
        provide = getattr(plugin, "package_extensions", None)
        if not callable(provide):
            continue
        for extension in provide() or ():
            versions[id(extension)] = version
    return versions


def _rejected_operations(owned: Mapping[str, str]) -> dict[str, dict[str, Any]]:
    operations: dict[str, dict[str, Any]] = {}
    for operation_key, mode in owned.items():
        operations[operation_key] = _operation_entry(
            mode,
            OPERATION_REJECTED,
            ADMISSION_REJECTED_CODE,
            "Plugin admission rejected the package revision",
        )
    return operations


def _failed_operations(owned: Mapping[str, str]) -> dict[str, dict[str, Any]]:
    operations: dict[str, dict[str, Any]] = {}
    for operation_key, mode in owned.items():
        operations[operation_key] = _operation_entry(
            mode,
            OPERATION_FAILED,
            ADMISSION_FAILED_CODE,
            "Plugin admission did not complete",
        )
    return operations


def _reported_operations(result: Any, owned: Mapping[str, str]) -> dict[str, dict[str, Any]]:
    """Reported outcomes of the operations the package declares for the extension.

    The core's declaration (``frontmatter.key`` or the file stem) decides
    which operations exist; a key the package does not declare as an
    operation (for example a manifest-only entry) gets no record entry.
    """

    operations: dict[str, dict[str, Any]] = {}
    reported = getattr(result, "operations", ()) if isinstance(result, AdmissionResult) else ()
    for operation in reported or ():
        if not isinstance(operation, OperationAdmission):
            continue
        key = str(operation.operation_key or "").strip()
        if key not in owned:
            continue
        status = OPERATION_AVAILABLE if operation.status == OPERATION_AVAILABLE else OPERATION_CONTRACT_INVALID
        mode = str(operation.execution_mode or owned.get(key) or "")
        operations[key] = _operation_entry(mode, status, operation.error_code, operation.message)
    return operations


def _mark_unreported(operations: dict[str, dict[str, Any]], owned: Mapping[str, str]) -> None:
    """An extension that reports per operation must report every declared one.

    An omitted operation is never treated as available.  Only the legacy
    ``None`` result keeps the admit-all meaning.
    """

    for key, mode in owned.items():
        if key not in operations:
            operations[key] = _operation_entry(
                mode,
                OPERATION_CONTRACT_INVALID,
                NOT_ADMITTED_CODE,
                "Plugin admission did not report this operation",
            )


def _reported_issues(result: Any) -> list[dict[str, Any]]:
    issues: list[dict[str, Any]] = []
    reported = getattr(result, "package_issues", ()) if isinstance(result, AdmissionResult) else ()
    for issue in reported or ():
        if not isinstance(issue, AdmissionIssue):
            continue
        keys: list[str] = []
        for key in issue.operation_keys or ():
            if str(key or "").strip():
                keys.append(str(key).strip())
        issues.append({"code": str(issue.code or ""), "message": str(issue.message or ""), "operation_keys": keys})
    return issues


def _apply_package_issues(
    operations: dict[str, dict[str, Any]],
    issues: list[dict[str, Any]],
    owned: Mapping[str, str],
) -> None:
    """A package-level contract issue makes the operations it names unavailable."""

    for issue in issues:
        keys = issue["operation_keys"] or sorted(owned)
        for key in keys:
            if key not in owned:
                continue
            current = operations.get(key)
            if current is not None and current["status"] != OPERATION_AVAILABLE:
                continue
            mode = str((current or {}).get("execution_mode") or owned.get(key) or "")
            operations[key] = _operation_entry(mode, OPERATION_CONTRACT_INVALID, issue["code"], issue["message"])


def _operation_entry(mode: str, status: str, error_code: str, message: str) -> dict[str, Any]:
    entry: dict[str, Any] = {"execution_mode": mode, "status": status, "retryable": False}
    entry["error_code"] = "" if status == OPERATION_AVAILABLE else str(error_code or "")
    entry["message"] = "" if status == OPERATION_AVAILABLE else str(message or "")
    return entry


def _extension_status(operations: Mapping[str, Mapping[str, Any]], issues: list[dict[str, Any]]) -> str:
    unavailable = 0
    for entry in operations.values():
        if entry.get("status") != OPERATION_AVAILABLE:
            unavailable += 1
    if unavailable == 0 and not issues:
        return EXTENSION_OK
    if operations and unavailable == len(operations):
        return EXTENSION_FAILED
    return EXTENSION_PARTIAL


def _read_manifest(root: Path) -> Optional[Mapping[str, Any]]:
    manifest_path = root / "manifest.yaml"
    if not manifest_path.exists() and not manifest_path.is_symlink():
        return None
    if not manifest_path.is_file() or manifest_path.is_symlink():
        raise ValueError("Ontology revision manifest is missing or unsafe")
    try:
        manifest = yaml.safe_load(manifest_path.read_text(encoding="utf-8")) or {}
    except (OSError, UnicodeDecodeError, yaml.YAMLError) as exc:
        raise ValueError("Ontology revision manifest cannot be read") from exc
    if not isinstance(manifest, Mapping):
        raise ValueError("Ontology revision manifest must be a mapping")
    return manifest


# Records -----------------------------------------------------------------------


def admission_record_path(workspace_id: str, ontology_id: str, version: Optional[str] = None) -> Path:
    from workspace.workspaces import get_workspace_paths

    ontology_name = _safe_name(ontology_id, "ontology id")
    directory = get_workspace_paths(workspace_id).runtime_dir / ADMISSION_DIR_NAME / ontology_name
    if version is None:
        return directory
    return directory / "{}.json".format(_safe_name(version, "ontology version"))


def build_admission_record(
    *,
    ontology_id: str,
    version: str,
    admission: PackageAdmission,
    content_revision: str,
    source_signature_digest: str,
    trigger: str,
) -> dict[str, Any]:
    if trigger not in ADMISSION_TRIGGERS:
        raise ValueError("unknown admission trigger")
    return {
        "schema": ADMISSION_SCHEMA,
        "ontology_id": ontology_id,
        "version": version,
        "content_revision": content_revision,
        "source_signature_digest": source_signature_digest,
        "admitted_at": datetime.now(timezone.utc).isoformat(),
        "trigger": trigger,
        **admission.to_payload(),
    }


def write_admission_record(workspace_id: str, ontology_id: str, version: str, record: Mapping[str, Any]) -> Path:
    from utils.atomic_files import staged_bytes

    path = admission_record_path(workspace_id, ontology_id, version)
    path.parent.mkdir(parents=True, exist_ok=True)
    payload = json.dumps(_plain(record), ensure_ascii=False, sort_keys=True, indent=2).encode("utf-8")
    with staged_bytes(directory=str(path.parent), prefix=".admission-", suffix=".tmp", payload=payload) as temporary:
        os.replace(temporary, path)
    return path


def read_admission_record(workspace_id: str, ontology_id: str, version: str) -> Optional[dict[str, Any]]:
    try:
        path = admission_record_path(workspace_id, ontology_id, version)
    except ValueError:
        return None
    if not path.is_file() or path.is_symlink():
        return None
    try:
        record = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, json.JSONDecodeError):
        logger.warning("Admission record of %s@%s is unreadable", ontology_id, version)
        return None
    return record if isinstance(record, dict) else None


def remove_admission_records(workspace_id: str, ontology_id: str, version: Optional[str] = None) -> None:
    """Drop the records of a deleted package (``version=None``) or version."""

    try:
        path = admission_record_path(workspace_id, ontology_id, version)
    except ValueError:
        return
    try:
        if version is None:
            if path.is_dir() and not path.is_symlink():
                shutil.rmtree(path)
        else:
            path.unlink(missing_ok=True)
    except OSError:
        logger.warning("Failed to remove admission records of %s", ontology_id, exc_info=True)


def record_admission(
    *,
    workspace_id: str,
    ontology_id: str,
    version: str,
    version_dir: Path,
    trigger: str,
    admission: Optional[PackageAdmission] = None,
    registry: Any = None,
    reject_security: bool = True,
) -> dict[str, Any]:
    """Admit (unless ``admission`` is given) and persist the record.

    A failed write is logged, not raised: the mutation it follows has already
    committed, and a missing record only makes the next preflight re-admit.
    """

    if admission is None:
        admission = run_admission(version_dir, registry=registry, reject_security=reject_security)
    from ontology.view_cache import build_package_content_revision

    record = build_admission_record(
        ontology_id=ontology_id,
        version=version,
        admission=admission,
        content_revision=build_package_content_revision(version_dir),
        source_signature_digest=build_source_signature_digest(version_dir),
        trigger=trigger,
    )
    _write_record_best_effort(workspace_id, ontology_id, version, record)
    return record


def ensure_fresh_admission(
    *,
    workspace_id: str,
    ontology_id: str,
    version: str,
    version_dir: Path,
    trigger: str,
    content_revision: Optional[str] = None,
    registry: Any = None,
    reject_security: bool = True,
) -> dict[str, Any]:
    """Return the stored record, re-admitting first when it is stale or missing."""

    if registry is None:
        from plugin_api.extensions import get_plugin_registry

        registry = get_plugin_registry()
    if content_revision is None:
        from ontology.view_cache import build_package_content_revision

        content_revision = build_package_content_revision(version_dir)
    record = read_admission_record(workspace_id, ontology_id, version)
    freshness = admission_freshness(record, registry, content_revision=content_revision)
    signature_digest = build_source_signature_digest(version_dir)
    fresh = freshness.state == FRESH and record is not None
    if fresh and reject_security and rejected_extensions(record):
        # A rejection recorded by a non-rejecting point (preflight) must still
        # reject enable and switch: re-admit, which raises while it is unsafe.
        fresh = False
    if fresh:
        if record.get("source_signature_digest") != signature_digest:
            # Same bytes, new file metadata: keep the cheap list check accurate.
            record = dict(record)
            record["source_signature_digest"] = signature_digest
            _write_record_best_effort(workspace_id, ontology_id, version, record)
        return record
    admission = run_admission(version_dir, registry=registry, reject_security=reject_security)
    record = build_admission_record(
        ontology_id=ontology_id,
        version=version,
        admission=admission,
        content_revision=content_revision,
        source_signature_digest=signature_digest,
        trigger=trigger,
    )
    _write_record_best_effort(workspace_id, ontology_id, version, record)
    return record


def _write_record_best_effort(workspace_id: str, ontology_id: str, version: str, record: Mapping[str, Any]) -> None:
    try:
        write_admission_record(workspace_id, ontology_id, version, record)
    except (OSError, ValueError):
        logger.warning("Failed to write the admission record of %s@%s", ontology_id, version, exc_info=True)


def build_source_signature_digest(version_dir: Path) -> str:
    from ontology.view_cache import build_package_revision_source_signature

    signature = build_package_revision_source_signature(Path(version_dir))
    return sha256_bytes(canonical_json_bytes(_plain(signature)))


def admission_freshness(
    record: Optional[Mapping[str, Any]],
    registry: Any = None,
    *,
    content_revision: Optional[str] = None,
    source_signature_digest: Optional[str] = None,
) -> AdmissionFreshness:
    """Judge a stored record against the current revision and plugin set.

    ``content_revision`` is checked at preflight and mutation points; the list
    passes only the cheap ``source_signature_digest``.
    """

    if record is None:
        return AdmissionFreshness(MISSING, "no admission record")
    if record.get("schema") != ADMISSION_SCHEMA:
        return AdmissionFreshness(STALE, "schema")
    if content_revision is not None and record.get("content_revision") != content_revision:
        return AdmissionFreshness(STALE, "content_revision")
    if source_signature_digest is not None and record.get("source_signature_digest") != source_signature_digest:
        return AdmissionFreshness(STALE, "source_signature")
    if registry is None:
        from plugin_api.extensions import get_plugin_registry

        registry = get_plugin_registry()
    recorded = _recorded_extensions(record)
    for entry in recorded.values():
        if entry.get("crashed") is True:
            return AdmissionFreshness(STALE, "admission_failed")
    for mode in sorted(set(_declared(record).values())):
        extension = registry.extension_for_mode(mode)
        recorded_entry = _recorded_extension_for_mode(recorded, mode)
        if extension is None:
            if recorded_entry is not None:
                return AdmissionFreshness(STALE, "extensions")
            continue
        if recorded_entry is None or recorded_entry[0] != str(getattr(extension, "extension_id", "") or ""):
            return AdmissionFreshness(STALE, "extensions")
        current_version = str(getattr(extension, "validator_version", "") or "")
        if str(recorded_entry[1].get("validator_version") or "") != current_version:
            return AdmissionFreshness(STALE, "validator_version")
    return AdmissionFreshness(FRESH)


def _declared(record: Mapping[str, Any]) -> dict[str, str]:
    declared = record.get("declared")
    result: dict[str, str] = {}
    if isinstance(declared, Mapping):
        for key, mode in declared.items():
            result[str(key)] = str(mode or "")
    return result


def _recorded_extensions(record: Mapping[str, Any]) -> dict[str, Mapping[str, Any]]:
    extensions = record.get("extensions")
    result: dict[str, Mapping[str, Any]] = {}
    if isinstance(extensions, Mapping):
        for extension_id, entry in extensions.items():
            if isinstance(entry, Mapping):
                result[str(extension_id)] = entry
    return result


def _recorded_extension_for_mode(
    recorded: Mapping[str, Mapping[str, Any]],
    mode: str,
) -> Optional[tuple[str, Mapping[str, Any]]]:
    for extension_id, entry in recorded.items():
        modes = entry.get("execution_modes")
        if isinstance(modes, (list, tuple)) and mode in modes:
            return extension_id, entry
    return None


def rejected_extensions(payload: Optional[Mapping[str, Any]]) -> frozenset[str]:
    """Extensions whose admission of this revision was rejected as unsafe."""

    rejected: set[str] = set()
    if not isinstance(payload, Mapping):
        return frozenset()
    for extension_id, entry in _recorded_extensions(payload).items():
        operations = entry.get("operations")
        if not isinstance(operations, Mapping) or not operations:
            if entry.get("status") == EXTENSION_FAILED:
                rejected.add(extension_id)
            continue
        for operation in operations.values():
            if isinstance(operation, Mapping) and operation.get("status") == OPERATION_REJECTED:
                rejected.add(extension_id)
                break
    return frozenset(rejected)


def unavailable_operations(payload: Optional[Mapping[str, Any]]) -> dict[str, dict[str, str]]:
    """``{operation_key: {execution_mode, extension_id, error_code, message}}``.

    Accepts a stored record or the ``extension_admissions`` preflight product,
    which share the ``declared``/``extensions`` shape.
    """

    result: dict[str, dict[str, str]] = {}
    if not isinstance(payload, Mapping):
        return result
    declared = _declared(payload)
    for extension_id, entry in sorted(_recorded_extensions(payload).items()):
        operations = entry.get("operations")
        if not isinstance(operations, Mapping):
            continue
        for operation_key, operation in sorted(operations.items()):
            if not isinstance(operation, Mapping) or operation.get("status") == OPERATION_AVAILABLE:
                continue
            key = str(operation_key)
            result[key] = {
                "execution_mode": str(operation.get("execution_mode") or declared.get(key) or ""),
                "extension_id": extension_id,
                "error_code": str(operation.get("error_code") or OPERATION_CONTRACT_INVALID),
                "message": str(operation.get("message") or ""),
            }
    return result


# Package list status -----------------------------------------------------------


def package_plugin_status(
    *,
    workspace_id: str,
    ontology_id: str,
    version: str,
    version_dir: Path,
    registry: Any = None,
) -> dict[str, Any]:
    """Plugin status of one package version for the package list.

    Built from the stored record, the registry and each extension's local
    ``operation_readiness``; never runs admission.  Without a record the
    declared operations are read from the operation frontmatter (cached by
    source signature) and the state is ``pending``.
    """

    signature_digest = build_source_signature_digest(version_dir)
    record = read_admission_record(workspace_id, ontology_id, version)
    declared = _declared(record) if record is not None else _declared_without_record(version_dir, signature_digest)
    modes = sorted(set(declared.values()))
    if not modes:
        return _status("not_required", "", "", [])
    if registry is None:
        from plugin_api.extensions import get_plugin_registry

        registry = get_plugin_registry()
    freshness = admission_freshness(record, registry, source_signature_digest=signature_digest)
    entries: list[dict[str, Any]] = []
    for mode in modes:
        keys: list[str] = []
        for operation_key, declared_mode in sorted(declared.items()):
            if declared_mode == mode:
                keys.append(operation_key)
        entries.append(
            _mode_status(
                registry,
                record,
                mode,
                keys,
                freshness=freshness.state,
                stale_reason=freshness.reason,
                workspace_id=workspace_id,
                ontology_id=ontology_id,
                version=version,
            )
        )
    reason_entry = _highest_reason(entries)
    if reason_entry is None:
        return _status(EXTENSION_OK, "", "", entries)
    reason_code = reason_entry["reason_code"]
    if reason_code in (REASON_STALE, REASON_PENDING):
        state = reason_code
    else:
        usable = 0
        for entry in entries:
            if entry["registered"] and entry["workspace_ready"]:
                usable += entry["operations"]["available"]
        state = "unavailable" if usable == 0 else EXTENSION_PARTIAL
    return _status(state, reason_code, reason_entry["reason"], entries)


_DECLARED_CACHE_LIMIT = 256
_DECLARED_CACHE: dict[tuple[str, str], dict[str, str]] = {}
_DECLARED_CACHE_LOCK = threading.Lock()


def _declared_without_record(version_dir: Path, signature_digest: str) -> dict[str, str]:
    key = (str(Path(version_dir).resolve()), signature_digest)
    with _DECLARED_CACHE_LOCK:
        cached = _DECLARED_CACHE.get(key)
    if cached is not None:
        return dict(cached)
    declared = declared_extension_operations(Path(version_dir))
    with _DECLARED_CACHE_LOCK:
        if len(_DECLARED_CACHE) >= _DECLARED_CACHE_LIMIT:
            _DECLARED_CACHE.pop(next(iter(_DECLARED_CACHE)))
        _DECLARED_CACHE[key] = dict(declared)
    return dict(declared)


def _status(state: str, reason_code: str, reason: str, extensions: list[dict[str, Any]]) -> dict[str, Any]:
    return {"state": state, "reason_code": reason_code, "reason": reason, "extensions": extensions}


def _highest_reason(entries: list[dict[str, Any]]) -> Optional[dict[str, Any]]:
    for reason_code in REASON_PRECEDENCE:
        for entry in entries:
            if entry["reason_code"] == reason_code:
                return entry
    return None


def _mode_status(
    registry: Any,
    record: Optional[Mapping[str, Any]],
    mode: str,
    keys: list[str],
    *,
    freshness: str,
    stale_reason: str = "",
    workspace_id: str,
    ontology_id: str,
    version: str,
) -> dict[str, Any]:
    stale_text = _stale_reason_text(stale_reason)
    extension = registry.extension_for_mode(mode)
    registered = registry.provider_for_mode(mode) is not None
    recorded_entry = None
    if record is not None:
        recorded_entry = _recorded_extension_for_mode(_recorded_extensions(record), mode)
    entry = {
        "execution_mode": mode,
        "extension_id": _extension_id_or_none(extension),
        "required": True,
        "registered": registered,
        "admission": freshness,
        "workspace_ready": True,
        "operations": {"total": len(keys), "available": 0, "unavailable": 0},
        "reason_code": "",
        "reason": "",
    }
    if not registered:
        entry["operations"]["unavailable"] = len(keys)
        entry["reason_code"] = REASON_NOT_REGISTERED
        entry["reason"] = "{} 个操作所需的插件能力（{}）未启用".format(len(keys), mode)
        return entry
    if recorded_entry is None:
        # Not admitted by the current extension yet: outcome unknown.
        unknown = REASON_STALE if freshness == STALE else REASON_PENDING
        entry["reason_code"] = unknown
        entry["reason"] = stale_text if unknown == REASON_STALE else _PENDING_REASON_TEXT
        return entry
    statuses = _recorded_operation_statuses(recorded_entry, keys)
    available_keys: list[str] = []
    rejected = 0
    failed = 0
    for key in keys:
        status = statuses.get(key)
        if status == OPERATION_AVAILABLE:
            available_keys.append(key)
        elif status == OPERATION_REJECTED:
            rejected += 1
        elif status == OPERATION_FAILED:
            failed += 1
    unavailable = len(keys) - len(available_keys)
    ready, ready_reason = _workspace_readiness(
        extension,
        recorded_entry,
        available_keys,
        workspace_id=workspace_id,
        ontology_id=ontology_id,
        version=version,
    )
    entry["workspace_ready"] = ready
    entry["operations"] = {"total": len(keys), "available": len(available_keys), "unavailable": unavailable}
    if rejected:
        entry["reason_code"] = REASON_SECURITY_REJECTED
        entry["reason"] = "插件安全校验未通过，{} 个操作不可用".format(rejected)
    elif failed:
        entry["reason_code"] = REASON_ADMISSION_FAILED
        entry["reason"] = "{}，{} 个操作暂不可用".format(_ADMISSION_FAILED_REASON_TEXT, failed)
    elif unavailable:
        entry["reason_code"] = REASON_CONTRACT_INVALID
        entry["reason"] = "{} 个操作契约无效".format(unavailable)
    elif not ready:
        entry["reason_code"] = REASON_WORKSPACE_NOT_READY
        entry["reason"] = ready_reason or _NOT_READY_REASON_TEXT
    elif freshness != FRESH:
        entry["reason_code"] = REASON_STALE
        entry["reason"] = stale_text
    return entry


def _stale_reason_text(reason: str) -> str:
    if reason in _CONTENT_STALE_REASONS:
        return _CONTENT_CHANGED_REASON_TEXT
    if reason == "admission_failed":
        return _ADMISSION_FAILED_REASON_TEXT
    return _STALE_REASON_TEXT


def _extension_id_or_none(extension: Any) -> Optional[str]:
    if extension is None:
        return None
    return str(getattr(extension, "extension_id", "") or "") or None


def _recorded_operation_statuses(
    recorded_entry: Optional[tuple[str, Mapping[str, Any]]],
    keys: list[str],
) -> dict[str, str]:
    """Status per declared key; an extension that reported nothing admits all."""

    statuses: dict[str, str] = {}
    if recorded_entry is None:
        return statuses
    operations = recorded_entry[1].get("operations")
    if not isinstance(operations, Mapping):
        operations = {}
    for key in keys:
        entry = operations.get(key)
        if isinstance(entry, Mapping):
            statuses[key] = str(entry.get("status") or "")
        else:
            statuses[key] = OPERATION_AVAILABLE
    return statuses


def _workspace_readiness(
    extension: Any,
    recorded_entry: Optional[tuple[str, Mapping[str, Any]]],
    available_keys: list[str],
    *,
    workspace_id: str,
    ontology_id: str,
    version: str,
) -> tuple[bool, str]:
    check = getattr(extension, "operation_readiness", None)
    if not available_keys or not callable(check) or recorded_entry is None:
        return True, ""
    try:
        readiness = check(
            workspace_id=workspace_id,
            package_id=ontology_id,
            package_revision=version,
            admission=admission_result_from_record(recorded_entry[0], recorded_entry[1]),
        )
    except Exception:
        logger.warning("Extension %s readiness check failed", recorded_entry[0], exc_info=True)
        return False, _NOT_READY_REASON_TEXT
    if not isinstance(readiness, Mapping):
        return True, ""
    for key in available_keys:
        item = readiness.get(key)
        if item is not None and not bool(getattr(item, "ready", True)):
            return False, str(getattr(item, "reason", "") or "")
    return True, ""


def admission_result_from_record(extension_id: str, entry: Mapping[str, Any]) -> AdmissionResult:
    """Rebuild the plugin-facing :class:`AdmissionResult` from a stored entry."""

    operations: list[OperationAdmission] = []
    raw_operations = entry.get("operations")
    if isinstance(raw_operations, Mapping):
        for key, item in sorted(raw_operations.items()):
            if not isinstance(item, Mapping):
                continue
            operations.append(
                OperationAdmission(
                    operation_key=str(key),
                    execution_mode=str(item.get("execution_mode") or ""),
                    status=str(item.get("status") or OPERATION_CONTRACT_INVALID),
                    error_code=str(item.get("error_code") or ""),
                    message=str(item.get("message") or ""),
                )
            )
    issues: list[AdmissionIssue] = []
    raw_issues = entry.get("package_issues")
    if isinstance(raw_issues, (list, tuple)):
        for item in raw_issues:
            if isinstance(item, Mapping):
                issues.append(
                    AdmissionIssue(
                        code=str(item.get("code") or ""),
                        message=str(item.get("message") or ""),
                        operation_keys=tuple(str(key) for key in item.get("operation_keys") or ()),
                    )
                )
    return AdmissionResult(
        extension_id=extension_id,
        validator_version=str(entry.get("validator_version") or ""),
        operations=tuple(operations),
        package_issues=tuple(issues),
    )


# Helpers -----------------------------------------------------------------------


def _safe_name(value: str, label: str) -> str:
    text = str(value or "").strip()
    if not _SAFE_NAME_RE.fullmatch(text):
        raise ValueError("Invalid {}".format(label))
    return text


def _plain(value: Any) -> Any:
    if isinstance(value, Mapping):
        result: dict[str, Any] = {}
        for key, item in value.items():
            result[str(key)] = _plain(item)
        return result
    if isinstance(value, (list, tuple)):
        items: list[Any] = []
        for item in value:
            items.append(_plain(item))
        return items
    return value


__all__ = [
    "ADMISSION_REJECTED_CODE",
    "ADMISSION_SCHEMA",
    "AdmissionFreshness",
    "ExtensionAdmission",
    "PackageAdmission",
    "admission_freshness",
    "admission_record_path",
    "admission_result_from_record",
    "build_admission_record",
    "ensure_fresh_admission",
    "package_plugin_status",
    "read_admission_record",
    "record_admission",
    "rejected_extensions",
    "remove_admission_records",
    "run_admission",
    "source_signature_digest",
    "unavailable_operations",
    "write_admission_record",
]
