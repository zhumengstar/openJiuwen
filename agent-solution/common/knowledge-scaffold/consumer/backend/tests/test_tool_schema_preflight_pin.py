# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Regression tests for request-admitted dynamic tool products."""

from __future__ import annotations

import asyncio
from types import SimpleNamespace

import agent.runtime.preflight as preflight_module
import agent.tools.execute_script as execute_script_module
import agent.tools.registry as tool_registry
from agent.core.shared.tool_context import (
    build_tool_context,
    ontology_preflight_tool_context,
)
from agent.runtime.contracts import RunPreflightSnapshot
from agent.tools.base import ToolInvocation
from agent.tools.executor import aexecute_tool_batch
from backend_synthetic_credentials import synthetic_secret
from internal_access import internal

WORKSPACE_ID = "workspace-admitted"
ONTOLOGY_ID = "ontology-admitted"
ONTOLOGY_VERSION = "1.2.3"
OPERATION_KEY = "optimize-admitted-route"
CONTRACT_DIGEST = "sha256:" + "a" * 64


def _execute_script_schema():
    return execute_script_module.build_execute_script_tool_schema_from_catalog(
        ontology_ids=(ONTOLOGY_ID,),
        script_catalog=(
            {
                "operation_key": OPERATION_KEY,
                "parameters": (
                    {
                        "name": "batch_count",
                        "type": "integer",
                        "required": True,
                    },
                ),
            },
        ),
    )


def _solver_capability(*, package_id: str = ONTOLOGY_ID):
    return {
        "package_id": package_id,
        "package_revision": ONTOLOGY_VERSION,
        "operation_key": OPERATION_KEY,
        "decision_model_id": "model-admitted",
        "problem_family": "synthetic.v1",
        "input_schema": {
            "type": "object",
            "properties": {
                "batch_count": {"type": "integer", "minimum": 1},
            },
            "required": ["batch_count"],
            "additionalProperties": False,
        },
        "result_schema": {"type": "object"},
        "contract_digest": CONTRACT_DIGEST,
        "validator_revision": "validator-admitted",
        "enabled": True,
    }


def _snapshot():
    return RunPreflightSnapshot(
        workspace_id=WORKSPACE_ID,
        workspace_config_generation=1,
        system_config_generation=2,
        ontology_id=ONTOLOGY_ID,
        ontology_version=ONTOLOGY_VERSION,
        mutation_revision=3,
        ontology_manifest={
            "id": ONTOLOGY_ID,
            "version": ONTOLOGY_VERSION,
            "ontology_dir": "C:/synthetic/admitted-package",
        },
        execute_script_tool_schema=_execute_script_schema(),
        solver_capabilities=(_solver_capability(),),
        model_profile={
            "id": "profile-secret",
            "api_key": synthetic_secret("tool_schema_preflight_pin-credential-01"),
        },
    )


def _state():
    return {
        "workspace_id": WORKSPACE_ID,
        "run_id": "run-admitted",
        "session_id": "session-admitted",
        "current_turn_id": 1,
        "user_id": "user-admitted",
        "messages": [],
        "user_context": {
            "selected_ontology_id": ONTOLOGY_ID,
            "selected_ontology_version": ONTOLOGY_VERSION,
            "agent_mode": "quick",
        },
    }


def _fail_live_read(*_args, **_kwargs):
    raise AssertionError("admitted tool products must not read the live package")


def _patch_live_package_reads_to_fail(monkeypatch):
    monkeypatch.setattr(
        execute_script_module.OntologyRegistry,
        "discover_ontologies",
        _fail_live_read,
    )
    monkeypatch.setattr(
        execute_script_module,
        "load_script_catalog",
        _fail_live_read,
    )
    monkeypatch.setattr(
        execute_script_module,
        "get_ontology_manifest",
        _fail_live_read,
    )
    monkeypatch.setattr(
        "ontology.ontology_catalog.build_root_payload",
        _fail_live_read,
    )
    monkeypatch.setattr(
        "ontology.ontology_catalog.get_ontology_manifest",
        _fail_live_read,
    )


def test_pure_execute_schema_builder_does_not_mutate_admitted_catalog():
    catalog = [
        {
            "operation_key": OPERATION_KEY,
            "parameters": [{"name": "batch_count", "type": "integer", "required": True}],
        }
    ]

    schema = execute_script_module.build_execute_script_tool_schema_from_catalog(
        ontology_ids=(ONTOLOGY_ID,),
        script_catalog=catalog,
    )
    schema["function"]["parameters"]["properties"]["operation_key"]["enum"].append("mutated")

    assert catalog == [
        {
            "operation_key": OPERATION_KEY,
            "parameters": [{"name": "batch_count", "type": "integer", "required": True}],
        }
    ]


def test_default_preflight_package_loader_freezes_dynamic_tool_products(
    monkeypatch,
    tmp_path,
):
    script_path = tmp_path / "run.py"
    script_path.write_text("print('admitted')\n", encoding="utf-8")
    manifest = SimpleNamespace(
        id=ONTOLOGY_ID,
        version=ONTOLOGY_VERSION,
        ontology_dir=str(tmp_path),
    )
    root_payload = {
        "script_catalog": [
            {
                "operation_key": OPERATION_KEY,
                "parameters": [
                    {
                        "name": "batch_count",
                        "type": "integer",
                        "required": True,
                    }
                ],
            },
            {
                "operation_key": "unsafe-operation",
                "parameters": [
                    {"name": "unsafe_value", "type": "string"},
                ],
            },
        ],
        "solver_catalog": [_solver_capability()],
    }
    monkeypatch.setattr(
        "ontology.ontology_catalog.build_root_payload",
        lambda **_kwargs: root_payload,
    )
    monkeypatch.setattr(
        "ontology.ontology_catalog.load_script_catalog",
        lambda _root: [
            {
                "operation_key": OPERATION_KEY,
                "_is_bound_operation": True,
                "_script_path": "run.py",
            },
            {
                "operation_key": "unsafe-operation",
                "_is_bound_operation": True,
                "_script_path": "missing.py",
            },
        ],
    )
    monkeypatch.setattr(
        "ontology.ontology_catalog.resolve_ontology_script_path",
        lambda _root, path: script_path if path == "run.py" else None,
    )
    monkeypatch.setattr(
        "ontology.ontologies.build_selected_ontology_preload_context_from_manifest",
        lambda *_args, **_kwargs: "admitted context",
    )
    monkeypatch.setattr(
        "ontology.ontologies.build_selected_ontology_preload_records_from_manifest",
        lambda *_args, **_kwargs: (),
    )
    monkeypatch.setattr(
        "ontology.view_cache.build_package_revision_source_signature",
        lambda _root: ("stable-signature",),
    )
    monkeypatch.setattr(
        "ontology.view_cache.build_package_content_revision",
        lambda _root: "sha256:" + "b" * 64,
    )

    product = internal(preflight_module).default_package_loader(manifest, WORKSPACE_ID)

    assert product["execute_script_tool_schema"]["function"]["parameters"]["properties"]["operation_key"]["enum"] == [
        OPERATION_KEY
    ]
    assert product["solver_capabilities"] == (_solver_capability(),)
    assert product["script_bindings"][OPERATION_KEY]["_expected_script_path"] == str(script_path.resolve())


def test_execute_script_executor_validation_uses_frozen_schema_without_live_read(
    monkeypatch,
):
    handler_calls = []
    _patch_live_package_reads_to_fail(monkeypatch)
    monkeypatch.setattr(
        execute_script_module,
        "handle_execute_script",
        lambda **kwargs: handler_calls.append(kwargs) or "executed",
    )

    async def exercise():
        with ontology_preflight_tool_context(_snapshot()):
            context = build_tool_context(
                _state(),
                memory_manager=None,
                agent_config=SimpleNamespace(
                    tool_timeout_seconds=5,
                    execute_script_timeout=5,
                    parallel_default_max_workers=1,
                ),
                caller="main",
                agent_iteration=1,
                workspace_id=WORKSPACE_ID,
                project_root=None,
            )
            invalid = await aexecute_tool_batch(
                [
                    ToolInvocation(
                        id="script-invalid",
                        name="execute_script",
                        arguments={
                            "ontology_id": ONTOLOGY_ID,
                            "operation_key": OPERATION_KEY,
                            "arguments": {
                                "batch_count": 2,
                                "live_only": True,
                            },
                        },
                    )
                ],
                context,
            )
            valid = await aexecute_tool_batch(
                [
                    ToolInvocation(
                        id="script-valid",
                        name="execute_script",
                        arguments={
                            "ontology_id": ONTOLOGY_ID,
                            "operation_key": OPERATION_KEY,
                            "arguments": {"batch_count": 2},
                        },
                    )
                ],
                context,
            )
            return invalid, valid

    invalid, valid = asyncio.run(exercise())

    assert len(handler_calls) == 1
    assert handler_calls[0]["operation_key"] == OPERATION_KEY
    assert "unexpected field" in invalid.messages[0]["content"]
    assert valid.messages[0]["content"] == "executed"


def test_matching_snapshot_with_missing_schema_fails_closed_without_live_read(
    monkeypatch,
):
    snapshot = RunPreflightSnapshot(
        workspace_id=WORKSPACE_ID,
        workspace_config_generation=1,
        system_config_generation=2,
        ontology_id=ONTOLOGY_ID,
        ontology_version=ONTOLOGY_VERSION,
        mutation_revision=3,
        ontology_manifest={"id": ONTOLOGY_ID, "version": ONTOLOGY_VERSION},
    )
    monkeypatch.setattr(
        tool_registry,
        "build_execute_script_tool_schema",
        _fail_live_read,
    )

    with ontology_preflight_tool_context(snapshot):
        schema = tool_registry.get_tool_schema_for_context(
            tool_registry.TOOL_SPECS["execute_script"],
            selected_ontology_id=ONTOLOGY_ID,
            selected_ontology_version=ONTOLOGY_VERSION,
            workspace_id=WORKSPACE_ID,
        )

    operation_schema = schema["function"]["parameters"]["properties"]["operation_key"]
    assert "enum" not in operation_schema


def test_mismatched_state_tool_context_does_not_receive_private_products():
    state = _state()
    state["user_context"] = {
        **state["user_context"],
        "selected_ontology_id": "different-ontology",
    }

    with ontology_preflight_tool_context(_snapshot()):
        context = build_tool_context(
            state,
            memory_manager=None,
            agent_config=SimpleNamespace(execute_script_timeout=5),
            caller="main",
            agent_iteration=1,
            workspace_id=WORKSPACE_ID,
            project_root=None,
        )

    assert context.preflight_ontology_manifest is None
    assert context.preflight_ontology_script_bindings is None
    assert context.preflight_execute_script_tool_schema is None
    assert context.preflight_solver_capabilities is None
