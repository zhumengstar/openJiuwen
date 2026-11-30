# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Per-operation solver package admission: contract problems vs unsafe content."""

from __future__ import annotations

import json
from pathlib import Path
from types import SimpleNamespace

import pytest
import yaml
from plugin_api.contracts import OperationReadiness, PackageSecurityError
from test_solver_capability_catalog import _write_solver_package

SECOND_OPERATION = """---
resource: operation
key: solve_detour
title: Solve detour
execution:
  mode: solver_workflow
  decision_model: detour_choice
---
Solve the synthetic detour problem.
"""


def _extension():
    from solver_coordination.plugin import SolverPackageExtension

    return SolverPackageExtension()


def _write_two_operation_package(root: Path) -> dict:
    """``solve_route`` plus ``solve_detour`` with its own decision model."""

    manifest = _write_solver_package(root)
    (root / "decision-models" / "detour-choice.yaml").write_text(
        "kind: decision-model\nid: detour_choice\nvariables: [detour_a]\n",
        encoding="utf-8",
    )
    (root / "schemas" / "detour-input.schema.json").write_text(
        json.dumps({"type": "object", "properties": {"stop": {"type": "string"}}, "additionalProperties": False}),
        encoding="utf-8",
    )
    manifest["capabilities"]["decision_models"].append(
        {
            "id": "detour_choice",
            "entry": "decision-models/detour-choice.yaml",
            "input_schema": "schemas/detour-input.schema.json",
            "result_schema": "schemas/solver-result.schema.json",
            "engine_requirements": {"problem_family": "binary_ordered_route.v1"},
        }
    )
    (root / "operations" / "solve-detour.md").write_text(SECOND_OPERATION, encoding="utf-8")
    _save_manifest(root, manifest)
    return manifest


def _save_manifest(root: Path, manifest: dict) -> None:
    (root / "manifest.yaml").write_text(yaml.safe_dump(manifest, sort_keys=False), encoding="utf-8")


def _statuses(result) -> dict:
    statuses = {}
    for operation in result.operations:
        statuses[operation.operation_key] = (operation.status, operation.error_code)
    return statuses


def _message(result, key: str) -> str:
    for operation in result.operations:
        if operation.operation_key == key:
            return operation.message
    raise AssertionError("operation {} was not reported".format(key))


def test_a_valid_package_admits_every_solver_operation(tmp_path):
    manifest = _write_two_operation_package(tmp_path)

    result = _extension().admit(tmp_path, manifest)

    assert result.extension_id == "solver"
    assert result.validator_version == "solver-admission/1"
    assert _statuses(result) == {"solve_detour": ("available", ""), "solve_route": ("available", "")}
    assert result.package_issues == ()


@pytest.mark.parametrize(
    ("mutate", "expected"),
    [
        ("missing_sidecar", "Input schema file is missing"),
        ("unknown_model", "Decision model is not declared"),
        ("missing_problem_family", "problem family is missing"),
        ("loose_input_schema", "strict object schema"),
        ("forbidden_input_field", "strict object schema"),
        ("remote_reference", "non-local JSON Schema"),
        ("malformed_schema", "Input schema is malformed"),
        ("non_finite_bound", "Input schema is not canonical"),
    ],
)
def test_one_contract_invalid_operation_leaves_the_other_available(tmp_path, mutate, expected):
    manifest = _write_two_operation_package(tmp_path)
    detour_schema = tmp_path / "schemas" / "detour-input.schema.json"
    detour_model = manifest["capabilities"]["decision_models"][1]
    if mutate == "missing_sidecar":
        detour_schema.unlink()
    elif mutate == "unknown_model":
        detour_model["id"] = "renamed_model"
    elif mutate == "missing_problem_family":
        detour_model["engine_requirements"] = {"capabilities": []}
    elif mutate == "loose_input_schema":
        detour_schema.write_text(json.dumps({"type": "object"}), encoding="utf-8")
    elif mutate == "forbidden_input_field":
        detour_schema.write_text(
            json.dumps(
                {"type": "object", "properties": {"credential_ref": {"type": "string"}}, "additionalProperties": False}
            ),
            encoding="utf-8",
        )
    elif mutate == "remote_reference":
        detour_schema.write_text(
            json.dumps(
                {
                    "type": "object",
                    "properties": {"stop": {"$ref": "https://schemas.example.com/stop.json"}},
                    "additionalProperties": False,
                }
            ),
            encoding="utf-8",
        )
    elif mutate == "non_finite_bound":
        # json.loads accepts 1e999 (infinity); the schema digest refuses it.
        detour_schema.write_text(
            '{"type": "object", "properties": {"stop": {"type": "number", "maximum": 1e999}},'
            ' "additionalProperties": false}',
            encoding="utf-8",
        )
    else:
        detour_schema.write_text("{not json", encoding="utf-8")
    _save_manifest(tmp_path, manifest)

    result = _extension().admit(tmp_path, manifest)

    statuses = _statuses(result)
    assert statuses["solve_route"] == ("available", "")
    assert statuses["solve_detour"] == ("contract_invalid", "solver_contract_invalid")
    assert expected in _message(result, "solve_detour")
    assert str(tmp_path) not in _message(result, "solve_detour")


def test_unsafe_sidecar_rejects_the_revision_even_when_its_operation_is_contract_invalid(tmp_path):
    manifest = _write_two_operation_package(tmp_path)
    # The detour model carries runtime binding data, and the same operation
    # also has an earlier contract problem (its input schema is missing).
    (tmp_path / "decision-models" / "detour-choice.yaml").write_text(
        "kind: decision-model\nid: detour_choice\nservice_endpoint: https://solver.example.com\n",
        encoding="utf-8",
    )
    (tmp_path / "schemas" / "detour-input.schema.json").unlink()

    with pytest.raises(PackageSecurityError):
        _extension().admit(tmp_path, manifest)


def test_keyless_and_duplicate_operations_are_reported_like_the_host_keys_them(tmp_path):
    manifest = _write_two_operation_package(tmp_path)
    (tmp_path / "operations" / "keyless-plan.md").write_text(
        SECOND_OPERATION.replace("key: solve_detour\n", ""),
        encoding="utf-8",
    )
    (tmp_path / "operations" / "solve-detour-copy.md").write_text(SECOND_OPERATION, encoding="utf-8")

    result = _extension().admit(tmp_path, manifest)

    statuses = _statuses(result)
    assert statuses["keyless-plan"] == ("contract_invalid", "solver_contract_invalid")
    assert "has no key" in _message(result, "keyless-plan")
    assert statuses["solve_detour"] == ("contract_invalid", "solver_contract_invalid")
    assert "Duplicate solver operation key" in _message(result, "solve_detour")
    assert statuses["solve_route"] == ("available", "")


def test_card_name_collision_invalidates_both_operations(tmp_path, monkeypatch):
    from solver_coordination.agent_tools import solver as solver_tools

    manifest = _write_two_operation_package(tmp_path)

    def colliding_specs(capabilities, **_kwargs):
        return (SimpleNamespace(name="solve_same_deadbeef"),)

    monkeypatch.setattr(solver_tools, "build_solver_tool_specs", colliding_specs)

    result = _extension().admit(tmp_path, manifest)

    assert _statuses(result) == {
        "solve_detour": ("contract_invalid", "solver_contract_invalid"),
        "solve_route": ("contract_invalid", "solver_contract_invalid"),
    }
    assert "name collides" in _message(result, "solve_route")


def test_package_level_contract_problem_marks_every_solver_operation(tmp_path):
    manifest = _write_two_operation_package(tmp_path)
    manifest["solver_operations"] = {"not": "a list"}
    _save_manifest(tmp_path, manifest)

    result = _extension().admit(tmp_path, manifest)

    assert len(result.package_issues) == 1
    assert result.package_issues[0].code == "solver_contract_invalid"
    assert set(result.package_issues[0].operation_keys) == {"solve_detour", "solve_route"}
    assert set(_statuses(result).values()) == {("contract_invalid", "solver_contract_invalid")}


@pytest.mark.parametrize(
    "mutate",
    ["sidecar_runtime_field", "manifest_model_runtime_field", "path_escape"],
)
def test_unsafe_content_raises_package_security_error(tmp_path, mutate):
    manifest = _write_two_operation_package(tmp_path)
    if mutate == "sidecar_runtime_field":
        (tmp_path / "schemas" / "detour-input.schema.json").write_text(
            json.dumps({"type": "object", "x-runtime": {"endpoint": "https://solver.example.net/solve"}}),
            encoding="utf-8",
        )
    elif mutate == "manifest_model_runtime_field":
        manifest["capabilities"]["decision_models"][1]["runtime_binding"] = {"platform": "synthetic"}
    else:
        manifest["capabilities"]["decision_models"][1]["input_schema"] = "../outside.json"

    with pytest.raises(PackageSecurityError) as exc_info:
        _extension().admit(tmp_path, manifest)

    assert exc_info.value.code == "solver_package_unsafe"


def test_catalog_and_projections_list_only_available_operations(tmp_path):
    from solver_coordination.capability_catalog import (
        SolverContractError,
        load_solver_capability_catalog,
        load_solver_summary_catalog,
    )

    manifest = _write_two_operation_package(tmp_path)
    baseline = load_solver_capability_catalog(tmp_path, manifest)
    route_digest = {record.operation_key: record.package_digest for record in baseline}["solve_route"]
    manifest["capabilities"]["decision_models"][1]["id"] = "renamed_model"

    records = load_solver_capability_catalog(tmp_path, manifest)
    summary = load_solver_summary_catalog(tmp_path, manifest)
    catalog = _extension().catalog(tmp_path, manifest, package_revision="1.0.0")

    assert [record.operation_key for record in records] == ["solve_route"]
    assert [entry["operation_key"] for entry in summary] == ["solve_route"]
    assert [entry["operation_key"] for entry in catalog] == ["solve_route"]
    # The package digest covers the available operations only.
    assert records[0].package_digest != route_digest
    single = tmp_path / "single"
    single.mkdir()
    single_manifest = _write_solver_package(single)
    assert load_solver_capability_catalog(single, single_manifest)[0].package_digest == records[0].package_digest
    with pytest.raises(SolverContractError, match="Decision model is not declared"):
        load_solver_capability_catalog(tmp_path, manifest, strict=True)


def test_projections_omit_solver_sections_for_unsafe_revisions(tmp_path):
    manifest = _write_two_operation_package(tmp_path)
    (tmp_path / "presentations" / "solver-result.yaml").write_text("token: synthetic\n", encoding="utf-8")

    projections = _extension().projections(
        tmp_path,
        manifest,
        package_revision="1.0.0",
        include_summary=True,
        include_catalog=True,
    )

    assert projections == {}


def test_operation_readiness_maps_workspace_readiness_to_available_operations(tmp_path, monkeypatch):
    from solver_coordination import readiness

    manifest = _write_two_operation_package(tmp_path)
    manifest["capabilities"]["decision_models"][1]["id"] = "renamed_model"
    admission = _extension().admit(tmp_path, manifest)
    calls = []
    not_ready = OperationReadiness(False, "solver_binding_not_configured", "工作区尚未登记求解服务")

    def workspace_readiness(workspace_id):
        calls.append(workspace_id)
        return not_ready

    monkeypatch.setattr(readiness, "current_workspace_readiness", workspace_readiness)

    result = _extension().operation_readiness(
        workspace_id="workspace-synthetic",
        package_id="knowledge-package-demo",
        package_revision="1.0.0",
        admission=admission,
    )

    assert result == {"solve_route": not_ready}
    assert calls == ["workspace-synthetic"]


def test_import_of_a_package_with_one_contract_invalid_operation_succeeds(tmp_path):
    from ontology.package_import import normalize_imported_package
    from plugin_api.extensions import PluginRegistry, install_plugin_registry
    from solver_coordination.plugin import SolverRuntimePlugin

    source = tmp_path / "source"
    source.mkdir()
    manifest = _write_two_operation_package(source)
    manifest["capabilities"]["decision_models"][1]["id"] = "renamed_model"
    _save_manifest(source, manifest)
    previous = install_plugin_registry(PluginRegistry([SolverRuntimePlugin()]))
    try:
        result = normalize_imported_package(source, tmp_path / "normalized")
    finally:
        install_plugin_registry(previous)

    unavailable = result.admission.unavailable_operations()
    assert list(unavailable) == ["solve_detour"]
    assert unavailable["solve_detour"]["error_code"] == "solver_contract_invalid"
    assert (tmp_path / "normalized" / "operations" / "solve-detour.md").is_file()
