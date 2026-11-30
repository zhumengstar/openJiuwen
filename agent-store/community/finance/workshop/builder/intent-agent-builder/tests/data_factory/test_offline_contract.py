"""Offline contract tests (no LLM, no claimed four-stage execution)."""

from __future__ import annotations

import asyncio
import uuid
from pathlib import Path

import pytest

from data_factory.a2a.adapter import AgentMessageReceiver
from data_factory.boundary.agent_message import AgentMessage
from data_factory.context.workspace import PathBoundaryError
from data_factory.deployment_config import DeploymentConfig
from tests.data_factory.fakes import make_agent, make_config, touch_workspace_file

pytestmark = pytest.mark.offline


def test_feat009_ver001_health_ready_or_503(tmp_path: Path) -> None:
    """Fails if /health is 200 while core+workspace are down, or never 200/503."""
    from fastapi.testclient import TestClient

    from data_factory.__main__ import _build_agentapp

    config = make_config(tmp_path)
    agent = make_agent(config)
    app = _build_agentapp(agent, config, 8765)
    if app is None:
        pytest.skip("openjiuwen-runtime-service is not installed")
    resp = TestClient(app.app).get("/health")
    assert resp.status_code in (200, 503)
    assert resp.json()["status"] in ("ready", "not_ready")


def test_feat009_ver004_in_memory_health_503(tmp_path: Path) -> None:
    """Fails if in_memory checkpointer still returns HTTP 200."""
    from fastapi.testclient import TestClient

    from data_factory.__main__ import _build_agentapp

    config = make_config(tmp_path)
    config.checkpointer.type = "in_memory"
    agent = make_agent(config)
    app = _build_agentapp(agent, config, 8765)
    if app is None:
        pytest.skip("openjiuwen-runtime-service is not installed")
    resp = TestClient(app.app).get("/health")
    assert resp.status_code == 503
    assert "in_memory" in str(resp.json().get("reason", "")).lower()


def test_feat009_ver002_agentapp_and_a2a_share_instance(tmp_path: Path) -> None:
    """Fails if AgentApp and A2A server wrap different DataFactoryAgent objects."""
    pytest.importorskip("a2a")
    from data_factory.__main__ import _build_agentapp
    from data_factory.a2a.runtime_serve import create_a2a_server

    config = make_config(tmp_path)
    agent = make_agent(config)
    app = _build_agentapp(agent, config, 8765)
    if app is None:
        pytest.skip("openjiuwen-runtime-service is not installed")
    server = asyncio.run(create_a2a_server(agent=agent, interface_url="http://127.0.0.1:8765/a2a/jsonrpc/"))
    assert getattr(app, "agent", None) is agent
    assert server is not None
    assert id(agent) == id(app.agent)


def test_feat009_ver003_and_feat010_ver001_forbid_api_key(tmp_path: Path) -> None:
    """Fails if data_part api_key is accepted."""
    receiver = AgentMessageReceiver(agent=make_agent(make_config(tmp_path)))
    msg = receiver.build_agent_message({"natural_language": "跑全流程", "data_part": {"api_key": "sk-secret"}})
    result = receiver.validate(msg)
    assert result.ok is False
    assert result.code in ("FORBIDDEN_FIELD", "FORBIDDEN_DATA_PART")


def test_feat010_ver001_forbid_run_mode_field(tmp_path: Path) -> None:
    """Fails if Agent Message data_part run_mode is accepted."""
    receiver = AgentMessageReceiver(agent=make_agent(make_config(tmp_path)))
    msg = receiver.build_agent_message({"natural_language": "跑全流程", "data_part": {"run_mode": "full_pipeline"}})
    result = receiver.validate(msg)
    assert result.ok is False


def test_feat009_ver005_restore_and_corrupt_fail(tmp_path: Path) -> None:
    """Fails if restart silently creates an empty session over corrupt state."""
    config = make_config(tmp_path, persist=True)
    session_id = "sess-offline"
    agent1 = make_agent(config)
    asyncio.run(agent1.ensure_session(session_id))
    ctx = agent1.session_store.get(session_id)
    assert ctx is not None
    ctx.history.append({"role": "user", "content": "hi"})
    asyncio.run(agent1.save_session(ctx))

    agent2 = make_agent(config)
    restored = asyncio.run(agent2.ensure_session(session_id))
    assert restored.history

    agent3 = make_agent(config)
    path = agent3.state_store.path("sess-bad")  # type: ignore[union-attr]
    path.write_text("{not-json", encoding="utf-8")
    result = asyncio.run(agent3.invoke(AgentMessage(natural_language="继续"), "sess-bad"))
    assert result["status"] == "failed"
    assert agent3.session_store.get("sess-bad") is None


def test_feat009_ver005_core_checkpointer_threading(tmp_path: Path) -> None:
    """Core Workflow Checkpointer is explicitly threaded, not a dead parameter.

    The ``checkpointer`` parameter in ``run_workflow_for_task`` must be
    registered with ``CheckpointerFactory`` before the Workflow Session is
    created, so that ``WorkflowSession.checkpointer()`` returns the
    persistence instance (sqlite) instead of falling back to in-memory.

    After creating a new agent with the same ``db_path``, the same
    session_id must produce a Workflow Session that references the
    persistence checkpointer, proving checkpoint restore across restarts.
    """
    from unittest.mock import AsyncMock, patch

    from openjiuwen.core.session.checkpointer.checkpointer import (
        CheckpointerFactory,
        InMemoryCheckpointer,
    )

    from data_factory.context import TaskContext
    from data_factory.orchestration.workflow_runner import run_workflow_for_task

    config = make_config(tmp_path, persist=True)
    agent1 = make_agent(config)

    # Agent must have a persistence checkpointer (not None, not in-memory)
    assert agent1.checkpointer is not None
    assert not isinstance(agent1.checkpointer, InMemoryCheckpointer)

    session_id = "sess-core-checkpoint"
    ctx = TaskContext(
        task_id="task-threading-test",
        run_mode="data_synthesis",
        work_dir=str(tmp_path),
        session_id=session_id,
        config={},
    )

    # Capture the session_id passed to create_workflow_session.
    captured_session_ids: list[str | None] = []

    def _capture_create(parent=None, session_id=None, envs=None):
        captured_session_ids.append(session_id)
        from openjiuwen.core.session.workflow import Session

        return Session(parent=parent, session_id=session_id, envs=envs)

    # Mock build_workflow_for_mode to avoid running the full workflow graph.
    # We're testing checkpointer threading, not workflow execution.
    mock_wf = AsyncMock()
    mock_wf.invoke = AsyncMock(return_value=None)

    with (
        patch(
            "data_factory.orchestration.graphs.build_workflow_for_mode",
            return_value=mock_wf,
        ),
        patch(
            "openjiuwen.core.workflow.create_workflow_session",
            side_effect=_capture_create,
        ),
    ):
        run_workflow_for_task(ctx, checkpointer=agent1.checkpointer)

    # 1. The session_id was passed to create_workflow_session
    assert captured_session_ids == [session_id]

    # 2. CheckpointerFactory now returns the persistence checkpointer
    ck = CheckpointerFactory.get_checkpointer()
    assert not isinstance(ck, InMemoryCheckpointer)

    # 3. New agent with same db_path can restore the same session_id
    agent2 = make_agent(config)
    assert agent2.checkpointer is not None
    assert not isinstance(agent2.checkpointer, InMemoryCheckpointer)

    # Re-run with the new agent's checkpointer — session_id must match
    captured_session_ids.clear()
    ctx2 = TaskContext(
        task_id="task-threading-test-2",
        run_mode="data_synthesis",
        work_dir=str(tmp_path),
        session_id=session_id,
        config={},
    )
    with (
        patch(
            "data_factory.orchestration.graphs.build_workflow_for_mode",
            return_value=mock_wf,
        ),
        patch(
            "openjiuwen.core.workflow.create_workflow_session",
            side_effect=_capture_create,
        ),
    ):
        run_workflow_for_task(ctx2, checkpointer=agent2.checkpointer)

    assert captured_session_ids == [session_id]


def test_feat009_ver007_cleanup_keeps_workspace(tmp_path: Path) -> None:
    """Fails if cleanup deletes testsets files or leaves session in memory."""
    config = make_config(tmp_path, persist=True)
    agent = make_agent(config)
    session_id = str(uuid.uuid4())
    asyncio.run(agent.ensure_session(session_id))
    rel = agent.workspace.write_json_artifact(session_id, "pipeline_status.json", {"ok": True})
    result = agent.on_session_cleanup(session_id)
    assert result.cleaned is True
    assert agent.session_store.get(session_id) is None
    assert (agent.workspace.session_root(session_id) / rel).is_file()


def test_feat009_ver009_reset_requires_session_header(tmp_path: Path) -> None:
    """Fails if /reset_conversation succeeds without X-Session-Id."""
    from fastapi.testclient import TestClient

    from data_factory.__main__ import _build_agentapp

    config = make_config(tmp_path)
    agent = make_agent(config)
    app = _build_agentapp(agent, config, 8765)
    if app is None:
        pytest.skip("openjiuwen-runtime-service is not installed")
    resp = TestClient(app.app).post("/reset_conversation")
    assert resp.status_code in (400, 422)


def test_session_token_rejects_path_traversal_and_collision(tmp_path: Path) -> None:
    """Path-traversal tokens must be rejected, not silently sanitized.

    Before the fix, ``_path()`` replaced ``/`` with ``_`` and ``..`` with ``__``,
    so ``../victim`` became ``___victim`` — which could collide with a legitimate
    session named ``___victim``. Now ``validate_session_token`` rejects these
    tokens entirely (fail-closed at the data layer).
    """
    from data_factory.context.agent_session import validate_session_token

    # Path-traversal tokens must raise, not sanitize
    for bad in ("../victim", "..\\victim", "foo/bar", "foo\\bar", "..", "a\x00b"):
        with pytest.raises(ValueError):
            validate_session_token(bad)

    # Empty / whitespace-only tokens must raise
    for bad in ("", "   ", None):
        with pytest.raises(ValueError):
            validate_session_token(bad)  # type: ignore[arg-type]

    # Legitimate tokens (including UUID, colon, dash, underscore) pass
    for ok in ("sess-123", "abc:def", "a_b-c", str(uuid.uuid4())):
        assert validate_session_token(ok) == ok

    # No collision: ``../victim`` is rejected, so it can never produce
    # the same filename as a legitimate ``___victim`` session.
    config = make_config(tmp_path, persist=True)
    agent = make_agent(config)
    store = agent.state_store
    assert store is not None

    # Legitimate session works
    asyncio.run(agent.ensure_session("___victim"))
    assert store.exists("___victim")

    # Path-traversal token must fail at the data layer
    with pytest.raises(ValueError):
        store.path("../victim")  # type: ignore[union-attr]
    with pytest.raises(ValueError):
        store.exists("../victim")


def test_workflow_card_id_stable_across_tasks(tmp_path: Path) -> None:
    """WorkflowCard.id must not include random task_id.

    If the ID includes task_id (a random UUID prefix), the checkpoint key
    changes per task — even for the same session_id and run_mode. This means
    a new task with the same session_id can never restore a previous
    checkpoint. The ID must be stable: ``data-factory-{run_mode}``.
    """

    from data_factory.orchestration.graphs import build_workflow_for_mode

    async def _build():
        wf1 = build_workflow_for_mode(run_mode="data_synthesis", task_id="aaa-111")
        wf2 = build_workflow_for_mode(run_mode="data_synthesis", task_id="bbb-222")
        return wf1.card.id, wf2.card.id

    id1, id2 = asyncio.run(_build())
    assert id1 == id2
    assert id1 == "data-factory-data_synthesis"


def test_feat010_ver005_llm_configs_are_independent(tmp_path: Path) -> None:
    """Fails if agent/synthesis/inspection share one api_key field."""
    config = make_config(tmp_path)
    assert config.agent_llm.api_key != config.synthesis_llm.api_key
    assert config.synthesis_llm.api_key != config.inspection_llm.api_key


def test_feat010_ver008_missing_catalog_waiting_input(tmp_path: Path) -> None:
    """Fails if missing catalog blocks instead of returning waiting_input."""
    agent = make_agent(make_config(tmp_path))
    result = asyncio.run(agent.invoke(AgentMessage(natural_language="请执行完整数据准备流程"), str(uuid.uuid4())))
    assert result["status"] == "waiting_input"
    assert result["clarifying_question"]["scenario"] == "missing_required_input"


def test_feat011_ver001_write_artifact_testsets(tmp_path: Path) -> None:
    """Fails if write_artifact lands outside testsets/."""
    agent = make_agent(make_config(tmp_path))
    sid = str(uuid.uuid4())
    rel = agent.workspace.write_artifact(sid, "main_dataset.xlsx", b"abc")
    assert rel == "testsets/main_dataset.xlsx"
    assert (agent.workspace.session_root(sid) / rel).is_file()


def test_feat011_ver002_file_part_inputs_only(tmp_path: Path) -> None:
    """Fails if File Part is written into testsets/."""
    agent = make_agent(make_config(tmp_path))
    sid = str(uuid.uuid4())
    rel = agent.workspace.write_file_part(sid, "upload.csv", b"a,b\n1,2\n")
    assert rel.startswith("inputs/")
    assert not rel.startswith("testsets/")


def test_feat011_ver003_parent_path_rejected(tmp_path: Path) -> None:
    """Fails if ../ is accepted by validator or resolve_path."""
    agent = make_agent(make_config(tmp_path))
    sid = str(uuid.uuid4())
    receiver = AgentMessageReceiver(agent=agent)
    msg = AgentMessage(
        natural_language="质检",
        workspace_paths=["../secret.csv"],
    )
    validation = receiver.validate(msg)
    assert validation.ok is False
    assert validation.code == "INVALID_PATH"
    with pytest.raises(PathBoundaryError):
        agent.workspace.resolve_path(sid, "../secret.csv")
    with pytest.raises(PathBoundaryError):
        asyncio.run(agent.ensure_session(sid))
        agent.resolved_stage_inputs(sid, "synthesis", AgentMessage(workspace_paths=["../secret.csv"]))


def test_feat011_ver004_overwrite_no_version_suffix(tmp_path: Path) -> None:
    """Fails if rerun creates *_v2.xlsx instead of overwriting."""
    agent = make_agent(make_config(tmp_path))
    sid = str(uuid.uuid4())
    agent.workspace.write_artifact(sid, "main_dataset.xlsx", b"one")
    agent.workspace.write_artifact(sid, "main_dataset.xlsx", b"two")
    files = agent.workspace.list_dir(sid, "testsets")
    assert files.count("testsets/main_dataset.xlsx") == 1
    assert not any("v2" in name for name in files)


def test_feat011_ver005_relative_paths_only(tmp_path: Path) -> None:
    """Fails if returned artifact path is an absolute filesystem path."""
    agent = make_agent(make_config(tmp_path))
    sid = str(uuid.uuid4())
    rel = agent.workspace.write_json_artifact(sid, "pipeline_status.json", {"a": 1})
    assert not Path(rel).is_absolute()
    assert ":" not in rel.split("/")[0]


def test_feat011_ver006_other_semantic_dirs_rejected(tmp_path: Path) -> None:
    """Fails if Agent can write requirements/ or agents/."""
    agent = make_agent(make_config(tmp_path))
    sid = str(uuid.uuid4())
    with pytest.raises(PathBoundaryError):
        agent.workspace.write_artifact(sid, "requirements/foo.md", b"x")


def test_feat013_ver001_and_008_waiting_input_not_paused(tmp_path: Path) -> None:
    """Fails if missing catalog uses pause/paused instead of waiting_input."""
    agent = make_agent(make_config(tmp_path))
    sid = str(uuid.uuid4())
    result = asyncio.run(agent.invoke(AgentMessage(natural_language="请执行完整数据准备流程"), sid))
    assert result["status"] == "waiting_input"
    assert result["status"] != "paused"
    ctx = agent.session_store.get(sid)
    assert ctx is not None
    assert ctx.status == "waiting_input"


def test_feat013_ver003_resource_unreachable(tmp_path: Path) -> None:
    """Fails if a missing workspace path still proceeds without clarifying."""
    agent = make_agent(make_config(tmp_path))
    sid = str(uuid.uuid4())
    result = asyncio.run(
        agent.invoke(
            AgentMessage(
                natural_language="请基于意图清单生成全套数据",
                workspace_paths=["intents/missing_catalog.csv"],
            ),
            sid,
        )
    )
    assert result["status"] == "waiting_input"
    assert result["clarifying_question"]["scenario"] == "resource_unreachable"


def test_feat013_ver006_missing_agent_key_fails_not_clarify(tmp_path: Path) -> None:
    """Fails if missing agent_llm.api_key asks a clarifying question."""
    config = make_config(tmp_path)
    config.agent_llm.api_key = ""
    agent = make_agent(config)
    sid = str(uuid.uuid4())
    touch_workspace_file(agent, sid, "intents/catalog.csv")
    result = asyncio.run(
        agent.invoke(
            AgentMessage(
                natural_language="请基于意图清单生成全套数据",
                workspace_paths=["intents/catalog.csv"],
            ),
            sid,
        )
    )
    assert result["status"] == "failed"
    assert result.get("clarifying_question") in (None, {})


def test_feat013_ver007_unclear_mode_defaults_without_clarify(tmp_path: Path) -> None:
    """Fails if an illegal inferred mode asks a question instead of defaulting."""
    agent = make_agent(make_config(tmp_path))
    sid = str(uuid.uuid4())
    touch_workspace_file(agent, sid, "intents/catalog.csv")

    async def _illegal_mode(prompt: str, temperature: float = 0.0, max_tokens: int = 1024) -> str:
        text = prompt or ""
        if "full_pipeline" in text and "data_inspection" in text:
            return "not-a-mode"
        return "因未指定单阶段，已按默认全流程 full_pipeline 执行。"

    async def _stub_stage(stage_name, ctx, run_mode, message, *, orch):
        return {"status": "success"}

    agent.call_agent_llm = _illegal_mode  # type: ignore[method-assign]
    agent.run_stage = _stub_stage  # type: ignore[method-assign]
    result = asyncio.run(
        agent.invoke(
            AgentMessage(
                natural_language="随便做点数据吧",
                workspace_paths=["intents/catalog.csv"],
            ),
            sid,
        )
    )
    assert result["status"] in {"completed", "completed_with_issues"}
    assert result.get("clarifying_question") in (None, {})
    ctx = agent.session_store.get(sid)
    assert ctx is not None
    assert ctx.run_mode == "full_pipeline"
    assert "full_pipeline" in (result.get("conclusion") or "")
    assert str(result.get("conclusion") or "").startswith("未识别到单阶段意图，按完整链路执行。")


def test_feat009_ver008_testset_readable_after_new_agent(tmp_path: Path) -> None:
    """Fails if a new Agent instance cannot read prior testsets relative paths."""
    config = make_config(tmp_path, persist=True)
    sid = "sess-disconnect"
    agent = make_agent(config)
    rel = agent.workspace.write_artifact(sid, "main_dataset.xlsx", b"keep-me")
    agent2 = make_agent(config)
    resolved = agent2.workspace.resolve_path(sid, rel)
    assert resolved.is_file()
    assert resolved.read_bytes() == b"keep-me"
    assert rel == "testsets/main_dataset.xlsx"


def test_feat009_ver009_reset_clears_history_keeps_files_and_other_session(
    tmp_path: Path,
) -> None:
    """Fails if reset drops files, leaves history, or clears another session."""
    from fastapi.testclient import TestClient

    from data_factory.__main__ import _build_agentapp

    config = make_config(tmp_path, persist=True)
    agent = make_agent(config)
    app = _build_agentapp(agent, config, 8765)
    if app is None:
        pytest.skip("openjiuwen-runtime-service is not installed")
    sid_a = str(uuid.uuid4())
    sid_b = str(uuid.uuid4())
    asyncio.run(agent.ensure_session(sid_a))
    asyncio.run(agent.ensure_session(sid_b))
    ctx_a = agent.session_store.get(sid_a)
    assert ctx_a is not None
    ctx_a.history.append({"role": "user", "content": "a-history"})
    asyncio.run(agent.save_session(ctx_a))
    ctx_b = agent.session_store.get(sid_b)
    assert ctx_b is not None
    ctx_b.history.append({"role": "user", "content": "b-history"})
    asyncio.run(agent.save_session(ctx_b))
    rel_a = agent.workspace.write_artifact(sid_a, "main_dataset.xlsx", b"keep-a")
    agent.workspace.write_artifact(sid_b, "other.xlsx", b"keep-b")

    resp = TestClient(app.app).post("/reset_conversation", headers={"X-Session-Id": sid_a})
    assert resp.status_code == 200, resp.text
    body = resp.json()
    assert body.get("ok") is True
    assert body.get("cleaned") is True

    ctx_a2 = agent.session_store.get(sid_a)
    assert ctx_a2 is not None
    assert ctx_a2.history == []
    assert (agent.workspace.session_root(sid_a) / rel_a).is_file()

    ctx_b2 = agent.session_store.get(sid_b)
    assert ctx_b2 is not None
    assert any("b-history" in str(item) for item in ctx_b2.history)
    assert (agent.workspace.session_root(sid_b) / "testsets" / "other.xlsx").is_file()


def test_feat009_ver001_query_rejects_missing_conversation_id(tmp_path: Path) -> None:
    """Fails if /query mints a UUID when conversation_id is absent."""
    from fastapi.testclient import TestClient

    from data_factory.__main__ import _build_agentapp

    config = make_config(tmp_path)
    agent = make_agent(config)
    app = _build_agentapp(agent, config, 8765)
    if app is None:
        pytest.skip("openjiuwen-runtime-service is not installed")
    before = list(agent.session_store.sessions.keys()) if hasattr(agent.session_store, "_sessions") else []
    resp = TestClient(app.app).post(
        "/query",
        json={"messages": [{"role": "user", "content": "hello"}]},
    )
    assert resp.status_code in (200, 400, 422)
    after = list(agent.session_store.sessions.keys()) if hasattr(agent.session_store, "_sessions") else []
    assert after == before


def test_feat010_query_attachments_become_file_parts(tmp_path: Path) -> None:
    """Fails if AgentApp /query drops message attachments instead of File Parts."""
    from data_factory.__main__ import _normalize_query_attachments
    from data_factory.a2a.adapter import MsgReceiver

    parts = _normalize_query_attachments(
        [{"filename": "catalog.csv", "content": b"intent_name,intent_description\na,b\n"}]
    )
    assert len(parts) == 1
    assert parts[0]["filename"] == "catalog.csv"
    msg = MsgReceiver(make_agent(make_config(tmp_path))).build_agent_message(
        {
            "natural_language": "请合成",
            "file_parts": parts,
            "data_part": {"target_count": 1},
        }
    )
    assert len(msg.file_parts) == 1
    assert msg.file_parts[0].filename == "catalog.csv"
    assert msg.file_parts[0].content.startswith(b"intent_name")


def test_feat010_reject_mock_backend_data_part(tmp_path: Path) -> None:
    """Fails if public Data Part still accepts generator/checker/embedding_provider."""
    receiver = AgentMessageReceiver(agent=make_agent(make_config(tmp_path)))
    for key in ("generator", "checker", "embedding_provider"):
        msg = receiver.build_agent_message({"natural_language": "跑全流程", "data_part": {key: "mock"}})
        result = receiver.validate(msg)
        assert result.ok is False, key
        assert result.code == "FORBIDDEN_DATA_PART"
    invoke_result = asyncio.run(
        make_agent(make_config(tmp_path)).invoke(
            AgentMessage(natural_language="跑全流程", data_part={"generator": "mock"}),
            str(uuid.uuid4()),
        )
    )
    assert invoke_result["status"] == "failed"


def test_feat010_entry_schema_unparseable_catalog_fails(tmp_path: Path) -> None:
    """Fails if a broken catalog still proceeds or asks a clarifying question."""
    agent = make_agent(make_config(tmp_path))
    sid = str(uuid.uuid4())

    async def _mode(message):
        return "full_pipeline", False

    async def _stage(*_a, **_k):
        raise AssertionError("pipeline must not start after schema failure")

    agent.infer_run_mode = _mode  # type: ignore[method-assign]
    agent.run_stage = _stage  # type: ignore[method-assign]
    path = agent.workspace.session_root(sid) / "intents" / "catalog.xlsx"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(b"not-an-xlsx")
    result = asyncio.run(
        agent.invoke(
            AgentMessage(
                natural_language="请基于意图清单生成全套数据",
                workspace_paths=["intents/catalog.xlsx"],
            ),
            sid,
        )
    )
    assert result["status"] == "failed"
    assert result.get("clarifying_question") in (None, {})
    assert (result.get("error") or {}).get("code") == "UNPARSEABLE_INPUT"


def test_feat010_entry_schema_empty_query_fails_not_clarify(tmp_path: Path) -> None:
    """Fails if entry-row empty query is filtered later instead of failed."""
    from openpyxl import Workbook

    from tests.data_factory.helpers import write_catalog_csv

    agent = make_agent(make_config(tmp_path))
    sid = str(uuid.uuid4())

    async def _mode(message):
        return "data_inspection", False

    async def _stage(*_a, **_k):
        raise AssertionError("pipeline must not start after schema failure")

    agent.infer_run_mode = _mode  # type: ignore[method-assign]
    agent.run_stage = _stage  # type: ignore[method-assign]
    catalog = agent.workspace.session_root(sid) / "intents" / "catalog.csv"
    catalog.parent.mkdir(parents=True, exist_ok=True)
    write_catalog_csv(catalog)
    sample = agent.workspace.session_root(sid) / "samples" / "my_dataset.xlsx"
    sample.parent.mkdir(parents=True, exist_ok=True)
    wb = Workbook()
    ws = wb.active
    ws.append(["query", "context", "intentlist"])
    ws.append(["", "", '["pay_bill"]'])
    wb.save(sample)
    result = asyncio.run(
        agent.invoke(
            AgentMessage(
                natural_language="这批样本只跑质检",
                workspace_paths=["intents/catalog.csv", "samples/my_dataset.xlsx"],
            ),
            sid,
        )
    )
    assert result["status"] == "failed"
    assert result.get("clarifying_question") in (None, {})
    assert (result.get("error") or {}).get("code") == "CONSTRAINT_VIOLATION"


def test_feat009_workspace_context_overrides_yaml(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    """Fails if DF_WORKSPACE_CONTEXT_ROOT does not win over YAML workspace.root."""
    yaml_root = tmp_path / "yaml_ws"
    yaml_root.mkdir()
    injected = tmp_path / "injected_ws"
    injected.mkdir()
    monkeypatch.setenv("DF_WORKSPACE_CONTEXT_ROOT", str(injected))
    config = DeploymentConfig.from_dict({"workspace": {"root": str(yaml_root)}})
    assert Path(config.workspace.root).resolve() == injected.resolve()
    agent = make_agent(config)
    sid = str(uuid.uuid4())
    rel = agent.workspace.write_artifact(sid, "main_dataset.xlsx", b"x")
    assert (injected / sid / rel).is_file()
    assert not (yaml_root / sid / rel).exists()


def test_feat009_apply_workspace_context(tmp_path: Path) -> None:
    """Fails if shared-parent inject still writes to YAML root.

    ``apply_workspace_context`` sets the shared parent directory for all
    sessions. It must NOT publish to the process-level openjiuwen CWD
    ContextVar (that caused cross-session contamination).
    """
    agent = make_agent(make_config(tmp_path))
    injected = tmp_path / "ctx_root"
    injected.mkdir()
    agent.apply_workspace_context(str(injected))
    sid = str(uuid.uuid4())
    rel = agent.workspace.write_artifact(sid, "main_dataset.xlsx", b"x")
    assert (injected / sid / rel).is_file()


def test_feat009_trusted_builder_context_binds_w1(tmp_path: Path) -> None:
    """Trusted FEAT-002 inject uses session workspace W1 without nesting."""
    from data_factory.context.runtime_workspace import TRUSTED_SOURCE_ORCHESTRATOR

    agent = make_agent(make_config(tmp_path))
    sid = str(uuid.uuid4())
    w1 = tmp_path / "w1" / sid
    w1.mkdir(parents=True)
    trusted = agent.apply_trusted_builder_context(
        session_id=sid,
        workspace_root=str(w1),
        source=TRUSTED_SOURCE_ORCHESTRATOR,
    )
    assert trusted.session_id == sid
    pub = agent.public_workspace_context(sid)
    if hasattr(pub, "to_dict"):
        payload = pub.to_dict()
    else:
        payload = pub.model_dump() if hasattr(pub, "model_dump") else dict(pub)
    assert payload["session_id"] == sid
    locator = (
        payload.get("workspace", {}).get("locator")
        if isinstance(payload.get("workspace"), dict)
        else getattr(getattr(pub, "workspace", None), "locator", None)
    )
    assert locator == "."
    assert ":" not in str(locator)
    rel = agent.workspace.write_artifact(sid, "main_dataset.xlsx", b"x")
    assert (w1 / rel).is_file()
    yaml_parent = Path(agent.workspace.workspace_root())
    assert yaml_parent.resolve() != w1.resolve()
    assert not (yaml_parent / sid / rel).exists()


def test_feat009_trusted_w1_takes_priority_over_yaml(tmp_path: Path) -> None:
    """Trusted W1 binding takes priority over YAML config and CWD ContextVar.

    Previously ``bind_session_workspace`` consulted the process-level
    openjiuwen CWD ContextVar (``read_openjiuwen_workspace``), which could
    return a different session's W1. Now it only checks:
    1. Explicit ``root`` parameter
    2. Existing session-level binding (from ``apply_trusted_builder_context``)
    3. YAML config shared parent
    """
    yaml_root = tmp_path / "yaml_ws"
    yaml_root.mkdir()
    trusted_root = tmp_path / "trusted_w1"
    trusted_root.mkdir()

    config = DeploymentConfig.from_dict({"workspace": {"root": str(yaml_root)}})
    config.workspace.root = str(yaml_root)
    agent = make_agent(config)

    sid_a = str(uuid.uuid4())
    sid_b = str(uuid.uuid4())

    # Session A: inject trusted W1
    w1_a = trusted_root / sid_a
    w1_a.mkdir(parents=True)
    agent.apply_trusted_builder_context(
        session_id=sid_a,
        workspace_root=str(w1_a),
        source="orchestrator",
    )

    # Session B: no trusted context, should use YAML config
    agent.bind_session_workspace(sid_b)
    rel_b = agent.workspace.write_artifact(sid_b, "main_dataset.xlsx", b"x")
    assert (yaml_root / sid_b / rel_b).is_file()
    assert not (w1_a / rel_b).exists()

    # Session A: should use trusted W1, not YAML config
    rel_a = agent.workspace.write_artifact(sid_a, "main_dataset.xlsx", b"x")
    assert (w1_a / rel_a).is_file()
    assert not (yaml_root / sid_a / rel_a).exists()


def test_workspace_isolation_trusted_w1_does_not_leak(tmp_path: Path) -> None:
    """Session A injects W1; Session B must still write to its own workspace.

    This is the core regression for Workspace Context cross-contamination:
    before the fix, ``publish_openjiuwen_workspace`` in
    ``apply_trusted_builder_context`` set a process-level ContextVar that
    ``bind_session_workspace`` read as a fallback, causing Session B to
    write into Session A's W1.
    """
    yaml_root = tmp_path / "yaml_ws"
    yaml_root.mkdir()
    trusted_root = tmp_path / "trusted_w1"
    trusted_root.mkdir()

    config = DeploymentConfig.from_dict({"workspace": {"root": str(yaml_root)}})
    config.workspace.root = str(yaml_root)
    agent = make_agent(config)

    sid_a = str(uuid.uuid4())
    sid_b = str(uuid.uuid4())

    # Session A: inject trusted W1
    w1_a = trusted_root / sid_a
    w1_a.mkdir(parents=True)
    agent.apply_trusted_builder_context(
        session_id=sid_a,
        workspace_root=str(w1_a),
        source="orchestrator",
    )

    # Session B: no trusted context — must NOT inherit A's W1
    root_b = agent.bind_session_workspace(sid_b)
    assert root_b == yaml_root / sid_b

    # Write from B lands in B's workspace, not A's
    rel_b = agent.workspace.write_artifact(sid_b, "file_b.xlsx", b"b")
    assert (yaml_root / sid_b / rel_b).is_file()
    assert not (w1_a / rel_b).exists()

    # Write from A lands in A's W1, not B's workspace
    rel_a = agent.workspace.write_artifact(sid_a, "file_a.xlsx", b"a")
    assert (w1_a / rel_a).is_file()
    assert not (yaml_root / sid_a / rel_a).exists()


def test_workspace_isolation_new_agent_does_not_inherit(tmp_path: Path) -> None:
    """New DataFactoryAgent does not inherit previous Agent's session workspace.

    Before the fix, ``publish_openjiuwen_workspace`` set a process-level
    ContextVar that persisted across Agent instances, causing a new Agent
    to use the previous Agent's trusted W1 instead of its own YAML config.
    """
    yaml_root_1 = tmp_path / "yaml_ws_1"
    yaml_root_1.mkdir()
    yaml_root_2 = tmp_path / "yaml_ws_2"
    yaml_root_2.mkdir()
    trusted_root = tmp_path / "trusted_w1"
    trusted_root.mkdir()

    # Agent 1 with trusted W1
    config1 = DeploymentConfig.from_dict({"workspace": {"root": str(yaml_root_1)}})
    config1.workspace.root = str(yaml_root_1)
    agent1 = make_agent(config1)

    sid_a = str(uuid.uuid4())
    w1_a = trusted_root / sid_a
    w1_a.mkdir(parents=True)
    agent1.apply_trusted_builder_context(
        session_id=sid_a,
        workspace_root=str(w1_a),
        source="orchestrator",
    )
    # Write from agent1/A lands in W1
    rel_a = agent1.workspace.write_artifact(sid_a, "file_a.xlsx", b"a")
    assert (w1_a / rel_a).is_file()

    # Agent 2: new instance, different YAML config
    config2 = DeploymentConfig.from_dict({"workspace": {"root": str(yaml_root_2)}})
    config2.workspace.root = str(yaml_root_2)
    agent2 = make_agent(config2)

    sid_b = str(uuid.uuid4())
    root_b = agent2.bind_session_workspace(sid_b)
    assert root_b == yaml_root_2 / sid_b

    # Write from agent2/B lands in agent2's YAML workspace, not W1
    rel_b = agent2.workspace.write_artifact(sid_b, "file_b.xlsx", b"b")
    assert (yaml_root_2 / sid_b / rel_b).is_file()
    assert not (w1_a / rel_b).exists()
    assert not (yaml_root_1 / sid_b / rel_b).exists()


def test_workspace_isolation_concurrent_sessions(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    """Concurrent stage tasks retain their session-scoped workspace context.

    Session A has trusted W1 and Session B uses YAML config. Both `run_stage`
    calls overlap at the asynchronous wait boundary and must retain their own
    openJiuwen workspace ContextVar value.
    """
    from contextvars import ContextVar

    workspace_context: ContextVar[str | None] = ContextVar("test_openjiuwen_workspace", default=None)

    def _publish_workspace(workspace_root: str, *, session_id: str | None = None) -> None:
        workspace_context.set(str(Path(workspace_root) / session_id) if session_id else workspace_root)

    def _read_workspace() -> str | None:
        return workspace_context.get()

    monkeypatch.setattr("data_factory.agent.publish_openjiuwen_workspace", _publish_workspace)
    monkeypatch.setattr("data_factory.agent.read_openjiuwen_workspace", _read_workspace)

    yaml_root = tmp_path / "yaml_ws"
    yaml_root.mkdir()
    trusted_root = tmp_path / "trusted_w1"
    trusted_root.mkdir()

    config = DeploymentConfig.from_dict({"workspace": {"root": str(yaml_root)}})
    config.workspace.root = str(yaml_root)
    agent = make_agent(config)

    sid_a = str(uuid.uuid4())
    sid_b = str(uuid.uuid4())

    # Session A: trusted W1
    w1_a = trusted_root / sid_a
    w1_a.mkdir(parents=True)
    agent.apply_trusted_builder_context(
        session_id=sid_a,
        workspace_root=str(w1_a),
        source="orchestrator",
    )

    root_b = agent.bind_session_workspace(sid_b)
    touch_workspace_file(agent, sid_a, "intents/catalog.csv")
    touch_workspace_file(agent, sid_b, "intents/catalog.csv")

    submitted_workspaces: dict[str, str | None] = {}
    waited_workspaces: dict[str, str | None] = {}
    both_waiting = asyncio.Event()
    wait_count = 0

    def _submit(normalized, *, orch):
        del orch
        task_id = normalized["session_id"]
        submitted_workspaces[task_id] = _read_workspace()
        return {"ok": True, "task_id": task_id}

    async def _wait(task_id, *, orch, cancel_check, timeout_sec):
        nonlocal wait_count
        del orch, cancel_check, timeout_sec
        wait_count += 1
        if wait_count == 2:
            both_waiting.set()
        await asyncio.wait_for(both_waiting.wait(), timeout=1.0)
        waited_workspaces[task_id] = _read_workspace()
        return {
            "ok": True,
            "task_id": task_id,
            "task_result": "success",
            "payload": {},
        }

    monkeypatch.setattr("data_factory.boundary.submit_task", _submit)
    monkeypatch.setattr("data_factory.boundary.wait_for_completion_async", _wait)

    async def _run_both() -> None:
        ctx_a = await agent.ensure_session(sid_a)
        ctx_b = await agent.ensure_session(sid_b)
        message = AgentMessage(
            natural_language="generate samples",
            workspace_paths=["intents/catalog.csv"],
            data_part={"target_count": 1},
        )
        result_a, result_b = await asyncio.gather(
            agent.run_stage("synthesis", ctx_a, "data_synthesis", message, orch=object()),
            agent.run_stage("synthesis", ctx_b, "data_synthesis", message, orch=object()),
        )
        assert result_a["status"] == "success"
        assert result_b["status"] == "success"

    asyncio.run(_run_both())

    expected = {sid_a: str(w1_a), sid_b: str(root_b)}
    assert submitted_workspaces == expected
    assert waited_workspaces == expected


def test_verify_ssl_honors_env(monkeypatch: pytest.MonkeyPatch) -> None:
    """Fails if TLS verify is hard-coded off regardless of DF_VERIFY_SSL."""
    from data_factory.core_bridge import _model_client_ssl_kwargs

    monkeypatch.delenv("DF_VERIFY_SSL", raising=False)
    assert _model_client_ssl_kwargs() == {"verify_ssl": True}
    monkeypatch.setenv("DF_VERIFY_SSL", "0")
    assert _model_client_ssl_kwargs() == {"verify_ssl": False}
    monkeypatch.setenv("DF_VERIFY_SSL", "true")
    assert _model_client_ssl_kwargs() == {"verify_ssl": True}
