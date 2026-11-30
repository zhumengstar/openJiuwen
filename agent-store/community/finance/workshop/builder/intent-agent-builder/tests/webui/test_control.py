"""FEAT-005 测试：任务控制——取消。

两层覆盖：
- HTTP 层（TestClient + httpx.MockTransport 假 Orchestrator）：control 路由
  契约（受理/no_active_turn/400/404）、VER-003 前端无 taskId 直连路径；
- 编排核心层（asyncio.run 直驱 SessionOrchestrator）：取消时序——
  VER-001（意图转发 + 确认状态经事件流回推）、VER-002（仅断开≠取消）、
  终态竞态（result 先到不被取消覆盖）、建连窗口取消、传输断开转发。

取消转发机制（L2 §8 与 orchestrator 现实对齐）：AgentApp 无独立取消
端点，``/query`` 检测客户端断连即触发取消级联——故"转发取消意图"的
协议载体是后端主动断开其持有的 SSE 连接（``OrchestratorClient.cancel_stream``
→ ``response.aclose``）。Mock 下 ``AsyncIteratorByteStream.aclose`` 为
no-op（已核验 httpx 源码），传输层真实断开由消费循环的取消检查兜底；
生产 AsyncHTTPTransport 下 aclose 直接断 TCP 连接。
"""

from __future__ import annotations

import asyncio
import json
from pathlib import Path

import httpx
from fastapi.testclient import TestClient

from tests.webui.conftest import ORCHESTRATOR_BASE_URL, absolute_url_prefix
from tests.webui.test_query import (
    create_session,
    install_fake_orchestrator,
    post_query,
    sse_response,
    std_chunks,
    stored_events,
)
from webui.backend.orchestration import SessionOrchestrator
from webui.backend.orchestrator_client import OrchestratorClient
from webui.backend.sessions import SessionStore
from webui.backend.workspaces import WorkspaceManager


def post_control(client: TestClient, session_id: str, body: object):
    return client.post(f"/api/sessions/{session_id}/control", json=body)


# ---------------------------------------------------------------------------
# HTTP 层：control 路由契约
# ---------------------------------------------------------------------------


class TestControlHttp:
    @staticmethod
    def test_control_without_active_turn_is_idempotent(client: TestClient) -> None:
        """无活跃消费时取消：200 + no_active_turn，不写任何事件。"""
        install_fake_orchestrator(client, lambda request: sse_response(std_chunks()))
        session_id = create_session(client)

        for _ in range(2):  # 重复取消同样幂等
            resp = post_control(client, session_id, {"control": "cancel"})
            assert resp.status_code == 200, resp.text
            assert resp.json() == {
                "session_id": session_id,
                "status": "no_active_turn",
            }
        assert stored_events(client, session_id) == []

    @staticmethod
    def test_control_contract_validation(client: TestClient) -> None:
        """错误契约：未知 action/缺字段 400；会话不存在 404。"""
        install_fake_orchestrator(client, lambda request: sse_response(std_chunks()))
        session_id = create_session(client)

        # 未知控制意图（暂停不在本 feature 范围）：400，非 5xx。
        for bad in ({"control": "pause"}, {"control": ""}, {"foo": 1}):
            resp = post_control(client, session_id, bad)
            assert resp.status_code == 400, (bad, resp.text)

        # 不存在的会话：404。
        resp = post_control(client, "0" * 32, {"control": "cancel"})
        assert resp.status_code == 404
        assert stored_events(client, session_id) == []

    @staticmethod
    def test_control_after_finished_turn_falls_back(client: TestClient) -> None:
        """轮次结束后取消：回落 no_active_turn（幂等语义）。"""
        install_fake_orchestrator(client, lambda request: sse_response(std_chunks()))
        session_id = create_session(client)

        frames = post_query(client, session_id, text="先跑完一轮")
        assert ("user", "message") in [(f["role"], f["kind"]) for f in frames]

        resp = post_control(client, session_id, {"control": "cancel"})
        assert resp.status_code == 200
        assert resp.json()["status"] == "no_active_turn"
        # 已完成的轮次不受取消影响：终态事件原样保留。
        kinds = [e["kind"] for e in stored_events(client, session_id)]
        assert kinds == ["message", "progress", "progress", "message"]

    @staticmethod
    def test_ver003_frontend_no_direct_task_cancel() -> None:
        """VER-003：前端无"直接取消专业 Agent taskId"的用户主路径。

        取消只发 POST …/control（编排层转发意图）；不出现 A2A cancel_task、
        taskId 或专业 Agent 地址直连。
        """
        frontend_dir = Path(__file__).resolve().parents[2] / "src" / "webui" / "frontend"
        app_js = (frontend_dir / "app.js").read_text(encoding="utf-8")
        index_html = (frontend_dir / "index.html").read_text(encoding="utf-8")

        assert 'id="cancel-btn"' in index_html  # 取消按钮存在
        assert "/control" in app_js  # 经编排层 control 路由转发
        assert "cancel_requested" not in app_js  # 前端不伪造后端取消语义
        for forbidden in ("cancel_task", "taskId", "task_id"):
            assert forbidden not in app_js, forbidden  # 无 A2A taskId 直控
        assert "8090" not in app_js and absolute_url_prefix("http") not in app_js


# ---------------------------------------------------------------------------
# 编排核心层：取消时序（VER-001/002、竞态）
# ---------------------------------------------------------------------------


class TestControlCore:
    """asyncio.run 直驱 SessionOrchestrator：绕开 TestClient 传输模型。"""

    @staticmethod
    def _build(tmp_path: Path, handler):
        (tmp_path / "state").mkdir(exist_ok=True)
        (tmp_path / "workspace").mkdir(exist_ok=True)
        store = SessionStore(tmp_path / "state" / "sessions.db")
        workspaces = WorkspaceManager(workspace_root=str(tmp_path / "workspace"))
        client = OrchestratorClient(ORCHESTRATOR_BASE_URL, transport=httpx.MockTransport(handler))
        return store, workspaces, SessionOrchestrator(store, workspaces, client)

    @staticmethod
    async def _wait_for(predicate, timeout_s: float = 2.0) -> None:
        for _ in range(int(timeout_s / 0.01)):
            if predicate():
                return
            await asyncio.sleep(0.01)
        raise AssertionError("condition not reached in time")

    @staticmethod
    def _sse_frames(chunks: list[dict]) -> bytes:
        return "".join("data: " + json.dumps(c, ensure_ascii=False) + "\n\n" for c in chunks).encode()

    def test_ver001_cancel_confirmed_via_event_stream(self, tmp_path: Path) -> None:
        """VER-001：取消意图转发；确认状态（control 事件 + cancelled）经 事件流回推——后端收尾写入，前端/本地不伪造。"""
        progress_chunk = std_chunks()[0]

        async def handler(request):
            async def raw():
                # 持续块流（模拟长任务在途）：取消后下一块到达即触发
                # 消费循环的取消检查（Mock 下 aclose 为 no-op，见模块注释）。
                while True:
                    yield self._sse_frames([progress_chunk])
                    await asyncio.sleep(0.02)

            return httpx.Response(
                200,
                headers={"content-type": "text/event-stream"},
                content=raw(),
            )

        async def scenario():
            store, _, orch = self._build(tmp_path, handler)
            session_id = store.create_session().session_id

            handle = await orch.submit(session_id, text="构建中……")
            await self._wait_for(lambda: len(store.list_events(session_id)) >= 2)

            # 取消转发：受理 + 断开活跃流（意图标记在 context 上）。
            status = await orch.cancel(session_id)
            assert status == "accepted"

            # 收尾：control 事件（本轮确认终态）+ cancelled 生命周期。
            await self._wait_for(lambda: store.get_session(session_id).lifecycle_state == "cancelled")
            events = store.list_events(session_id)
            kinds = [e.kind for e in events]
            # 用户消息 → 若干 progress → control 终态；无伪造的业务终态。
            assert kinds[0] == "message"
            assert kinds[-1] == "control"
            assert set(kinds) <= {"message", "progress", "control"}
            assert ("orchestrator", "message") not in [(e.role, e.kind) for e in events]
            control = events[-1]
            assert control.role == "user"
            assert control.payload["control"] == "cancel"
            assert control.seq > handle.user_seq

            # 活跃消费已结束：可再次提交（取消不留下 409 死锁）。
            handle2 = await orch.submit(session_id, text="取消后重提")
            assert handle2.user_seq > handle.user_seq
            # 第二轮同样可取消（取消→重提→再取消循环可用），并让消费
            # 任务收尾、事件循环干净退出。
            assert await orch.cancel(session_id) == "accepted"
            await self._wait_for(lambda: len([e for e in store.list_events(session_id) if e.kind == "control"]) == 2)

        asyncio.run(scenario())

    def test_ver002_browser_disconnect_is_not_cancel(self, tmp_path: Path) -> None:
        """VER-002：仅浏览器断开（退订流）不产生取消——消费继续、终态权威。"""
        released = asyncio.Event()

        async def handler(request):
            await released.wait()
            return sse_response(std_chunks(evaluation_passed=True))

        async def scenario():
            store, _, orch = self._build(tmp_path, handler)
            session_id = store.create_session().session_id
            await orch.submit(session_id, text="断线≠取消")

            async def browser():
                stream = orch.stream_turn(session_id, user_seq=1)
                async for _event in stream:
                    return  # 收到 user 事件即断开（浏览器侧）

            await browser()  # 浏览器已离开
            released.set()  # Orchestrator 返回完整流

            # 消费独立完成：终态权威给出 passed（非 cancelled），无 control。
            await self._wait_for(lambda: store.get_session(session_id).lifecycle_state == "passed")
            events = store.list_events(session_id)
            assert "control" not in [e.kind for e in events]
            assert [e.kind for e in events] == [
                "message",
                "progress",
                "progress",
                "message",
            ]

        asyncio.run(scenario())

    def test_cancel_racing_terminal_keeps_verdict(self, tmp_path: Path) -> None:
        """竞态：result 已落库（终态权威）后取消到达——不覆盖、不补事件。"""
        open_gate = asyncio.Event()

        async def handler(request):
            async def raw():
                yield self._sse_frames([std_chunks(evaluation_passed=True)[2]])
                await open_gate.wait()  # result 已发但连接仍开着（在途）

            return httpx.Response(200, headers={"content-type": "text/event-stream"}, content=raw())

        async def scenario():
            store, _, orch = self._build(tmp_path, handler)
            session_id = store.create_session().session_id
            await orch.submit(session_id, text="恰好完成时取消")
            await self._wait_for(lambda: store.get_session(session_id).lifecycle_state == "passed")

            status = await orch.cancel(session_id)  # 连接仍活跃 → accepted
            assert status == "accepted"
            await asyncio.sleep(0.05)

            # 终态权威保留：passed 不被改成 cancelled，无 control/error 事件。
            assert store.get_session(session_id).lifecycle_state == "passed"
            kinds = [e.kind for e in store.list_events(session_id)]
            assert "control" not in kinds and "error" not in kinds
            # 流结束后收尾仍尊重终态（竞态保护的稳定态），并等消费退出。
            open_gate.set()
            await self._wait_for(lambda: session_id not in orch.active)
            assert store.get_session(session_id).lifecycle_state == "passed"
            assert "control" not in [e.kind for e in store.list_events(session_id)]

        asyncio.run(scenario())

    def test_cancel_before_connection_established(self, tmp_path: Path) -> None:
        """建连窗口内取消：意图已置位，首块到达即停止消费（不落后续事件）。"""
        connect_allowed = asyncio.Event()

        async def handler(request):
            await connect_allowed.wait()  # 建连挂起（消费任务已起）
            return sse_response(std_chunks())

        async def scenario():
            store, _, orch = self._build(tmp_path, handler)
            session_id = store.create_session().session_id
            await orch.submit(session_id, text="抢在建连前取消")
            await asyncio.sleep(0.02)  # 消费任务运行中、连接未建立

            status = await orch.cancel(session_id)
            assert status == "accepted"  # 意图标记（无活跃流可断也受理）

            connect_allowed.set()  # 首块到达 → 循环检查取消 → 停止
            await self._wait_for(lambda: store.get_session(session_id).lifecycle_state == "cancelled")
            kinds = [e.kind for e in store.list_events(session_id)]
            assert kinds == ["message", "control"]  # progress 未落库

        asyncio.run(scenario())

    def test_cancel_stream_closes_registered_response(self, tmp_path: Path) -> None:
        """
        转发即断开：cancel() 命中活跃流注册表并调用 response.aclose （is_closed 置位——Mock 下传输 no-op，生产 AsyncHTTPTransport 下即 断 TCP 连接触发
        AgentApp 断连取消级联）；消费停止后注册表清理。
        """
        progress_chunk = std_chunks()[0]

        async def handler(request):
            async def raw():
                while True:
                    yield self._sse_frames([progress_chunk])
                    await asyncio.sleep(0.02)

            return httpx.Response(200, headers={"content-type": "text/event-stream"}, content=raw())

        async def scenario():
            store, _, orch = self._build(tmp_path, handler)
            session_id = store.create_session().session_id
            await orch.submit(session_id, text="断开转发验证")
            await self._wait_for(lambda: len(store.list_events(session_id)) >= 2)

            # 注册表命中；取消转发对响应执行了 aclose（断开的直接证据）。
            registered = orch.client.active_streams.get(session_id)
            assert registered is not None
            assert await orch.cancel(session_id) == "accepted"
            assert registered.is_closed is True

            await self._wait_for(lambda: store.get_session(session_id).lifecycle_state == "cancelled")
            # 消费结束后注册表必然清理（stream_query finally 注销）。
            assert session_id not in orch.client.active_streams

        asyncio.run(scenario())
