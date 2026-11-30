"""FEAT-002 VER-001~004：会话创建/历史隔离/独立删除/无 taskId。"""

from __future__ import annotations

import sqlite3
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from webui.backend.app import SESSIONS_DB_NAME
from webui.backend.sessions import SessionStore
from webui.backend.workspaces import SKELETON_DIRS


def open_store(config) -> SessionStore:
    """打开与被测 app 同一状态库（WAL 支持多连接），供测试注入历史事件。"""
    return SessionStore(Path(config.state_root) / SESSIONS_DB_NAME)


def append_event(store: SessionStore, session_id: str, text: str) -> int:
    return store.append_event(session_id, role="user", kind="message", payload={"text": text})


def workspace_dir(config, session_id: str) -> Path:
    return Path(config.workspace_root) / session_id


class TestVer001CreateSession:
    @staticmethod
    def test_create_returns_unique_id_and_skeleton(self, client: TestClient, config) -> None:
        resp = client.post("/api/sessions")
        assert resp.status_code == 201
        body = resp.json()
        session_id = body["session_id"]
        assert len(session_id) == 32  # uuid4().hex，不透明
        assert body["lifecycle_state"] == "pending"
        assert body["workspace_rel"] == session_id
        workspace = workspace_dir(config, session_id)
        assert workspace.is_dir()
        assert sorted(p.name for p in workspace.iterdir()) == sorted(SKELETON_DIRS)

    @staticmethod
    def test_two_sessions_have_distinct_ids(client: TestClient) -> None:
        first = client.post("/api/sessions").json()["session_id"]
        second = client.post("/api/sessions").json()["session_id"]
        assert first != second

    @staticmethod
    def test_client_supplied_workspace_path_is_ignored(self, client: TestClient, config) -> None:
        """VER-001：请求体携带自定义工作区绝对路径 → 忽略，不可注入。"""
        injected = str(Path(config.workspace_root) / "evil")
        resp = client.post(
            "/api/sessions",
            json={
                "workspace_root": injected,
                "workspace": injected,
                "path": injected,
            },
        )
        assert resp.status_code == 201
        body = resp.json()
        # 映射仍由后端按配置生成：workspace_rel == session_id。
        assert body["workspace_rel"] == body["session_id"]
        # 响应不回显注入路径。
        assert injected not in resp.text
        # 磁盘上不存在注入目录。
        assert not (Path(config.workspace_root) / "evil").exists()

    @staticmethod
    def test_invalid_session_id_shape_404(client: TestClient) -> None:
        """非后端生成的 id 形状（含路径注入尝试）一律 404，不触文件系统。"""
        for bad in ("../webui", "abc", "0" * 31, "%2e%2e%2fwebui"):
            assert client.get(f"/api/sessions/{bad}").status_code == 404, bad


class TestVer002HistoryIsolation:
    @staticmethod
    def test_histories_do_not_cross(client: TestClient, config) -> None:
        """VER-002：切换会话只看到该会话的用户可见历史。"""
        s1 = client.post("/api/sessions").json()["session_id"]
        s2 = client.post("/api/sessions").json()["session_id"]
        store = open_store(config)
        append_event(store, s1, "会话一消息 A")
        append_event(store, s1, "会话一消息 B")
        append_event(store, s2, "会话二消息 C")

        events1 = client.get(f"/api/sessions/{s1}").json()["events"]
        events2 = client.get(f"/api/sessions/{s2}").json()["events"]
        assert [e["payload"]["text"] for e in events1] == ["会话一消息 A", "会话一消息 B"]
        assert [e["payload"]["text"] for e in events2] == ["会话二消息 C"]

    @staticmethod
    def test_after_seq_returns_only_later_events(self, client: TestClient, config) -> None:
        session_id = client.post("/api/sessions").json()["session_id"]
        store = open_store(config)
        append_event(store, session_id, "第一条")
        append_event(store, session_id, "第二条")
        append_event(store, session_id, "第三条")
        resp = client.get(f"/api/sessions/{session_id}", params={"after_seq": 1}).json()
        assert [e["payload"]["text"] for e in resp["events"]] == ["第二条", "第三条"]

    @staticmethod
    def test_list_shows_sessions_with_lifecycle(self, client: TestClient) -> None:
        client.post("/api/sessions")
        client.post("/api/sessions")
        resp = client.get("/api/sessions")
        assert resp.status_code == 200
        sessions = resp.json()["sessions"]
        assert len(sessions) == 2
        for item in sessions:
            assert set(item) == {
                "session_id",
                "title",
                "lifecycle_state",
                "created_at",
                "updated_at",
                "workspace_rel",
            }


class TestVer003DeleteIndependence:
    @staticmethod
    def test_delete_record_keeps_workspace(client: TestClient, config) -> None:
        """VER-003：删除会话记录 ≠ 删除工作区。"""
        session_id = client.post("/api/sessions").json()["session_id"]
        resp = client.delete(f"/api/sessions/{session_id}")
        assert resp.status_code == 204
        # 记录已删：列表与详情均不可见。
        assert all(s["session_id"] != session_id for s in client.get("/api/sessions").json()["sessions"])
        assert client.get(f"/api/sessions/{session_id}").status_code == 404
        assert client.delete(f"/api/sessions/{session_id}").status_code == 404
        # 工作区文件仍在。
        assert workspace_dir(config, session_id).is_dir()

    @staticmethod
    def test_delete_workspace_keeps_record(client: TestClient, config) -> None:
        session_id = client.post("/api/sessions").json()["session_id"]
        resp = client.delete(f"/api/sessions/{session_id}/workspace")
        assert resp.status_code == 204
        assert not workspace_dir(config, session_id).exists()
        # 会话记录仍在。
        assert client.get(f"/api/sessions/{session_id}").status_code == 200

    @staticmethod
    def test_workspace_deletable_after_record_deleted(self, client: TestClient, config) -> None:
        """US-003 完整链：删记录后仍可明确删工作区。"""
        session_id = client.post("/api/sessions").json()["session_id"]
        assert client.delete(f"/api/sessions/{session_id}").status_code == 204
        assert client.delete(f"/api/sessions/{session_id}/workspace").status_code == 204
        assert not workspace_dir(config, session_id).exists()

    @staticmethod
    def test_delete_workspace_twice_404(client: TestClient) -> None:
        session_id = client.post("/api/sessions").json()["session_id"]
        assert client.delete(f"/api/sessions/{session_id}/workspace").status_code == 204
        assert client.delete(f"/api/sessions/{session_id}/workspace").status_code == 404

    @staticmethod
    def test_delete_unknown_workspace_404(client: TestClient, config) -> None:
        """会话存在但工作区目录不存在（如手工移除）→ 404 而非 500。"""
        session_id = client.post("/api/sessions").json()["session_id"]
        import shutil

        shutil.rmtree(workspace_dir(config, session_id))
        assert client.delete(f"/api/sessions/{session_id}/workspace").status_code == 404

    @staticmethod
    def test_responses_have_no_absolute_paths(self, client: TestClient, config) -> None:
        """VER-003：所有 sessions 响应不含服务端绝对路径。"""
        session_id = client.post("/api/sessions").json()["session_id"]
        responses = [
            client.get("/api/sessions"),
            client.get(f"/api/sessions/{session_id}"),
            client.delete(f"/api/sessions/{session_id}"),
        ]
        another = client.post("/api/sessions").json()["session_id"]
        responses.append(client.delete(f"/api/sessions/{another}/workspace"))
        for resp in responses:
            combined = resp.text + str(resp.headers)
            assert str(Path(config.state_root)) not in combined
            assert str(Path(config.workspace_root)) not in combined


class TestDeleteDuringActiveTurn:
    """评审 M1 回归：活跃编排轮期间删除会话记录 → 409。

    路由层用注入的 is_turn_active 谓词判定（生产装配来自
    SessionOrchestrator，见 app.py）；本组测试直装独立 FastAPI app
    验证路由契约本身，谓词语义另见 test_query.py 核心层。
    """

    @staticmethod
    def _install(config, active_ids: set[str]) -> TestClient:
        from fastapi import FastAPI

        from webui.backend.sessions import install_sessions_routes
        from webui.backend.workspaces import WorkspaceManager

        app = FastAPI()
        store = SessionStore(Path(config.state_root) / "sessions-guard.db")
        workspaces = WorkspaceManager(workspace_root=config.workspace_root)
        install_sessions_routes(
            app,
            store,
            workspaces,
            is_turn_active=lambda sid: sid in active_ids,
        )
        return TestClient(app)

    def test_active_turn_delete_rejected_409(self, client: TestClient, config) -> None:
        active: set[str] = set()
        guarded = self._install(config, active)
        session_id = guarded.post("/api/sessions").json()["session_id"]
        active.add(session_id)  # 轮开始

        resp = guarded.delete(f"/api/sessions/{session_id}")
        assert resp.status_code == 409
        # 记录未被删除。
        assert guarded.get(f"/api/sessions/{session_id}").status_code == 200

        active.discard(session_id)  # 轮结束
        assert guarded.delete(f"/api/sessions/{session_id}").status_code == 204

    def test_active_turn_of_one_session_does_not_block_others(self, client: TestClient, config) -> None:
        active: set[str] = set()
        guarded = self._install(config, active)
        busy = guarded.post("/api/sessions").json()["session_id"]
        idle = guarded.post("/api/sessions").json()["session_id"]
        active.add(busy)

        assert guarded.delete(f"/api/sessions/{idle}").status_code == 204
        assert guarded.delete(f"/api/sessions/{busy}").status_code == 409

    @staticmethod
    def test_guard_absent_keeps_delete_allowed(config) -> None:
        """未注入谓词（如单测直装）时跳过校验：保持既有行为。"""
        from fastapi import FastAPI

        from webui.backend.sessions import install_sessions_routes
        from webui.backend.workspaces import WorkspaceManager

        app = FastAPI()
        store = SessionStore(Path(config.state_root) / "sessions-noguard.db")
        install_sessions_routes(app, store, WorkspaceManager(workspace_root=config.workspace_root))
        unguarded = TestClient(app)
        session_id = unguarded.post("/api/sessions").json()["session_id"]
        assert unguarded.delete(f"/api/sessions/{session_id}").status_code == 204


class TestVer004NoTaskId:
    @staticmethod
    def test_api_never_uses_task_id_as_session_handle(self, client: TestClient, config) -> None:
        """VER-004：界面/API 不以 taskId 标识 Builder Session。"""
        session_id = client.post("/api/sessions").json()["session_id"]
        store = open_store(config)
        append_event(store, session_id, "内容")
        for path in (
            "/api/sessions",
            f"/api/sessions/{session_id}",
        ):
            assert "taskId" not in client.get(path).text
        assert "taskId" not in client.post("/api/sessions").text

    @staticmethod
    def test_frontend_bundle_has_no_task_id() -> None:
        frontend_dir = Path(__file__).resolve().parents[2] / "src" / "webui" / "frontend"
        for asset in frontend_dir.iterdir():
            if asset.is_file():
                assert "taskId" not in asset.read_text(encoding="utf-8"), asset.name

    @staticmethod
    def test_us004_webui_history_has_no_agent_reset_path(self, client: TestClient, config) -> None:
        """US-004：WebUI 历史独立于 Agent Session——无 Agent 重置/Checkpoint API。"""
        session_id = client.post("/api/sessions").json()["session_id"]
        store = open_store(config)
        append_event(store, session_id, "应保留的历史")
        paths = client.get("/openapi.json").json()["paths"]
        assert not any("checkpoint" in path.lower() or "agent-session" in path.lower() for path in paths)
        events = client.get(f"/api/sessions/{session_id}").json()["events"]
        assert [e["payload"]["text"] for e in events] == ["应保留的历史"]


class TestSessionStoreUnit:
    @staticmethod
    def test_seq_increments_per_session(config) -> None:
        store = SessionStore(Path(config.state_root) / "sessions-a.db")
        s1 = store.create_session().session_id
        s2 = store.create_session().session_id
        assert store.append_event(s1, role="user", kind="message", payload={}) == 1
        assert store.append_event(s1, role="user", kind="message", payload={}) == 2
        # 新会话 seq 从 1 重新计数（会话内序，§5.2）。
        assert store.append_event(s2, role="user", kind="message", payload={}) == 1

    @staticmethod
    def test_soft_deleted_hidden_but_row_kept(config) -> None:
        store = SessionStore(Path(config.state_root) / "sessions-b.db")
        session_id = store.create_session().session_id
        assert store.soft_delete_session(session_id) is True
        assert store.list_sessions() == []
        assert store.get_session(session_id) is None
        # 软删行保留（workspace 映射仍可查，供删工作区）。
        assert store.get_session(session_id, include_deleted=True) is not None
        assert store.soft_delete_session(session_id) is False

    @staticmethod
    def test_append_event_validates_role_and_kind(config) -> None:
        store = SessionStore(Path(config.state_root) / "sessions-c.db")
        session_id = store.create_session().session_id
        with pytest.raises(ValueError):
            store.append_event(session_id, role="agent", kind="message", payload={})
        with pytest.raises(ValueError):
            store.append_event(session_id, role="user", kind="unknown", payload={})

    @staticmethod
    def test_append_event_unknown_session_raises(config) -> None:
        store = SessionStore(Path(config.state_root) / "sessions-d.db")
        with pytest.raises(KeyError):
            store.append_event("f" * 32, role="user", kind="message", payload={})

    @staticmethod
    def test_client_submit_id_unique_per_session(config) -> None:
        """§5.2：(session_id, client_submit_id) 非空时唯一（幂等键基础）。"""
        store = SessionStore(Path(config.state_root) / "sessions-e.db")
        session_id = store.create_session().session_id
        store.append_event(
            session_id,
            role="user",
            kind="message",
            payload={},
            client_submit_id="submit-1",
        )
        with pytest.raises(sqlite3.IntegrityError):
            store.append_event(
                session_id,
                role="user",
                kind="message",
                payload={},
                client_submit_id="submit-1",
            )

    @staticmethod
    def test_append_event_updates_session_updated_at(config) -> None:
        store = SessionStore(Path(config.state_root) / "sessions-f.db")
        session_id = store.create_session().session_id
        before = store.get_session(session_id).updated_at
        store.append_event(session_id, role="user", kind="message", payload={})
        after = store.get_session(session_id).updated_at
        assert after >= before
