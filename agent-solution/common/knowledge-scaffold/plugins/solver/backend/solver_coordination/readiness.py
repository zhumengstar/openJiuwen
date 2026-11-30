# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Local-only readiness of a workspace for solver operations.

Readiness answers "would a solver card call get past binding selection right
now?" from local state only: the bound coordination service, a dry run of the
shared binding selector over the workspace's revisions, and whether the
selected revision's credential reference resolves in this process.  It never
contacts the Solver Service, never writes a binding back and never sees a
credential value (the credential probe returns booleans only).

While a deployment-default provisioner stands in for a workspace without
administrator revisions, readiness checks the family, version and declared
capabilities the default revision would carry plus its credential reference;
the limits and fingerprint of the live service are only checked at run time.
"""

from __future__ import annotations

from collections import OrderedDict
from collections.abc import Callable, Mapping, Sequence
from dataclasses import dataclass
import logging
import threading
import time
from types import MappingProxyType
from typing import Any

from plugin_api.contracts import OperationReadiness

from .bindings import (
    BINDING_AMBIGUOUS,
    BINDING_INCOMPATIBLE,
    BINDING_NOT_CONFIGURED,
    BindingContractError,
    BindingRequirement,
)

logger = logging.getLogger(__name__)

SOLVER_UNAVAILABLE = "solver_unavailable"
CREDENTIAL_UNAVAILABLE = "solver_credential_unavailable"
# Workspace-level precedence: the first code present wins.
READINESS_CODES = (
    SOLVER_UNAVAILABLE,
    BINDING_NOT_CONFIGURED,
    BINDING_AMBIGUOUS,
    BINDING_INCOMPATIBLE,
    CREDENTIAL_UNAVAILABLE,
)
_REASONS = {
    SOLVER_UNAVAILABLE: "求解协调服务未启用或暂不可用。",
    BINDING_NOT_CONFIGURED: "当前工作区尚未登记可用的求解服务。",
    BINDING_AMBIGUOUS: "当前工作区登记了多个可服务同一问题族的求解服务。",
    BINDING_INCOMPATIBLE: "当前工作区登记的求解服务与所需问题族或当前接入策略不兼容。",
    CREDENTIAL_UNAVAILABLE: "求解服务凭据引用在当前环境中无法解析。",
}
READY = OperationReadiness(ready=True)
_WORKSPACE_KEY = "workspace"


def readiness_failure(code: str) -> OperationReadiness:
    """Not-ready value with the stable code and its Chinese reason."""

    return OperationReadiness(ready=False, code=code, reason=_REASONS.get(code, "求解服务暂不可用。"))


def workspace_level(values: Sequence[OperationReadiness]) -> OperationReadiness:
    """Collapse per-operation values with the workspace precedence."""

    codes = {value.code for value in values if not value.ready}
    for code in READINESS_CODES:
        if code in codes:
            return readiness_failure(code)
    if codes:
        return readiness_failure(sorted(codes)[0])
    return READY


@dataclass(frozen=True)
class SolverReadinessReport:
    workspace_id: str
    generation: int | None
    operations: Mapping[str, OperationReadiness]

    @property
    def workspace(self) -> OperationReadiness:
        return workspace_level(tuple(self.operations.values()))

    @property
    def ready(self) -> bool:
        return self.workspace.ready

    @property
    def code(self) -> str:
        return self.workspace.code


def credential_presence(resolver: Callable[[str], Any]) -> Callable[[str], bool]:
    """Wrap a credential resolver so that only a boolean ever leaves it."""

    def available(reference: str) -> bool:
        try:
            return bool(resolver(reference))
        except Exception:
            return False

    return available


@dataclass
class _CacheEntry:
    value: Any
    generation: int
    expires_at: float


def _capability_value(capability: Any, name: str) -> Any:
    if isinstance(capability, Mapping):
        return capability.get(name)
    return getattr(capability, name, None)


class _BindingStoreUnreadable(Exception):
    """Carries the fallback value of an evaluation whose binding read failed."""

    def __init__(self, value: Any) -> None:
        super().__init__("solver binding store unreadable")
        self.value = value


# Sentinel failure for a read error; never cached (see ``_cached``).
_UNREADABLE = OperationReadiness(False, "solver_unavailable", "")


class SolverReadinessProbe:
    """Classify a workspace's binding readiness with a small bounded cache.

    One turn builds the scoped tool list several times, so results are cached
    per (workspace, requirement set) for ``ttl_seconds``.  After the TTL an
    entry is revalidated against the store's workspace binding generation (one
    primary-key read) and recomputed only when it changed.  Register and
    disable bump that generation in their own transaction, which covers other
    processes; the binding routes also call :meth:`invalidate` directly.  A
    service refresh builds a new probe, which drops the cache together with
    any credential or endpoint-policy change.
    """

    def __init__(
        self,
        *,
        store: Any,
        binding_resolver: Any,
        credential_available: Callable[[str], bool],
        ttl_seconds: float = 5.0,
        max_entries: int = 256,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        if not callable(getattr(binding_resolver, "binding_records", None)):
            raise TypeError("binding_resolver must provide binding_records")
        if not callable(credential_available):
            raise TypeError("credential_available must be callable")
        if isinstance(max_entries, bool) or not isinstance(max_entries, int) or max_entries < 1:
            raise ValueError("max_entries must be a positive integer")
        self.store = store
        self.binding_resolver = binding_resolver
        self._credential_available = credential_available
        self.ttl_seconds = float(ttl_seconds)
        self.max_entries = max_entries
        self._clock = clock
        self._lock = threading.Lock()
        self._entries: OrderedDict[tuple[str, Any], _CacheEntry] = OrderedDict()

    def check(self, *, workspace_id: str, capabilities: Sequence[Any]) -> SolverReadinessReport:
        """Return per-operation readiness for the given public capabilities."""

        workspace = str(workspace_id or "").strip()
        requirements: dict[str, BindingRequirement] = {}
        operations: dict[str, OperationReadiness] = {}
        for capability in capabilities:
            operation_key = str(_capability_value(capability, "operation_key") or "").strip()
            if not operation_key:
                continue
            try:
                requirements[operation_key] = BindingRequirement.from_identity({"capability": capability})
            except BindingContractError as exc:
                operations[operation_key] = readiness_failure(exc.code)
        if not workspace:
            for operation_key in requirements:
                operations[operation_key] = readiness_failure(BINDING_NOT_CONFIGURED)
            return SolverReadinessReport(workspace, None, MappingProxyType(operations))
        if not requirements:
            return SolverReadinessReport(workspace, None, MappingProxyType(operations))
        wanted = frozenset(requirements.values())
        results, generation = self._cached(
            (workspace, wanted),
            workspace,
            lambda: self._evaluate(workspace, wanted),
        )
        for operation_key, requirement in requirements.items():
            operations[operation_key] = results.get(requirement, readiness_failure(SOLVER_UNAVAILABLE))
        return SolverReadinessReport(workspace, generation, MappingProxyType(operations))

    def workspace_readiness(self, workspace_id: str) -> OperationReadiness:
        """Workspace-level readiness: configured, unique, credential resolvable.

        No family check: it answers whether the workspace as a whole has a
        usable binding, for the readiness endpoint and the package list.
        """

        workspace = str(workspace_id or "").strip()
        if not workspace:
            return readiness_failure(BINDING_NOT_CONFIGURED)
        value, _generation = self._cached(
            (workspace, _WORKSPACE_KEY),
            workspace,
            lambda: self._evaluate_workspace(workspace),
        )
        return value

    def invalidate(self, workspace_id: str | None = None) -> None:
        """Drop cached results for one workspace, or for all of them."""

        with self._lock:
            if workspace_id is None:
                self._entries.clear()
                return
            workspace = str(workspace_id).strip()
            stale = [key for key in self._entries if key[0] == workspace]
            for key in stale:
                del self._entries[key]

    def _generation(self, workspace_id: str) -> int | None:
        reader = getattr(self.store, "binding_generation", None)
        if not callable(reader):
            return None
        try:
            return int(reader(workspace_id))
        except Exception:
            logger.warning("Solver binding generation could not be read", exc_info=True)
            return None

    def _cached(
        self,
        key: tuple[str, Any],
        workspace_id: str,
        compute: Callable[[], Any],
    ) -> tuple[Any, int | None]:
        now = self._clock()
        with self._lock:
            entry = self._entries.get(key)
            if entry is not None and now < entry.expires_at:
                self._entries.move_to_end(key)
                return entry.value, entry.generation
        generation = self._generation(workspace_id)
        if generation is None:
            # Without a generation the result cannot be revalidated later.
            try:
                return compute(), None
            except _BindingStoreUnreadable as exc:
                return exc.value, None
        with self._lock:
            entry = self._entries.get(key)
            if entry is not None and entry.generation == generation:
                entry.expires_at = now + self.ttl_seconds
                self._entries.move_to_end(key)
                return entry.value, generation
        try:
            value = compute()
        except _BindingStoreUnreadable as exc:
            # A failed read says nothing about the bindings; caching it would
            # pin the failure until the generation changes.
            return exc.value, generation
        with self._lock:
            self._entries[key] = _CacheEntry(value=value, generation=generation, expires_at=now + self.ttl_seconds)
            self._entries.move_to_end(key)
            while len(self._entries) > self.max_entries:
                self._entries.popitem(last=False)
        return value, generation

    def _records(self, workspace_id: str) -> tuple[Any, OperationReadiness | None]:
        try:
            return self.binding_resolver.binding_records(workspace_id=workspace_id), None
        except BindingContractError as exc:
            return (), readiness_failure(exc.code)
        except Exception:
            logger.warning("Solver binding revisions could not be read for readiness", exc_info=True)
            return (), _UNREADABLE

    @staticmethod
    def _raise_if_unreadable(failure: OperationReadiness | None, value: Any) -> None:
        if failure is _UNREADABLE:
            raise _BindingStoreUnreadable(value)

    def _credential_ready(self, reference: str) -> bool:
        try:
            return bool(self._credential_available(reference))
        except Exception:
            return False

    def _default_provisioner(self, records: Sequence[Any]) -> Any | None:
        provisions_default = getattr(self.binding_resolver, "provisions_default", None)
        if callable(provisions_default) and provisions_default(records):
            return self.binding_resolver.default_provisioner
        return None

    def _default_readiness(self, provisioner: Any, requirement: BindingRequirement) -> OperationReadiness:
        if not provisioner.serves(requirement):
            return readiness_failure(BINDING_INCOMPATIBLE)
        if not self._credential_ready(provisioner.credential_ref):
            return readiness_failure(CREDENTIAL_UNAVAILABLE)
        return READY

    def _evaluate(
        self,
        workspace_id: str,
        requirements: frozenset[BindingRequirement],
    ) -> Mapping[BindingRequirement, OperationReadiness]:
        records, failure = self._records(workspace_id)
        results: dict[BindingRequirement, OperationReadiness] = {}
        if failure is _UNREADABLE:
            for requirement in requirements:
                results[requirement] = readiness_failure(SOLVER_UNAVAILABLE)
            self._raise_if_unreadable(failure, MappingProxyType(results))
        provisioner = self._default_provisioner(records) if failure is None else None
        for requirement in requirements:
            if failure is not None:
                results[requirement] = failure
                continue
            if provisioner is not None:
                results[requirement] = self._default_readiness(provisioner, requirement)
                continue
            selection = self.binding_resolver.select(records, workspace_id=workspace_id, requirement=requirement)
            if selection.binding is None:
                results[requirement] = readiness_failure(selection.code)
            elif not self._credential_ready(selection.binding.service_credential_ref):
                results[requirement] = readiness_failure(CREDENTIAL_UNAVAILABLE)
            else:
                results[requirement] = READY
        return MappingProxyType(results)

    def _evaluate_workspace(self, workspace_id: str) -> OperationReadiness:
        records, failure = self._records(workspace_id)
        self._raise_if_unreadable(failure, readiness_failure(SOLVER_UNAVAILABLE))
        if failure is not None:
            return failure
        provisioner = self._default_provisioner(records)
        if provisioner is not None:
            if not self._credential_ready(provisioner.credential_ref):
                return readiness_failure(CREDENTIAL_UNAVAILABLE)
            return READY
        summary = self.binding_resolver.select_workspace(records, workspace_id=workspace_id)
        if summary.code:
            return readiness_failure(summary.code)
        for binding in summary.bindings:
            if not self._credential_ready(binding.service_credential_ref):
                return readiness_failure(CREDENTIAL_UNAVAILABLE)
        return READY


def service_operation_readiness(
    service: Any,
    *,
    workspace_id: str,
    capabilities: Sequence[Any],
) -> Mapping[str, OperationReadiness]:
    """Per-operation readiness for cards; empty (all ready) without a probe."""

    probe = getattr(service, "readiness", None)
    if probe is None:
        return {}
    try:
        return probe.check(workspace_id=workspace_id, capabilities=capabilities).operations
    except Exception:
        logger.warning("Solver readiness check failed", exc_info=True)
        unavailable = readiness_failure(SOLVER_UNAVAILABLE)
        operations = {}
        for capability in capabilities:
            operation_key = str(_capability_value(capability, "operation_key") or "").strip()
            if operation_key:
                operations[operation_key] = unavailable
        return operations


def service_workspace_readiness(service: Any, workspace_id: str) -> OperationReadiness:
    """Workspace-level readiness of one service; a service without a probe is ready."""

    if service is None:
        return readiness_failure(SOLVER_UNAVAILABLE)
    probe = getattr(service, "readiness", None)
    if probe is None:
        return READY
    try:
        return probe.workspace_readiness(workspace_id)
    except Exception:
        logger.warning("Solver workspace readiness check failed", exc_info=True)
        return readiness_failure(SOLVER_UNAVAILABLE)


def invalidate_service_readiness(service: Any, workspace_id: str | None = None) -> None:
    probe = getattr(service, "readiness", None)
    invalidate = getattr(probe, "invalidate", None)
    if callable(invalidate):
        invalidate(workspace_id)


_BOUND_SERVICE: Any = None


def bind_readiness_service(service: Any) -> None:
    """Remember the app-scoped service (called by ``configure_solver_tool_service``)."""

    global _BOUND_SERVICE
    _BOUND_SERVICE = service
    invalidate_service_readiness(service)


def current_workspace_readiness(workspace_id: str) -> OperationReadiness:
    """Workspace-level readiness through the currently bound service."""

    return service_workspace_readiness(_BOUND_SERVICE, workspace_id)


__all__ = [
    "CREDENTIAL_UNAVAILABLE",
    "READINESS_CODES",
    "READY",
    "SOLVER_UNAVAILABLE",
    "SolverReadinessProbe",
    "SolverReadinessReport",
    "bind_readiness_service",
    "credential_presence",
    "current_workspace_readiness",
    "invalidate_service_readiness",
    "readiness_failure",
    "service_operation_readiness",
    "service_workspace_readiness",
    "workspace_level",
]
