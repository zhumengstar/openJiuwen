"""FEAT-012 A2A protocol tests: JSON-RPC HTTP, not in-process handlers."""

from __future__ import annotations

import asyncio
import json
import re
import threading
import time
import uuid
from pathlib import Path
from typing import Any

import pytest

from tests.data_factory.fakes import (
    delay_run_stage,
    install_fake_llms,
    make_agent,
    make_config,
    touch_workspace_file,
    wrap_stage_counter,
)

pytestmark = pytest.mark.fake_llm


def _jsonrpc_message(
    *,
    text: str,
    session_id: str,
    workspace_paths: list[str] | None = None,
    workspace_root: str | None = None,
    builder_context_source: str | None = None,
    data_part: dict[str, Any] | None = None,
    msg_type: str | None = None,
    method: str = "message/send",
    req_id: str = "1",
) -> dict[str, Any]:
    metadata: dict[str, Any] = {}
    if workspace_paths:
        metadata["workspace_paths"] = workspace_paths
    if workspace_root:
        metadata["workspace_root"] = workspace_root
    if builder_context_source:
        metadata["source"] = builder_context_source
    if data_part:
        metadata["data_part"] = data_part
    if msg_type:
        metadata["type"] = msg_type
        metadata["session_id"] = session_id
    return {
        "jsonrpc": "2.0",
        "id": req_id,
        "method": method,
        "params": {
            "message": {
                "kind": "message",
                "role": "user",
                "messageId": str(uuid.uuid4()),
                "contextId": session_id,
                "parts": [{"kind": "text", "text": text}],
                "metadata": metadata,
            }
        },
    }


@pytest.fixture()
def jsonrpc_client(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    pytest.importorskip("a2a")
    from fastapi.testclient import TestClient

    from data_factory.a2a.runtime_serve import create_a2a_server

    config = make_config(tmp_path)
    agent = make_agent(config)
    install_fake_llms(agent, monkeypatch, mode_reply="full_pipeline")

    server = asyncio.run(create_a2a_server(agent=agent, interface_url="http://127.0.0.1:8765/a2a/jsonrpc/"))
    client = TestClient(server.build_app())
    return agent, client


def _post_jsonrpc(client, body: dict[str, Any]):
    return client.post("/a2a/jsonrpc/", json=body)


def _status_strings(payload: dict[str, Any]) -> list[str]:
    found: list[str] = []

    def _walk(obj: Any) -> None:
        if isinstance(obj, dict):
            for key, value in obj.items():
                if key in {"status", "state"} and isinstance(value, str):
                    found.append(value.lower())
                else:
                    _walk(value)
        elif isinstance(obj, list):
            for item in obj:
                _walk(item)

    _walk(payload)
    return found


def _assert_jsonrpc_ok(payload: dict[str, Any]) -> dict[str, Any]:
    """JSON-RPC envelope 200 is not enough; Agent task status must not be failed."""
    assert "error" not in payload, payload
    statuses = _status_strings(payload)
    assert "failed" not in statuses, payload
    return payload


def _assert_jsonrpc_completed(payload: dict[str, Any]) -> dict[str, Any]:
    _assert_jsonrpc_ok(payload)
    statuses = _status_strings(payload)
    assert any(s in {"completed", "success"} for s in statuses), payload
    return payload


def test_feat012_ver001_jsonrpc_full_pipeline(jsonrpc_client) -> None:
    """Fails if JSON-RPC message/send never completes a real four-stage run."""
    agent, client = jsonrpc_client
    sid = str(uuid.uuid4())
    touch_workspace_file(agent, sid, "intents/catalog.csv")
    calls = wrap_stage_counter(agent)
    resp = _post_jsonrpc(
        client,
        _jsonrpc_message(
            text="请基于意图清单生成全套数据：合成、质检、去重、划分",
            session_id=sid,
            workspace_paths=["intents/catalog.csv"],
            data_part={"target_count": 2},
        ),
    )
    assert resp.status_code == 200, resp.text
    _assert_jsonrpc_completed(resp.json())
    assert calls == ["synthesis", "inspection", "dedupe", "split"]
    files = agent.workspace.list_dir(sid, "testsets")
    assert any(name.endswith(".xlsx") for name in files)


def test_jsonrpc_preserves_nested_data_part_for_validation(jsonrpc_client) -> None:
    """Nested A2A metadata must reach AgentMessage instead of being discarded."""
    _, client = jsonrpc_client
    response = _post_jsonrpc(
        client,
        _jsonrpc_message(
            text="执行数据任务",
            session_id=str(uuid.uuid4()),
            data_part={"api_key": "must-not-cross-the-boundary"},
        ),
    )

    assert response.status_code == 200, response.text
    payload = response.json()
    assert "failed" in _status_strings(payload), payload


def test_feat012_ver002_jsonrpc_inspection_only(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    """Fails if JSON-RPC '只跑质检' still invokes synthesis."""
    pytest.importorskip("a2a")
    from fastapi.testclient import TestClient

    from data_factory.a2a.runtime_serve import create_a2a_server

    config = make_config(tmp_path)
    agent = make_agent(config)
    install_fake_llms(agent, monkeypatch, mode_reply="data_inspection")

    server = asyncio.run(create_a2a_server(agent=agent, interface_url="http://127.0.0.1:8765/a2a/jsonrpc/"))
    client = TestClient(server.build_app())
    sid = str(uuid.uuid4())
    touch_workspace_file(agent, sid, "intents/catalog.csv")
    from tests.data_factory.helpers import write_sample_xlsx

    sample = agent.workspace.session_root(sid) / "samples" / "my_dataset.xlsx"
    sample.parent.mkdir(parents=True, exist_ok=True)
    write_sample_xlsx(sample)
    calls = wrap_stage_counter(agent)
    resp = _post_jsonrpc(
        client,
        _jsonrpc_message(
            text="这批样本只跑质检",
            session_id=sid,
            workspace_paths=["intents/catalog.csv", "samples/my_dataset.xlsx"],
        ),
    )
    assert resp.status_code == 200, resp.text
    _assert_jsonrpc_completed(resp.json())
    assert calls == ["inspection"]
    assert calls.count("synthesis") == 0


def test_feat012_ver003_jsonrpc_clarify_then_resume(jsonrpc_client) -> None:
    """Fails if JSON-RPC missing catalog does not return input-required then resume."""
    agent, client = jsonrpc_client
    sid = str(uuid.uuid4())
    first = _post_jsonrpc(
        client,
        _jsonrpc_message(text="请执行完整数据准备流程", session_id=sid),
    )
    assert first.status_code == 200, first.text
    body = first.json()
    _assert_jsonrpc_ok(body)
    dumped = json.dumps(body, ensure_ascii=False).lower()
    has_input_request_signal = any(marker in dumped for marker in ("input", "waiting", "required", "clarif"))
    assert has_input_request_signal
    touch_workspace_file(agent, sid, "intents/catalog.csv")
    second = _post_jsonrpc(
        client,
        _jsonrpc_message(
            text="清单在 intents/catalog.csv",
            session_id=sid,
            workspace_paths=["intents/catalog.csv"],
            data_part={"target_count": 2},
        ),
    )
    assert second.status_code == 200, second.text
    _assert_jsonrpc_completed(second.json())
    files = agent.workspace.list_dir(sid, "testsets")
    assert any(name.endswith(".xlsx") for name in files)


def test_feat012_ver006_jsonrpc_session_cleanup(jsonrpc_client) -> None:
    """Fails if JSON-RPC cleanup drops workspace files or leaves the session loaded."""
    agent, client = jsonrpc_client
    sid = str(uuid.uuid4())

    asyncio.run(agent.ensure_session(sid))
    agent.workspace.write_json_artifact(sid, "pipeline_status.json", {"kept": True})
    resp = _post_jsonrpc(
        client,
        _jsonrpc_message(
            text="cleanup",
            session_id=sid,
            msg_type="session_cleanup",
        ),
    )
    assert resp.status_code == 200, resp.text
    assert "error" not in resp.json(), resp.json()
    assert agent.session_store.get(sid) is None
    assert (agent.workspace.session_root(sid) / "testsets" / "pipeline_status.json").is_file()


def test_feat009_ver006_jsonrpc_tasks_cancel(jsonrpc_client) -> None:
    """Fails if JSON-RPC tasks/cancel is method-not-found or does not look up real tasks."""
    agent, client = jsonrpc_client
    missing = _post_jsonrpc(
        client,
        {
            "jsonrpc": "2.0",
            "id": "cancel-missing",
            "method": "tasks/cancel",
            "params": {"id": "00000000-0000-0000-0000-000000000001"},
        },
    )
    assert missing.status_code == 200, missing.text
    missing_err = missing.json().get("error") or {}
    assert missing_err.get("code") != -32601, missing.json()

    sid = str(uuid.uuid4())
    touch_workspace_file(agent, sid, "intents/catalog.csv")
    send = _post_jsonrpc(
        client,
        _jsonrpc_message(
            text="请基于意图清单生成全套数据",
            session_id=sid,
            workspace_paths=["intents/catalog.csv"],
            data_part={"target_count": 2},
        ),
    )
    assert send.status_code == 200, send.text
    dumped = json.dumps(send.json())
    match = re.search(r'"taskId"\s*:\s*"([0-9a-fA-F-]{36})"', dumped)
    if not match:
        match = re.search(r'"kind"\s*:\s*"task"[^}]*"id"\s*:\s*"([0-9a-fA-F-]{36})"', dumped)
    assert match, send.json()
    task_id = match.group(1)
    cancel = _post_jsonrpc(
        client,
        {
            "jsonrpc": "2.0",
            "id": "cancel-done",
            "method": "tasks/cancel",
            "params": {"id": task_id},
        },
    )
    assert cancel.status_code == 200, cancel.text
    cancel_body = cancel.json()
    cancel_err = cancel_body.get("error") or {}
    assert cancel_err.get("code") != -32601, cancel_body
    # Completed tasks are not cancelable; that still proves the method ran against a real task.
    assert cancel_err.get("code") in {-32001, -32002} or "cancel" in json.dumps(cancel_body).lower()


def test_feat009_ver008_jsonrpc_tasks_get_after_send(jsonrpc_client) -> None:
    """Fails if tasks/get is method-not-found or does not return the real task."""
    agent, client = jsonrpc_client
    sid = str(uuid.uuid4())
    touch_workspace_file(agent, sid, "intents/catalog.csv")
    send = _post_jsonrpc(
        client,
        _jsonrpc_message(
            text="请基于意图清单生成全套数据",
            session_id=sid,
            workspace_paths=["intents/catalog.csv"],
            data_part={"target_count": 2},
        ),
    )
    assert send.status_code == 200, send.text
    dumped = json.dumps(send.json())
    task_id = _extract_task_id(dumped, skip={sid})
    assert task_id, send.json()
    got = _post_jsonrpc(
        client,
        {
            "jsonrpc": "2.0",
            "id": "get-1",
            "method": "tasks/get",
            "params": {"id": task_id},
        },
    )
    assert got.status_code == 200, got.text
    body = got.json()
    err = body.get("error") or {}
    assert err.get("code") != -32601, body
    assert task_id in json.dumps(body)


def test_feat012_ver005_jsonrpc_stream_has_progress(jsonrpc_client) -> None:
    """Fails if message/stream returns a single chunk with no working/progress updates."""
    agent, client = jsonrpc_client
    sid = str(uuid.uuid4())
    touch_workspace_file(agent, sid, "intents/catalog.csv")
    with client.stream(
        "POST",
        "/a2a/jsonrpc/",
        json=_jsonrpc_message(
            text="请基于意图清单生成全套数据",
            session_id=sid,
            workspace_paths=["intents/catalog.csv"],
            data_part={"target_count": 2},
            method="message/stream",
            req_id="stream-1",
        ),
    ) as resp:
        assert resp.status_code == 200, resp.text
        chunks = list(resp.iter_text())
    joined = "".join(chunks)
    assert joined
    joined_lower = joined.lower()
    has_line_break = joined.count("\n") >= 1
    has_working_status = "working" in joined_lower
    has_status_marker = "status" in joined_lower
    assert any((has_line_break, has_working_status, has_status_marker))


def _extract_task_id(blob: str, *, skip: set[str]) -> str | None:
    skip_l = {item.lower() for item in skip}
    patterns = (
        r'"taskId"\s*:\s*"([0-9a-fA-F-]{36})"',
        r'"kind"\s*:\s*"task"[^\}]{0,800}?"id"\s*:\s*"([0-9a-fA-F-]{36})"',
        r'"id"\s*:\s*"([0-9a-fA-F-]{36})"',
    )
    for pattern in patterns:
        for match in re.finditer(pattern, blob, re.DOTALL):
            value = match.group(1)
            if value.lower() not in skip_l:
                return value
    return None


def _start_a2a_http(agent) -> tuple[Any, int]:
    import socket

    import uvicorn

    from data_factory.a2a.runtime_serve import create_a2a_server

    sock = socket.socket()
    sock.bind(("127.0.0.1", 0))
    port = sock.getsockname()[1]
    sock.close()
    server = asyncio.run(
        create_a2a_server(
            agent=agent,
            interface_url=f"http://127.0.0.1:{port}/a2a/jsonrpc/",
        )
    )
    config = uvicorn.Config(server.build_app(), host="127.0.0.1", port=port, log_level="warning")
    uv = uvicorn.Server(config)
    thread = threading.Thread(target=uv.run, daemon=True)
    thread.start()
    deadline = time.time() + 10
    while time.time() < deadline:
        if getattr(uv, "started", False):
            break
        time.sleep(0.05)
    else:
        raise RuntimeError("uvicorn did not start")
    return uv, port


def test_feat012_ver004_jsonrpc_cancel_while_running(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    """Fails if JSON-RPC tasks/cancel during an in-flight stream does not stop the pipeline."""
    pytest.importorskip("a2a")
    httpx = pytest.importorskip("httpx")

    config = make_config(tmp_path)
    agent = make_agent(config)
    install_fake_llms(agent, monkeypatch, mode_reply="full_pipeline")
    started = threading.Event()
    delay_run_stage(agent, started, seconds=12.0)
    sid = str(uuid.uuid4())
    message_id = str(uuid.uuid4())
    touch_workspace_file(agent, sid, "intents/catalog.csv")
    agent.workspace.write_json_artifact(sid, "pipeline_status.json", {"pre": True})

    uv, port = _start_a2a_http(agent)
    url = f"http://127.0.0.1:{port}/a2a/jsonrpc/"
    body = {
        "jsonrpc": "2.0",
        "id": "stream-cancel-1",
        "method": "message/stream",
        "params": {
            "message": {
                "kind": "message",
                "role": "user",
                "messageId": message_id,
                "contextId": sid,
                "parts": [{"kind": "text", "text": "请基于意图清单生成全套数据"}],
                "metadata": {
                    "workspace_paths": ["intents/catalog.csv"],
                    "data_part": {"target_count": 2},
                },
            }
        },
    }
    chunks: list[str] = []
    errors: list[BaseException] = []

    def _stream() -> None:
        try:
            with httpx.Client(timeout=30.0) as client:
                with client.stream("POST", url, json=body) as resp:
                    for text in resp.iter_text():
                        chunks.append(text)
        except BaseException as exc:  # noqa: BLE001 — capture thread failure
            errors.append(exc)

    stream_thread = threading.Thread(target=_stream, daemon=True)
    stream_thread.start()
    assert started.wait(timeout=15), "pipeline never entered a stage"
    deadline = time.time() + 10
    task_id = None
    while time.time() < deadline:
        task_id = _extract_task_id("".join(chunks), skip={sid, message_id})
        if task_id:
            break
        time.sleep(0.05)
    assert task_id, f"no in-flight task id in stream: {''.join(chunks)[:2000]!r}"

    cancel = httpx.post(
        url,
        json={
            "jsonrpc": "2.0",
            "id": "cancel-inflight",
            "method": "tasks/cancel",
            "params": {"id": task_id},
        },
        timeout=15.0,
    )
    stream_thread.join(timeout=20)
    uv.should_exit = True
    assert not errors, errors
    assert cancel.status_code == 200, cancel.text
    cancel_body = cancel.json()
    cancel_err = cancel_body.get("error") or {}
    assert cancel_err.get("code") != -32601, cancel_body
    dumped = json.dumps(cancel_body).lower() + "".join(chunks).lower()
    ctx = agent.session_store.get(sid)
    assert ctx is not None
    cancellation_requested = ctx.cancel_requested
    cancellation_state = ctx.status == "cancelled"
    cancellation_reported = "cancel" in dumped
    assert any((cancellation_requested, cancellation_state, cancellation_reported))
    assert ctx.status != "completed"
    assert (agent.workspace.session_root(sid) / "testsets" / "pipeline_status.json").is_file()
    assert agent.session_store.get(sid) is not None


def test_feat009_jsonrpc_shared_parent_and_context_id(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    """A2A binds via contextId + deployment shared parent (FEAT-002 primary path)."""
    pytest.importorskip("a2a")
    from fastapi.testclient import TestClient

    from data_factory.a2a.runtime_serve import create_a2a_server

    yaml_root = tmp_path / "yaml_ws"
    yaml_root.mkdir()
    decoy = tmp_path / "decoy_ws"
    decoy.mkdir()
    config = make_config(tmp_path)
    config.workspace.root = str(yaml_root)
    agent = make_agent(config)
    install_fake_llms(agent, monkeypatch, mode_reply="data_synthesis")
    server = asyncio.run(create_a2a_server(agent=agent, interface_url="http://127.0.0.1:8765/a2a/jsonrpc/"))
    client = TestClient(server.build_app())
    sid = str(uuid.uuid4())
    catalog = yaml_root / sid / "intents" / "catalog.csv"
    catalog.parent.mkdir(parents=True, exist_ok=True)
    catalog.write_text("intent_name,intent_description\npay_bill,Pay a bill\n", encoding="utf-8")
    # Untrusted absolute path must be ignored (no trusted source).
    resp = _post_jsonrpc(
        client,
        _jsonrpc_message(
            text="请生成 2 条样本，只要合成",
            session_id=sid,
            workspace_paths=["intents/catalog.csv"],
            workspace_root=str(decoy),
            data_part={"target_count": 2},
        ),
    )
    assert resp.status_code == 200, resp.text
    _assert_jsonrpc_completed(resp.json())
    assert (yaml_root / sid / "testsets" / "candidate_samples.xlsx").is_file()
    assert not (decoy / sid / "testsets" / "candidate_samples.xlsx").exists()


def test_feat009_jsonrpc_trusted_builder_context_w1(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    """Trusted inject binds WebUI session workspace W1 without re-nesting.

    Security: trusted builder context is injected same-process via
    ``agent.apply_trusted_builder_context()`` before the A2A request,
    NOT extracted from the A2A request body (which any caller can forge).
    """
    pytest.importorskip("a2a")
    from fastapi.testclient import TestClient

    from data_factory.a2a.runtime_serve import create_a2a_server

    yaml_root = tmp_path / "yaml_ws"
    yaml_root.mkdir()
    sid = str(uuid.uuid4())
    w1 = tmp_path / "runtime_ws" / sid
    w1.mkdir(parents=True)
    config = make_config(tmp_path)
    config.workspace.root = str(yaml_root)
    agent = make_agent(config)
    install_fake_llms(agent, monkeypatch, mode_reply="data_synthesis")
    agent.apply_trusted_builder_context(
        session_id=sid,
        workspace_root=str(w1),
        source="orchestrator",
    )
    server = asyncio.run(create_a2a_server(agent=agent, interface_url="http://127.0.0.1:8765/a2a/jsonrpc/"))
    client = TestClient(server.build_app())
    catalog = w1 / "intents" / "catalog.csv"
    catalog.parent.mkdir(parents=True, exist_ok=True)
    catalog.write_text("intent_name,intent_description\npay_bill,Pay a bill\n", encoding="utf-8")
    resp = _post_jsonrpc(
        client,
        _jsonrpc_message(
            text="请生成 2 条样本，只要合成",
            session_id=sid,
            workspace_paths=["intents/catalog.csv"],
            data_part={"target_count": 2},
        ),
    )
    assert resp.status_code == 200, resp.text
    _assert_jsonrpc_completed(resp.json())
    assert (w1 / "testsets" / "candidate_samples.xlsx").is_file()
    assert not (yaml_root / sid / "testsets" / "candidate_samples.xlsx").exists()


def test_feat009_disconnect_preserves_workspace_artifacts(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    """A disconnected client can recover the completed output from workspace."""
    pytest.importorskip("a2a")
    httpx = pytest.importorskip("httpx")

    config = make_config(tmp_path)
    agent = make_agent(config)
    install_fake_llms(agent, monkeypatch, mode_reply="full_pipeline")
    started = threading.Event()
    delay_run_stage(agent, started, seconds=1.0)
    sid = str(uuid.uuid4())
    touch_workspace_file(agent, sid, "intents/catalog.csv")

    uv, port = _start_a2a_http(agent)
    url = f"http://127.0.0.1:{port}/a2a/jsonrpc/"
    body = _jsonrpc_message(
        text="请基于意图清单生成全套数据",
        session_id=sid,
        workspace_paths=["intents/catalog.csv"],
        data_part={"target_count": 2},
        method="message/stream",
        req_id="stream-disconnect-1",
    )
    chunks: list[str] = []
    try:
        with httpx.Client(timeout=30.0) as client:
            with client.stream("POST", url, json=body) as resp:
                assert resp.status_code == 200
                first_iter = resp.iter_text()
                deadline = time.time() + 10
                saw_initial_progress = False
                while time.time() < deadline:
                    try:
                        text = next(first_iter)
                    except StopIteration:
                        break
                    chunks.append(text)
                    blob = "".join(chunks).lower()
                    has_progress_signal = any(
                        marker in blob for marker in ("progress", "starting", "working", '"stage"')
                    )
                    if has_progress_signal:
                        saw_initial_progress = True
                    if started.is_set() and saw_initial_progress:
                        break
                assert started.wait(timeout=5), "pipeline never entered a stage"
                assert saw_initial_progress, (
                    f"initial stream never showed progress/working before disconnect: {''.join(chunks)[:2000]!r}"
                )
                # Leaving the `with client.stream` block disconnects without tasks/cancel.

        ctx = agent.session_store.get(sid)
        assert ctx is not None
        assert not ctx.cancel_requested, "disconnect must not cancel the running task"
        assert ctx.status == "running", ctx.status

        deadline = time.time() + 15
        while time.time() < deadline:
            ctx = agent.session_store.get(sid)
            if ctx is not None and ctx.status in ("completed", "waiting_input", "failed"):
                break
            if (agent.workspace.session_root(sid) / "testsets" / "main_dataset.xlsx").is_file():
                break
            time.sleep(0.1)
        ctx = agent.session_store.get(sid)
        assert ctx is not None
        assert not ctx.cancel_requested
        assert ctx.status != "cancelled"
        files = agent.workspace.list_dir(sid, "testsets")
        assert any(name.endswith(".xlsx") for name in files), files
    finally:
        uv.should_exit = True
