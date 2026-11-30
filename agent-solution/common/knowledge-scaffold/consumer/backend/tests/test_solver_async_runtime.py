# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
from __future__ import annotations

import asyncio
from operator import getitem
from types import SimpleNamespace

from agent.core.jiuwen.tools import CurrentRuntimeToolAdapter
from agent.runtime.contracts import RunPreflightSnapshot, RuntimeInvocationContext
from agent.runtime.jiuwen import JiuwenAsyncAgentRuntime
from agent.tools.base import ToolBatchResult
from backend_synthetic_credentials import synthetic_secret
from internal_access import internal


_SOLVER_TOOL_NAME = "solve_synthetic_route_aaaaaaaa"


def _context(
    run_id: str,
    *,
    query: str = "solve synthetic route plan",
    history_messages: list[dict] | None = None,
) -> RuntimeInvocationContext:
    return RuntimeInvocationContext(
        run_id=run_id,
        session_id="session-solver",
        turn_id=1,
        workspace_id="workspace-solver",
        username="operator-solver",
        query=query,
        arguments={
            "selected_ontology_id": "ontology-solver",
            "selected_ontology_version": "2.1.0",
        },
        history_messages=history_messages or [],
    )


def test_native_runtime_seeds_exact_preflight_products():
    snapshot = RunPreflightSnapshot(
        workspace_id="workspace-solver",
        workspace_config_generation=1,
        system_config_generation=2,
        ontology_id="ontology-solver",
        ontology_version="2.1.0",
        mutation_revision=3,
        ontology_manifest={
            "id": "ontology-solver",
            "version": "2.1.0",
            "ontology_dir": "C:/synthetic/ontology-solver",
        },
        root_payload={"operations_catalog": [], "solver_catalog": []},
        selected_ontology_context="<Selected-Ontology />",
        preload_records=(
            {
                "path": "ontologies/ontology-solver/index.md",
                "normalized_path": "ontologies/ontology-solver/index.md",
                "source": "preload",
                "turn_id": 0,
            },
        ),
        deterministic_candidate=False,
    )
    context = _context("run-preflight-products").model_copy(update={"preflight_snapshot": snapshot})

    state = internal(JiuwenAsyncAgentRuntime).build_engine_state(context)

    assert state["_selected_ontology_context_cache"] == "<Selected-Ontology />"
    assert state["_preflight_selected_ontology_preload_records"] == (
        tuple(dict(record) for record in snapshot.preload_records)
    )
    assert state["_preflight_selected_ontology_preload_records"] is not snapshot.preload_records


def test_native_runtime_uses_private_frozen_preflight_model_config(monkeypatch):
    from agent.core.jiuwen_engine import _resolve_jiuwen_llm_config

    current_resolutions = []

    class CurrentRouter:
        agent_config = SimpleNamespace()

        # pylint: disable-next=add-staticmethod-or-classmethod-decorator
        def get_config(self, purpose, profile_id=None, workspace_id=None):
            current_resolutions.append((purpose, profile_id, workspace_id))
            return SimpleNamespace(
                model="current-model",
                api_key=synthetic_secret("solver_async_runtime-credential-01"),
                max_tokens=128,
            )

    monkeypatch.setattr(
        "agent.core.jiuwen_engine.get_llm_router",
        lambda: CurrentRouter(),
    )
    observed = {}

    class Engine:
        def __init__(self, **_kwargs):
            pass

        async def arun(self, state, **_kwargs):
            resolved = _resolve_jiuwen_llm_config(
                state,
                caller="main",
                agent_config=SimpleNamespace(),
            )
            observed["model"] = resolved.model
            observed["api_key"] = resolved.api_key
            observed["state"] = state
            return {**state, "final_output": "frozen profile used"}

    snapshot = RunPreflightSnapshot(
        workspace_id="workspace-solver",
        workspace_config_generation=1,
        system_config_generation=2,
        model_profile={
            "id": "accepted-profile",
            "model_profile_ref": {"scope": "global", "id": "accepted-profile"},
            "provider": "openai_compatible",
            "base_url": "https://synthetic.example.net/v1",
            "model": "frozen-model",
            "api_key": synthetic_secret("solver_async_runtime-credential-02"),
            "timeout": 30,
            "max_tokens": 256,
            "temperature": 0.1,
        },
        deterministic_candidate=False,
    )
    context = _context("run-frozen-profile").model_copy(
        update={
            "arguments": None,
            "model_profile_id": "accepted-profile",
            "model_profile_ref": {"scope": "global", "id": "accepted-profile"},
            "preflight_snapshot": snapshot,
        }
    )

    async def exercise():
        runtime = JiuwenAsyncAgentRuntime(
            agent_config=SimpleNamespace(),
            engine_factory=Engine,
        )
        return [event async for event in runtime.astream(context)]

    events = asyncio.run(exercise())

    assert events[-1].status == "completed"
    assert observed["model"] == "frozen-model"
    assert observed["api_key"] == synthetic_secret("solver_async_runtime-credential-02")
    assert current_resolutions == []
    assert "preflight_snapshot" not in observed["state"]
    assert synthetic_secret("solver_async_runtime-credential-02") not in repr(observed["state"])

    current = _resolve_jiuwen_llm_config(
        {
            "workspace_id": "workspace-solver",
            "user_context": {"model_profile_id": "accepted-profile"},
        },
        caller="main",
        agent_config=SimpleNamespace(),
    )
    assert current.model == "current-model"
    assert len(current_resolutions) == 1


def test_preflight_preload_records_skip_second_package_read(monkeypatch):
    from agent.core.shared.ontology_context import (
        hydrate_selected_ontology_read_documents,
    )

    monkeypatch.setattr(
        "agent.core.shared.ontology_context.build_selected_ontology_preload_records",
        lambda **_kwargs: (_ for _ in ()).throw(AssertionError("preflight records must be reused")),
    )
    monkeypatch.setattr(
        "agent.core.shared.ontology_context._stamp_preload_evidence_context",
        lambda *_args, **_kwargs: None,
    )
    path = "ontologies/ontology-solver/index.md"
    state = {
        "workspace_id": "workspace-solver",
        "current_turn_id": 7,
        "user_context": {
            "selected_ontology_id": "ontology-solver",
            "selected_ontology_version": "2.1.0",
        },
        "_preflight_selected_ontology_preload_records": (
            {
                "path": path,
                "normalized_path": path,
                "source": "preload",
                "turn_id": 0,
            },
        ),
    }

    hydrate_selected_ontology_read_documents(state)

    assert getitem(getitem(getitem(getitem(state, "read_documents"), "by_path"), path), "turn_id") == 7


def test_tool_adapter_awaits_snapshot_before_solver_dispatch():
    order = []
    state = {"run_id": "run-snapshot-order", "messages": [], "results": {}}

    async def snapshot_callback(_snapshot):
        order.append("snapshot-start")
        await asyncio.sleep(0)
        order.append("snapshot-done")

    async def executor(tool_calls, _context):
        order.append("execute")
        call = tool_calls[0]
        return ToolBatchResult(
            messages=[
                {
                    "role": "tool",
                    "content": "done",
                    "tool_call_id": call.id,
                    "name": call.name,
                }
            ]
        )

    async def exercise():
        adapter = CurrentRuntimeToolAdapter(
            tool_name=_SOLVER_TOOL_NAME,
            state=state,
            context_factory=lambda: SimpleNamespace(),
            tool_batch_executor=executor,
            state_snapshot_callback=snapshot_callback,
        )
        return await adapter.invoke({"item_count": 2})

    assert asyncio.run(exercise()) == "done"
    assert order[:3] == ["snapshot-start", "snapshot-done", "execute"]
