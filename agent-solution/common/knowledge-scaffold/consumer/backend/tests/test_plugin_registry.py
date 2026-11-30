# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Plugin registry loading, enable switch and the no-plugin package path."""

from __future__ import annotations

import json
from types import SimpleNamespace

import agent.tools.registry as tool_registry
import pytest
import yaml
from agent.tools.base import ToolContext
from agent.tools.unavailable_capability import (
    CAPABILITY_NOT_REGISTERED,
    build_unavailable_capability_tool,
    placeholder_specs_for_package,
)
from ontology.operation_execution import EXTENSION_EXECUTION_MODES, declared_extension_operations
from ontology.package_import import normalize_imported_package
from plugin_api import extensions
from plugin_api.extensions import PLUGIN_ENABLE_ENV, PluginRegistry, install_plugin_registry

PACKAGE_ID = "plugin-free-demo"
PACKAGE_REVISION = "1.0.0"
WORKSPACE_ID = "workspace-plugin-free"


class _Provider:
    provider_id = "synthetic-provider"
    execution_modes = frozenset({"solver_workflow"})

    def __init__(self):
        self.calls = []

    def specs_for_context(self, *, workspace_id, package_id, package_revision):
        self.calls.append((workspace_id, package_id, package_revision))
        return (SimpleNamespace(name="synthetic_card", concurrency_safe=False, max_parallelism=1),)


class _Plugin:
    plugin_id = "synthetic"
    service_key = "SYNTHETIC_PLUGIN_SERVICE"

    def __init__(self, provider=None, extension=None):
        self._provider = provider
        self._extension = extension

    def tool_providers(self):
        return () if self._provider is None else (self._provider,)

    def package_extensions(self):
        return () if self._extension is None else (self._extension,)


class _Extension:
    extension_id = "synthetic-extension"
    execution_modes = frozenset({"solver_workflow"})

    def __init__(self):
        self.admitted = []

    def admit(self, root, manifest):
        self.admitted.append((root.name, manifest.get("id")))


@pytest.fixture
def registry_slot():
    previous = install_plugin_registry(None)
    try:
        yield
    finally:
        install_plugin_registry(previous)


def _write_plugin_package(root):
    (root / "operations").mkdir(parents=True)
    manifest = {
        "kind": "ontology-package",
        "schema_version": "0.2",
        "id": PACKAGE_ID,
        "name": "Plugin free demo",
        "description": "Synthetic package with a plugin-owned operation",
        "version": PACKAGE_REVISION,
    }
    (root / "manifest.yaml").write_text(yaml.safe_dump(manifest, sort_keys=False), encoding="utf-8")
    (root / "operations" / "plan-route.md").write_text(
        "---\nresource: operation\nkey: plan_route\ntitle: Plan route\n"
        "execution:\n  mode: solver_workflow\n  decision_model: route_choice\n---\nPlan a route.\n",
        encoding="utf-8",
    )
    (root / "operations" / "disabled-plan.md").write_text(
        "---\nresource: operation\nkey: disabled_plan\nenabled: false\n"
        "execution:\n  mode: solver_workflow\n---\n",
        encoding="utf-8",
    )
    return manifest


@pytest.mark.usefixtures("registry_slot")
def test_unset_switch_enables_every_known_plugin(monkeypatch):
    monkeypatch.delenv(PLUGIN_ENABLE_ENV, raising=False)

    assert extensions.enabled_plugin_ids() == tuple(extensions.KNOWN_PLUGINS)


@pytest.mark.parametrize("value", ("", "none", " None ", ","))
def test_empty_or_none_switch_disables_every_plugin(monkeypatch, value):
    monkeypatch.setenv(PLUGIN_ENABLE_ENV, value)

    assert extensions.enabled_plugin_ids() == ()
    assert extensions.load_enabled_plugins() == ()


def test_switch_rejects_unknown_plugin_names(monkeypatch):
    monkeypatch.setenv(PLUGIN_ENABLE_ENV, "synthetic-unknown")

    with pytest.raises(ValueError, match="synthetic-unknown"):
        extensions.enabled_plugin_ids()


def test_missing_plugin_module_is_absence_not_failure(monkeypatch):
    monkeypatch.setattr(extensions, "KNOWN_PLUGINS", {"absent": "synthetic_absent_plugin.entry:Plugin"})
    monkeypatch.setenv(PLUGIN_ENABLE_ENV, "absent")

    assert extensions.load_enabled_plugins() == ()


def test_installed_plugin_is_built_from_its_entry_point(monkeypatch):
    monkeypatch.setattr(extensions, "KNOWN_PLUGINS", {"stub": "types:SimpleNamespace"})
    monkeypatch.setenv(PLUGIN_ENABLE_ENV, "stub")

    (plugin,) = extensions.load_enabled_plugins()

    assert isinstance(plugin, SimpleNamespace)


@pytest.mark.usefixtures("registry_slot")
def test_registry_is_built_once_and_can_be_replaced(monkeypatch):
    builds = []

    def load():
        builds.append(1)
        return ()

    monkeypatch.setattr(extensions, "load_enabled_plugins", load)

    first = extensions.get_plugin_registry()
    second = extensions.get_plugin_registry()
    replacement = PluginRegistry()
    install_plugin_registry(replacement)

    assert first is second
    assert builds == [1]
    assert extensions.get_plugin_registry() is replacement


def test_registry_routes_execution_modes_to_their_owner():
    provider = _Provider()
    extension = _Extension()
    registry = PluginRegistry([_Plugin(provider, extension)])

    assert registry.provider_for_mode("solver_workflow") is provider
    assert registry.extension_for_mode("solver_workflow") is extension
    assert registry.provider_for_mode("unknown_mode") is None
    assert PluginRegistry().provider_for_mode("solver_workflow") is None


def test_declared_extension_operations_lists_enabled_plugin_operations(tmp_path):
    _write_plugin_package(tmp_path)

    assert declared_extension_operations(tmp_path) == {"plan_route": "solver_workflow"}
    assert set(declared_extension_operations(tmp_path).values()) <= EXTENSION_EXECUTION_MODES


def test_placeholder_card_ends_the_run_with_a_stable_code():
    card = build_unavailable_capability_tool("plan_route", "solver_workflow")

    context = ToolContext(
        memory_manager=None,
        messages=[],
        run_id="run-plugin-free",
        session_id="session-plugin-free",
        turn_id=1,
        agent_config=SimpleNamespace(),
        caller="main",
    )
    outcome = card.execute(args={}, context=context)
    payload = json.loads(outcome.content)

    assert card.name.startswith("unavailable_plan_route_")
    assert len(card.name) <= 64
    assert card.result_policy == "authoritative"
    assert "never compute" in card.schema["function"]["description"]
    assert outcome.terminal is True
    assert outcome.outcome_class == "failure_terminal"
    assert payload["code"] == CAPABILITY_NOT_REGISTERED
    assert payload["operation_key"] == "plan_route"
    assert outcome.state_updates["terminal_error"]["error_code"] == CAPABILITY_NOT_REGISTERED
    assert outcome.state_updates["terminal_error"]["tool_name"] == card.name


def test_placeholder_names_are_stable_and_distinct_for_non_ascii_keys():
    first = build_unavailable_capability_tool("路径规划", "solver_workflow")
    again = build_unavailable_capability_tool("路径规划", "solver_workflow")
    other = build_unavailable_capability_tool("排程优化", "solver_workflow")

    assert first.name == again.name
    assert first.name != other.name
    assert first.name.startswith("unavailable_operation_")


def test_placeholders_cover_only_modes_without_a_provider(tmp_path):
    _write_plugin_package(tmp_path)

    missing = placeholder_specs_for_package(tmp_path, package_revision="r1", has_provider=lambda _mode: False)
    provided = placeholder_specs_for_package(tmp_path, package_revision="r1", has_provider=lambda _mode: True)

    assert [card.operation_key for card in missing] == ["plan_route"]
    assert provided == ()


def _manifest_for(root):
    return SimpleNamespace(schema_version="0.2", ontology_dir=str(root))


def test_scoped_cards_without_plugins_are_placeholders(monkeypatch, tmp_path):
    _write_plugin_package(tmp_path)
    monkeypatch.setattr(
        "ontology.ontology_catalog.get_ontology_manifest",
        lambda *_args, **_kwargs: (_manifest_for(tmp_path), None),
    )
    previous = install_plugin_registry(PluginRegistry())
    try:
        specs = tool_registry.get_scoped_tool_specs_for_context(
            selected_ontology_id=PACKAGE_ID,
            selected_ontology_version=PACKAGE_REVISION,
            workspace_id=WORKSPACE_ID,
        )
    finally:
        install_plugin_registry(previous)

    assert [spec.operation_key for spec in specs] == ["plan_route"]
    assert tool_registry.get_scoped_tool_policy(specs[0].name) == (False, 1)


def test_scoped_cards_with_a_provider_read_only_the_admission_record(monkeypatch):
    provider = _Provider()
    record_reads = []

    def fail_read(*_args, **_kwargs):
        raise AssertionError("placeholder lookup must not read the package when every mode is provided")

    def read_record(*args, **_kwargs):
        record_reads.append(args)
        return None

    monkeypatch.setattr("ontology.ontology_catalog.get_ontology_manifest", fail_read)
    monkeypatch.setattr("ontology.plugin_admission.read_admission_record", read_record)
    previous = install_plugin_registry(PluginRegistry([_Plugin(provider)]))
    try:
        specs = tool_registry.get_scoped_tool_specs_for_context(
            selected_ontology_id=PACKAGE_ID,
            selected_ontology_version=PACKAGE_REVISION,
            workspace_id=WORKSPACE_ID,
        )
    finally:
        install_plugin_registry(previous)

    assert [spec.name for spec in specs] == ["synthetic_card"]
    assert provider.calls == [(WORKSPACE_ID, PACKAGE_ID, PACKAGE_REVISION)]
    assert record_reads == [(WORKSPACE_ID, PACKAGE_ID, PACKAGE_REVISION)]


def test_package_with_plugin_operations_imports_without_plugins(tmp_path):
    source = tmp_path / "source"
    target = tmp_path / "normalized"
    _write_plugin_package(source)
    previous = install_plugin_registry(PluginRegistry())
    try:
        normalize_imported_package(source, target)
    finally:
        install_plugin_registry(previous)

    normalized = yaml.safe_load((target / "manifest.yaml").read_text(encoding="utf-8"))
    assert normalized["id"] == PACKAGE_ID
    assert (target / "operations" / "plan-route.md").is_file()


def test_package_admission_is_delegated_to_registered_extensions(tmp_path):
    source = tmp_path / "source"
    target = tmp_path / "normalized"
    _write_plugin_package(source)
    extension = _Extension()
    previous = install_plugin_registry(PluginRegistry([_Plugin(extension=extension)]))
    try:
        normalize_imported_package(source, target)
    finally:
        install_plugin_registry(previous)

    # Admission runs once, on the normalized bytes that will be installed.
    assert extension.admitted == [("normalized", PACKAGE_ID)]


def test_placeholders_follow_a_same_version_overwrite(tmp_path):
    _write_plugin_package(tmp_path)
    first = placeholder_specs_for_package(tmp_path, package_revision="r1", has_provider=lambda _mode: False)
    (tmp_path / "operations" / "plan-route.md").unlink()

    second = placeholder_specs_for_package(tmp_path, package_revision="r1", has_provider=lambda _mode: False)

    assert [card.operation_key for card in first] == ["plan_route"]
    assert second == ()
