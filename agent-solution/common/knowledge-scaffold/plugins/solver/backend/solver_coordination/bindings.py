# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Immutable Solver Service binding revisions and their workspace selection.

A binding revision belongs to one workspace: an administrator registers it
once and every member's solver run in that workspace selects from the same
set.  The configuration of a revision never changes; the only lifecycle state
is a one-way ``disabled_at`` column kept by the store.
"""

from __future__ import annotations

from collections.abc import Mapping, Sequence
from dataclasses import dataclass
import hashlib
import re
from types import MappingProxyType
from typing import Any

from .canonical import canonical_json_bytes
from .connectors.endpoint_policy import EndpointPolicy, EndpointPolicyError

# Stable selection outcomes shared by runtime selection and readiness.
BINDING_NOT_CONFIGURED = "solver_binding_not_configured"
BINDING_AMBIGUOUS = "solver_binding_ambiguous"
BINDING_INCOMPATIBLE = "solver_binding_incompatible"
BINDING_INVALID = "solver_binding_invalid"
BINDING_UNAVAILABLE = "solver_unavailable"
# Compose files default SOLVER_BINDING_REVISION_ID to this value; it means
# "no administrator pin" and can never be registered as a revision id.
UNCONFIGURED_BINDING_SENTINEL = "connector-binding-unconfigured"
# Revision ids with this prefix are written only by the deployment-default
# provisioner.  Administrators must not register revisions under it.
DEPLOYMENT_DEFAULT_REVISION_PREFIX = "deployment-default-"


_CONFIGURATION_FIELDS = {
    "endpoint",
    "connector_type",
    "service_api_version",
    "service_credential_ref",
    "capability_fingerprint",
    "allowed_families",
    "neutral_limits",
    "execution_profile_ref",
    "enabled",
}
_LIMIT_FIELDS = {
    "max_payload_bytes",
    "max_solve_time_ms",
    "max_workers",
}
_DIGEST_RE = re.compile(r"^sha256:[0-9a-f]{64}$")
_OPAQUE_REF_RE = re.compile(r"^[A-Za-z][A-Za-z0-9+.-]*://[^\s]+$")
_FAMILY_VERSION_SUFFIX_RE = re.compile(r"^(?P<family>.+)\.v(?P<major>[0-9]+)$")

# Consumer's first internal family names are intentionally accepted here as
# aliases. They all map to the one public problem type exposed by the
# ``ortools.solver.v1`` Solver Service API.
_FAMILY_ALIASES = {
    "candidate_selection": "binary_ordered_route",
    "candidate_selection.v1": "binary_ordered_route",
    "binary_ordered_route.v1": "binary_ordered_route",
}


class BindingContractError(ValueError):
    """Raised when a binding revision crosses the Solver Service boundary.

    ``code`` is the stable public outcome; the message is a fixed English
    text that never echoes configuration values.  Binding problems are local
    configuration an administrator must fix, so they are never retryable.
    """

    retryable = False

    def __init__(self, message: str, *, code: str = BINDING_INVALID) -> None:
        super().__init__(message)
        self.code = code


def _identity_value(identity: Mapping[str, Any], name: str) -> Any:
    """Read a resolver identity value from kwargs or a capability object."""

    if name in identity and identity[name] is not None:
        return identity[name]
    capability = identity.get("capability")
    if isinstance(capability, Mapping):
        return capability.get(name)
    if capability is not None:
        return getattr(capability, name, None)
    return None


def _family_and_version(value: Any, version: Any = None) -> tuple[str | None, str | None]:
    if not isinstance(value, str) or not value.strip():
        return None, None
    family = value.strip()
    inferred_version: str | None = None
    suffix = _FAMILY_VERSION_SUFFIX_RE.fullmatch(family)
    if suffix is not None:
        family = suffix.group("family")
        inferred_version = "{}.0".format(suffix.group("major"))
    family = _FAMILY_ALIASES.get(family, family)
    if version is None:
        version = inferred_version
    if version is not None:
        if not isinstance(version, str) or not version.strip():
            return family, None
        version = version.strip()
    return family, version


def _required_capabilities(identity: Mapping[str, Any]) -> tuple[str, ...]:
    raw = identity.get("required_capabilities")
    if raw is None:
        raw = identity.get("capabilities")
    if raw is None:
        raw = identity.get("engine_capabilities")
    if raw is None:
        capability = identity.get("capability")
        if isinstance(capability, Mapping):
            raw = capability.get("engine_capabilities") or capability.get("capabilities")
        elif capability is not None:
            raw = getattr(capability, "engine_capabilities", None)
    if raw is None:
        return ()
    if isinstance(raw, str):
        raw = (raw,)
    if not isinstance(raw, Sequence) or isinstance(raw, (bytes, bytearray)):
        raise BindingContractError("capability requirements are invalid", code=BINDING_INCOMPATIBLE)
    values = tuple(sorted({item.strip() for item in raw if isinstance(item, str) and item.strip()}))
    if len(values) != len(tuple(raw)):
        raise BindingContractError("capability requirements are invalid", code=BINDING_INCOMPATIBLE)
    return values


def _declared_supported_capabilities(identity: Mapping[str, Any]) -> tuple[str, ...] | None:
    raw = identity.get("supported_capabilities")
    if raw is None:
        descriptor = identity.get("connector_capabilities")
        if isinstance(descriptor, Mapping):
            raw = descriptor.get("features")
    if raw is None:
        return None
    if isinstance(raw, str):
        raw = (raw,)
    if not isinstance(raw, Sequence) or isinstance(raw, (bytes, bytearray)):
        raise BindingContractError("supported capabilities are invalid", code=BINDING_INCOMPATIBLE)
    values = tuple(sorted({item.strip() for item in raw if isinstance(item, str) and item.strip()}))
    if len(values) != len(tuple(raw)):
        raise BindingContractError("supported capabilities are invalid", code=BINDING_INCOMPATIBLE)
    return values


def _requested_limits(identity: Mapping[str, Any]) -> Mapping[str, Any] | None:
    raw = identity.get("limits")
    if raw is None:
        capability = identity.get("capability")
        if isinstance(capability, Mapping):
            raw = capability.get("limits") or capability.get("neutral_limits")
        elif capability is not None:
            raw = getattr(capability, "limits", None)
    return raw if isinstance(raw, Mapping) else None


def _binding_versions_for_family(
    binding: "SolverBindingRevision", requested_family: str
) -> tuple[str, ...] | None:
    """Return versions for a public family, accepting internal aliases.

    Persisted revisions created by the federated API use the public family
    name.  During migration a few pre-federation records may still contain
    ``candidate_selection.v1``/``binary_ordered_route.v1``; treating those as
    aliases is safe because they normalize to the same public family and do
    not introduce a second selection preference.
    """

    direct = binding.allowed_families.get(requested_family)
    if direct is not None:
        return direct
    matches: list[tuple[str, ...]] = []
    for key, versions in binding.allowed_families.items():
        normalized, inferred = _family_and_version(key)
        if normalized != requested_family:
            continue
        if inferred is not None:
            matches.append(tuple(item for item in versions if item == inferred))
        else:
            matches.append(tuple(versions))
    if not matches:
        return None
    return tuple(sorted({version for values in matches for version in values}))


def _text(value: Any, field_name: str) -> str:
    if not isinstance(value, str) or not value or value != value.strip():
        raise BindingContractError("{} is required".format(field_name))
    return value


def _positive_int(value: Any, field_name: str) -> int:
    if isinstance(value, bool) or not isinstance(value, int) or value < 1:
        raise BindingContractError("{} must be a positive integer".format(field_name))
    return value


@dataclass(frozen=True)
class SolverBindingRevision:
    revision_id: str
    workspace_id: str
    endpoint: str
    connector_type: str
    service_api_version: str
    service_credential_ref: str
    capability_fingerprint: str
    allowed_families: Mapping[str, tuple[str, ...]]
    neutral_limits: Mapping[str, int]
    execution_profile_ref: str | None
    enabled: bool

    @classmethod
    def from_configuration(
        cls,
        *,
        revision_id: str,
        workspace_id: str,
        configuration: Mapping[str, Any],
        endpoint_policy: EndpointPolicy | None = None,
    ) -> "SolverBindingRevision":
        if not isinstance(configuration, Mapping) or set(configuration) != _CONFIGURATION_FIELDS:
            raise BindingContractError("binding configuration fields are invalid")
        connector_type = _text(
            configuration.get("connector_type"), "connector type"
        )
        if connector_type != "ortools":
            raise BindingContractError("connector type is unsupported")
        service_api_version = _text(
            configuration.get("service_api_version"), "service API version"
        )
        if service_api_version != "ortools.solver.v1":
            raise BindingContractError("service API version is unsupported")
        credential_ref = _text(
            configuration.get("service_credential_ref"),
            "service credential reference",
        )
        if not _OPAQUE_REF_RE.fullmatch(credential_ref):
            raise BindingContractError("service credential reference is invalid")
        fingerprint = _text(
            configuration.get("capability_fingerprint"),
            "capability_fingerprint",
        )
        if not _DIGEST_RE.fullmatch(fingerprint):
            raise BindingContractError("capability_fingerprint is invalid")

        raw_families = configuration.get("allowed_families")
        if not isinstance(raw_families, Mapping) or not raw_families:
            raise BindingContractError("allowed_families must be a non-empty object")
        families: dict[str, tuple[str, ...]] = {}
        for family, raw_versions in raw_families.items():
            name = _text(family, "problem family")
            if (
                not isinstance(raw_versions, (list, tuple))
                or not raw_versions
                or any(not isinstance(item, str) or not item or item != item.strip() for item in raw_versions)
            ):
                raise BindingContractError("allowed family versions are invalid")
            versions = tuple(raw_versions)
            if len(set(versions)) != len(versions):
                raise BindingContractError("allowed family versions contain duplicates")
            families[name] = versions

        raw_limits = configuration.get("neutral_limits")
        if not isinstance(raw_limits, Mapping) or set(raw_limits) != _LIMIT_FIELDS:
            raise BindingContractError("neutral_limits fields are invalid")
        limits = {
            name: _positive_int(raw_limits.get(name), "neutral_limits.{}".format(name))
            for name in sorted(_LIMIT_FIELDS)
        }
        profile = configuration.get("execution_profile_ref")
        if profile is not None:
            profile = _text(profile, "execution_profile_ref")
        enabled = configuration.get("enabled")
        if not isinstance(enabled, bool):
            raise BindingContractError("enabled must be a boolean")
        try:
            validated_endpoint = (endpoint_policy or EndpointPolicy()).validate(
                configuration.get("endpoint")
            )
        except EndpointPolicyError as exc:
            raise BindingContractError(str(exc)) from exc
        return cls(
            revision_id=_text(revision_id, "revision_id"),
            workspace_id=_text(workspace_id, "workspace_id"),
            endpoint=validated_endpoint,
            connector_type=connector_type,
            service_api_version=service_api_version,
            service_credential_ref=credential_ref,
            capability_fingerprint=fingerprint,
            allowed_families=MappingProxyType(families),
            neutral_limits=MappingProxyType(limits),
            execution_profile_ref=profile,
            enabled=enabled,
        )

    def to_configuration(self) -> dict[str, Any]:
        return {
            "endpoint": self.endpoint,
            "connector_type": self.connector_type,
            "service_api_version": self.service_api_version,
            "service_credential_ref": self.service_credential_ref,
            "capability_fingerprint": self.capability_fingerprint,
            "allowed_families": {
                name: list(versions)
                for name, versions in self.allowed_families.items()
            },
            "neutral_limits": dict(self.neutral_limits),
            "execution_profile_ref": self.execution_profile_ref,
            "enabled": self.enabled,
        }

    def assert_capabilities(self, payload: Mapping[str, Any]) -> None:
        fingerprint = "sha256:" + hashlib.sha256(canonical_json_bytes(payload)).hexdigest()
        if fingerprint != self.capability_fingerprint:
            raise BindingContractError("solver capability drift detected", code="solver_capability_drift")


def _limit_items(limits: Mapping[str, Any] | None) -> tuple[tuple[str, int | None], ...] | None:
    """Freeze requested limits; a non-integer value can never be satisfied."""

    if limits is None:
        return None
    items = []
    for name, value in limits.items():
        usable = isinstance(value, int) and not isinstance(value, bool)
        items.append((str(name), value if usable else None))
    return tuple(sorted(items))


@dataclass(frozen=True)
class BindingRequirement:
    """What one operation asks of a binding; hashable so readiness can cache it."""

    problem_family: str | None = None
    family_version: str | None = None
    required_capabilities: tuple[str, ...] = ()
    supported_capabilities: tuple[str, ...] | None = None
    limits: tuple[tuple[str, int | None], ...] | None = None
    capability_fingerprint: str | None = None

    @classmethod
    def from_identity(cls, identity: Mapping[str, Any]) -> "BindingRequirement":
        family, version = _family_and_version(
            _identity_value(identity, "problem_family"),
            _identity_value(identity, "family_version"),
        )
        fingerprint = _identity_value(identity, "capability_fingerprint")
        if fingerprint is not None and (
            not isinstance(fingerprint, str) or _DIGEST_RE.fullmatch(fingerprint) is None
        ):
            raise BindingContractError(
                "capability fingerprint requirement is invalid", code=BINDING_INCOMPATIBLE
            )
        return cls(
            problem_family=family,
            family_version=version,
            required_capabilities=_required_capabilities(identity),
            supported_capabilities=_declared_supported_capabilities(identity),
            limits=_limit_items(_requested_limits(identity)),
            capability_fingerprint=fingerprint,
        )


@dataclass(frozen=True)
class BindingSelection:
    """Outcome of selecting one binding for one requirement.

    Exactly one of ``binding`` and ``code`` is set.  ``message`` is a fixed
    English text for logs and errors.
    """

    binding: SolverBindingRevision | None = None
    code: str = ""
    message: str = ""


@dataclass(frozen=True)
class WorkspaceBindings:
    """Enabled, policy-valid revisions of one workspace and their health code."""

    bindings: tuple[SolverBindingRevision, ...] = ()
    code: str = ""
    message: str = ""


def binding_matches(binding: SolverBindingRevision, requirement: BindingRequirement) -> bool:
    """Return whether an enabled binding can serve ``requirement``.

    Binding revisions deliberately store no engine capability list; required
    capabilities are checked against the live Solver Service descriptor and
    fingerprint handshake, not guessed from an opaque execution profile.
    """

    if requirement.problem_family is not None:
        versions = _binding_versions_for_family(binding, requirement.problem_family)
        if versions is None:
            return False
        if requirement.family_version is not None and requirement.family_version not in versions:
            return False
    fingerprint = requirement.capability_fingerprint
    if fingerprint is not None and binding.capability_fingerprint != fingerprint:
        return False
    supported = requirement.supported_capabilities
    if supported is not None and not set(requirement.required_capabilities).issubset(supported):
        return False
    for name, value in requirement.limits or ():
        ceiling = binding.neutral_limits.get(name)
        if value is None or not isinstance(ceiling, int) or value > ceiling:
            return False
    return True


def _record_revision(record: Any) -> str | None:
    if not isinstance(record, Mapping):
        return None
    revision = record.get("binding_revision_id")
    if not isinstance(revision, str) or not revision.strip():
        return None
    return revision


def _record_binding(
    record: Mapping[str, Any],
    *,
    revision: str,
    workspace_id: str,
    endpoint_policy: EndpointPolicy | None,
) -> SolverBindingRevision:
    """Parse one persisted revision under the current administrator policy.

    A row the current policy rejects (for example after the host allowlist
    changed) is reported as incompatible, never as "not configured".
    """

    try:
        return SolverBindingRevision.from_configuration(
            revision_id=revision,
            workspace_id=workspace_id,
            configuration=record.get("configuration"),
            endpoint_policy=endpoint_policy,
        )
    except BindingContractError as exc:
        raise BindingContractError(str(exc), code=BINDING_INCOMPATIBLE) from exc


def select_binding(
    records: Sequence[Any],
    *,
    workspace_id: str,
    requirement: BindingRequirement,
    endpoint_policy: EndpointPolicy | None = None,
    pinned: bool = False,
) -> BindingSelection:
    """Select exactly one enabled, compatible revision without any I/O.

    Runtime selection and the readiness dry run both call this function, so
    their classification cannot diverge.  Disabled rows (store lifecycle or a
    configuration with ``enabled: false``) are skipped; there is no ranking.
    """

    candidates: list[SolverBindingRevision] = []
    saw_disabled = False
    saw_rejected = False
    for record in records:
        revision = _record_revision(record)
        if revision is None:
            continue
        if record.get("disabled_at") is not None:
            saw_disabled = True
            continue
        try:
            binding = _record_binding(
                record,
                revision=revision,
                workspace_id=workspace_id,
                endpoint_policy=endpoint_policy,
            )
        except BindingContractError as exc:
            if pinned:
                return BindingSelection(code=exc.code, message=str(exc))
            saw_rejected = True
            continue
        if not binding.enabled:
            saw_disabled = True
            continue
        if not binding_matches(binding, requirement):
            saw_rejected = True
            continue
        candidates.append(binding)
    if len(candidates) == 1:
        return BindingSelection(binding=candidates[0])
    if candidates:
        return BindingSelection(code=BINDING_AMBIGUOUS, message="solver binding selection is ambiguous")
    if saw_rejected:
        message = "solver binding revision is incompatible" if pinned else "no compatible solver binding is configured"
        return BindingSelection(code=BINDING_INCOMPATIBLE, message=message)
    message = "solver binding revision is not configured"
    if pinned and saw_disabled:
        message = "solver binding revision is disabled"
    return BindingSelection(code=BINDING_NOT_CONFIGURED, message=message)


def _family_versions(binding: SolverBindingRevision) -> set[tuple[str, str]]:
    pairs: set[tuple[str, str]] = set()
    for key, versions in binding.allowed_families.items():
        family, inferred = _family_and_version(key)
        if family is None:
            continue
        for version in versions:
            if inferred is None or version == inferred:
                pairs.add((family, version))
    return pairs


def _served_families(binding: SolverBindingRevision) -> set[str]:
    families: set[str] = set()
    for family, _version in _family_versions(binding):
        families.add(family)
    return families


def select_workspace_bindings(
    records: Sequence[Any],
    *,
    workspace_id: str,
    endpoint_policy: EndpointPolicy | None = None,
    pinned: bool = False,
) -> WorkspaceBindings:
    """Classify a workspace without a concrete operation (no family filter).

    Two enabled revisions that both serve the same problem family make
    selection ambiguous for every operation that declares the family without
    a version (the usual form), so the workspace reports it even when their
    versions differ.  Rotating to a new service version therefore means
    registering the new revision and disabling the old one.
    """

    bindings: list[SolverBindingRevision] = []
    saw_rejected = False
    for record in records:
        revision = _record_revision(record)
        if revision is None or record.get("disabled_at") is not None:
            continue
        try:
            binding = _record_binding(
                record,
                revision=revision,
                workspace_id=workspace_id,
                endpoint_policy=endpoint_policy,
            )
        except BindingContractError:
            saw_rejected = True
            continue
        if binding.enabled:
            bindings.append(binding)
    if not bindings:
        if saw_rejected:
            return WorkspaceBindings(code=BINDING_INCOMPATIBLE, message="no compatible solver binding is configured")
        return WorkspaceBindings(code=BINDING_NOT_CONFIGURED, message="solver binding is not configured")
    if not pinned:
        seen: set[str] = set()
        for binding in bindings:
            families = _served_families(binding)
            if families & seen:
                return WorkspaceBindings(
                    bindings=tuple(bindings),
                    code=BINDING_AMBIGUOUS,
                    message="solver binding selection is ambiguous",
                )
            seen |= families
    return WorkspaceBindings(bindings=tuple(bindings))


def _workspace_scope(workspace_id: Any) -> str:
    if not isinstance(workspace_id, str) or not workspace_id.strip():
        raise BindingContractError("workspace scope is invalid", code=BINDING_NOT_CONFIGURED)
    return workspace_id.strip()


def is_deployment_default_revision(record: Any) -> bool:
    revision = record.get("binding_revision_id") if isinstance(record, Mapping) else None
    return isinstance(revision, str) and revision.startswith(DEPLOYMENT_DEFAULT_REVISION_PREFIX)


class DurableSolverBindingResolver:
    """Resolve one enabled Solver Service binding without exposing it to packages.

    Bindings are workspace-scoped: every member of a workspace selects from
    the revisions its administrators registered.  An administrator may pin
    ``revision_id`` (``SOLVER_BINDING_REVISION_ID``); the pin is process-wide
    and is looked up inside each workspace.  Without a pin, all enabled
    revisions of the workspace are evaluated against the requested
    family/version and capability requirements.  The resolver never ranks or
    silently prefers a service: exactly one compatible enabled revision is
    required.

    ``default_provisioner`` applies only to dynamic selection.  Revisions it
    wrote (``DEPLOYMENT_DEFAULT_REVISION_PREFIX``) are never candidates on
    their own: while the workspace holds no administrator revision, the
    provisioner supplies the one revision that matches the live deployment
    service; any administrator revision, enabled or disabled, takes over the
    workspace.  Without a provisioner, its revisions are ignored.
    """

    def __init__(
        self,
        *,
        store: Any,
        revision_id: str | None = None,
        endpoint_policy: EndpointPolicy | None = None,
        default_provisioner: Any | None = None,
    ) -> None:
        self.store = store
        self.revision_id = (
            _text(revision_id, "revision_id") if revision_id is not None else None
        )
        self.endpoint_policy = endpoint_policy or EndpointPolicy()
        if default_provisioner is not None and not self.dynamic_selection:
            raise BindingContractError("deployment default binding requires dynamic selection")
        self.default_provisioner = default_provisioner

    @property
    def dynamic_selection(self) -> bool:
        """True unless an administrator pinned one revision id.

        Runtime assembly historically used the unconfigured sentinel before
        dynamic selection existed; it is treated exactly like no pin.
        """

        return self.revision_id is None or self.revision_id == UNCONFIGURED_BINDING_SENTINEL

    def binding_records(self, *, workspace_id: str) -> tuple[Mapping[str, Any], ...]:
        """Read the candidate rows of one workspace (lifecycle included)."""

        workspace = _workspace_scope(workspace_id)
        if not self.dynamic_selection:
            record = self.store.get_binding_revision(self.revision_id, workspace_id=workspace)
            return (record,) if isinstance(record, Mapping) else ()
        list_revisions = getattr(self.store, "list_binding_revisions", None)
        if not callable(list_revisions):
            raise BindingContractError(
                "solver binding revisions cannot be listed", code=BINDING_UNAVAILABLE
            )
        administrator_records = []
        for record in list_revisions(workspace_id=workspace):
            if not is_deployment_default_revision(record):
                administrator_records.append(record)
        return tuple(administrator_records)

    def provisions_default(self, records: Sequence[Any]) -> bool:
        """Whether the deployment default stands in for ``records`` (from :meth:`binding_records`)."""

        return self.default_provisioner is not None and not records

    def select(
        self,
        records: Sequence[Any],
        *,
        workspace_id: str,
        requirement: BindingRequirement,
    ) -> BindingSelection:
        return select_binding(
            records,
            workspace_id=_workspace_scope(workspace_id),
            requirement=requirement,
            endpoint_policy=self.endpoint_policy,
            pinned=not self.dynamic_selection,
        )

    def select_workspace(self, records: Sequence[Any], *, workspace_id: str) -> WorkspaceBindings:
        return select_workspace_bindings(
            records,
            workspace_id=_workspace_scope(workspace_id),
            endpoint_policy=self.endpoint_policy,
            pinned=not self.dynamic_selection,
        )

    def resolve(self, *, workspace_id: str, **identity: Any) -> dict[str, Any]:
        # ``owner_id`` is accepted and ignored for one release: callers from
        # the owner-scoped era may still pass it.
        identity.pop("owner_id", None)
        workspace = _workspace_scope(workspace_id)
        records = self.binding_records(workspace_id=workspace)
        if self.provisions_default(records):
            records = (self.default_provisioner.provision(workspace_id=workspace),)
        selection = self.select(
            records,
            workspace_id=workspace,
            requirement=BindingRequirement.from_identity(identity),
        )
        if selection.binding is None:
            raise BindingContractError(selection.message, code=selection.code)
        return {
            "binding_revision_id": selection.binding.revision_id,
            "configuration": selection.binding.to_configuration(),
        }


__all__ = [
    "BINDING_AMBIGUOUS",
    "BINDING_INCOMPATIBLE",
    "BINDING_INVALID",
    "BINDING_NOT_CONFIGURED",
    "BINDING_UNAVAILABLE",
    "DEPLOYMENT_DEFAULT_REVISION_PREFIX",
    "UNCONFIGURED_BINDING_SENTINEL",
    "BindingContractError",
    "BindingRequirement",
    "BindingSelection",
    "DurableSolverBindingResolver",
    "SolverBindingRevision",
    "WorkspaceBindings",
    "binding_matches",
    "is_deployment_default_revision",
    "select_binding",
    "select_workspace_bindings",
]
