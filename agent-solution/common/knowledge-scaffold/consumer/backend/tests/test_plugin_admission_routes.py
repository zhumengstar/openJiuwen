# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Ontology routes at plugin admission points: import, edit guard, switch, enable, delete, list."""

from __future__ import annotations

import io
import json

import pytest
import yaml
from ontology import plugin_admission
from plugin_api.extensions import PluginRegistry, install_plugin_registry
from test_ontology_routes import _build_test_client, _build_zip_file, _post
from test_plugin_admission import (
    CONTRACT_INVALID,
    PACKAGE_ID,
    SECURITY_MARKER,
    WORKSPACE_ID,
    _Extension,
    _install_package,
    _operation,
    _Provider,
    _registry,
    _revision_manifest,
)

DETERMINISTIC_OPERATION = (
    "---\nresource: operation\nkey: query\n"
    "execution:\n  type: deterministic\n  input_schema: schemas/query.input.json\n"
    "  output_schema: schemas/query.output.json\n---\n"
)


@pytest.fixture
def extension():
    synthetic = _Extension()
    previous = install_plugin_registry(_registry(synthetic, _Provider()))
    try:
        yield synthetic
    finally:
        install_plugin_registry(previous)


def _record_path(paths, version="1.0.0"):
    return paths.runtime_dir / "plugin-admission" / PACKAGE_ID / "{}.json".format(version)


def _read_record(paths, version="1.0.0"):
    return json.loads(_record_path(paths, version).read_text(encoding="utf-8"))


def _package_zip(*operations: tuple[str, str]) -> io.BytesIO:
    entries = {"pkg/manifest.yaml": yaml.safe_dump(_revision_manifest("1.0.0"), sort_keys=False)}
    for key, content in operations:
        entries["pkg/operations/{}.md".format(key)] = content
    return _build_zip_file(entries)


def _put_file(client, headers, path, content, version=None):
    folder, name = path.split("/", 1)
    payload = {"folder": folder, "name": name, "content": content}
    if version:
        payload["version"] = version
    return client.put("/agentic/ontologies/{}/file".format(PACKAGE_ID), headers=headers, json=payload)


def _upload_file(client, headers, name, content):
    return _post(
        client,
        "/agentic/ontologies/{}/upload".format(PACKAGE_ID),
        headers=headers,
        data={"folder": "operations", "file": (io.BytesIO(content.encode("utf-8")), name)},
    )


def _plugin_status(client, headers):
    response = client.get("/agentic/ontologies", headers=headers)
    assert response.status_code == 200
    (package,) = [item for item in response.json()["ontologies"] if item["id"] == PACKAGE_ID]
    return package["plugin_status"]


# Import ------------------------------------------------------------------------------


def test_import_with_a_contract_invalid_operation_succeeds_and_is_recorded(tmp_path, monkeypatch, extension):
    paths, _ontology_dir = _install_package(tmp_path, monkeypatch, keys=())
    client, headers = _build_test_client(tmp_path)
    archive = _package_zip(("plan_route", _operation("plan_route")), ("broken_route", _operation("broken_route")))

    response = _post(
        client,
        "/agentic/ontologies/import-zip",
        headers=headers,
        data={"file": (archive, "package.zip"), "action": "create_version", "new_version": "1.1.0"},
    )

    assert response.status_code == 201, response.text
    payload = response.json()
    assert payload["warnings"]["operations"] == [
        "broken_route (solver_contract_invalid): Decision model is not declared: missing_model"
    ]
    assert payload["plugin_status"]["state"] == "partial"
    assert payload["plugin_status"]["reason_code"] == "contract_invalid"
    assert extension.admitted == [PACKAGE_ID]
    record = _read_record(paths, "1.1.0")
    assert record["trigger"] == "import"
    assert record["extensions"]["synthetic-extension"]["operations"]["broken_route"]["error_code"] == CONTRACT_INVALID
    status = _plugin_status(client, headers)
    assert (status["state"], status["reason"]) == ("partial", "1 个操作契约无效")


@pytest.mark.usefixtures("extension")
def test_import_overwrite_cannot_change_a_solver_operation_in_place(tmp_path, monkeypatch):
    _paths, ontology_dir = _install_package(tmp_path, monkeypatch, keys=("plan_route",))
    client, headers = _build_test_client(tmp_path)
    original = (ontology_dir / "versions" / "1.0.0" / "operations" / "plan_route.md").read_text(encoding="utf-8")
    changed = _package_zip(("plan_route", original.replace("Plan", "Replanned", 1) + "\nchanged\n"))
    unchanged = _package_zip(("plan_route", original))

    rejected = _post(
        client,
        "/agentic/ontologies/import-zip",
        headers=headers,
        data={"file": (changed, "package.zip"), "action": "overwrite_matching"},
    )
    accepted = _post(
        client,
        "/agentic/ontologies/import-zip",
        headers=headers,
        data={"file": (unchanged, "package.zip"), "action": "overwrite_matching"},
    )

    assert rejected.status_code == 409, rejected.text
    assert rejected.json()["error_code"] == "solver_operation_immutable"
    current = (ontology_dir / "versions" / "1.0.0" / "operations" / "plan_route.md").read_text(encoding="utf-8")
    assert current == original
    assert accepted.status_code == 201, accepted.text


def test_import_security_finding_is_rejected_with_an_error_code(tmp_path, monkeypatch, extension):
    paths, ontology_dir = _install_package(tmp_path, monkeypatch, keys=())
    client, headers = _build_test_client(tmp_path)
    archive = _package_zip(("plan_route", _operation("plan_route", extra=SECURITY_MARKER)))

    response = _post(
        client,
        "/agentic/ontologies/import-zip",
        headers=headers,
        data={"file": (archive, "package.zip"), "action": "create_version", "new_version": "1.1.0"},
    )

    assert response.status_code == 400
    assert response.json()["error_code"] == "synthetic_unsafe"
    assert not (ontology_dir / "versions" / "1.1.0").exists()
    assert not _record_path(paths, "1.1.0").exists()


# Edit guard ----------------------------------------------------------------------------


def test_edit_guard_codes_follow_the_existing_and_new_execution_mode(tmp_path, monkeypatch, extension):
    _paths, ontology_dir = _install_package(tmp_path, monkeypatch)
    operations_dir = ontology_dir / "versions" / "1.0.0" / "operations"
    (operations_dir / "lookup.md").write_text("# Lookup\n\nPlain operation.\n", encoding="utf-8")
    original = (operations_dir / "plan_route.md").read_text(encoding="utf-8")
    client, headers = _build_test_client(tmp_path)

    # The existing file declares solver_workflow: removing the block is rejected too.
    existing = _put_file(client, headers, "operations/plan_route.md", "# Plan route\n\nNo execution.\n")
    # New content declares solver_workflow on a plain operation.
    declared = _put_file(client, headers, "operations/lookup.md", _operation("lookup"))
    uploaded = _upload_file(client, headers, "new_plan.md", _operation("new_plan"))

    for response in (existing, declared, uploaded):
        assert response.status_code == 409
        assert response.json()["error_code"] == "solver_operation_immutable"
        assert response.json()["execution_mode"] == "solver_workflow"
        assert response.json()["error"]
    assert (operations_dir / "plan_route.md").read_text(encoding="utf-8") == original
    assert not (operations_dir / "new_plan.md").exists()
    assert extension.admitted == []


def test_edit_guard_reports_deterministic_for_existing_and_new_content(tmp_path, monkeypatch, extension):
    _paths, ontology_dir = _install_package(tmp_path, monkeypatch, keys=())
    operations_dir = ontology_dir / "versions" / "1.0.0" / "operations"
    (operations_dir / "query.md").write_text(DETERMINISTIC_OPERATION, encoding="utf-8")
    (operations_dir / "lookup.md").write_text("# Lookup\n", encoding="utf-8")
    client, headers = _build_test_client(tmp_path)

    existing = _put_file(client, headers, "operations/query.md", "# Query\n\nNo execution any more.\n")
    declared = _put_file(client, headers, "operations/lookup.md", DETERMINISTIC_OPERATION)
    unparseable = _upload_file(client, headers, "broken.md", "---\nexecution: [unclosed\n---\n")

    for response in (existing, declared, unparseable):
        assert response.status_code == 409
        assert response.json()["error_code"] == "deterministic_operation_immutable"
        assert response.json()["execution_mode"] == "deterministic"
    assert (operations_dir / "query.md").read_text(encoding="utf-8") == DETERMINISTIC_OPERATION


def test_accepted_edit_re_admits_and_records_the_edited_version(tmp_path, monkeypatch, extension):
    paths, ontology_dir = _install_package(tmp_path, monkeypatch)
    operations_dir = ontology_dir / "versions" / "1.0.0" / "operations"
    (operations_dir / "lookup.md").write_text("# Lookup\n", encoding="utf-8")
    client, headers = _build_test_client(tmp_path)

    response = _put_file(client, headers, "operations/lookup.md", "# Lookup\n\nEdited.\n")

    assert response.status_code == 200, response.text
    assert extension.admitted == ["revision"]
    record = _read_record(paths)
    assert record["trigger"] == "edit"
    assert plugin_admission.admission_freshness(record, PluginRegistry()).reason == "extensions"
    assert _plugin_status(client, headers)["state"] == "ok"


def test_edit_with_unsafe_content_is_rejected_with_an_error_code(tmp_path, monkeypatch, extension):
    paths, ontology_dir = _install_package(tmp_path, monkeypatch)
    object_path = ontology_dir / "versions" / "1.0.0" / "objects" / "route.md"
    original = object_path.read_text(encoding="utf-8")
    client, headers = _build_test_client(tmp_path)

    response = _put_file(client, headers, "objects/route.md", "# Route\n\n{}\n".format(SECURITY_MARKER))

    assert response.status_code == 400
    assert response.json()["error_code"] == "synthetic_unsafe"
    assert object_path.read_text(encoding="utf-8") == original
    assert not _record_path(paths).exists()


# Switch and enable ---------------------------------------------------------------------


def test_version_switch_admits_the_target_and_rejects_unsafe_targets(tmp_path, monkeypatch, extension):
    paths, ontology_dir = _install_package(tmp_path, monkeypatch, versions=("1.0.0", "2.0.0"))
    client, headers = _build_test_client(tmp_path)
    url = "/agentic/ontologies/{}/active-version".format(PACKAGE_ID)

    switched = client.put(url, headers=headers, json={"version": "2.0.0"})

    assert switched.status_code == 200, switched.text
    assert switched.json()["plugin_status"]["state"] == "ok"
    assert _read_record(paths, "2.0.0")["trigger"] == "activate"
    assert extension.admitted == ["2.0.0"]

    unsafe = ontology_dir / "versions" / "1.0.0" / "operations" / "plan_route.md"
    unsafe.write_text(_operation("plan_route", extra=SECURITY_MARKER), encoding="utf-8")
    rejected = client.put(url, headers=headers, json={"version": "1.0.0"})

    assert rejected.status_code == 400
    assert rejected.json()["error_code"] == "synthetic_unsafe"
    manifest = yaml.safe_load((ontology_dir / "manifest.yaml").read_text(encoding="utf-8"))
    assert manifest["active_version"] == "2.0.0"


def test_enable_admits_only_when_turning_on(tmp_path, monkeypatch, extension):
    paths, _ontology_dir = _install_package(tmp_path, monkeypatch, enabled=False)
    client, headers = _build_test_client(tmp_path)
    url = "/agentic/ontologies/{}/status".format(PACKAGE_ID)

    enabled = client.put(url, headers=headers, json={"enabled": True})
    enabled_again = client.put(url, headers=headers, json={"enabled": True})
    disabled = client.put(url, headers=headers, json={"enabled": False})

    assert [response.status_code for response in (enabled, enabled_again, disabled)] == [200, 200, 200]
    assert enabled.json()["plugin_status"]["state"] == "ok"
    assert _read_record(paths)["trigger"] == "enable"
    assert extension.admitted == ["1.0.0"]


def test_enable_rejects_unsafe_content_and_stays_disabled(tmp_path, monkeypatch, extension):
    _paths, ontology_dir = _install_package(tmp_path, monkeypatch, enabled=False)
    unsafe = ontology_dir / "versions" / "1.0.0" / "operations" / "plan_route.md"
    unsafe.write_text(_operation("plan_route", extra=SECURITY_MARKER), encoding="utf-8")
    client, headers = _build_test_client(tmp_path)

    response = client.put("/agentic/ontologies/{}/status".format(PACKAGE_ID), headers=headers, json={"enabled": True})

    assert response.status_code == 400
    assert response.json()["error_code"] == "synthetic_unsafe"
    manifest = yaml.safe_load((ontology_dir / "manifest.yaml").read_text(encoding="utf-8"))
    assert manifest["enabled"] is False


@pytest.mark.usefixtures("extension")
def test_enable_still_rejects_after_preflight_recorded_the_rejection(tmp_path, monkeypatch):
    _paths, ontology_dir = _install_package(tmp_path, monkeypatch, enabled=False)
    version_dir = ontology_dir / "versions" / "1.0.0"
    (version_dir / "operations" / "plan_route.md").write_text(
        _operation("plan_route", extra=SECURITY_MARKER),
        encoding="utf-8",
    )
    # A preflight (non-rejecting admission point) records the rejection first.
    plugin_admission.ensure_fresh_admission(
        workspace_id=WORKSPACE_ID,
        ontology_id=PACKAGE_ID,
        version="1.0.0",
        version_dir=version_dir,
        trigger="preflight",
        reject_security=False,
    )
    client, headers = _build_test_client(tmp_path)

    response = client.put("/agentic/ontologies/{}/status".format(PACKAGE_ID), headers=headers, json={"enabled": True})

    assert response.status_code == 400
    assert response.json()["error_code"] == "synthetic_unsafe"
    manifest = yaml.safe_load((ontology_dir / "manifest.yaml").read_text(encoding="utf-8"))
    assert manifest["enabled"] is False


# Delete and list ---------------------------------------------------------------------------


def test_deletes_remove_admission_records(tmp_path, monkeypatch, extension):
    paths, ontology_dir = _install_package(tmp_path, monkeypatch, versions=("1.0.0", "2.0.0"))
    for version in ("1.0.0", "2.0.0"):
        plugin_admission.record_admission(
            workspace_id=WORKSPACE_ID,
            ontology_id=PACKAGE_ID,
            version=version,
            version_dir=ontology_dir / "versions" / version,
            trigger="import",
        )
    client, headers = _build_test_client(tmp_path)

    deleted_version = client.delete("/agentic/ontologies/{}/versions/2.0.0".format(PACKAGE_ID), headers=headers)
    assert deleted_version.status_code == 200, deleted_version.text
    assert _record_path(paths, "1.0.0").exists()
    assert not _record_path(paths, "2.0.0").exists()

    deleted = client.delete("/agentic/ontologies/{}".format(PACKAGE_ID), headers=headers)
    assert deleted.status_code == 200, deleted.text
    assert not (paths.runtime_dir / "plugin-admission" / PACKAGE_ID).exists()


def test_list_reports_plugin_status_without_running_admission(tmp_path, monkeypatch, extension):
    _paths, ontology_dir = _install_package(tmp_path, monkeypatch, keys=("plan_route", "broken_route"))
    client, headers = _build_test_client(tmp_path)

    pending = _plugin_status(client, headers)
    assert (pending["state"], pending["reason_code"], pending["reason"]) == ("pending", "pending", "插件校验待执行")

    plugin_admission.record_admission(
        workspace_id=WORKSPACE_ID,
        ontology_id=PACKAGE_ID,
        version="1.0.0",
        version_dir=ontology_dir / "versions" / "1.0.0",
        trigger="import",
    )
    admitted = len(extension.admitted)
    partial = _plugin_status(client, headers)
    assert (partial["state"], partial["reason_code"]) == ("partial", "contract_invalid")

    previous = install_plugin_registry(PluginRegistry())
    try:
        unregistered = _plugin_status(client, headers)
    finally:
        install_plugin_registry(previous)
    assert (unregistered["state"], unregistered["reason_code"]) == ("unavailable", "capability_not_registered")
    assert len(extension.admitted) == admitted
