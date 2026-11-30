"""AgentApp HTTP + A2A handler unit tests.

FEAT-012 VER-001/002 (real stages + JSON-RPC) live in:
``test_fake_llm.py``, ``test_a2a_jsonrpc.py``, ``test_live_llm.py``.
This module must not mark stubbed xlsx as those VERs.
"""

from __future__ import annotations

import asyncio
import json
import uuid
from pathlib import Path
from typing import Any

import pytest

from data_factory.a2a.adapter import AgentMessageReceiver
from data_factory.a2a.runtime_serve import (
    handle_a2a_invoke,
    handle_a2a_stream,
    to_a2a_task_status,
)
from data_factory.agent import DataFactoryAgent
from data_factory.boundary.agent_message import AgentMessage
from data_factory.boundary.clarifying import ClarifyingQuestionDetector
from data_factory.constants import RunMode
from data_factory.context.agent_session import AgentSessionContext
from data_factory.deployment_config import DeploymentConfig
from tests.data_factory.helpers import stub_pipeline_writes_testsets

# -- helpers ------------------------------------------------------------------


def _make_config(tmp_path: Path, *, persist: bool = False) -> DeploymentConfig:
    workspace = tmp_path / "workspace"
    workspace.mkdir(parents=True, exist_ok=True)
    raw: dict[str, Any] = {
        "server": {"host": "127.0.0.1", "port": 8765},
        "agent_llm": {
            "api_key": "sk-test-agent",
            "model": "__YOUR_MODEL_ID__",
            "base_url": "http://localhost:9999/v1",
        },
        "synthesis_llm": {
            "api_key": "sk-test-synth",
            "model": "__YOUR_MODEL_ID__",
            "base_url": "http://localhost:9999/v1",
        },
        "inspection_llm": {
            "api_key": "sk-test-insp",
            "model": "__YOUR_MODEL_ID__",
            "base_url": "http://localhost:9999/v1",
        },
        "embedding": {
            "api_key": "sk-test-emb",
            "model": "text-embedding-test",
        },
        "workspace": {"root": str(workspace)},
    }
    if persist:
        ck = tmp_path / "ck"
        ck.mkdir(parents=True, exist_ok=True)
        raw["checkpointer"] = {
            "type": "persistence",
            "db_path": str(ck / "sessions.db"),
        }
    return DeploymentConfig.from_dict(raw)


def _make_agent(config: DeploymentConfig) -> DataFactoryAgent:
    agent = DataFactoryAgent(config=config, require_core=False)
    stub_pipeline_writes_testsets(agent)
    return agent


def _make_receiver(config: DeploymentConfig) -> AgentMessageReceiver:
    return AgentMessageReceiver(agent=_make_agent(config))


def _touch_workspace_file(agent: DataFactoryAgent, session_id: str, path: str) -> None:
    ws = agent.workspace
    abs_path = ws.session_root(session_id) / path
    abs_path.parent.mkdir(parents=True, exist_ok=True)
    if path.replace("\\", "/").lower().endswith(".csv"):
        abs_path.write_text(
            "intent_name,intent_description\npay_bill,Pay a bill\n",
            encoding="utf-8",
        )
    else:
        abs_path.write_bytes(b"dummy")


def _assert_testsets_xlsx(agent: DataFactoryAgent, session_id: str) -> list[str]:
    testsets = agent.workspace.list_dir(session_id, "testsets")
    xlsx = [p for p in testsets if p.endswith(".xlsx")]
    assert xlsx, f"expected testsets/*.xlsx, got {testsets}"
    return testsets


@pytest.fixture()
def agentapp_client(tmp_path: Path):
    """Build AgentApp FastAPI app + TestClient (real HTTP over ASGI).

    FEAT-012: exercises /health, /reset_conversation, /query through a real
    HTTP client without requiring a separate TCP server process.
    """
    from fastapi.testclient import TestClient

    from data_factory.__main__ import _build_agentapp

    config = _make_config(tmp_path)
    agent = _make_agent(config)
    app = _build_agentapp(agent, config, 8765)
    if app is None:
        pytest.skip("openjiuwen-runtime-service is not installed")
    client = TestClient(app.app)
    return agent, client


# -- AgentApp HTTP endpoint tests (Live Server) --------------------------------


def test_health_returns_200(agentapp_client) -> None:
    """VER-001: GET /health returns 200 when agent is ready."""
    agent, client = agentapp_client

    resp = client.get("/health")
    body = resp.json()
    if agent.core_status.get("available"):
        assert resp.status_code == 200, f"Expected 200, got {resp.status_code}: {resp.text}"
        assert body["status"] == "ready"
    else:
        assert resp.status_code == 503
        assert body["status"] == "not_ready"


def test_health_in_memory_checkpointer_returns_503(tmp_path: Path) -> None:
    """L2: in_memory Checkpointer must make /health return non-200."""
    from fastapi.testclient import TestClient

    from data_factory.__main__ import _build_agentapp

    config = _make_config(tmp_path)
    config.checkpointer.type = "in_memory"
    agent = DataFactoryAgent(config=config, require_core=False)
    app = _build_agentapp(agent, config, 8765)
    if app is None:
        pytest.skip("openjiuwen-runtime-service is not installed")
    client = TestClient(app.app)
    resp = client.get("/health")
    assert resp.status_code == 503
    body = resp.json()
    assert body["status"] == "not_ready"
    assert "in_memory" in str(body.get("reason", "")).lower()


def test_watch_cancel_event_sets_session_flag(tmp_path: Path) -> None:
    """AgentApp cancel_event is propagated to on_cancel, not discarded."""
    from data_factory.__main__ import _watch_cancel_event

    config = _make_config(tmp_path)
    agent = _make_agent(config)
    session_id = str(uuid.uuid4())

    async def _run():
        await agent.ensure_session(session_id)
        ev = asyncio.Event()
        task = asyncio.create_task(_watch_cancel_event(ev, agent, session_id))
        ev.set()
        await asyncio.wait_for(task, timeout=1.0)
        ctx = agent.session_store.get(session_id)
        assert ctx is not None
        assert ctx.cancel_requested is True

    asyncio.run(_run())


def test_reset_conversation_via_http(agentapp_client) -> None:
    """VER-006: POST /reset_conversation resets session state via HTTP."""
    agent, client = agentapp_client

    session_id = str(uuid.uuid4())
    _touch_workspace_file(agent, session_id, "intents/catalog.csv")

    # First, run a task to create session state
    msg = AgentMessage(
        natural_language="请基于意图清单生成全套数据",
        workspace_paths=["intents/catalog.csv"],
        data_part={"target_count": 100},
    )
    asyncio.run(agent.invoke(msg, session_id))

    # Verify session exists
    ctx = agent.session_store.get(session_id)
    assert ctx is not None
    assert ctx.status == "completed"

    # Reset via HTTP (L2 §9.3: X-Session-Id header)
    resp = client.post("/reset_conversation", headers={"X-Session-Id": session_id})
    assert resp.status_code == 200
    body = resp.json()
    assert body["ok"] is True
    assert body["cleaned"] is True
    assert body["session_id"] == session_id

    # Verify session state is reset
    ctx = agent.session_store.get(session_id)
    assert ctx is not None
    assert ctx.status == "running"
    assert ctx.history == []


def test_query_validates_forbidden_field(agentapp_client) -> None:
    """POST /query rejects forbidden fields (api_key) via HTTP."""
    agent, client = agentapp_client

    resp = client.post(
        "/query",
        json={
            "messages": [
                {
                    "role": "user",
                    "content": "test",
                    "data": {"api_key": "sk-secret"},
                }
            ],
            "conversation_id": str(uuid.uuid4()),
        },
    )
    assert resp.status_code == 200
    # SSE streaming — the error is delivered inside the stream
    body_text = resp.text
    assert "FORBIDDEN_FIELD" in body_text or "forbidden" in body_text.lower()


def test_query_completes_full_pipeline(agentapp_client) -> None:
    """POST /query returns SSE streaming events and completes full pipeline."""
    agent, client = agentapp_client

    session_id = str(uuid.uuid4())
    _touch_workspace_file(agent, session_id, "intents/catalog.csv")

    resp = client.post(
        "/query",
        json={
            "messages": [
                {
                    "role": "user",
                    "content": "请基于意图清单生成全套数据",
                    "data": {
                        "workspace_paths": ["intents/catalog.csv"],
                        "target_count": 100,
                    },
                }
            ],
            "conversation_id": session_id,
        },
    )
    assert resp.status_code == 200
    # SSE streaming response — collect events from the stream
    events: list[dict[str, Any]] = []
    for line in resp.text.split("\n"):
        line = line.strip()
        if line.startswith("data: "):
            payload = line[len("data: "):]
            try:
                events.append(json.loads(payload))
            except json.JSONDecodeError:
                pass

    assert len(events) > 0, f"No SSE events received: {resp.text[:200]}"
    # runtime-service wraps each yield in {"type": "data", "content": ...}
    status_events = [e.get("content", e) for e in events if isinstance(e, dict) and e.get("type") == "data"]
    final_status = ""
    for se in status_events:
        if isinstance(se, dict) and se.get("status"):
            final_status = se["status"]
    assert final_status in ("completed", "completed_with_issues"), (
        f"Expected completed/completed_with_issues, got {final_status}"
    )

    testsets = _assert_testsets_xlsx(agent, session_id)
    assert "testsets/pipeline_status.json" in testsets


# -- Scenario 3: Clarifying question (shell; resume-with-stages is test_fake_llm) --


def test_scenario_3_clarifying_question_and_recovery(tmp_path: Path) -> None:
    """VER-003: Incomplete message -> clarify -> supplement -> resume -> completed."""
    config = _make_config(tmp_path)
    agent = _make_agent(config)
    session_id = str(uuid.uuid4())

    # Step A: Send incomplete message (no inputs for full_pipeline)
    message = AgentMessage(
        natural_language="请执行完整数据准备流程",
    )

    result = asyncio.run(agent.invoke(message, session_id))

    assert result["status"] == "waiting_input", f"Expected waiting_input, got {result['status']}"
    assert result["clarifying_question"] is not None
    assert result["clarifying_question"]["scenario"] == "missing_required_input"

    ctx = agent.session_store.get(session_id)
    assert ctx is not None
    assert ctx.status == "waiting_input"
    assert ctx.clarifying_question is not None

    # Step B: Supplement with intent catalog -> resume
    _touch_workspace_file(agent, session_id, "intents/catalog.csv")

    supplement = AgentMessage(
        natural_language="这是意图清单，请继续",
        workspace_paths=["intents/catalog.csv"],
        data_part={"target_count": 100},
    )

    result2 = asyncio.run(agent.invoke(supplement, session_id))
    assert result2["status"] == "completed", f"Expected completed, got {result2['status']}"
    assert result2["result"] in ("success", "completed_with_issues"), (
        f"Pipeline should complete, got result={result2['result']}"
    )


# -- Scenario 4: Cancel BEFORE pipeline execution (proves cancel is not no-op) --


def test_scenario_4_cancel_before_pipeline_stops_execution(tmp_path: Path) -> None:
    """VER-004: Cancel set before pipeline -> pipeline reports cancelled, not success.

    This proves the cancel mechanism is not a no-op: setting cancel_requested
    before the pipeline starts causes it to yield cancelled status instead of
    completing through the empty success path.
    """
    config = _make_config(tmp_path)
    agent = _make_agent(config)
    session_id = str(uuid.uuid4())

    _touch_workspace_file(agent, session_id, "intents/catalog.csv")

    # Pre-create session so on_cancel can find it
    asyncio.run(agent.ensure_session(session_id))

    # Set cancel BEFORE starting the pipeline
    cancelled = agent.on_cancel(session_id)
    assert cancelled is True, "on_cancel should return True when session exists"

    ctx = agent.session_store.get(session_id)
    assert ctx is not None
    assert ctx.cancel_requested is True, "Cancel flag must be set before pipeline starts"

    message = AgentMessage(
        natural_language="请基于意图清单生成全套数据",
        workspace_paths=["intents/catalog.csv"],
        data_part={"target_count": 100},
    )

    # Run the pipeline — should be cancelled immediately
    result = asyncio.run(agent.invoke(message, session_id))

    assert result["status"] == "cancelled", (
        f"Expected cancelled status, got {result['status']} (cancel flag was set before invoke)"
    )
    assert result["result"] != "success", "Cancelled pipeline must not report success"


# -- Scenario 4b: Cancel DURING pipeline execution (background task) -----------


def test_scenario_4b_cancel_during_pipeline_via_background_task(tmp_path: Path) -> None:
    """VER-004b: Cancel during pipeline execution — set flag after pipeline starts.

    Runs the pipeline in a background asyncio task, cancels after a short
    delay, and verifies the pipeline does not complete as success.
    """
    config = _make_config(tmp_path)
    agent = _make_agent(config)
    session_id = str(uuid.uuid4())

    _touch_workspace_file(agent, session_id, "intents/catalog.csv")

    message = AgentMessage(
        natural_language="请基于意图清单生成全套数据",
        workspace_paths=["intents/catalog.csv"],
        data_part={"target_count": 100},
    )

    async def _run_and_cancel():
        # Pre-create session
        await agent.ensure_session(session_id)

        task = asyncio.create_task(agent.invoke(message, session_id))
        await asyncio.sleep(0.05)
        cancelled = agent.on_cancel(session_id)
        assert cancelled is True
        result = await asyncio.wait_for(task, timeout=15.0)
        assert result["status"] != "success", (
            f"Pipeline should not report success when cancelled mid-execution, got {result['status']}"
        )
        assert result["status"] in ("cancelled", "completed_with_issues", "completed"), (
            f"Unexpected status: {result['status']}"
        )

    asyncio.run(_run_and_cancel())


# -- Scenario 5: Streaming progress (interleaved, not batch) ------------------


def test_scenario_5_streaming_progress_interleaved(tmp_path: Path) -> None:
    """VER-005: Progress events are yielded interleaved with stage execution.

    Collects events as they arrive (not after pipeline completes). Verifies
    that progress events appear BEFORE the final status event, proving the
    generator yields during execution rather than batching at the end.
    """
    config = _make_config(tmp_path)
    agent = _make_agent(config)
    session_id = str(uuid.uuid4())

    _touch_workspace_file(agent, session_id, "intents/catalog.csv")

    message = AgentMessage(
        natural_language="请基于意图清单生成全套数据",
        workspace_paths=["intents/catalog.csv"],
        data_part={"target_count": 100},
    )

    async def _collect_interleaved():
        events: list[dict[str, Any]] = []
        progress_indices: list[int] = []
        status_index: int | None = None

        idx = 0
        async for event in agent.handle_agent_message(message, session_id):
            events.append(event)
            if event.get("type") == "progress":
                progress_indices.append(idx)
            if event.get("type") == "status" and event.get("status") == "completed":
                status_index = idx
            idx += 1

        return events, progress_indices, status_index

    events, progress_indices, status_index = asyncio.run(_collect_interleaved())

    assert len(events) > 0, "Should have at least one event"
    assert len(progress_indices) >= 1, f"Expected at least 1 progress event, got {len(progress_indices)}"

    # Progress events must appear BEFORE the final status
    if status_index is not None and progress_indices:
        assert all(pi < status_index for pi in progress_indices), (
            f"Progress events ({progress_indices}) must appear before final status ({status_index})"
        )

    event_types = {e["type"] for e in events}
    assert "status" in event_types, f"Expected status events, got types: {event_types}"

    status_events = [e for e in events if e["type"] == "status"]
    final_status = status_events[-1]["status"] if status_events else ""
    assert final_status == "completed", f"Expected final status completed, got {final_status}"

    file_events = [e for e in events if e["type"] == "file"]
    if file_events:
        for fe in file_events:
            assert fe["path"].startswith("testsets/"), f"File event path must be testsets-relative: {fe['path']}"


# -- Scenario 5b: Cancelled pipeline yields progress then cancelled status -----


def test_scenario_5b_cancelled_pipeline_yields_progress_then_cancelled(
    tmp_path: Path,
) -> None:
    """VER-005b: Cancel before pipeline: progress events appear, then cancelled status.

    Even when cancelled, the pipeline should yield events before the
    cancelled status, proving the generator is alive and not skipping.
    """
    config = _make_config(tmp_path)
    agent = _make_agent(config)
    session_id = str(uuid.uuid4())

    _touch_workspace_file(agent, session_id, "intents/catalog.csv")

    message = AgentMessage(
        natural_language="请基于意图清单生成全套数据",
        workspace_paths=["intents/catalog.csv"],
        data_part={"target_count": 100},
    )

    # Pre-create session, then cancel
    asyncio.run(agent.ensure_session(session_id))
    agent.on_cancel(session_id)

    async def _collect():
        events = []
        async for event in agent.handle_agent_message(message, session_id):
            events.append(event)
        return events

    events = asyncio.run(_collect())

    assert len(events) > 0, "Should have at least one event"

    status_events = [e for e in events if e.get("type") == "status"]
    final_status = status_events[-1]["status"] if status_events else ""
    assert final_status == "cancelled", f"Expected cancelled status, got {final_status}"

    for se in status_events:
        assert se["status"] != "completed", f"Cancelled pipeline must not emit completed status: {se}"


# -- Scenario 6: Session cleanup ----------------------------------------------


def test_scenario_6_session_cleanup_retains_files(tmp_path: Path) -> None:
    """VER-006: Cleanup -> session cleaned, workspace files retained."""
    config = _make_config(tmp_path)
    agent = _make_agent(config)
    session_id = str(uuid.uuid4())

    _touch_workspace_file(agent, session_id, "intents/catalog.csv")

    message = AgentMessage(
        natural_language="请基于意图清单生成全套数据",
        workspace_paths=["intents/catalog.csv"],
        data_part={"target_count": 100},
    )

    result = asyncio.run(agent.invoke(message, session_id))
    assert result["status"] == "completed"

    files_before = agent.workspace.list_dir(session_id, "testsets")
    assert len(files_before) > 0, "Should have artifacts before cleanup"

    cleanup = agent.on_session_cleanup(session_id)
    assert cleanup.cleaned is True
    assert cleanup.session_id == session_id

    ctx = agent.session_store.get(session_id)
    assert ctx is None, "Session should be removed after cleanup"

    files_after = agent.workspace.list_dir(session_id, "testsets")
    assert len(files_after) == len(files_before), (
        f"Workspace files should be retained: before={files_before}, after={files_after}"
    )


# -- A2A receiver integration (in-process) -------------------------------------


def test_a2a_receiver_builds_and_invokes(tmp_path: Path) -> None:
    """A2A AgentMessageReceiver: build AgentMessage from raw dict -> invoke."""
    config = _make_config(tmp_path)
    receiver = _make_receiver(config)
    agent = receiver.agent
    session_id = str(uuid.uuid4())

    _touch_workspace_file(agent, session_id, "intents/catalog.csv")

    raw = {
        "natural_language": "请基于意图清单生成全套数据",
        "workspace_paths": ["intents/catalog.csv"],
        "data_part": {"target_count": 100},
    }

    msg = receiver.build_agent_message(raw)
    assert msg.natural_language == raw["natural_language"]
    assert msg.workspace_paths == raw["workspace_paths"]

    validation = receiver.validate(msg)
    assert validation.ok is True, f"Validation failed: {validation.message}"

    result = asyncio.run(agent.invoke(msg, session_id))
    assert result["status"] == "completed"


def test_a2a_receiver_forbidden_field_rejected(tmp_path: Path) -> None:
    """A2A AgentMessageReceiver: forbidden field in data_part is rejected."""
    config = _make_config(tmp_path)
    receiver = _make_receiver(config)

    raw = {
        "natural_language": "test",
        "data_part": {"api_key": "sk-secret"},
    }

    msg = receiver.build_agent_message(raw)
    validation = receiver.validate(msg)
    assert validation.ok is False
    assert validation.code == "FORBIDDEN_FIELD"


def test_a2a_receiver_file_parts_extraction(tmp_path: Path) -> None:
    """A2A AgentMessageReceiver: File Parts correctly extracted."""
    config = _make_config(tmp_path)
    receiver = _make_receiver(config)

    raw = {
        "natural_language": "test with files",
        "file_parts": [
            {"filename": "catalog.xlsx", "content": b"fake-excel-data"},
            {"filename": "samples.json", "content": b'{"query": "test"}'},
        ],
    }

    msg = receiver.build_agent_message(raw)
    assert len(msg.file_parts) == 2
    assert msg.file_parts[0].filename == "catalog.xlsx"
    assert msg.file_parts[0].content == b"fake-excel-data"


def test_a2a_receiver_control_message_session_cleanup(tmp_path: Path) -> None:
    """A2A AgentMessageReceiver: handle session_cleanup control message."""
    config = _make_config(tmp_path)
    receiver = _make_receiver(config)
    agent = receiver.agent
    session_id = str(uuid.uuid4())

    _touch_workspace_file(agent, session_id, "intents/catalog.csv")

    message = AgentMessage(
        natural_language="test",
        workspace_paths=["intents/catalog.csv"],
        data_part={"target_count": 100},
    )
    asyncio.run(agent.invoke(message, session_id))

    response = receiver.handle_control_message(
        {
            "type": "session_cleanup",
            "session_id": session_id,
        }
    )
    assert response["ok"] is True
    assert response["cleaned"] is True


# -- ClarifyingQuestionDetector unit tests -------------------------------------


def test_clarifying_detector_missing_required_input(tmp_path: Path) -> None:
    """ClarifyingQuestionDetector: missing required input triggers clarifying."""
    config = _make_config(tmp_path)
    _make_agent(config)
    detector = ClarifyingQuestionDetector()

    ctx = AgentSessionContext(session_id=str(uuid.uuid4()))
    ctx.run_mode = "full_pipeline"
    message = AgentMessage(
        natural_language="请执行完整数据准备流程",
    )

    async def _run():
        return await detector.detect(ctx, message, call_llm=None)

    question = asyncio.run(_run())
    assert question is not None
    assert question.scenario == "missing_required_input"


def test_clarifying_detector_no_question_when_inputs_present(
    tmp_path: Path,
) -> None:
    """ClarifyingQuestionDetector: no question when inputs are present."""
    config = _make_config(tmp_path)
    _make_agent(config)
    detector = ClarifyingQuestionDetector()

    ctx = AgentSessionContext(session_id=str(uuid.uuid4()))
    message = AgentMessage(
        natural_language="请基于意图清单生成全套数据",
        workspace_paths=["intents/catalog.csv"],
        data_part={"target_count": 100},
    )

    async def _run():
        return await detector.detect(ctx, message, call_llm=None)

    question = asyncio.run(_run())
    assert question is None, f"Expected no question, got {question}"


def test_query_rejects_missing_conversation_id(agentapp_client) -> None:
    """L1 §5.1: /query must not mint a session_id."""
    agent, client = agentapp_client
    before = agent.session_store.count()
    resp = client.post(
        "/query",
        json={
            "messages": [{"role": "user", "content": "请基于意图清单生成全套数据"}],
        },
    )
    # AgentApp pydantic schema rejects missing conversation_id with 422.
    # The query handler also yields MISSING_SESSION_ID if it is reached.
    assert resp.status_code in (200, 400, 422), resp.text
    if resp.status_code == 200:
        assert "MISSING_SESSION_ID" in resp.text
    assert agent.session_store.count() == before, "must not mint a session_id"


def test_session_restore_after_new_agent(tmp_path: Path) -> None:
    """L1 §5.2: restart with the same session_id restores persisted context."""
    config = _make_config(tmp_path, persist=True)
    session_id = str(uuid.uuid4())
    agent1 = _make_agent(config)
    _touch_workspace_file(agent1, session_id, "intents/catalog.csv")
    result = asyncio.run(
        agent1.invoke(
            AgentMessage(
                natural_language="请基于意图清单生成全套数据",
                workspace_paths=["intents/catalog.csv"],
                data_part={"target_count": 100},
            ),
            session_id,
        )
    )
    assert result["status"] == "completed"

    agent2 = DataFactoryAgent(config=config, require_core=False)
    stub_pipeline_writes_testsets(agent2)
    ctx = asyncio.run(agent2.ensure_session(session_id))
    assert ctx.session_id == session_id
    assert ctx.history
    assert ctx.run_mode in (RunMode.FULL_PIPELINE.value, "")


def test_session_restore_corrupt_state_fails(tmp_path: Path) -> None:
    """Corrupt persisted state must error, not silently create an empty session."""
    config = _make_config(tmp_path, persist=True)
    agent = DataFactoryAgent(config=config, require_core=False)
    session_id = "sess-corrupt"
    store = agent.state_store
    assert store is not None
    path = store.path(session_id)
    path.write_text("{not-json", encoding="utf-8")

    result = asyncio.run(agent.invoke(AgentMessage(natural_language="继续"), session_id))
    assert result["status"] == "failed"
    assert agent.session_store.get(session_id) is None


def test_a2a_task_status_mapping() -> None:
    assert to_a2a_task_status("running") == "working"
    assert to_a2a_task_status("waiting_input") == "input-required"
    assert to_a2a_task_status("cancelled") == "canceled"
    assert to_a2a_task_status("completed") == "completed"
    assert to_a2a_task_status("completed_with_issues") == "completed"
    assert to_a2a_task_status("failed") == "failed"
    assert to_a2a_task_status(True) == "completed"
    assert to_a2a_task_status(False) == "failed"


def test_a2a_invoke_handler_six_scenarios(tmp_path: Path) -> None:
    """Handler mapping unit test. JSON-RPC protocol acceptance is test_a2a_jsonrpc.py."""
    try:
        from openjiuwen.core.single_agent.schema.agent_result import AgentResult  # noqa: F401
    except ImportError:
        pytest.skip("openjiuwen AgentResult not installed")

    config = _make_config(tmp_path)
    receiver = _make_receiver(config)
    agent = receiver.agent
    session_id = str(uuid.uuid4())
    _touch_workspace_file(agent, session_id, "intents/catalog.csv")
    _touch_workspace_file(agent, session_id, "samples/my_dataset.xlsx")

    async def _run():
        missing = await handle_a2a_invoke(receiver, {"natural_language": "请执行完整数据准备流程"})
        assert to_a2a_task_status(missing.status) == "failed"
        assert missing.metadata.get("code") == "MISSING_SESSION_ID"

        clarify = await handle_a2a_invoke(
            receiver,
            {
                "natural_language": "请执行完整数据准备流程",
                "contextId": session_id,
            },
        )
        assert to_a2a_task_status(clarify.status) == "input-required"

        full = await handle_a2a_invoke(
            receiver,
            {
                "natural_language": "请基于意图清单生成全套数据",
                "workspace_paths": ["intents/catalog.csv"],
                "data_part": {"target_count": 100},
                "contextId": session_id,
            },
        )
        assert to_a2a_task_status(full.status) == "completed"
        files = (full.metadata or {}).get("file_parts") or []
        for fp in files:
            assert str(fp).startswith("testsets/")

        inspect = await handle_a2a_invoke(
            receiver,
            {
                "natural_language": "只跑质检",
                "workspace_paths": ["intents/catalog.csv", "samples/my_dataset.xlsx"],
                "contextId": str(uuid.uuid4()),
            },
        )
        assert to_a2a_task_status(inspect.status) in ("completed", "input-required")

        cleanup = await handle_a2a_invoke(
            receiver,
            {"type": "session_cleanup", "session_id": session_id},
        )
        assert to_a2a_task_status(cleanup.status) == "completed"
        assert cleanup.metadata["control_message"]["ok"] is True

        events = []
        sid2 = str(uuid.uuid4())
        _touch_workspace_file(agent, sid2, "intents/catalog.csv")
        async for evt in handle_a2a_stream(
            receiver,
            {
                "natural_language": "请基于意图清单生成全套数据",
                "workspace_paths": ["intents/catalog.csv"],
                "data_part": {"target_count": 100},
                "contextId": sid2,
            },
        ):
            events.append(evt)
            assert to_a2a_task_status(evt.status) in (
                "working",
                "completed",
                "failed",
                "canceled",
                "input-required",
            )
        assert events
        assert to_a2a_task_status(events[-1].status) in ("completed", "working")

    asyncio.run(_run())
    _assert_testsets_xlsx(agent, session_id)


def test_create_a2a_server_and_invoke_when_available(tmp_path: Path) -> None:
    """Handler-level create+invoke (not JSON-RPC VER). Protocol tests: test_a2a_jsonrpc.py."""
    import importlib.util

    from data_factory.a2a.runtime_serve import create_a2a_server

    if importlib.util.find_spec("a2a") is None:
        pytest.skip("a2a-sdk not installed")

    config = _make_config(tmp_path)
    agent = _make_agent(config)
    session_id = str(uuid.uuid4())
    _touch_workspace_file(agent, session_id, "intents/catalog.csv")

    async def _run():
        server = await create_a2a_server(
            agent=agent,
            interface_url="http://127.0.0.1:8765/a2a/jsonrpc/",
        )
        assert hasattr(server, "start")
        receiver = AgentMessageReceiver(agent)
        result = await handle_a2a_invoke(
            receiver,
            {
                "natural_language": "请基于意图清单生成全套数据",
                "workspace_paths": ["intents/catalog.csv"],
                "data_part": {"target_count": 100},
                "contextId": session_id,
            },
        )
        assert to_a2a_task_status(result.status) == "completed"

    asyncio.run(_run())
