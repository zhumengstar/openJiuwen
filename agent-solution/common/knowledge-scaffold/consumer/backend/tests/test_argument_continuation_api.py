# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Canonical HTTP admission tests with synthetic identities and durable turns."""

import asyncio

import pytest

from agent.runtime.contracts import RuntimeResult
from internal_access import internal
import test_canonical_run_api as contracts
import test_acp_routes as acp_contracts
import test_session_routes as session_contracts


def test_recovery_with_different_request_keys_reuses_active_successor(monkeypatch, tmp_path):
    async def scenario():
        app, harness = internal(contracts).install_harness(monkeypatch, tmp_path)
        store = harness.execution_store
        source, _ = store.create_turn_for_run(session_id="session_recovery", user_request="synthetic task")
        store.fail_turn("session_recovery", source["turn_id"], error="synthetic failure", run_id=source["run_id"])
        payload = {"request": "继续执行", "session_id": "session_recovery",
                   "continuation": {"mode": "recover", "source_run_id": source["run_id"]}}
        async with await internal(contracts).client_for(app) as client:
            first = await client.post("/agentic/runs", json=payload, headers={"Idempotency-Key": "recovery_one"})
            assert first.status_code == 202, first.text
            second = await client.post("/agentic/runs", json=payload, headers={"Idempotency-Key": "recovery_two"})
            assert second.status_code == 200, second.text
            assert first.json()["run_id"] == second.json()["run_id"]
            assert harness.manager.task_start_count == 1
            assert harness.manager.started_contexts[0].continuation == payload["continuation"]
    asyncio.run(scenario())


@pytest.mark.parametrize("path", ["/acp/runs", "/acp/runs/execute_stream"])
@pytest.mark.parametrize("placement", ["top", "context"])
def test_acp_explicit_continuation_is_rejected_instead_of_ignored(monkeypatch, tmp_path, path, placement):
    from fastapi.testclient import TestClient
    from persistence.execution_store import ExecutionStore

    store = ExecutionStore(str(tmp_path / "executions"))
    manager = internal(acp_contracts).Manager()

    async def resolve_stores(*_args):
        return object(), store

    monkeypatch.setattr(acp_contracts.acp_server, "_stores", resolve_stores)
    payload = {"messages": [{"role": "user", "parts": [{"type": "text", "content": "synthetic request"}]}],
               "context": {"session_id": "session_demo"}}
    target = payload if placement == "top" else payload["context"]
    target["continuation"] = {"mode": "rerun", "source_run_id": "run_demo"}
    response = TestClient(internal(acp_contracts).app(store, manager)).post(path, json=payload)
    assert response.status_code in {400, 409}
    assert "canonical Run API" in response.json()["detail"]
    assert not manager.snapshots


@pytest.mark.parametrize("extra,status", [
    ({"continuation": {"mode": "rerun", "source_run_id": "run_demo", "trusted_evidence": {}}}, 400),
    ({"continuation": {"mode": "recover", "source_run_id": "run_unavailable"}}, 409),
    ({"continuation": {"mode": "rerun", "source_run_id": "run_demo"}, "interaction_response": {}}, 409),
])
def test_bad_continuation_requests_do_not_start_runs(monkeypatch, tmp_path, extra, status):
    async def scenario():
        app, harness = internal(contracts).install_harness(monkeypatch, tmp_path)
        async with await internal(contracts).client_for(app) as client:
            result = await client.post("/agentic/runs", json={
                "request": "synthetic task", "session_id": "session_bad_continuation", **extra,
            }, headers={"Idempotency-Key": "request_demo"})
            assert result.status_code == status, result.text
            assert harness.manager.task_start_count == 0
    asyncio.run(scenario())


def test_request_fingerprint_preserves_legacy_and_distinguishes_sources():
    fingerprint = internal(contracts.workflows).request_fingerprint
    common = {"username": "operator_a", "workspace_id": "workspace_demo", "session_id": "session_demo"}
    old = {"request": "synthetic request"}
    assert fingerprint(**common, data=old) == fingerprint(**common, data={**old, "continuation": None})
    new = {**old, "continuation": {"mode": "rerun", "source_run_id": "run_source_a"}}
    other = {**old, "continuation": {"mode": "rerun", "source_run_id": "run_source_b"}}
    assert fingerprint(**common, data=new) != fingerprint(**common, data=other)
    assert fingerprint(**common, data=new) != fingerprint(**common, data=old)


def test_session_turn_response_never_exports_internal_argument_sources(monkeypatch, tmp_path):
    helpers = internal(session_contracts)
    client, headers = helpers.build_test_client(tmp_path, monkeypatch)
    chat_store = helpers.FakeChatStore(helpers.FakeSession("session_demo"))
    private = {"argument_checkpoint": {"evidence": {"records": [{"device_id": "device_synthetic_hidden"}]}},
               "argument_continuation": {"source_run_id": "run_demo"},
               "recovery_consumed_by_run_id": "run_successor"}
    store = helpers.FakeExecutionStore([{"turn_id": 1, "status": "success", **private}])
    monkeypatch.setattr("api.routes.sessions._get_user_stores", lambda: (chat_store, store))
    response = client.get("/agentic/sessions/session_demo/turns", headers=headers)
    assert response.status_code == 200
    assert response.json() == {"turns": [{"turn_id": 1, "status": "success"}], "count": 1}
    assert "device_synthetic_hidden" not in response.text


def test_sync_rerun_passes_reference_and_rejects_unsupported_recovery(monkeypatch, tmp_path):
    async def scenario():
        app, harness = internal(contracts).install_harness(monkeypatch, tmp_path)
        harness.manager.completion_result = RuntimeResult(status="completed", content="synthetic result")
        async with await internal(contracts).client_for(app) as client:
            payload = {"request": "按相同参数重新计算", "session_id": "session_sync_continuation",
                       "continuation": {"mode": "rerun", "source_run_id": "run_synthetic_source"}}
            response = await client.post("/agentic/runs/sync", json=payload)
            assert response.status_code == 200, response.text
            assert harness.manager.started_contexts[0].continuation == payload["continuation"]
            payload["continuation"]["mode"] = "recover"
            response = await client.post("/agentic/runs/sync", json=payload)
            assert response.status_code == 400
            assert harness.manager.task_start_count == 1
    asyncio.run(scenario())
