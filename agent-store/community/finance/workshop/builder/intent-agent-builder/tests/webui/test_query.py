"""FEAT-004 测试：单入口对话提交、SSE 流式映射、并发/幂等/消费解耦。

两层覆盖：
- HTTP 层（TestClient + httpx.MockTransport 假 Orchestrator）：路由契约、
  VER-001~005 事件语义、lifecycle 映射、after_seq 补齐、受信通道请求形状；
- 编排核心层（asyncio.run 直驱 SessionOrchestrator）：并发冲突、幂等重放、
  浏览器断开与消费任务解耦（§5.1.1）——这些时序行为在同步 TestClient 的
  传输模型下不可靠，故绕开 HTTP 层直测。
"""

from __future__ import annotations

import asyncio
import json
import threading
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient

from tests.webui.conftest import ORCHESTRATOR_BASE_URL
from webui.backend.orchestration import QueryConflictError, SessionOrchestrator
from webui.backend.orchestrator_client import OrchestratorClient
from webui.backend.sessions import SessionStore
from webui.backend.workspaces import WorkspaceManager

# ---------------------------------------------------------------------------
# 假 Orchestrator：构造 /query SSE 响应
# ---------------------------------------------------------------------------


def std_chunks(reply: str = "构建完成", **result_extra: object) -> list[dict]:
    """一轮典型编排：两条 progress（含协议敏感字段）+ 一条 result。"""
    return [
        {
            "type": "progress",
            "stage": "ingestion",
            "agent": "intent-ingestion",
            "state": "working",
            "task_id": "task-opaque-1",
            "text": "正在理解意图",
            "conversation_id": "conv-internal",
            "instance_token": "tok-internal",
        },
        {
            "type": "progress",
            "stage": "evaluation",
            "agent": "evaluation",
            "state": "working",
            "task_id": "task-opaque-2",
            "text": "评测进行中",
            "conversation_id": "conv-internal",
            "instance_token": "tok-internal",
        },
        {
            "type": "result",
            "text": reply,
            "conversation_id": "conv-internal",
            "instance_token": "tok-internal",
            "stopped_by_disconnect": False,
            **result_extra,
        },
    ]


def sse_response(chunks: list[dict]) -> httpx.Response:
    body = "".join("data: " + json.dumps(chunk, ensure_ascii=False) + "\n\n" for chunk in chunks)
    return httpx.Response(200, headers={"content-type": "text/event-stream"}, content=body.encode())


def install_fake_orchestrator(
    client: TestClient,
    handler,
    *,
    token: str | None = None,
) -> None:
    """替换受信通道实现（MockTransport），其余装配保持生产路径。"""
    orchestration = client.app.state.orchestration
    orchestration.client = OrchestratorClient(
        ORCHESTRATOR_BASE_URL,
        token=token,
        transport=httpx.MockTransport(handler),
    )


def create_session(client: TestClient) -> str:
    resp = client.post("/api/sessions")
    assert resp.status_code == 201
    return resp.json()["session_id"]


def post_query(
    client: TestClient,
    session_id: str,
    text: str = "帮我构建意图识别 Agent",
    submit_id: str | None = None,
):
    url = f"/api/sessions/{session_id}/query"
    if submit_id:
        url += "?client_submit_id=" + submit_id
    resp = client.post(url, json={"text": text})
    assert resp.status_code == 200, resp.text
    assert resp.headers["content-type"].startswith("text/event-stream")
    return parse_sse(resp.text)


def parse_sse(text: str) -> list[dict]:
    frames = []
    for line in text.splitlines():
        if line.startswith("data:"):
            raw = line[len("data:"):].strip()
            if raw:
                frames.append(json.loads(raw))
    return frames


def stored_events(client: TestClient, session_id: str) -> list[dict]:
    resp = client.get(f"/api/sessions/{session_id}")
    assert resp.status_code == 200
    return resp.json()["events"]


# ---------------------------------------------------------------------------
# HTTP 层：路由契约与 VER-001~005
# ---------------------------------------------------------------------------


class TestQueryHttp:
    @staticmethod
    def test_query_stream_contract(client: TestClient) -> None:
        """POST /query：SSE 帧为 StoredEvent 形状，含 user 与终态事件。"""
        install_fake_orchestrator(client, lambda request: sse_response(std_chunks()))
        session_id = create_session(client)
        frames = post_query(client, session_id, text="第一轮输入")

        roles = [(frame["role"], frame["kind"]) for frame in frames]
        assert ("user", "message") in roles
        assert ("orchestrator", "progress") in roles
        assert ("orchestrator", "message") in roles
        for frame in frames:
            assert set(frame) >= {"seq", "role", "kind", "payload", "created_at"}

    @staticmethod
    def test_ver001_no_protocol_fields_leak(client: TestClient) -> None:
        """VER-001：落库事件与响应不含 task_id/conversation_id/instance_token。"""
        install_fake_orchestrator(client, lambda request: sse_response(std_chunks()))
        session_id = create_session(client)
        frames = post_query(client, session_id)

        for frame in frames:
            serialized = json.dumps(frame, ensure_ascii=False)
            assert "task-opaque" not in serialized
            assert "conv-internal" not in serialized
            assert "tok-internal" not in serialized
            for key in ("task_id", "conversation_id", "instance_token"):
                assert key not in frame["payload"]

        # 会话详情（历史回放）同样不泄露。
        detail_text = json.dumps(client.get(f"/api/sessions/{session_id}").json(), ensure_ascii=False)
        assert "task_id" not in detail_text
        assert "instance_token" not in detail_text
        assert "conv-internal" not in detail_text

    @staticmethod
    def test_ver002_progress_keeps_current_agent(client: TestClient) -> None:
        """VER-002：进度事件保留当前 Agent（供控制栏展示）。"""
        install_fake_orchestrator(client, lambda request: sse_response(std_chunks()))
        session_id = create_session(client)
        frames = post_query(client, session_id)

        progresses = [f for f in frames if f["kind"] == "progress"]
        assert [p["payload"]["agent"] for p in progresses] == [
            "intent-ingestion",
            "evaluation",
        ]

    @staticmethod
    def test_ver003_waiting_input_then_reply(client: TestClient) -> None:
        """VER-003：反问落 ask + waiting_input；同 session 再提交被接受。"""
        install_fake_orchestrator(
            client,
            lambda request: sse_response(std_chunks(reply="请补充意图清单", waiting_input=True)),
        )
        session_id = create_session(client)
        frames = post_query(client, session_id, text="构建一个意图 Agent")

        ask = [f for f in frames if f["kind"] == "ask"]
        assert ask and ask[0]["payload"]["waiting_input"] is True

        session = client.get(f"/api/sessions/{session_id}").json()["session"]
        assert session["lifecycle_state"] == "waiting_input"

        # 反问回复：同一 session（无活跃消费）再次提交成功。
        install_fake_orchestrator(client, lambda request: sse_response(std_chunks(reply="收到补充")))
        frames2 = post_query(client, session_id, text="意图清单已上传")
        assert any(f["kind"] == "message" for f in frames2)

    @staticmethod
    def test_ver004_unknown_chunk_downgraded(client: TestClient) -> None:
        """VER-004：未知事件类型降级展示，不丢整条流。"""
        chunks = [
            {"type": "exotic", "text": "未来版本的新事件"},
            {"type": "another-unknown", "payload": {"x": 1}},
        ] + std_chunks(reply="降级后照常完成")
        install_fake_orchestrator(client, lambda request: sse_response(chunks))
        session_id = create_session(client)
        frames = post_query(client, session_id)

        unknowns = [f for f in frames if f["payload"].get("unknown")]
        assert len(unknowns) == 2
        assert all(f["kind"] == "message" for f in unknowns)
        # 后续 result 正常落库（流未中断）。
        assert any(f["kind"] == "message" and not f["payload"].get("unknown") for f in frames)

    @staticmethod
    def test_ver005_unavailable_then_retry(client: TestClient) -> None:
        """VER-005：不可用如实呈现为可重试错误；输入保留；重试成功。"""

        def broken(request):
            raise httpx.ConnectError("orchestrator down")

        install_fake_orchestrator(client, broken)
        session_id = create_session(client)
        frames = post_query(client, session_id, text="请构建")

        errors = [f for f in frames if f["kind"] == "error"]
        assert errors and errors[0]["payload"]["code"] == "webui.orchestrator_unavailable"

        session = client.get(f"/api/sessions/{session_id}").json()
        assert session["session"]["lifecycle_state"] == "technical_error"
        # 用户输入保留在历史中。
        assert any(e["role"] == "user" and e["payload"]["text"] == "请构建" for e in session["events"])

        # 服务恢复后同会话重试成功。
        install_fake_orchestrator(client, lambda request: sse_response(std_chunks()))
        frames2 = post_query(client, session_id, text="请构建")
        assert any(f["kind"] == "message" and "text" in f["payload"] for f in frames2)

    @pytest.mark.parametrize(
        ("result_extra", "expected_kind", "expected_lifecycle"),
        [
            ({"evaluation_passed": True}, "message", "passed"),
            ({"evaluation_passed": False}, "message", "unmet"),
            ({"downstream_error": "agent.data-factory.invalid_input"}, "error", "technical_error"),
            ({"stopped_by_disconnect": True}, "message", "cancelled"),
            ({}, "message", "running"),
        ],
    )
    def test_result_lifecycle_mappings(
        self, client: TestClient, result_extra, expected_kind, expected_lifecycle
    ) -> None:
        """§7.2：result 条件字段 → kind 与 lifecycle 终态映射。"""
        install_fake_orchestrator(
            client,
            lambda request: sse_response(std_chunks(**result_extra)),
        )
        session_id = create_session(client)
        frames = post_query(client, session_id)

        assert any(f["kind"] == expected_kind for f in frames)
        session = client.get(f"/api/sessions/{session_id}").json()["session"]
        assert session["lifecycle_state"] == expected_lifecycle

    @staticmethod
    def test_progress_state_maps_lifecycle(client: TestClient) -> None:
        """§7.2：progress.state 过程态（working/waiting-input）映射 lifecycle。"""
        chunks = [
            {
                "type": "progress",
                "agent": "intent-ingestion",
                "state": "working",
                "text": "理解中",
                "task_id": "t",
                "conversation_id": "c",
                "instance_token": "k",
            },
            {
                "type": "progress",
                "agent": "intent-ingestion",
                "state": "waiting-input",
                "text": "等待补充",
                "task_id": "t",
                "conversation_id": "c",
                "instance_token": "k",
            },
        ] + std_chunks(reply="done")
        install_fake_orchestrator(client, lambda request: sse_response(chunks))
        session_id = create_session(client)
        post_query(client, session_id)

        session = client.get(f"/api/sessions/{session_id}").json()["session"]
        # 终态由 result 决定（无评测结论 → 停留在 running）。
        assert session["lifecycle_state"] == "running"

    @staticmethod
    def test_evaluation_agent_mirrored_in_payload(client: TestClient) -> None:
        """EvalFixView 数据源：evaluation 进度与评测结论落库可回放。"""
        install_fake_orchestrator(
            client,
            lambda request: sse_response(std_chunks(reply="评测通过", evaluation_passed=True)),
        )
        session_id = create_session(client)
        post_query(client, session_id)

        events = stored_events(client, session_id)
        eval_progress = []
        for event in events:
            is_evaluation_progress = event["kind"] == "progress" and event["payload"].get("agent") == "evaluation"
            if is_evaluation_progress:
                eval_progress.append(event)
        assert eval_progress and eval_progress[0]["payload"]["text"] == "评测进行中"
        verdict = []
        for event in events:
            is_evaluation_verdict = event["kind"] == "message" and "evaluation_passed" in event["payload"]
            if is_evaluation_verdict:
                verdict.append(event)
        assert verdict and verdict[0]["payload"]["evaluation_passed"] is True

    @staticmethod
    def test_request_shape_space_id_and_auth(client: TestClient, tmp_path: Path) -> None:
        """受信通道：space_id=会话工作区绝对路径；Bearer 头按配置携带。"""
        captured: dict = {}

        def handler(request):
            captured["path"] = request.url.path
            captured["auth"] = request.headers.get("authorization")
            captured["payload"] = json.loads(request.content)
            return sse_response(std_chunks())

        install_fake_orchestrator(client, handler, token="__YOUR_TOKEN__")
        session_id = create_session(client)
        post_query(client, session_id)

        assert captured["path"] == "/query"
        assert captured["auth"] == "Bearer __YOUR_TOKEN__"
        payload = captured["payload"]
        assert payload["messages"] == [{"role": "user", "content": "帮我构建意图识别 Agent"}]
        assert payload["conversation_id"] == session_id
        assert payload["stream"] is True
        # space_id 是服务端工作区绝对路径（受信开通字段，不下发浏览器）。
        workspace_root = Path(client.app.state.config.workspace_root)
        assert Path(payload["space_id"]) == workspace_root / session_id

    @staticmethod
    def test_bad_requests(client: TestClient) -> None:
        """校验：未知会话 404；空文本 400；坏 JSON 400。"""
        install_fake_orchestrator(client, lambda request: sse_response(std_chunks()))
        assert client.post("/api/sessions/nonexistent000000/query", json={"text": "hi"}).status_code == 404
        session_id = create_session(client)
        assert client.post(f"/api/sessions/{session_id}/query", json={"text": "  "}).status_code == 400
        resp = client.post(
            f"/api/sessions/{session_id}/query",
            content=b"not-json",
            headers={"content-type": "application/json"},
        )
        assert resp.status_code == 400

    @staticmethod
    def test_idempotent_submit_http(client: TestClient) -> None:
        """幂等（§10.1-3）：同 client_submit_id 重复提交不新增轮次。"""
        install_fake_orchestrator(client, lambda request: sse_response(std_chunks()))
        session_id = create_session(client)

        first = post_query(client, session_id, text="幂等输入", submit_id="cs-1")
        before = len(stored_events(client, session_id))

        second = post_query(client, session_id, text="幂等输入", submit_id="cs-1")
        after_events = stored_events(client, session_id)

        assert len(after_events) == before  # 未新增事件
        # 重放流从既有 user 事件开始。
        assert second[0]["role"] == "user"
        assert second[0]["payload"]["text"] == "幂等输入"
        assert any(f["kind"] == "message" for f in second)
        _ = first

    @staticmethod
    def test_ver006_frontend_wiring() -> None:
        """VER-006/前端接线：发送入口、幂等键、events/stream 补齐路径。"""
        frontend_dir = Path(__file__).resolve().parents[2] / "src" / "webui" / "frontend"
        app_js = (frontend_dir / "app.js").read_text(encoding="utf-8")
        index_html = (frontend_dir / "index.html").read_text(encoding="utf-8")

        assert 'id="send-btn"' in index_html
        assert "client_submit_id" in app_js  # 幂等键随提交携带
        assert "events/stream" in app_js  # 断线补齐走 events/stream
        # L2 §10.1-2：先 GET ?after_seq= 补历史，再挂 EventSource。
        assert "resumeViaEventStream" in app_js
        assert '?after_seq=" +' in app_js or "?after_seq=" in app_js
        assert "EventSource" in app_js
        # EventSource 关闭（如会话已删 404）不再永久"重连中"锁死输入区。
        assert "EventSource.CLOSED" in app_js
        assert "chat-progress" in app_js  # 六类语义渲染
        assert "evaluation" in app_js  # 评估修正视图镜像
        # 上传仍复用 FEAT-003 API（无第二套协议）。
        assert "workspace/upload" in app_js

    @staticmethod
    def test_review_fixes_frontend_anchors() -> None:
        """评审 M2/M3 前端锚点：降级消息非终态；评测面板增量渲染。"""
        frontend_dir = Path(__file__).resolve().parents[2] / "src" / "webui" / "frontend"
        app_js = (frontend_dir / "app.js").read_text(encoding="utf-8")

        # M2：message 不在恒终态集合，真实 result 映射经 !payload.unknown 判定。
        assert "var TERMINAL_KINDS = { ask: 1, error: 1 };" in app_js
        assert "payload.unknown" in app_js
        # M3：活跃轮事件路径走增量渲染（O(1) 追加），全量渲染仅留历史回放。
        assert "renderEvalFixIncremental" in app_js
        assert "evalLineNode" in app_js
        # m2：删除类操作检查 result.ok，失败可见（不静默按成功刷新）。
        assert "deleteErrorDetail" in app_js
        assert "删除会话记录失败：" in app_js
        # 桌面评测内容到达后移除占位布局，空态才恢复该 class。
        assert 'classList.remove("pane-placeholder")' in app_js
        assert 'classList.add("pane-placeholder")' in app_js


# ---------------------------------------------------------------------------
# 编排核心层：并发 / 幂等 / 消费解耦（§5.1.1、§10.1）
# ---------------------------------------------------------------------------


class TestOrchestrationCore:
    """asyncio.run 直驱 SessionOrchestrator：绕开 TestClient 传输模型。"""

    @staticmethod
    def _build(tmp_path: Path, handler):
        (tmp_path / "state").mkdir(exist_ok=True)
        (tmp_path / "workspace").mkdir(exist_ok=True)
        store = SessionStore(tmp_path / "state" / "sessions.db")
        workspaces = WorkspaceManager(workspace_root=str(tmp_path / "workspace"))
        client = OrchestratorClient(ORCHESTRATOR_BASE_URL, transport=httpx.MockTransport(handler))
        return store, workspaces, SessionOrchestrator(store, workspaces, client)

    def test_events_stream_after_seq(self, tmp_path: Path) -> None:
        """GET events/stream：after_seq 只补其后的存量事件；不触发新编排。"""

        async def scenario():
            store, _, orch = self._build(tmp_path, lambda request: sse_response(std_chunks()))
            session_id = store.create_session().session_id
            await orch.submit(session_id, text="补齐验证")
            for _ in range(100):
                if len(store.list_events(session_id)) >= 4:
                    break
                await asyncio.sleep(0.02)

            # after_seq=2：只推 seq 3/4（无限流，存量收毕即退出）。
            got = []
            stream = orch.stream_session(session_id, after_seq=2)
            async for event in stream:
                got.append(event)
                if len(got) == 2:
                    break
            assert [e.seq for e in got] == [3, 4]
            assert len(store.list_events(session_id)) == 4

        asyncio.run(scenario())

    def test_concurrent_submit_conflict_and_release(self, tmp_path: Path) -> None:
        """同 session 二次提交被拒（§5.1.1）；消费结束后可再次提交。"""

        async def scenario():
            async def slow_handler(request):
                await asyncio.sleep(0.15)
                return sse_response(std_chunks())

            store, _, orch = self._build(tmp_path, slow_handler)
            session_id = store.create_session().session_id

            first = await orch.submit(session_id, text="第一轮")
            with pytest.raises(QueryConflictError):
                await orch.submit(session_id, text="第二轮")

            await asyncio.sleep(0.3)  # 消费任务独立完成
            while len(store.list_events(session_id)) < 4:
                await asyncio.sleep(0.02)
            assert store.get_session(session_id).lifecycle_state == "running"

            # 消费结束（无活跃）：允许新轮次。
            second = await orch.submit(session_id, text="第二轮重试")
            await asyncio.sleep(0.3)
            while len(store.list_events(session_id)) < 8:
                await asyncio.sleep(0.02)
            assert second.user_seq > first.user_seq

        asyncio.run(scenario())

    def test_simultaneous_submit_reserves_single_active_turn(self, tmp_path: Path) -> None:
        """两个真正重叠的 submit 只能建一个 worker，另一请求稳定冲突。"""

        async def scenario():
            async def slow_handler(request):
                await asyncio.sleep(0.15)
                return sse_response(std_chunks())

            store, _, orch = self._build(tmp_path, slow_handler)
            session_id = store.create_session().session_id
            original_append = store.append_event
            first_entered = threading.Event()
            release_first = threading.Event()

            def delayed_append(*args, **kwargs):
                if kwargs.get("role") == "user" and not first_entered.is_set():
                    first_entered.set()
                    assert release_first.wait(timeout=2)
                return original_append(*args, **kwargs)

            store.append_event = delayed_append  # type: ignore[method-assign]
            first = asyncio.create_task(orch.submit(session_id, text="第一轮"))
            assert await asyncio.to_thread(first_entered.wait, 1)
            second = asyncio.create_task(orch.submit(session_id, text="第二轮"))
            await asyncio.sleep(0.05)
            release_first.set()

            results = await asyncio.gather(first, second, return_exceptions=True)
            assert sum(not isinstance(item, BaseException) for item in results) == 1
            assert sum(isinstance(item, QueryConflictError) for item in results) == 1
            user_events = [event for event in store.list_events(session_id) if event.role == "user"]
            assert len(user_events) == 1
            assert len(orch.workers) == 1
            assert orch.is_turn_active(session_id) is True

        asyncio.run(scenario())

    def test_browser_disconnect_keeps_consumption(self, tmp_path: Path) -> None:
        """消费解耦（§5.1.1/§10.1-1）：浏览器流早退，事件仍完整落库。"""

        async def scenario():
            released = asyncio.Event()

            async def handler(request):
                await released.wait()
                return sse_response(std_chunks())

            store, _, orch = self._build(tmp_path, handler)
            session_id = store.create_session().session_id

            handle = await orch.submit(session_id, text="解耦验证")

            async def browser():
                stream = orch.stream_turn(session_id, user_seq=handle.user_seq)
                async for _event in stream:
                    return  # 收到 user 事件即断开（生成器关闭）

            await browser()
            # 浏览器已断开，但消费任务尚未拿到响应：事件库只有 user 事件。
            assert [e.role for e in store.list_events(session_id)] == ["user"]

            released.set()  # Orchestrator 现在返回完整流
            for _ in range(100):
                if len(store.list_events(session_id)) >= 4:
                    break
                await asyncio.sleep(0.02)
            events = store.list_events(session_id)
            assert [e.kind for e in events] == [
                "message",
                "progress",
                "progress",
                "message",
            ]

        asyncio.run(scenario())

    def test_idempotent_resubmit_replays_stored(self, tmp_path: Path) -> None:
        """幂等（§10.1-3）：同 client_submit_id 重放存量，不再起消费任务。"""

        async def scenario():
            store, _, orch = self._build(tmp_path, lambda request: sse_response(std_chunks()))
            session_id = store.create_session().session_id

            first = await orch.submit(session_id, text="幂等", client_submit_id="cs-42")
            await asyncio.sleep(0.1)
            while len(store.list_events(session_id)) < 4:
                await asyncio.sleep(0.02)

            again = await orch.submit(session_id, text="幂等", client_submit_id="cs-42")
            assert again.user_seq == first.user_seq
            assert len(store.list_events(session_id)) == 4  # 无新增

            replayed = []
            async for event in orch.stream_turn(session_id, user_seq=again.user_seq):
                replayed.append(event)
            assert [e.kind for e in replayed] == [
                "message",
                "progress",
                "progress",
                "message",
            ]

        asyncio.run(scenario())

    def test_waiting_input_then_new_turn(self, tmp_path: Path) -> None:
        """反问轮（waiting_input）后允许同会话新提交（VER-003 后端语义）。"""

        async def scenario():
            store, _, orch = self._build(
                tmp_path,
                lambda request: sse_response(std_chunks(reply="请补充", waiting_input=True)),
            )
            session_id = store.create_session().session_id

            await orch.submit(session_id, text="构建")
            for _ in range(100):
                events = store.list_events(session_id)
                if any(e.kind == "ask" for e in events):
                    break
                await asyncio.sleep(0.02)
            assert store.get_session(session_id).lifecycle_state == "waiting_input"
            # 等消费任务收尾退出（ask 落库后仍有终态检查等收尾动作）。
            for _ in range(100):
                if not orch.is_turn_active(session_id):
                    break
                await asyncio.sleep(0.02)

            # 反问回复：无活跃消费 → 允许。
            handle = await orch.submit(session_id, text="补充材料")
            assert handle.user_seq > 1

        asyncio.run(scenario())

    def test_unknown_only_stream_gets_terminal_fallback(self, tmp_path: Path) -> None:
        """终态兜底（评审 M2 连带）：流只发未知块、无 result → 后端补 error 终态（前端降级消息非终态后，靠此兜底收尾，不永久等待）。"""

        async def scenario():
            chunks = [
                {"type": "exotic", "text": "只有未知块"},
            ]
            store, _, orch = self._build(tmp_path, lambda request: sse_response(chunks))
            session_id = store.create_session().session_id
            handle = await orch.submit(session_id, text="未知流")

            kinds = []
            async for event in orch.stream_turn(session_id, user_seq=handle.user_seq):
                kinds.append(event.kind)

            assert "error" in kinds
            events = store.list_events(session_id)
            fallback = [e for e in events if e.kind == "error"]
            assert fallback[0].payload["code"] == "webui.missing_terminal_state"
            assert store.get_session(session_id).lifecycle_state == "technical_error"

        asyncio.run(scenario())

    def test_unexpected_error_surfaces_as_event(self, tmp_path: Path) -> None:
        """未预期异常（非"不可用"）：error 事件 + technical_error（自检 m2）。

        原实现只捕 OrchestratorUnavailableError——意外异常会静默杀掉消费
        任务，浏览器流收不到终态（界面永久"重连中"）。
        """

        def handler(request):
            raise RuntimeError("simulated storage failure")

        async def scenario():
            store, _, orch = self._build(tmp_path, handler)
            session_id = store.create_session().session_id

            handle = await orch.submit(session_id, text="意外失败轮")
            kinds = []
            async for event in orch.stream_turn(session_id, user_seq=handle.user_seq):
                kinds.append(event.kind if event is not None else "<sentinel>")
            assert "error" in kinds  # 终态经浏览器流可见，流以哨兵收束

            errors = [e for e in store.list_events(session_id) if e.kind == "error"]
            assert errors, "error 事件必须落库"
            assert errors[0].payload["code"] == "webui.internal_error"
            session = store.get_session(session_id)
            assert session.lifecycle_state == "technical_error"
            assert session_id not in orch.active  # 注册表确定性清理

            # 技术错误非活跃消费：允许重试新轮次（可操作错误语义）。
            retry = await orch.submit(session_id, text="重试")
            assert retry.user_seq > handle.user_seq

        asyncio.run(scenario())

    def test_soft_delete_during_consumption_tolerated(self, tmp_path: Path) -> None:
        """删除竞态兜底（评审 M1）：消费中途会话被软删（绕过 409 的并发 窗口）→ worker 停止写库，不产生 error 事件、无 KeyError 逃逸， 活跃注册表正常清空。"""

        async def scenario():
            released = asyncio.Event()

            async def handler(request):
                await released.wait()
                return sse_response(std_chunks())

            store, _, orch = self._build(tmp_path, handler)
            session_id = store.create_session().session_id
            await orch.submit(session_id, text="删除竞态轮")
            assert orch.is_turn_active(session_id) is True

            store.soft_delete_session(session_id)  # 竞态：记录已删
            released.set()  # handler 返回完整流，worker 开始落库

            for _ in range(100):
                if not orch.is_turn_active(session_id):
                    break
                await asyncio.sleep(0.02)
            assert orch.is_turn_active(session_id) is False

            # 事件停留在软删前的 user 消息：无 progress、无 error 兜底。
            events = store.list_events(session_id)
            assert [e.role for e in events] == ["user"]
            assert store.get_session(session_id) is None  # 软删状态未被复活

        asyncio.run(scenario())

    def test_is_turn_active_tracks_consumption_window(self, tmp_path: Path) -> None:
        """is_turn_active 谓词（评审 M1）：仅消费窗口内为真，供删除路由 409。"""

        async def scenario():
            async def slow_handler(request):
                await asyncio.sleep(0.1)
                return sse_response(std_chunks())

            store, _, orch = self._build(tmp_path, slow_handler)
            session_id = store.create_session().session_id
            assert orch.is_turn_active(session_id) is False

            await orch.submit(session_id, text="谓词窗口")
            assert orch.is_turn_active(session_id) is True

            for _ in range(100):
                if not orch.is_turn_active(session_id):
                    break
                await asyncio.sleep(0.02)
            assert orch.is_turn_active(session_id) is False

        asyncio.run(scenario())
