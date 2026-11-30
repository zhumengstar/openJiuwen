# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Plugin admission: admission points only, per-version records, list status, placeholders."""

from __future__ import annotations

import json
from pathlib import Path
from types import SimpleNamespace

import agent.tools.registry as tool_registry
import pytest
import yaml
from agent.core.shared.tool_context import ontology_preflight_tool_context
from agent.runtime import preflight
from agent.tools.base import ToolContext
from internal_access import internal
from ontology import plugin_admission
from ontology.operation_execution import declared_extension_operations
from ontology.package_import import (
    PackageNormalizationError,
    admit_ontology_revision,
    normalize_imported_package,
    validate_ontology_revision,
)
from plugin_api.contracts import (
    AdmissionIssue,
    AdmissionResult,
    OperationAdmission,
    OperationReadiness,
    PackageSecurityError,
)
from plugin_api.extensions import PluginRegistry, install_plugin_registry
from workspace.workspaces import create_workspace, get_workspace_paths

WORKSPACE_ID = "admission-ws"
PACKAGE_ID = "admission-demo"
SECURITY_MARKER = "UNSAFE-SYNTHETIC-MARKER"
CONTRACT_INVALID = "solver_contract_invalid"


class _Extension:
    """Synthetic solver-mode extension; marks ``broken_*`` keys contract invalid."""

    extension_id = "synthetic-extension"
    execution_modes = frozenset({"solver_workflow"})
    summary_key = "synthetic_summary"
    catalog_key = "synthetic_catalog"

    def __init__(self, *, validator_version="synthetic-admission/1", ready=True, legacy_none=False):
        self.validator_version = validator_version
        self.ready = ready
        self.legacy_none = legacy_none
        self.admitted = []
        self.readiness_calls = []

    def admit(self, root, manifest):
        self.admitted.append(Path(root).name)
        for path in Path(root).rglob("*.md"):
            if SECURITY_MARKER in path.read_text(encoding="utf-8"):
                raise PackageSecurityError("Synthetic sidecar is unsafe", code="synthetic_unsafe")
        if self.legacy_none:
            return None
        operations = []
        for key in sorted(declared_extension_operations(Path(root))):
            if key.startswith("broken_"):
                operations.append(
                    OperationAdmission(
                        operation_key=key,
                        execution_mode="solver_workflow",
                        status="contract_invalid",
                        error_code=CONTRACT_INVALID,
                        message="Decision model is not declared: missing_model",
                    )
                )
            else:
                operations.append(OperationAdmission(operation_key=key, execution_mode="solver_workflow"))
        return AdmissionResult(self.extension_id, self.validator_version, tuple(operations))

    def operation_readiness(self, *, workspace_id, package_id, package_revision, admission):
        self.readiness_calls.append((workspace_id, package_id, package_revision))
        readiness = OperationReadiness(self.ready, "" if self.ready else "solver_binding_not_configured", "")
        if not self.ready:
            readiness = OperationReadiness(False, "solver_binding_not_configured", "工作区尚未登记求解服务")
        result = {}
        for operation in admission.operations:
            if operation.status == "available":
                result[operation.operation_key] = readiness
        return result

    @staticmethod
    def projections(root, manifest, *, package_revision, include_summary, include_catalog):
        return {}

    @staticmethod
    def catalog(root, manifest, *, package_revision):
        return []

    @staticmethod
    def format_summary(entries):
        return []

    @staticmethod
    def format_catalog(entries):
        return []


class _Provider:
    provider_id = "synthetic-provider"
    execution_modes = frozenset({"solver_workflow"})

    def __init__(self, cards=()):
        self.cards = tuple(cards)

    def specs_for_context(self, *, workspace_id, package_id, package_revision):
        return self.cards


class _Plugin:
    plugin_id = "synthetic"
    service_key = "SYNTHETIC_ADMISSION_SERVICE"
    plugin_version = "synthetic-plugin/7"

    def __init__(self, provider=None, extension=None):
        self._provider = provider
        self._extension = extension

    def tool_providers(self):
        return () if self._provider is None else (self._provider,)

    def package_extensions(self):
        return () if self._extension is None else (self._extension,)


def _registry(extension=None, provider=None):
    return PluginRegistry([_Plugin(provider=provider, extension=extension)])


@pytest.fixture
def registry_slot():
    previous = install_plugin_registry(None)
    try:
        yield
    finally:
        install_plugin_registry(previous)


def _operation(key: str, *, mode: str = "solver_workflow", extra: str = "") -> str:
    return (
        "---\nresource: operation\nkey: {key}\ntitle: {key}\n"
        "execution:\n  mode: {mode}\n  decision_model: route_choice\n---\nSynthetic {key}.{extra}\n"
    ).format(key=key, mode=mode, extra=extra)


def _revision_manifest(version: str) -> dict:
    return {
        "kind": "ontology-package",
        "schema_version": "0.2",
        "id": PACKAGE_ID,
        "name": "Admission demo",
        "description": "Synthetic package for plugin admission",
        "version": version,
        "language": "en",
    }


def _write_revision(root: Path, *, version: str = "1.0.0", keys=("plan_route",), plain=False) -> Path:
    (root / "operations").mkdir(parents=True, exist_ok=True)
    (root / "objects").mkdir(parents=True, exist_ok=True)
    (root / "manifest.yaml").write_text(yaml.safe_dump(_revision_manifest(version), sort_keys=False), encoding="utf-8")
    (root / "objects" / "route.md").write_text("# Route\n\nA synthetic route.\n", encoding="utf-8")
    if plain:
        (root / "operations" / "lookup.md").write_text("# Lookup\n\nPlain operation.\n", encoding="utf-8")
        return root
    for key in keys:
        (root / "operations" / "{}.md".format(key)).write_text(_operation(key), encoding="utf-8")
    return root


def _install_package(tmp_path, monkeypatch, *, versions=("1.0.0",), keys=("plan_route",), plain=False, enabled=True):
    monkeypatch.setenv("PROJECT_ROOT", str(tmp_path / ".onto-runtime"))
    create_workspace("Admission workspace", workspace_id=WORKSPACE_ID, set_as_default=True)
    paths = get_workspace_paths(WORKSPACE_ID)
    ontology_dir = paths.ontologies_dir / PACKAGE_ID
    for version in versions:
        _write_revision(ontology_dir / "versions" / version, version=version, keys=keys, plain=plain)
    shared = _revision_manifest(versions[0])
    shared.update({"active_version": versions[0], "versions": list(versions), "enabled": enabled})
    (ontology_dir / "manifest.yaml").write_text(yaml.safe_dump(shared, sort_keys=False), encoding="utf-8")
    return paths, ontology_dir


def _record(version_dir: Path, *, registry, version="1.0.0", trigger="import", reject_security=True):
    return plugin_admission.record_admission(
        workspace_id=WORKSPACE_ID,
        ontology_id=PACKAGE_ID,
        version=version,
        version_dir=version_dir,
        trigger=trigger,
        registry=registry,
        reject_security=reject_security,
    )


def _status(version_dir: Path, *, registry, version="1.0.0"):
    return plugin_admission.package_plugin_status(
        workspace_id=WORKSPACE_ID,
        ontology_id=PACKAGE_ID,
        version=version,
        version_dir=version_dir,
        registry=registry,
    )


# Admission points only ----------------------------------------------------------


@pytest.mark.usefixtures("registry_slot")
def test_read_paths_never_run_plugin_admission(tmp_path, monkeypatch):
    from ontology.ontologies import (
        OntologyLoader,
        get_ontology_registry,
        get_ontology_version_dir,
        get_runtime_ontology_manifest,
        load_ontology_manifest_data,
    )

    _paths, ontology_dir = _install_package(tmp_path, monkeypatch, versions=("1.0.0", "2.0.0"))
    extension = _Extension()
    install_plugin_registry(_registry(extension, _Provider()))

    registry = get_ontology_registry(workspace_id=WORKSPACE_ID)
    registry.refresh()
    load_ontology_manifest_data(ontology_dir)
    get_ontology_version_dir(ontology_dir, "2.0.0")
    OntologyLoader.load_ontology(ontology_dir, version="2.0.0")
    runtime = get_runtime_ontology_manifest(PACKAGE_ID, version="1.0.0", workspace_id=WORKSPACE_ID)
    validate_ontology_revision(ontology_dir / "versions" / "1.0.0")

    assert registry.get_ontology(PACKAGE_ID) is not None
    assert runtime is not None
    assert extension.admitted == []


@pytest.mark.usefixtures("registry_slot")
def test_plugin_contract_problem_no_longer_hides_the_package_from_reads(tmp_path, monkeypatch):
    from ontology.ontologies import get_ontology_registry

    _install_package(tmp_path, monkeypatch, keys=("broken_route",))
    install_plugin_registry(_registry(_Extension(), _Provider()))

    assert get_ontology_registry(workspace_id=WORKSPACE_ID).get_ontology(PACKAGE_ID) is not None


@pytest.mark.usefixtures("registry_slot")
def test_import_admits_once_and_records_contract_invalid_operations(tmp_path):
    source = _write_revision(tmp_path / "source", keys=("plan_route", "broken_route"))
    extension = _Extension()
    install_plugin_registry(_registry(extension, _Provider()))

    result = normalize_imported_package(source, tmp_path / "normalized")

    assert extension.admitted == ["normalized"]
    assert result.admission.declared == {"broken_route": "solver_workflow", "plan_route": "solver_workflow"}
    unavailable = result.admission.unavailable_operations()
    assert list(unavailable) == ["broken_route"]
    assert unavailable["broken_route"]["error_code"] == CONTRACT_INVALID
    payload = result.admission.to_payload()["extensions"]["synthetic-extension"]
    assert payload["status"] == "partial"
    assert payload["validator_version"] == "synthetic-admission/1"
    assert payload["plugin_version"] == "synthetic-plugin/7"
    assert payload["operations"]["plan_route"]["status"] == "available"


@pytest.mark.usefixtures("registry_slot")
def test_import_security_finding_rejects_the_package_and_leaves_nothing(tmp_path):
    source = _write_revision(tmp_path / "source")
    (source / "operations" / "plan_route.md").write_text(_operation("plan_route", extra=SECURITY_MARKER), "utf-8")
    install_plugin_registry(_registry(_Extension(), _Provider()))
    target = tmp_path / "normalized"

    with pytest.raises(PackageNormalizationError) as exc_info:
        normalize_imported_package(source, target)

    assert exc_info.value.code == "synthetic_unsafe"
    assert not target.exists()


@pytest.mark.usefixtures("registry_slot")
def test_plain_value_error_from_an_older_plugin_is_a_security_rejection(tmp_path):
    class _OldExtension(_Extension):
        def admit(self, root, manifest):
            raise ValueError("legacy rejection")

    source = _write_revision(tmp_path / "source")
    install_plugin_registry(_registry(_OldExtension(), _Provider()))

    with pytest.raises(PackageNormalizationError) as exc_info:
        normalize_imported_package(source, tmp_path / "normalized")

    assert exc_info.value.code == "package_admission_rejected"


def test_an_extension_returning_none_admits_every_declared_operation(tmp_path):
    root = _write_revision(tmp_path / "revision", keys=("plan_route", "broken_route"))

    admission = admit_ontology_revision(root, registry=_registry(_Extension(legacy_none=True), _Provider()))

    assert admission.unavailable_operations() == {}
    assert admission.to_payload()["extensions"]["synthetic-extension"]["status"] == "ok"


def test_package_issue_without_keys_marks_every_owned_operation(tmp_path):
    class _IssueExtension(_Extension):
        def admit(self, root, manifest):
            issue = AdmissionIssue("solver_contract_invalid", "Unsupported solver package layout marker: v9")
            return AdmissionResult(self.extension_id, self.validator_version, (), (issue,))

    root = _write_revision(tmp_path / "revision", keys=("plan_route", "plan_more"))

    admission = admit_ontology_revision(root, registry=_registry(_IssueExtension(), _Provider()))

    unavailable = admission.unavailable_operations()
    assert sorted(unavailable) == ["plan_more", "plan_route"]
    assert "layout marker" in unavailable["plan_route"]["message"]


def test_modes_without_an_extension_are_listed_as_unregistered(tmp_path):
    root = _write_revision(tmp_path / "revision")

    admission = admit_ontology_revision(root, registry=PluginRegistry())

    assert admission.unregistered_modes == ("solver_workflow",)
    assert admission.extensions == {}


def test_outcomes_for_operations_the_package_does_not_declare_are_ignored_and_omissions_fail_closed(tmp_path):
    class _GhostExtension(_Extension):
        def admit(self, root, manifest):
            ghost = OperationAdmission("ghost_route", "solver_workflow", "contract_invalid", CONTRACT_INVALID, "ghost")
            issue = AdmissionIssue(CONTRACT_INVALID, "Index is inconsistent", ("ghost_route",))
            return AdmissionResult(self.extension_id, self.validator_version, (ghost,), (issue,))

    root = _write_revision(tmp_path / "revision")

    admission = admit_ontology_revision(root, registry=_registry(_GhostExtension(), _Provider()))

    entry = admission.to_payload()["extensions"]["synthetic-extension"]
    assert "ghost_route" not in entry["operations"]
    assert entry["package_issues"][0]["operation_keys"] == ["ghost_route"]
    # The declared operation the extension did not report is not available.
    unavailable = admission.unavailable_operations()
    assert sorted(unavailable) == ["plan_route"]
    assert unavailable["plan_route"]["error_code"] == plugin_admission.NOT_ADMITTED_CODE


# Records -------------------------------------------------------------------------


@pytest.mark.usefixtures("registry_slot")
def test_record_lives_in_the_workspace_runtime_dir_not_in_the_package(tmp_path, monkeypatch):
    paths, ontology_dir = _install_package(tmp_path, monkeypatch, keys=("plan_route", "broken_route"))
    version_dir = ontology_dir / "versions" / "1.0.0"

    record = _record(version_dir, registry=_registry(_Extension(), _Provider()))

    record_path = paths.runtime_dir / "plugin-admission" / PACKAGE_ID / "1.0.0.json"
    assert record_path.is_file()
    stored = json.loads(record_path.read_text(encoding="utf-8"))
    assert stored == record
    assert stored["schema"] == "plugin-admission.v1"
    assert stored["trigger"] == "import"
    assert stored["content_revision"].startswith("sha256:")
    assert stored["source_signature_digest"].startswith("sha256:")
    assert stored["declared"] == {"broken_route": "solver_workflow", "plan_route": "solver_workflow"}
    extension = stored["extensions"]["synthetic-extension"]
    assert extension["result_digest"].startswith("sha256:")
    assert extension["operations"]["broken_route"] == {
        "execution_mode": "solver_workflow",
        "status": "contract_invalid",
        "error_code": CONTRACT_INVALID,
        "message": "Decision model is not declared: missing_model",
        "retryable": False,
    }
    for path in ontology_dir.rglob("*.json"):
        assert "admission" not in path.name


@pytest.mark.usefixtures("registry_slot")
def test_record_freshness_follows_content_validator_and_extension_set(tmp_path, monkeypatch):
    from ontology.view_cache import build_package_content_revision

    _paths, ontology_dir = _install_package(tmp_path, monkeypatch)
    version_dir = ontology_dir / "versions" / "1.0.0"
    registry = _registry(_Extension(), _Provider())
    record = _record(version_dir, registry=registry)
    revision = build_package_content_revision(version_dir)
    digest = plugin_admission.build_source_signature_digest(version_dir)

    def freshness(candidate, *, using=registry, **kwargs):
        return plugin_admission.admission_freshness(candidate, using, **kwargs)

    assert freshness(record, content_revision=revision, source_signature_digest=digest).state == "fresh"
    assert freshness(None).state == "missing"
    assert freshness({**record, "schema": "plugin-admission.v0"}).reason == "schema"
    assert freshness(record, content_revision="sha256:" + "0" * 64).reason == "content_revision"
    assert freshness(record, source_signature_digest="sha256:other").reason == "source_signature"
    assert freshness(record, using=PluginRegistry()).reason == "extensions"
    bumped = _registry(_Extension(validator_version="synthetic-admission/2"), _Provider())
    assert freshness(record, using=bumped).reason == "validator_version"

    (version_dir / "objects" / "route.md").write_text("# Route\n\nEdited.\n", encoding="utf-8")
    current = build_package_content_revision(version_dir)
    assert freshness(record, content_revision=current).state == "stale"


@pytest.mark.usefixtures("registry_slot")
def test_ensure_fresh_admission_re_admits_only_stale_or_missing_records(tmp_path, monkeypatch):
    _paths, ontology_dir = _install_package(tmp_path, monkeypatch)
    version_dir = ontology_dir / "versions" / "1.0.0"
    extension = _Extension()
    registry = _registry(extension, _Provider())

    def ensure(using):
        return plugin_admission.ensure_fresh_admission(
            workspace_id=WORKSPACE_ID,
            ontology_id=PACKAGE_ID,
            version="1.0.0",
            version_dir=version_dir,
            trigger="preflight",
            registry=using,
        )

    first = ensure(registry)
    second = ensure(registry)
    assert extension.admitted == ["1.0.0"]
    assert first["admitted_at"] == second["admitted_at"]

    upgraded = _Extension(validator_version="synthetic-admission/2")
    third = ensure(_registry(upgraded, _Provider()))
    assert upgraded.admitted == ["1.0.0"]
    assert third["extensions"]["synthetic-extension"]["validator_version"] == "synthetic-admission/2"


@pytest.mark.usefixtures("registry_slot")
def test_re_admission_can_record_a_security_rejection_instead_of_raising(tmp_path, monkeypatch):
    _paths, ontology_dir = _install_package(tmp_path, monkeypatch, keys=("plan_route", "plan_more"))
    version_dir = ontology_dir / "versions" / "1.0.0"
    (version_dir / "operations" / "plan_more.md").write_text(_operation("plan_more", extra=SECURITY_MARKER), "utf-8")
    registry = _registry(_Extension(), _Provider())

    with pytest.raises(PackageSecurityError):
        _record(version_dir, registry=registry, trigger="activate")
    record = _record(version_dir, registry=registry, trigger="preflight", reject_security=False)

    unavailable = plugin_admission.unavailable_operations(record)
    assert sorted(unavailable) == ["plan_more", "plan_route"]
    assert unavailable["plan_route"]["error_code"] == plugin_admission.ADMISSION_REJECTED_CODE
    assert record["extensions"]["synthetic-extension"]["status"] == "failed"
    assert plugin_admission.rejected_extensions(record) == frozenset({"synthetic-extension"})


@pytest.mark.usefixtures("registry_slot")
def test_records_are_removed_per_version_and_per_package(tmp_path, monkeypatch):
    paths, ontology_dir = _install_package(tmp_path, monkeypatch, versions=("1.0.0", "2.0.0"))
    registry = _registry(_Extension(), _Provider())
    for version in ("1.0.0", "2.0.0"):
        _record(ontology_dir / "versions" / version, registry=registry, version=version)
    records_dir = paths.runtime_dir / "plugin-admission" / PACKAGE_ID

    plugin_admission.remove_admission_records(WORKSPACE_ID, PACKAGE_ID, "2.0.0")
    assert sorted(path.name for path in records_dir.iterdir()) == ["1.0.0.json"]

    plugin_admission.remove_admission_records(WORKSPACE_ID, PACKAGE_ID)
    assert not records_dir.exists()


@pytest.mark.usefixtures("registry_slot")
def test_record_paths_reject_names_that_could_escape_the_runtime_dir(tmp_path, monkeypatch):
    _install_package(tmp_path, monkeypatch)

    with pytest.raises(ValueError):
        plugin_admission.admission_record_path(WORKSPACE_ID, "../escape", "1.0.0")
    with pytest.raises(ValueError):
        plugin_admission.admission_record_path(WORKSPACE_ID, PACKAGE_ID, "..")
    assert plugin_admission.read_admission_record(WORKSPACE_ID, "../escape", "1.0.0") is None
    plugin_admission.remove_admission_records(WORKSPACE_ID, "../escape")


# List status -----------------------------------------------------------------------


@pytest.mark.usefixtures("registry_slot")
def test_list_status_states_and_reasons(tmp_path, monkeypatch):
    _paths, ontology_dir = _install_package(tmp_path, monkeypatch, keys=("plan_route", "broken_route"))
    version_dir = ontology_dir / "versions" / "1.0.0"
    extension = _Extension()
    registry = _registry(extension, _Provider())

    pending = _status(version_dir, registry=registry)
    assert (pending["state"], pending["reason_code"]) == ("pending", "pending")
    assert pending["extensions"][0]["admission"] == "missing"

    not_registered = _status(version_dir, registry=PluginRegistry())
    assert (not_registered["state"], not_registered["reason_code"]) == ("unavailable", "capability_not_registered")
    assert not_registered["extensions"][0]["extension_id"] is None
    assert not_registered["extensions"][0]["operations"] == {"total": 2, "available": 0, "unavailable": 2}

    _record(version_dir, registry=registry)
    partial = _status(version_dir, registry=registry)
    assert (partial["state"], partial["reason_code"]) == ("partial", "contract_invalid")
    assert partial["reason"] == "1 个操作契约无效"
    assert partial["extensions"][0] == {
        "execution_mode": "solver_workflow",
        "extension_id": "synthetic-extension",
        "required": True,
        "registered": True,
        "admission": "fresh",
        "workspace_ready": True,
        "operations": {"total": 2, "available": 1, "unavailable": 1},
        "reason_code": "contract_invalid",
        "reason": "1 个操作契约无效",
    }
    # Not registered outranks contract problems found earlier.
    assert _status(version_dir, registry=PluginRegistry())["reason_code"] == "capability_not_registered"
    assert extension.admitted == ["1.0.0"]


@pytest.mark.usefixtures("registry_slot")
def test_list_status_ok_not_ready_stale_and_not_required(tmp_path, monkeypatch):
    _paths, ontology_dir = _install_package(tmp_path, monkeypatch)
    version_dir = ontology_dir / "versions" / "1.0.0"
    ready = _Extension()
    _record(version_dir, registry=_registry(ready, _Provider()))

    ok = _status(version_dir, registry=_registry(ready, _Provider()))
    assert (ok["state"], ok["reason_code"], ok["reason"]) == ("ok", "", "")
    assert ready.readiness_calls == [(WORKSPACE_ID, PACKAGE_ID, "1.0.0")]

    not_ready = _status(version_dir, registry=_registry(_Extension(ready=False), _Provider()))
    assert (not_ready["state"], not_ready["reason_code"]) == ("unavailable", "workspace_not_ready")
    assert not_ready["reason"] == "工作区尚未登记求解服务"
    assert not_ready["extensions"][0]["workspace_ready"] is False

    upgraded = _registry(_Extension(validator_version="synthetic-admission/2"), _Provider())
    stale = _status(version_dir, registry=upgraded)
    assert (stale["state"], stale["reason_code"], stale["reason"]) == ("stale", "stale", "插件已更新，待重新校验")

    plain_dir = _write_revision(tmp_path / "plain", plain=True)
    assert _status(plain_dir, registry=upgraded, version="9.9.9")["state"] == "not_required"


@pytest.mark.usefixtures("registry_slot")
def test_list_status_reason_precedence(tmp_path, monkeypatch):
    _paths, ontology_dir = _install_package(tmp_path, monkeypatch, keys=("plan_route", "broken_route"))
    version_dir = ontology_dir / "versions" / "1.0.0"
    _record(version_dir, registry=_registry(_Extension(), _Provider()))

    # contract_invalid > workspace_not_ready
    assert _status(version_dir, registry=_registry(_Extension(ready=False), _Provider()))["reason_code"] == (
        "contract_invalid"
    )
    # contract_invalid > stale
    upgraded = _registry(_Extension(validator_version="synthetic-admission/2"), _Provider())
    assert _status(version_dir, registry=upgraded)["reason_code"] == "contract_invalid"

    # security_rejected > contract_invalid
    (version_dir / "operations" / "plan_route.md").write_text(_operation("plan_route", extra=SECURITY_MARKER), "utf-8")
    _record(version_dir, registry=_registry(_Extension(), _Provider()), reject_security=False)
    rejected = _status(version_dir, registry=_registry(_Extension(), _Provider()))
    assert (rejected["state"], rejected["reason_code"]) == ("unavailable", "security_rejected")


@pytest.mark.usefixtures("registry_slot")
def test_list_status_reports_a_new_extension_as_stale_until_admitted(tmp_path, monkeypatch):
    _paths, ontology_dir = _install_package(tmp_path, monkeypatch)
    version_dir = ontology_dir / "versions" / "1.0.0"
    _record(version_dir, registry=PluginRegistry())

    status = _status(version_dir, registry=_registry(_Extension(), _Provider()))

    assert (status["state"], status["reason_code"]) == ("stale", "stale")
    assert status["extensions"][0]["operations"] == {"total": 1, "available": 0, "unavailable": 0}


# Placeholders -------------------------------------------------------------------------


def _scoped_specs():
    return tool_registry.get_scoped_tool_specs_for_context(
        selected_ontology_id=PACKAGE_ID,
        selected_ontology_version="1.0.0",
        workspace_id=WORKSPACE_ID,
    )


def _fail_package_read(*_args, **_kwargs):
    raise AssertionError("placeholders must not read package bytes when a provider exists")


@pytest.mark.usefixtures("registry_slot")
def test_contract_invalid_operations_get_placeholders_from_the_record(tmp_path, monkeypatch):
    _paths, ontology_dir = _install_package(tmp_path, monkeypatch, keys=("plan_route", "broken_route"))
    card = SimpleNamespace(name="solve_plan_route_deadbeef", operation_key="plan_route", max_parallelism=1)
    registry = _registry(_Extension(), _Provider(cards=(card,)))
    _record(ontology_dir / "versions" / "1.0.0", registry=registry)
    install_plugin_registry(registry)
    monkeypatch.setattr("ontology.ontology_catalog.get_ontology_manifest", _fail_package_read)

    specs = _scoped_specs()

    assert [getattr(spec, "operation_key", "") for spec in specs] == ["plan_route", "broken_route"]
    placeholder = specs[1]
    assert placeholder.code == CONTRACT_INVALID
    assert placeholder.execution_mode == "solver_workflow"
    context = ToolContext(
        memory_manager=None,
        messages=[],
        run_id="run-admission",
        session_id="session-admission",
        turn_id=1,
        agent_config=SimpleNamespace(),
        caller="main",
    )
    outcome = placeholder.execute(args={}, context=context)
    payload = json.loads(outcome.content)
    assert outcome.terminal is True
    assert payload["code"] == CONTRACT_INVALID
    assert payload["retryable"] is False


@pytest.mark.usefixtures("registry_slot")
def test_a_provider_card_for_the_same_operation_suppresses_the_placeholder(tmp_path, monkeypatch):
    _paths, ontology_dir = _install_package(tmp_path, monkeypatch, keys=("broken_route",))
    binding = SimpleNamespace(operation_key="broken_route")
    card = SimpleNamespace(name="solve_broken_route_deadbeef", binding=binding, max_parallelism=1)
    registry = _registry(_Extension(), _Provider(cards=(card,)))
    _record(ontology_dir / "versions" / "1.0.0", registry=registry)
    install_plugin_registry(registry)
    monkeypatch.setattr("ontology.ontology_catalog.get_ontology_manifest", _fail_package_read)

    assert [spec.name for spec in _scoped_specs()] == ["solve_broken_route_deadbeef"]


@pytest.mark.usefixtures("registry_slot")
def test_the_pinned_preflight_product_wins_over_the_stored_record(tmp_path, monkeypatch):
    _paths, ontology_dir = _install_package(tmp_path, monkeypatch, keys=("plan_route",))
    registry = _registry(_Extension(), _Provider())
    _record(ontology_dir / "versions" / "1.0.0", registry=registry)
    install_plugin_registry(registry)
    monkeypatch.setattr("ontology.ontology_catalog.get_ontology_manifest", _fail_package_read)
    rejected = {
        "declared": {"plan_route": "solver_workflow"},
        "extensions": {
            "synthetic-extension": {
                "execution_modes": ["solver_workflow"],
                "status": "failed",
                "operations": {
                    "plan_route": {
                        "execution_mode": "solver_workflow",
                        "status": "rejected",
                        "error_code": plugin_admission.ADMISSION_REJECTED_CODE,
                        "message": "Plugin admission rejected the package revision",
                    }
                },
            }
        },
    }
    snapshot = SimpleNamespace(
        workspace_id=WORKSPACE_ID,
        ontology_id=PACKAGE_ID,
        ontology_version="1.0.0",
        ontology_manifest={"id": PACKAGE_ID, "version": "1.0.0"},
        extension_admissions=rejected,
    )

    assert _scoped_specs() == ()
    with ontology_preflight_tool_context(snapshot):
        (placeholder,) = _scoped_specs()

    assert placeholder.code == plugin_admission.ADMISSION_REJECTED_CODE
    assert placeholder.operation_key == "plan_route"


# Preflight --------------------------------------------------------------------------------


@pytest.mark.usefixtures("registry_slot")
def test_preflight_re_admits_stale_records_and_skips_rejected_extension_catalogs(tmp_path, monkeypatch):
    from ontology.view_cache import build_package_content_revision

    _paths, ontology_dir = _install_package(tmp_path, monkeypatch)
    version_dir = ontology_dir / "versions" / "1.0.0"
    (version_dir / "operations" / "plan_route.md").write_text(_operation("plan_route", extra=SECURITY_MARKER), "utf-8")

    class _CatalogExtension(_Extension):
        @staticmethod
        def catalog(root, manifest, *, package_revision):
            raise AssertionError("a rejected extension must not load its catalog")

    extension = _CatalogExtension()
    registry = _registry(extension, _Provider())
    install_plugin_registry(registry)
    manifest = SimpleNamespace(id=PACKAGE_ID, version="1.0.0", schema_version="0.2")
    revision = build_package_content_revision(version_dir)

    internals = internal(preflight)
    admissions = internals.extension_admissions(manifest, WORKSPACE_ID, version_dir, content_revision=revision)
    internals.extension_admissions(manifest, WORKSPACE_ID, version_dir, content_revision=revision)
    catalog = internals.admitted_extension_catalog(
        registry,
        version_dir,
        {},
        package_revision="1.0.0",
        extension_admissions=admissions,
    )

    assert extension.admitted == ["1.0.0"]
    assert catalog == ()
    entry = admissions["extensions"]["synthetic-extension"]["operations"]["plan_route"]
    assert entry["error_code"] == plugin_admission.ADMISSION_REJECTED_CODE


def test_preflight_catalog_drops_entries_the_admission_marks_unavailable(tmp_path):
    class _ListingExtension(_Extension):
        @staticmethod
        def catalog(root, manifest, *, package_revision):
            return [{"operation_key": "plan_route"}, {"operation_key": "broken_route"}, "not-a-mapping"]

    admissions = {
        "declared": {"plan_route": "solver_workflow", "broken_route": "solver_workflow"},
        "extensions": {
            "synthetic-extension": {
                "execution_modes": ["solver_workflow"],
                "status": "partial",
                "operations": {
                    "plan_route": {"status": "available"},
                    "broken_route": {"status": "contract_invalid", "error_code": CONTRACT_INVALID},
                },
            }
        },
    }

    catalog = internal(preflight).admitted_extension_catalog(
        _registry(_ListingExtension(), _Provider()),
        tmp_path,
        {},
        package_revision="1.0.0",
        extension_admissions=admissions,
    )

    assert catalog == ({"operation_key": "plan_route"},)


def test_preflight_snapshot_freezes_extension_admissions():
    from agent.runtime.contracts import RunPreflightSnapshot

    snapshot = RunPreflightSnapshot(
        workspace_id=WORKSPACE_ID,
        workspace_config_generation=0,
        system_config_generation=0,
        extension_admissions={"declared": {"plan_route": "solver_workflow"}, "extensions": {}},
    )

    with pytest.raises(TypeError):
        snapshot.extension_admissions["declared"] = {}


def test_the_snapshot_builder_pins_the_admission_from_the_package_product():
    from agent.runtime.preflight import build_run_preflight_snapshot

    admissions = {"declared": {"plan_route": "solver_workflow"}, "extensions": {}}

    class Manifest:
        id = PACKAGE_ID
        version = "1.0.0"

        @staticmethod
        def model_dump(mode="python"):
            return {"id": PACKAGE_ID, "version": "1.0.0", "enabled": True}

    snapshot = build_run_preflight_snapshot(
        workspace_id=WORKSPACE_ID,
        ontology_manifest=Manifest(),
        deterministic_candidate=False,
        model_profile_loader=None,
        generation_resolver=lambda _workspace_id, _ontology_id: (1, 1, 1),
        package_loader=lambda _manifest, _workspace_id: {"extension_admissions": admissions},
    )

    assert snapshot.extension_admissions == admissions
    with pytest.raises(TypeError):
        snapshot.extension_admissions["declared"] = {}


class _CrashingExtension(_Extension):
    def __init__(self):
        super().__init__()
        self.crash = True

    def admit(self, root, manifest):
        if self.crash:
            self.crash = False
            raise OSError("synthetic transient failure")
        return super().admit(root, manifest)


@pytest.mark.usefixtures("registry_slot")
def test_an_extension_crash_is_retried_at_the_next_admission_point(tmp_path, monkeypatch):
    _paths, ontology_dir = _install_package(tmp_path, monkeypatch, keys=("plan_route",))
    version_dir = ontology_dir / "versions" / "1.0.0"
    extension = _CrashingExtension()
    registry = _registry(extension, _Provider())
    install_plugin_registry(registry)

    def admit():
        return plugin_admission.ensure_fresh_admission(
            workspace_id=WORKSPACE_ID,
            ontology_id=PACKAGE_ID,
            version="1.0.0",
            version_dir=version_dir,
            trigger="preflight",
            registry=registry,
            reject_security=False,
        )

    crashed = admit()
    status = plugin_admission.package_plugin_status(
        workspace_id=WORKSPACE_ID,
        ontology_id=PACKAGE_ID,
        version="1.0.0",
        version_dir=version_dir,
        registry=registry,
    )
    recovered = admit()

    assert plugin_admission.unavailable_operations(crashed)["plan_route"]["error_code"] == (
        plugin_admission.ADMISSION_FAILED_CODE
    )
    assert plugin_admission.rejected_extensions(crashed) == frozenset()
    assert status["reason_code"] == plugin_admission.REASON_ADMISSION_FAILED
    assert "安全" not in status["reason"]
    assert plugin_admission.unavailable_operations(recovered) == {}


@pytest.mark.usefixtures("registry_slot")
def test_stale_reason_names_the_cause(tmp_path, monkeypatch):
    _paths, ontology_dir = _install_package(tmp_path, monkeypatch, keys=("plan_route",))
    version_dir = ontology_dir / "versions" / "1.0.0"
    old_registry = _registry(_Extension(), _Provider())
    _record(version_dir, registry=old_registry)

    def reason(registry):
        return plugin_admission.package_plugin_status(
            workspace_id=WORKSPACE_ID,
            ontology_id=PACKAGE_ID,
            version="1.0.0",
            version_dir=version_dir,
            registry=registry,
        )["reason"]

    upgraded = _registry(_Extension(validator_version="synthetic-admission/2"), _Provider())
    plugin_text = reason(upgraded)
    (version_dir / "operations" / "notes.md").write_text("# synthetic notes\n", encoding="utf-8")
    content_text = reason(old_registry)

    assert "插件已更新" in plugin_text
    assert "内容已变化" in content_text
