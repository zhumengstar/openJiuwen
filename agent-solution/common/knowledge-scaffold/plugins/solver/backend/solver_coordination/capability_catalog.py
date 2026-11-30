# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Immutable, public-safe catalog of ontology solver capabilities."""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass, field as dataclass_field
import hashlib
import json
import logging
from pathlib import Path
from types import MappingProxyType
from typing import Any

import yaml

from plugin_api.packages import (
    SUPPORTED_ONTOLOGY_SCHEMA_VERSIONS,
    validate_no_runtime_binding_data,
)
from solver_coordination.canonical import json_schema_digest, sha256_digest

logger = logging.getLogger(__name__)


class SolverCapabilityCatalogError(ValueError):
    """Raised when a declared solver contract is unsafe or inconsistent."""


class SolverPackageSecurityError(SolverCapabilityCatalogError):
    """Unsafe package content: links, path escape or runtime binding data.

    Package admission rejects the revision for these findings.
    """


class SolverContractError(SolverCapabilityCatalogError):
    """An inconsistent solver declaration.

    It makes the affected operations unavailable (``solver_contract_invalid``)
    without rejecting the package.
    """


# Error code of an operation whose solver contract did not pass admission.
SOLVER_CONTRACT_INVALID = "solver_contract_invalid"


@dataclass(frozen=True, slots=True)
class SolverOperationCapability:
    package_id: str
    package_revision: str
    operation_key: str
    decision_model_id: str
    problem_family: str
    input_schema: Mapping[str, Any]
    result_schema: Mapping[str, Any]
    contract_digest: str
    validator_revision: str
    enabled: bool
    package_digest: str
    operation_digest: str
    decision_model_digest: str
    input_schema_digest: str
    result_schema_digest: str
    fact_snapshot_schema_digest: str = ""
    engine_capabilities: tuple[str, ...] = ()
    # Model-facing wording for the ToolCard; not part of any contract digest.
    title: str = ""
    summary: str = ""
    aliases: tuple[str, ...] = ()


SolverCapability = SolverOperationCapability

_CARD_SUMMARY_LIMIT = 280
_CARD_ALIAS_LIMIT = 6
_LAYOUT_MARKERS = ("solver_layout", "solver_layout_version", "layout_version", "layout")
_LAYOUT_CONTAINERS = ("capabilities", "solver", "solver_capabilities")
_LAYOUT_CATALOG_MISMATCH = "Solver package layout and executable catalog are inconsistent"


class SolverContractResolver:
    """Package-bound resolver for the complete solver contract.

    ``solver_summary`` is deliberately a model-facing discovery projection.
    This resolver is the explicit private boundary used by ToolCard and
    compiler paths when they need the input/result schemas.  Keeping the
    package root and manifest on the resolver makes it harder for a caller to
    accidentally combine a summary from one revision with a contract from
    another revision.
    """

    def __init__(
        self,
        package_root: Path,
        manifest: Mapping[str, Any],
        *,
        package_revision: str | None = None,
    ) -> None:
        self.package_root = Path(package_root)
        self.manifest = manifest
        self.package_revision = package_revision

    def load(self) -> tuple[SolverOperationCapability, ...]:
        return load_solver_capability_catalog(
            self.package_root,
            self.manifest,
            package_revision=self.package_revision,
        )

    def load_public(self) -> list[dict[str, Any]]:
        return public_solver_catalog(self.load())

    def load_operation(self, operation_key: str) -> dict[str, Any] | None:
        normalized = str(operation_key or "").strip()
        for item in self.load_public():
            if str(item.get("operation_key") or "").strip() == normalized:
                return item
        return None


@dataclass(frozen=True, slots=True)
class SolverCapabilityScan:
    """Tolerant scan of one package revision's solver operations.

    ``records`` holds the available operations only; their ``package_digest``
    (and therefore every ``contract_digest``) is computed over exactly that
    set.  ``invalid`` maps every other solver operation key -- the file stem
    for a keyless operation, as the host keys it -- to a generic,
    package-relative message.  ``package_issues`` are findings that make every
    solver operation of the package unavailable.
    """

    records: tuple[SolverOperationCapability, ...] = ()
    invalid: Mapping[str, str] = dataclass_field(default_factory=dict)
    package_issues: tuple[str, ...] = ()
    operation_keys: tuple[str, ...] = ()


@dataclass(frozen=True, slots=True)
class _OperationCandidate:
    operation_key: str
    path: Path
    frontmatter: Mapping[str, Any]
    execution: Mapping[str, Any]
    problem: str = ""


@dataclass(frozen=True, slots=True)
class _ModelCatalog:
    models: Mapping[str, Mapping[str, Any]]
    duplicate_ids: frozenset[str]
    overrides: tuple[Mapping[str, Any], ...]
    # Every enabled model declaration, duplicates included (security sweep).
    declarations: tuple[Mapping[str, Any], ...] = ()


@dataclass(frozen=True, slots=True)
class _CapabilityDraft:
    operation_key: str
    decision_model_id: str
    problem_family: str
    input_schema: Mapping[str, Any]
    result_schema: Mapping[str, Any]
    validator_revision: str
    operation_digest: str
    decision_model_digest: str
    input_schema_digest: str
    result_schema_digest: str
    fact_snapshot_schema_digest: str
    engine_capabilities: tuple[str, ...]
    package_basis: Mapping[str, Any]
    contract_basis: Mapping[str, Any]
    title: str = ""
    summary: str = ""
    aliases: tuple[str, ...] = ()


def load_solver_capability_catalog(
    package_root: Path,
    manifest: Mapping[str, Any],
    *,
    package_revision: str | None = None,
    strict: bool = False,
) -> tuple[SolverOperationCapability, ...]:
    """Load the available solver operations of an immutable package revision.

    Unsafe content always raises :class:`SolverPackageSecurityError`.  A
    contract-invalid operation is left out (the host shows it as unavailable);
    ``strict=True`` raises :class:`SolverContractError` for it instead.
    """

    scan = scan_solver_capabilities(package_root, manifest, package_revision=package_revision)
    if strict and scan.package_issues:
        raise SolverContractError(scan.package_issues[0])
    if strict and scan.invalid:
        raise SolverContractError(scan.invalid[min(scan.invalid)])
    return scan.records


def scan_solver_capabilities(
    package_root: Path,
    manifest: Mapping[str, Any],
    *,
    package_revision: str | None = None,
    include_layout: bool = True,
) -> SolverCapabilityScan:
    """Scan every solver operation; one broken operation never hides the others.

    The operation-centric layout rules, when the manifest declares a layout,
    and the ToolCard rules (strict object input schema, no runtime field
    names, distinct card names) are part of the scan, so cards, preflight and
    execution all see the same available set.
    """

    _validate_declarative_contract(manifest)
    schema_version = str(manifest.get("schema_version") or "").strip()
    if schema_version not in SUPPORTED_ONTOLOGY_SCHEMA_VERSIONS:
        raise SolverContractError(
            "Unsupported ontology schema version: {}".format(schema_version or "missing")
        )
    if schema_version == "0.1" or not _is_enabled(manifest.get("enabled", True)):
        return SolverCapabilityScan()
    capabilities = manifest.get("capabilities")
    if isinstance(capabilities, Mapping) and not _is_enabled(capabilities.get("enabled", True)):
        return SolverCapabilityScan()

    root = Path(package_root).resolve(strict=True)
    package_id = str(manifest.get("id") or "").strip()
    revision = str(package_revision or manifest.get("version") or "").strip()
    package_issues: list[str] = []
    if not package_id or not revision:
        package_issues.append("Solver package identity is incomplete")
    model_catalog = _declared_models(manifest, capabilities, package_issues)
    _sweep_declared_sidecars(root, model_catalog)
    candidates = _operation_candidates(root)

    key_counts: dict[str, int] = {}
    for candidate in candidates:
        key_counts[candidate.operation_key] = key_counts.get(candidate.operation_key, 0) + 1
    invalid: dict[str, str] = {}
    drafts: dict[str, _CapabilityDraft] = {}
    for candidate in candidates:
        key = candidate.operation_key
        if candidate.problem:
            invalid.setdefault(key, candidate.problem)
            continue
        if key_counts[key] > 1:
            invalid.setdefault(key, "Duplicate solver operation key: {}".format(key))
            continue
        try:
            drafts[key] = _capability_draft(root, candidate, model_catalog)
        except SolverPackageSecurityError:
            raise
        except SolverCapabilityCatalogError as exc:
            invalid.setdefault(key, str(exc))
        except (ValueError, TypeError, RecursionError):
            logger.warning("Solver operation %s has an unreadable contract", key, exc_info=True)
            invalid.setdefault(key, "Solver operation contract is not canonical")

    operation_keys = set(key_counts)
    if include_layout and declares_solver_layout(manifest):
        _merge_layout_findings(root, manifest, operation_keys, invalid, package_issues)
    if package_issues:
        for key in operation_keys:
            invalid.setdefault(key, package_issues[0])
    records: tuple[SolverOperationCapability, ...] = ()
    if not package_issues:
        records = _available_records(
            drafts,
            invalid,
            package_id=package_id,
            revision=revision,
            schema_version=schema_version,
        )
    return SolverCapabilityScan(
        records=records,
        invalid=MappingProxyType(dict(invalid)),
        package_issues=tuple(package_issues),
        operation_keys=tuple(sorted(operation_keys | set(invalid))),
    )


def declares_solver_layout(manifest: Mapping[str, Any]) -> bool:
    """Whether the manifest opts into a solver package layout marker."""

    for key in _LAYOUT_MARKERS:
        if key in manifest:
            return True
    for container in _LAYOUT_CONTAINERS:
        section = manifest.get(container)
        if not isinstance(section, Mapping):
            continue
        for key in _LAYOUT_MARKERS:
            if key in section:
                return True
    return False


def _declared_models(
    manifest: Mapping[str, Any],
    capabilities: Any,
    package_issues: list[str],
) -> _ModelCatalog:
    raw_models: list[Any] = []
    raw_overrides: list[Any] = []
    if isinstance(capabilities, Mapping):
        for key, target in (("decision_models", raw_models), ("solver_operations", raw_overrides)):
            value = capabilities.get(key)
            if value is None:
                continue
            if not isinstance(value, list):
                package_issues.append("capabilities.{} must be a list".format(key))
                continue
            target.extend(value)
    for key, target in (("decision_models", raw_models), ("solver_operations", raw_overrides)):
        value = manifest.get(key)
        if value is None:
            continue
        if not isinstance(value, list):
            package_issues.append("{} must be a list".format(key))
            continue
        target.extend(value)

    overrides: list[Mapping[str, Any]] = []
    for raw_override in raw_overrides:
        if not isinstance(raw_override, Mapping):
            continue
        _validate_declarative_contract(raw_override)
        if _is_enabled(raw_override.get("enabled", True)):
            overrides.append(raw_override)
    models: dict[str, Mapping[str, Any]] = {}
    duplicates: set[str] = set()
    declarations: list[Mapping[str, Any]] = []
    for raw_model in raw_models:
        if not isinstance(raw_model, Mapping):
            continue
        _validate_declarative_contract(raw_model)
        if not _is_enabled(raw_model.get("enabled", True)):
            continue
        declarations.append(raw_model)
        model_id = str(raw_model.get("id") or "").strip()
        if not model_id:
            continue
        if model_id in models:
            duplicates.add(model_id)
        models[model_id] = raw_model
    return _ModelCatalog(
        models=MappingProxyType(models),
        duplicate_ids=frozenset(duplicates),
        overrides=tuple(overrides),
        declarations=tuple(declarations),
    )


# Sidecar fields a model or override may declare: (field, label, format).
_SIDECAR_FIELDS = (
    ("entry", "decision model", "yaml"),
    ("input_schema", "input schema", "json"),
    ("result_schema", "result schema", "json"),
    ("fact_snapshot_schema", "fact snapshot schema", "json"),
    ("fact_schema", "fact snapshot schema", "json"),
    ("fact_snapshot", "fact snapshot schema", "json"),
    ("presentation", "presentation", "yaml"),
    ("presentation_path", "presentation", "yaml"),
)


def _sweep_declared_sidecars(root: Path, model_catalog: _ModelCatalog) -> None:
    """Run the security checks over every declared sidecar up front.

    Per-operation contract errors stop that operation's draft early, so the
    security checks must not depend on reaching it: a sidecar with runtime
    binding data or a path escape rejects the revision even when its
    operation is also contract-invalid.  Contract problems found here are
    ignored; the per-operation scan reports them.
    """

    declarations = list(model_catalog.declarations)
    declarations.extend(model_catalog.overrides)
    for declaration in declarations:
        for field, label, document_format in _SIDECAR_FIELDS:
            value = declaration.get(field)
            if not value:
                continue
            try:
                path = _resolve_declared_file(root, value, label)
                if document_format == "json":
                    document = _read_json_mapping(path, label)
                else:
                    document = _read_yaml_mapping(path, label)
            except SolverContractError:
                continue
            _validate_declarative_contract(document)


def _operation_candidates(root: Path) -> list[_OperationCandidate]:
    """Every enabled operation declaring ``solver_workflow``, keyed like the host."""

    operations_dir = root / "operations"
    if not operations_dir.is_dir():
        return []
    for path in operations_dir.rglob("*.md"):
        if path.parent != operations_dir:
            raise SolverPackageSecurityError(
                "Operation Markdown files must use a flat operations directory"
            )
    candidates: list[_OperationCandidate] = []
    for listed_path in sorted(operations_dir.glob("*.md")):
        if listed_path.name.lower() == "index.md":
            continue
        operation_path = _resolve_declared_file(root, listed_path.relative_to(root), "operation")
        frontmatter = _read_operation_frontmatter(operation_path)
        if frontmatter is None:
            continue
        _validate_declarative_contract(frontmatter)
        if not _is_enabled(frontmatter.get("enabled", True)):
            continue
        execution = frontmatter.get("execution")
        if not isinstance(execution, Mapping):
            continue
        if str(execution.get("mode") or "").strip() != "solver_workflow":
            continue
        if not _is_enabled(execution.get("enabled", True)):
            continue
        declared_key = str(frontmatter.get("key") or "").strip()
        problem = ""
        if not declared_key:
            problem = "Solver operation has no key: {}".format(listed_path.name)
        elif str(frontmatter.get("resource") or "").strip() != "operation":
            problem = "Solver operation must declare resource: operation"
        candidates.append(
            _OperationCandidate(
                operation_key=declared_key or listed_path.stem,
                path=operation_path,
                frontmatter=frontmatter,
                execution=execution,
                problem=problem,
            )
        )
    return candidates


def _capability_draft(root: Path, candidate: _OperationCandidate, model_catalog: _ModelCatalog) -> _CapabilityDraft:
    frontmatter = candidate.frontmatter
    execution = candidate.execution
    operation_key = candidate.operation_key
    operation_path = candidate.path
    model_id = str(
        execution.get("decision_model")
        or execution.get("decision_model_id")
        or frontmatter.get("decision_model")
        or frontmatter.get("decision_model_id")
        or ""
    ).strip()
    if not model_id:
        raise SolverContractError("Solver operation has no decision model")
    if model_id in model_catalog.duplicate_ids:
        raise SolverContractError("Duplicate decision model id: {}".format(model_id))
    if model_id not in model_catalog.models:
        raise SolverContractError("Decision model is not declared: {}".format(model_id))

    model = _merged_model_declaration(
        model_catalog.models[model_id],
        list(model_catalog.overrides),
        operation_key=operation_key,
        model_id=model_id,
    )
    entry_path = _resolve_declared_file(root, model.get("entry"), "decision model")
    input_path = _resolve_declared_file(root, model.get("input_schema"), "input schema")
    result_path = _resolve_declared_file(root, model.get("result_schema"), "result schema")
    fact_snapshot = (
        model.get("fact_snapshot_schema")
        or model.get("fact_schema")
        or model.get("fact_snapshot")
    )
    presentation = model.get("presentation") or model.get("presentation_path")

    model_document = _read_yaml_mapping(entry_path, "decision model")
    _validate_declarative_contract(model_document)
    document_id = str(model_document.get("id") or "").strip()
    if document_id and document_id != model_id:
        raise SolverContractError(
            "Decision model id does not match its declaration: {}".format(model_id)
        )
    input_schema = _read_json_mapping(input_path, "input schema")
    result_schema = _read_json_mapping(result_path, "result schema")
    _validate_declarative_contract(input_schema)
    _validate_declarative_contract(result_schema)
    _reject_remote_references(input_schema, "input schema")
    _reject_remote_references(result_schema, "result schema")
    engine_requirements = model.get("engine_requirements")
    if not isinstance(engine_requirements, Mapping):
        raise SolverContractError("Decision model engine requirements are missing")
    problem_family = str(engine_requirements.get("problem_family") or "").strip()
    if not problem_family:
        raise SolverContractError("Decision model problem family is missing")
    raw_engine_capabilities = engine_requirements.get("capabilities") or []
    if not isinstance(raw_engine_capabilities, list):
        raise SolverContractError("Engine capabilities must be a list")
    normalized_capabilities: set[str] = set()
    for item in raw_engine_capabilities:
        value = str(item or "").strip()
        if value:
            normalized_capabilities.add(value)
    engine_capabilities = tuple(sorted(normalized_capabilities))

    operation_digest = _file_digest(operation_path)
    try:
        decision_model_digest = sha256_digest(model_document)
    except ValueError as exc:
        raise SolverContractError("Decision model is not canonical") from exc
    input_schema_digest = _schema_digest(input_schema, "Input schema")
    result_schema_digest = _schema_digest(result_schema, "Result schema")
    fact_snapshot_schema_digest = ""
    if fact_snapshot:
        fact_snapshot_path = _resolve_declared_file(root, fact_snapshot, "fact snapshot schema")
        fact_snapshot_schema = _read_json_mapping(fact_snapshot_path, "fact snapshot schema")
        _validate_declarative_contract(fact_snapshot_schema)
        _reject_remote_references(fact_snapshot_schema, "fact snapshot schema")
        fact_snapshot_schema_digest = _schema_digest(fact_snapshot_schema, "Fact snapshot schema")
    validator_revision = str(
        execution.get("validator_revision")
        or model.get("validator_revision")
        or ""
    ).strip()
    policy = execution.get("policy") or model.get("policy") or {}
    if not isinstance(policy, Mapping):
        raise SolverContractError("Solver policy must be a mapping")
    _validate_declarative_contract(policy)
    try:
        policy_digest = sha256_digest(policy)
    except ValueError as exc:
        raise SolverContractError("Solver policy is not canonical") from exc
    presentation_digest = ""
    if presentation:
        presentation_path = _resolve_declared_file(root, presentation, "presentation")
        presentation_document = _read_yaml_mapping(presentation_path, "presentation")
        _validate_declarative_contract(presentation_document)
        presentation_digest = _file_digest(presentation_path)

    package_basis = {
        "decision_model_id": model_id,
        "decision_model_digest": decision_model_digest,
        "input_schema_digest": input_schema_digest,
        "result_schema_digest": result_schema_digest,
        "presentation_digest": presentation_digest,
        "problem_family": problem_family,
        "validator_revision": validator_revision,
        "engine_capabilities": engine_capabilities,
        "policy_digest": policy_digest,
    }
    if fact_snapshot_schema_digest:
        package_basis["fact_snapshot_schema_digest"] = fact_snapshot_schema_digest
    contract_basis = {
        **package_basis,
        "operation_key": operation_key,
        "operation_digest": operation_digest,
    }
    return _CapabilityDraft(
        operation_key=operation_key,
        decision_model_id=model_id,
        problem_family=problem_family,
        input_schema=input_schema,
        result_schema=result_schema,
        validator_revision=validator_revision,
        operation_digest=operation_digest,
        decision_model_digest=decision_model_digest,
        input_schema_digest=input_schema_digest,
        result_schema_digest=result_schema_digest,
        fact_snapshot_schema_digest=fact_snapshot_schema_digest,
        engine_capabilities=engine_capabilities,
        package_basis=package_basis,
        contract_basis=contract_basis,
        title=str(frontmatter.get("title") or frontmatter.get("name") or "").strip(),
        summary=_operation_summary(operation_path),
        aliases=_operation_aliases(frontmatter.get("aliases")),
    )


def _merge_layout_findings(
    root: Path,
    manifest: Mapping[str, Any],
    operation_keys: set[str],
    invalid: dict[str, str],
    package_issues: list[str],
) -> None:
    """Fold the operation-centric layout rules into the scan."""

    from solver_coordination.package.layout import (
        SolverPackageLayoutError,
        SolverPackageLayoutSecurityError,
        inspect_solver_package_layout,
    )

    try:
        inspection = inspect_solver_package_layout(root, manifest)
    except SolverPackageLayoutSecurityError as exc:
        raise SolverPackageSecurityError(str(exc)) from exc
    except SolverPackageLayoutError as exc:
        package_issues.append(str(exc))
        return
    package_issues.extend(inspection.package_issues)
    for key, message in inspection.invalid.items():
        invalid.setdefault(key, message)
    layout_keys = set(inspection.operation_keys)
    for key in sorted(layout_keys ^ operation_keys):
        invalid.setdefault(key, _LAYOUT_CATALOG_MISMATCH)
    operation_keys.update(layout_keys)


def _available_records(
    drafts: Mapping[str, _CapabilityDraft],
    invalid: dict[str, str],
    *,
    package_id: str,
    revision: str,
    schema_version: str,
) -> tuple[SolverOperationCapability, ...]:
    """Records of the valid drafts; ToolCard problems invalidate operations.

    Removing an operation changes the package digest and so every card name;
    re-check until the set is stable (at most once per removed operation).
    """

    remaining: list[_CapabilityDraft] = []
    for key, draft in drafts.items():
        if key not in invalid:
            remaining.append(draft)
    for _attempt in range(len(remaining) + 1):
        records = _capability_records(
            remaining,
            package_id=package_id,
            revision=revision,
            schema_version=schema_version,
        )
        problems = _tool_card_problems(records)
        if not problems:
            return records
        kept: list[_CapabilityDraft] = []
        for draft in remaining:
            if draft.operation_key in problems:
                invalid.setdefault(draft.operation_key, problems[draft.operation_key])
            else:
                kept.append(draft)
        remaining = kept
    return ()


def _capability_records(
    drafts: list[_CapabilityDraft],
    *,
    package_id: str,
    revision: str,
    schema_version: str,
) -> tuple[SolverOperationCapability, ...]:
    if not drafts:
        return ()
    package_contracts = set()
    for draft in drafts:
        package_contracts.add(sha256_digest(draft.package_basis))
    normalized_package_contracts = sorted(package_contracts)
    package_digest = sha256_digest(
        {
            "package_id": package_id,
            "package_revision": revision,
            "schema_version": schema_version,
            "solver_contracts": normalized_package_contracts,
        }
    )
    records = []
    for draft in drafts:
        records.append(
            SolverOperationCapability(
                package_id=package_id,
                package_revision=revision,
                operation_key=draft.operation_key,
                decision_model_id=draft.decision_model_id,
                problem_family=draft.problem_family,
                input_schema=_freeze(draft.input_schema),
                result_schema=_freeze(draft.result_schema),
                contract_digest=sha256_digest(
                    {"package_digest": package_digest, **draft.contract_basis}
                ),
                validator_revision=draft.validator_revision,
                enabled=True,
                package_digest=package_digest,
                operation_digest=draft.operation_digest,
                decision_model_digest=draft.decision_model_digest,
                input_schema_digest=draft.input_schema_digest,
                result_schema_digest=draft.result_schema_digest,
                fact_snapshot_schema_digest=draft.fact_snapshot_schema_digest,
                engine_capabilities=draft.engine_capabilities,
                title=draft.title,
                summary=draft.summary,
                aliases=draft.aliases,
            )
        )
    return tuple(records)


def _tool_card_problems(records: tuple[SolverOperationCapability, ...]) -> dict[str, str]:
    """ToolCard rules checked at admission: build each card and compare names."""

    if not records:
        return {}
    from solver_coordination.agent_tools.solver import (
        SolverToolCatalogError,
        build_solver_tool_specs,
    )

    problems: dict[str, str] = {}
    owners: dict[str, list[str]] = {}
    for record in records:
        try:
            specs = build_solver_tool_specs(public_solver_catalog((record,)))
        except SolverToolCatalogError:
            specs = ()
        if len(specs) != 1:
            problems[record.operation_key] = (
                "Solver input schema must be a strict object schema without runtime fields"
            )
            continue
        owners.setdefault(specs[0].name, []).append(record.operation_key)
    for keys in owners.values():
        if len(keys) > 1:
            for key in keys:
                problems[key] = "Solver ToolCard name collides with another operation"
    return problems


def _reject_remote_references(schema: Mapping[str, Any], label: str) -> None:
    from solver_coordination.package.layout import has_remote_schema_references

    if has_remote_schema_references(schema):
        raise SolverContractError("{} references a non-local JSON Schema".format(label.capitalize()))


def _operation_summary(path: Path) -> str:
    """Return the first prose paragraph after the frontmatter, bounded."""

    try:
        lines = path.read_text(encoding="utf-8").splitlines()
    except (OSError, UnicodeError):
        return ""
    body_start = 0
    if lines and lines[0].strip() == "---":
        for index in range(1, len(lines)):
            if lines[index].strip() == "---":
                body_start = index + 1
                break
    paragraph: list[str] = []
    for line in lines[body_start:]:
        text = line.strip()
        if text.startswith("#") or text.startswith("|") or text.startswith("```"):
            if paragraph:
                break
            continue
        if not text:
            if paragraph:
                break
            continue
        paragraph.append(text.lstrip("-* ").strip())
    summary = " ".join(paragraph).strip()
    if len(summary) > _CARD_SUMMARY_LIMIT:
        summary = summary[: _CARD_SUMMARY_LIMIT - 1].rstrip() + "…"
    return summary


def _operation_aliases(value: Any) -> tuple[str, ...]:
    raw_items: list[Any] = []
    if isinstance(value, str):
        raw_items = value.replace("，", ",").split(",")
    elif isinstance(value, list):
        raw_items = value
    aliases: list[str] = []
    for item in raw_items:
        text = str(item or "").strip()
        if text and text not in aliases:
            aliases.append(text)
        if len(aliases) >= _CARD_ALIAS_LIMIT:
            break
    return tuple(aliases)


def public_solver_catalog(
    records: tuple[SolverOperationCapability, ...],
) -> list[dict[str, Any]]:
    """Serialize only solver contract metadata safe for model-facing payloads."""

    return [
        {
            "package_id": record.package_id,
            "package_revision": record.package_revision,
            "operation_key": record.operation_key,
            "decision_model_id": record.decision_model_id,
            "problem_family": record.problem_family,
            "input_schema": _thaw(record.input_schema),
            "result_schema": _thaw(record.result_schema),
            "contract_digest": record.contract_digest,
            "validator_revision": record.validator_revision,
            "enabled": record.enabled,
            "package_digest": record.package_digest,
            "operation_digest": record.operation_digest,
            "decision_model_digest": record.decision_model_digest,
            "input_schema_digest": record.input_schema_digest,
            "result_schema_digest": record.result_schema_digest,
            "fact_snapshot_schema_digest": record.fact_snapshot_schema_digest,
            "engine_capabilities": list(record.engine_capabilities),
            "title": record.title,
            "summary": record.summary,
            "aliases": list(record.aliases),
        }
        for record in records
    ]


def public_solver_summary(
    records: tuple[SolverOperationCapability, ...] | list[SolverOperationCapability],
) -> list[dict[str, Any]]:
    """Project solver capabilities for the progressive root context.

    The root ontology context is model-facing and is intentionally a discovery
    surface, not a ToolCard schema transport.  Keep this projection limited to
    routing and display metadata; callers that need input/result schemas must
    use :func:`load_public_solver_capabilities` (the private, package-bound
    loader) instead.
    """

    return [
        {
            "package_id": record.package_id,
            "package_revision": record.package_revision,
            "operation_key": record.operation_key,
            "decision_model_id": record.decision_model_id,
            "problem_family": record.problem_family,
            "validator_revision": record.validator_revision,
            "enabled": record.enabled,
            "engine_capabilities": list(record.engine_capabilities),
            "load_policy": "progressive",
            "next_action": {
                "resource": "operation",
                "key": record.operation_key,
            },
        }
        for record in records
    ]


def load_public_solver_capabilities(
    package_root: Path,
    manifest: Mapping[str, Any],
    *,
    package_revision: str | None = None,
) -> list[dict[str, Any]]:
    """Load the complete, package-bound capability projection for execution.

    Despite the historical ``public`` name, this function is not used for the
    model-facing root context.  It is the explicit full-contract loading path
    for platform code that must build a strict Solver ToolCard.  The returned
    records include the validated input/result schemas, while still excluding
    runtime binding data through the catalog loader's existing checks.
    """

    records = load_solver_capability_catalog(
        package_root,
        manifest,
        package_revision=package_revision,
    )
    return public_solver_catalog(records)


def load_solver_summary_catalog(
    package_root: Path,
    manifest: Mapping[str, Any],
    *,
    package_revision: str | None = None,
) -> list[dict[str, Any]]:
    """Load a schema-free progressive summary from package declarations.

    L0 must not parse or materialize input/result schemas.  We therefore read
    only operation frontmatter and the manifest's lightweight engine metadata.
    Digests that require sidecar bytes are intentionally omitted here; the
    private contract resolver computes them when a ToolCard is admitted.
    Declarations it can see are broken (unknown or duplicate model, missing
    problem family, duplicate key) are left out; sidecar problems only show
    in the full scan, where the host turns them into unavailable placeholders.
    """

    _validate_declarative_contract(manifest)
    schema_version = str(manifest.get("schema_version") or "").strip()
    if schema_version not in SUPPORTED_ONTOLOGY_SCHEMA_VERSIONS:
        raise SolverContractError(
            "Unsupported ontology schema version: {}".format(schema_version or "missing")
        )
    if schema_version == "0.1" or not _is_enabled(manifest.get("enabled", True)):
        return []
    capabilities = manifest.get("capabilities")
    if isinstance(capabilities, Mapping) and not _is_enabled(capabilities.get("enabled", True)):
        return []
    package_issues: list[str] = []
    model_catalog = _declared_models(manifest, capabilities, package_issues)
    root = Path(package_root).resolve(strict=True)
    package_id = str(manifest.get("id") or "").strip()
    revision = str(package_revision or manifest.get("version") or "").strip()
    if package_issues or not package_id or not revision:
        return []
    operations_dir = root / "operations"
    if not operations_dir.is_dir() or operations_dir.is_symlink():
        return []
    entries: list[tuple[str, dict[str, Any] | None]] = []
    for operation_path in sorted(operations_dir.glob("*.md")):
        if operation_path.name.casefold() == "index.md":
            continue
        frontmatter = _read_operation_frontmatter(operation_path)
        if not isinstance(frontmatter, Mapping) or not _is_enabled(frontmatter.get("enabled", True)):
            continue
        if str(frontmatter.get("resource") or "").strip() != "operation":
            continue
        execution = frontmatter.get("execution")
        if not isinstance(execution, Mapping) or str(execution.get("mode") or "").strip() != "solver_workflow":
            continue
        if not _is_enabled(execution.get("enabled", True)):
            continue
        operation_key = str(frontmatter.get("key") or "").strip()
        if operation_key:
            entries.append(
                (operation_key, _summary_entry(execution, frontmatter, model_catalog, package_id, revision))
            )
    key_counts: dict[str, int] = {}
    for operation_key, _entry in entries:
        key_counts[operation_key] = key_counts.get(operation_key, 0) + 1
    summaries: list[dict[str, Any]] = []
    for operation_key, entry in entries:
        if entry is not None and key_counts[operation_key] == 1:
            summaries.append(entry)
    return summaries


def _summary_entry(
    execution: Mapping[str, Any],
    frontmatter: Mapping[str, Any],
    model_catalog: _ModelCatalog,
    package_id: str,
    revision: str,
) -> dict[str, Any] | None:
    operation_key = str(frontmatter.get("key") or "").strip()
    model_id = str(
        execution.get("decision_model")
        or execution.get("decision_model_id")
        or frontmatter.get("decision_model")
        or frontmatter.get("decision_model_id")
        or ""
    ).strip()
    base_model = model_catalog.models.get(model_id)
    if not base_model or model_id in model_catalog.duplicate_ids:
        return None
    try:
        model = _merged_model_declaration(
            base_model,
            list(model_catalog.overrides),
            operation_key=operation_key,
            model_id=model_id,
        )
    except SolverContractError:
        return None
    requirements = model.get("engine_requirements")
    if not isinstance(requirements, Mapping):
        return None
    problem_family = str(requirements.get("problem_family") or "").strip()
    raw_engine_capabilities = requirements.get("capabilities") or []
    if not problem_family or not isinstance(raw_engine_capabilities, list):
        return None
    engine_capabilities: set[str] = set()
    for item in raw_engine_capabilities:
        if str(item or "").strip():
            engine_capabilities.add(str(item).strip())
    return {
        "package_id": package_id,
        "package_revision": revision,
        "operation_key": operation_key,
        "decision_model_id": model_id,
        "problem_family": problem_family,
        "validator_revision": str(
            model.get("validator_revision")
            or execution.get("validator_revision")
            or ""
        ).strip(),
        "enabled": True,
        "engine_capabilities": sorted(engine_capabilities),
        "load_policy": "progressive",
        "next_action": {"resource": "operation", "key": operation_key},
    }


def _merged_model_declaration(
    base_model: Mapping[str, Any],
    operation_overrides: list[Mapping[str, Any]],
    *,
    operation_key: str,
    model_id: str,
) -> dict[str, Any]:
    matches: list[Mapping[str, Any]] = []
    for item in operation_overrides:
        declared_operation = str(
            item.get("operation_key") or item.get("operation") or item.get("key") or ""
        ).strip()
        declared_model = str(
            item.get("decision_model")
            or item.get("decision_model_id")
            or item.get("model_id")
            or ""
        ).strip()
        if declared_operation == operation_key or declared_model == model_id:
            matches.append(item)
    if len(matches) > 1:
        raise SolverContractError(
            "Solver operation maps to multiple capability declarations: {}".format(
                operation_key
            )
        )
    model = dict(base_model)
    if not matches:
        return model
    override = dict(matches[0])
    base_requirements = model.get("engine_requirements")
    requirements = (
        dict(base_requirements) if isinstance(base_requirements, Mapping) else {}
    )
    override_requirements = override.pop("engine_requirements", None)
    if isinstance(override_requirements, Mapping):
        requirements.update(override_requirements)
    if str(override.get("problem_family") or "").strip():
        requirements["problem_family"] = override["problem_family"]
    if "capabilities" in override:
        requirements["capabilities"] = override["capabilities"]
    for field in ("validator_revision", "policy"):
        if field in override:
            model[field] = override[field]
    if requirements:
        model["engine_requirements"] = requirements
    return model


def load_full_solver_capability_catalog(
    package_root: Path,
    manifest: Mapping[str, Any],
    *,
    package_revision: str | None = None,
) -> list[dict[str, Any]]:
    """Compatibility alias for callers that prefer an explicit full name."""

    return load_public_solver_capabilities(
        package_root,
        manifest,
        package_revision=package_revision,
    )


def _read_operation_frontmatter(path: Path) -> Mapping[str, Any] | None:
    try:
        text = path.read_text(encoding="utf-8")
    except (OSError, UnicodeError):
        return None
    lines = text.splitlines()
    if not lines or lines[0].strip() != "---":
        return None
    try:
        closing = next(index for index in range(1, len(lines)) if lines[index].strip() == "---")
        parsed = yaml.safe_load("\n".join(lines[1:closing])) or {}
    except (StopIteration, yaml.YAMLError):
        return None
    return parsed if isinstance(parsed, Mapping) else None


def _resolve_declared_file(root: Path, value: Any, label: str) -> Path:
    raw = str(value or "").strip()
    if not raw:
        raise SolverContractError("{} path is missing".format(label.capitalize()))
    relative = Path(raw)
    if relative.is_absolute() or ".." in relative.parts:
        raise SolverPackageSecurityError(
            "{} path must be contained in the package".format(label.capitalize())
        )
    cursor = root
    for part in relative.parts:
        cursor = cursor / part
        if cursor.is_symlink():
            raise SolverPackageSecurityError(
                "{} path must be contained in the package".format(label.capitalize())
            )
    try:
        resolved = (root / relative).resolve(strict=True)
    except OSError as exc:
        raise SolverContractError("{} file is missing".format(label.capitalize())) from exc
    if not resolved.is_relative_to(root):
        raise SolverPackageSecurityError(
            "{} path must be contained in the package".format(label.capitalize())
        )
    if not resolved.is_file():
        raise SolverContractError("{} file is missing".format(label.capitalize()))
    return resolved


def _schema_digest(schema: Mapping[str, Any], label: str) -> str:
    try:
        return json_schema_digest(schema)
    except ValueError as exc:
        raise SolverContractError("{} is not canonical".format(label)) from exc


def _read_yaml_mapping(path: Path, label: str) -> Mapping[str, Any]:
    try:
        value = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
    except (OSError, UnicodeError, yaml.YAMLError) as exc:
        raise SolverContractError("{} is malformed".format(label.capitalize())) from exc
    if not isinstance(value, Mapping):
        raise SolverContractError("{} must be a mapping".format(label.capitalize()))
    return value


def _read_json_mapping(path: Path, label: str) -> Mapping[str, Any]:
    try:
        value = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, UnicodeError, json.JSONDecodeError) as exc:
        raise SolverContractError("{} is malformed".format(label.capitalize())) from exc
    if not isinstance(value, Mapping):
        raise SolverContractError("{} must be a mapping".format(label.capitalize()))
    return value


def _file_digest(path: Path) -> str:
    return sha256_digest({"sha256": hashlib.sha256(path.read_bytes()).hexdigest()})


def _validate_declarative_contract(value: Any) -> None:
    try:
        validate_no_runtime_binding_data(value)
    except ValueError as exc:
        raise SolverPackageSecurityError(str(exc)) from exc


def _is_enabled(value: Any) -> bool:
    if isinstance(value, bool):
        return value
    if isinstance(value, int):
        return value == 1
    return str(value or "").strip().lower() in {"true", "1", "yes", "on", "enabled"}


def _freeze(value: Any) -> Any:
    if isinstance(value, Mapping):
        return MappingProxyType({str(key): _freeze(item) for key, item in value.items()})
    if isinstance(value, list):
        return tuple(_freeze(item) for item in value)
    return value


def _thaw(value: Any) -> Any:
    if isinstance(value, Mapping):
        return {str(key): _thaw(item) for key, item in value.items()}
    if isinstance(value, tuple):
        return [_thaw(item) for item in value]
    return value
