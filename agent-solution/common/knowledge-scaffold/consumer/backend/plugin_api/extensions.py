# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Plugin protocols and the three registries the Consumer core consults.

The core knows plugins only by a string table of entry points.  A plugin is
loaded when its module is importable and it is enabled by
``CONSUMER_PLUGINS`` (unset: every importable plugin; empty or ``none``: no
plugin).  The decision is taken once per process because plugin routers are
attached when the FastAPI application is created.
"""

from __future__ import annotations

import importlib
import importlib.util
import logging
import os
import threading
from collections.abc import Mapping, Sequence
from pathlib import Path
from types import MappingProxyType
from typing import Any, Optional, Protocol, runtime_checkable

from plugin_api.contracts import (
    PROMPT_SLOTS,
    AdmissionResult,
    EventTypeSpec,
    PromptContext,
    PromptFragment,
    validate_event_type_spec,
)

logger = logging.getLogger(__name__)

PLUGIN_ENABLE_ENV = "CONSUMER_PLUGINS"

# Plugin id -> "module:attribute" of its RuntimePlugin factory.
KNOWN_PLUGINS: Mapping[str, str] = {
    "solver": "solver_coordination.plugin:SolverRuntimePlugin",
}


@runtime_checkable
class ToolProvider(Protocol):
    """Supplies request-scoped tool cards for operations it owns."""

    provider_id: str
    execution_modes: frozenset[str]

    def specs_for_context(
        self,
        *,
        workspace_id: Optional[str],
        package_id: Optional[str],
        package_revision: Optional[str],
    ) -> Sequence[Any]:
        ...


@runtime_checkable
class PackageExtension(Protocol):
    """Adds plugin-owned sections to package admission and root projections.

    ``admit`` runs only at admission points (import, online edit, version
    switch or enable, and preflight when the stored record is stale).  It
    raises :class:`PackageSecurityError` for unsafe content and reports
    contract problems per operation in the returned :class:`AdmissionResult`.
    ``validator_version`` changes whenever an admission rule changes, which
    makes stored admission records stale.

    Optional: ``operation_readiness(*, workspace_id, package_id,
    package_revision, admission)`` returns ``{operation_key:
    OperationReadiness}`` from local state only.
    """

    extension_id: str
    execution_modes: frozenset[str]
    summary_key: str
    catalog_key: str
    validator_version: str

    def admit(self, root: Path, manifest: Mapping[str, Any]) -> Optional[AdmissionResult]:
        ...

    def projections(
        self,
        root: Path,
        manifest: Mapping[str, Any],
        *,
        package_revision: str,
        include_summary: bool,
        include_catalog: bool,
    ) -> dict[str, list[Any]]:
        ...

    def catalog(self, root: Path, manifest: Mapping[str, Any], *, package_revision: str) -> list[Any]:
        ...

    def format_summary(self, entries: Any) -> list[str]:
        ...

    def format_catalog(self, entries: Any) -> list[str]:
        ...


@runtime_checkable
class RuntimePlugin(Protocol):
    """One loadable plugin: its providers, extensions, routers and services.

    Optional members, read with ``getattr``:

    - ``plugin_version``: diagnostic version string;
    - ``event_types()``: the :class:`EventTypeSpec` values it publishes;
    - ``prompt_fragments(context)``: :class:`PromptFragment` values for the
      slots in :data:`PROMPT_SLOTS`, given a :class:`PromptContext`.
    """

    plugin_id: str
    service_key: str

    def tool_providers(self) -> Sequence[ToolProvider]:
        ...

    def package_extensions(self) -> Sequence[PackageExtension]:
        ...

    def routers(self) -> Sequence[Any]:
        ...

    def build_services(self, *, runtime_root: Path) -> Any:
        ...

    def bind_services(self, services: Any) -> None:
        ...

    def create_worker(self, services: Any) -> Any:
        ...


class PluginRegistry:
    def __init__(self, plugins: Sequence[RuntimePlugin] = ()) -> None:
        self.plugins: tuple[RuntimePlugin, ...] = tuple(plugins)
        providers: list[ToolProvider] = []
        extensions: list[PackageExtension] = []
        event_types: dict[str, EventTypeSpec] = {}
        for plugin in self.plugins:
            providers.extend(plugin.tool_providers())
            extensions.extend(plugin.package_extensions())
            for spec in _declared_event_types(plugin):
                if spec.name in event_types:
                    raise ValueError("event type {} is declared twice".format(spec.name))
                event_types[spec.name] = spec
        self.tool_providers: tuple[ToolProvider, ...] = tuple(providers)
        self.package_extensions: tuple[PackageExtension, ...] = tuple(extensions)
        # Misdeclared event types fail here, when the application is created.
        self.event_types: Mapping[str, EventTypeSpec] = MappingProxyType(event_types)

    def prompt_sections(self, context: PromptContext) -> dict[str, str]:
        """Join every plugin's prompt fragments per slot.

        A plugin that fails or returns something malformed contributes
        nothing; its cards still carry their own rules.
        """

        sections: dict[str, list[str]] = {}
        for plugin in self.plugins:
            for fragment in _plugin_prompt_fragments(plugin, context):
                sections.setdefault(fragment.slot, []).append(fragment.text)
        joined: dict[str, str] = {}
        for slot, texts in sections.items():
            joined[slot] = "".join(texts)
        return joined

    def provider_for_mode(self, execution_mode: str) -> Optional[ToolProvider]:
        for provider in self.tool_providers:
            if execution_mode in provider.execution_modes:
                return provider
        return None

    def extension_for_mode(self, execution_mode: str) -> Optional[PackageExtension]:
        for extension in self.package_extensions:
            if execution_mode in extension.execution_modes:
                return extension
        return None


def _declared_event_types(plugin: Any) -> tuple[EventTypeSpec, ...]:
    declare = getattr(plugin, "event_types", None)
    if not callable(declare):
        return ()
    plugin_id = str(getattr(plugin, "plugin_id", "") or "")
    validated: list[EventTypeSpec] = []
    for spec in declare():
        validated.append(validate_event_type_spec(plugin_id, spec))
    return tuple(validated)


def _plugin_prompt_fragments(plugin: Any, context: PromptContext) -> tuple[PromptFragment, ...]:
    contribute = getattr(plugin, "prompt_fragments", None)
    if not callable(contribute):
        return ()
    try:
        fragments = tuple(contribute(context) or ())
    except Exception:
        logger.exception("Plugin %s prompt fragments failed; omitted", getattr(plugin, "plugin_id", "?"))
        return ()
    accepted: list[PromptFragment] = []
    for fragment in fragments:
        valid = isinstance(fragment, PromptFragment) and fragment.slot in PROMPT_SLOTS
        if valid and isinstance(fragment.text, str) and fragment.text:
            accepted.append(fragment)
        else:
            logger.warning("Plugin %s returned an invalid prompt fragment", getattr(plugin, "plugin_id", "?"))
    return tuple(accepted)


_REGISTRY_LOCK = threading.Lock()
_REGISTRY: Optional[PluginRegistry] = None


def get_plugin_registry() -> PluginRegistry:
    global _REGISTRY
    with _REGISTRY_LOCK:
        if _REGISTRY is None:
            _REGISTRY = PluginRegistry(load_enabled_plugins())
        return _REGISTRY


def install_plugin_registry(registry: Optional[PluginRegistry]) -> Optional[PluginRegistry]:
    """Replace the process registry (tests); ``None`` reloads lazily."""

    global _REGISTRY
    with _REGISTRY_LOCK:
        previous = _REGISTRY
        _REGISTRY = registry
        return previous


def enabled_plugin_ids() -> tuple[str, ...]:
    raw = os.environ.get(PLUGIN_ENABLE_ENV)
    if raw is None:
        return tuple(KNOWN_PLUGINS)
    requested: list[str] = []
    for item in raw.replace(";", ",").split(","):
        name = item.strip().lower()
        if name and name != "none" and name not in requested:
            requested.append(name)
    unknown = [name for name in requested if name not in KNOWN_PLUGINS]
    if unknown:
        raise ValueError("{} names unknown plugins: {}".format(PLUGIN_ENABLE_ENV, ", ".join(unknown)))
    return tuple(requested)


def load_enabled_plugins() -> tuple[RuntimePlugin, ...]:
    plugins: list[RuntimePlugin] = []
    for plugin_id in enabled_plugin_ids():
        plugin = _load_plugin(plugin_id, KNOWN_PLUGINS[plugin_id])
        if plugin is not None:
            plugins.append(plugin)
    return tuple(plugins)


def _load_plugin(plugin_id: str, entry_point: str) -> Optional[RuntimePlugin]:
    module_name, _, attribute = entry_point.partition(":")
    if not _module_is_installed(module_name):
        logger.info("Plugin %s is not installed; its capabilities are unregistered", plugin_id)
        return None
    # Import errors inside an installed plugin are real failures, not absence.
    module = importlib.import_module(module_name)
    factory = getattr(module, attribute)
    plugin = factory()
    logger.info("Plugin %s loaded", plugin_id)
    return plugin


def _module_is_installed(module_name: str) -> bool:
    parts = module_name.split(".")
    for index in range(1, len(parts) + 1):
        prefix = ".".join(parts[:index])
        try:
            spec = importlib.util.find_spec(prefix)
        except ModuleNotFoundError as exc:
            if exc.name and module_name.startswith(exc.name):
                return False
            raise
        if spec is None:
            return False
        # A directory left with only __pycache__ is a namespace package, not a plugin.
        if spec.origin is None and index == 1:
            return False
    return True
