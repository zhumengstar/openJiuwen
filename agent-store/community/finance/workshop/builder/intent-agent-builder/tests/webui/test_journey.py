"""FEAT-006 验收：用户经统一 WebUI 完成端到端构建（用户旅程证据）。

不新增 WebUI 业务能力（Feature Record 范围边界）：本文件只以"用户操作面
必须是 WebUI"的方式串联 FEAT-001~005 全能力，产出旅程可观察证据；
下游 Orchestrator 为满足接口契约的测试替身（httpx.MockTransport）。

旅程覆盖（Feature Record「功能说明」六点）：
1. 单一入口用自然语言与工作区材料创建端到端任务（上传 + POST /query）；
2. 控制栏持续展示当前运行 Agent 与进度（progress.agent 序列）；
3. 反问到达后，用户在原 Session 回复并继续（ask → waiting_input → 再提交）；
4. 至少一轮 Evaluation 未达标与自动修正过程可在评估修正视图追踪
   （unmet 结论 → 修正 progress → 复评 → passed 结论，全程落库可回放）；
5. 取消可用，且 SSE 断线不等于取消（核心层旅程：control 终态 vs passed）；
6. 页面与下载不泄露凭据、完整提示词、服务端路径或未脱敏敏感数据
   （敏感哨兵埋进替身事件与受信通道，扫描全部浏览器可见响应）。

Verification：
- VER-001：断言消息携带 FEAT 编号，失败即归因（VER-002 同）；
- VER-003：旅程始终 WebUI → WebUI 后端 → Orchestrator——浏览器可见
  响应无 token/内部地址，替身收到的 /query 均带后端注入的 Bearer。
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
    parse_sse,
    sse_response,
    std_chunks,
)
from webui.backend.orchestration import SessionOrchestrator
from webui.backend.orchestrator_client import OrchestratorClient
from webui.backend.sessions import SessionStore
from webui.backend.workspaces import WorkspaceManager

# ---------------------------------------------------------------------------
# 旅程替身脚本：按用户输入路由；敏感哨兵埋进白名单外字段
# ---------------------------------------------------------------------------

#: 哨兵字段：协议细节（task_id/conversation_id/instance_token）与"完整
#: 提示词"样本。事件映射白名单化（orchestration._map_chunk）应全部丢弃。
_REDACTED_FIELDS = {
    "task_id": "task-j-secret-1",
    "conversation_id": "conv-j-secret",
    "instance_token": "tok-j-secret",
    "prompt_template": "完整提示词：你必须遵守 sk-live-journey-key",
}


def _chunk(chunk: dict) -> dict:
    return {**_REDACTED_FIELDS, **chunk}


#: 轮 1：反问（材料缺 description 列）。
_TURN_ASK = [
    _chunk(
        {
            "type": "progress",
            "stage": "ingestion",
            "agent": "intent-ingestion",
            "state": "working",
            "text": "正在解析意图清单",
        }
    ),
    _chunk({"type": "result", "text": "意图清单缺少 description 列，请补充后继续", "waiting_input": True}),
]

#: 轮 2：未达标 → 自动修正 → 复评通过（评估修正视图数据源）。
_TURN_BUILD = [
    _chunk(
        {
            "type": "progress",
            "stage": "ingestion",
            "agent": "intent-ingestion",
            "state": "working",
            "text": "材料齐备，开始构建",
        }
    ),
    _chunk(
        {
            "type": "progress",
            "stage": "development",
            "agent": "intent-agent-developer",
            "state": "working",
            "text": "生成 Agent 配置",
        }
    ),
    _chunk(
        {"type": "progress", "stage": "evaluation", "agent": "evaluation", "state": "working", "text": "首轮评测中"}
    ),
    _chunk({"type": "result", "text": "首轮评测未达标：准确率 0.62", "evaluation_passed": False}),
    _chunk(
        {
            "type": "progress",
            "stage": "development",
            "agent": "intent-agent-developer",
            "state": "working",
            "text": "按评测结论修正配置",
        }
    ),
    _chunk({"type": "progress", "stage": "evaluation", "agent": "evaluation", "state": "working", "text": "复评中"}),
    _chunk({"type": "result", "text": "修正完成，评测通过：准确率 0.91", "evaluation_passed": True}),
]

_TURN_BY_INPUT = {
    "帮我构建意图识别 Agent": _TURN_ASK,
    "清单已上传，请继续构建": _TURN_BUILD,
}

_TRUSTED_TOKEN = "__YOUR_TOKEN__"


def _journey_handler(captured: list[dict]):
    """替身 Orchestrator：记录后端转发请求（VER-003 证据），按输入出脚本。"""

    def handler(request: httpx.Request) -> httpx.Response:
        payload = json.loads(request.content)
        captured.append(
            {
                "path": request.url.path,
                "auth": request.headers.get("authorization"),
                "payload": payload,
            }
        )
        text = payload["messages"][0]["content"]
        return sse_response(_TURN_BY_INPUT[text])

    return handler


def _upload(client: TestClient, session_id: str, path: str, content: bytes):
    return client.post(
        f"/api/sessions/{session_id}/workspace/upload",
        params={"path": path},
        files={"file": ("upload.bin", content, "text/csv")},
    )


def _query_raw(client: TestClient, session_id: str, text: str):
    """提交并返回 (SSE 原始文本, 解析帧)：旅程保留原始文本供泄露扫描。"""
    resp = client.post(f"/api/sessions/{session_id}/query", json={"text": text})
    assert resp.status_code == 200, resp.text
    return resp.text, parse_sse(resp.text)


def _assert_no_secrets(texts: list[str], config) -> None:
    """旅程点 6：浏览器可见响应不泄露凭据/提示词/服务端路径/协议细节。"""
    forbidden = [
        _TRUSTED_TOKEN,  # 受信通道 Bearer 凭据
        "127.0.0.1:8090",  # Orchestrator 内部地址
        "task-j-secret",  # A2A taskId（协议细节）
        "conv-j-secret",  # 内部会话标识
        "tok-j-secret",  # 运行实例令牌
        "sk-live-journey-key",  # 凭据样本（埋在提示词哨兵值内）
        "prompt_template",  # 完整提示词透传
    ]
    for root in (str(config.state_root), str(config.workspace_root)):
        forbidden.append(root)
        forbidden.append(root.replace("\\", "\\\\"))  # JSON 转义形态
    for index, text in enumerate(texts):
        for secret in forbidden:
            assert secret not in text, (index, secret)


# ---------------------------------------------------------------------------
# HTTP 层：完整用户旅程（用户操作面仅 WebUI API）
# ---------------------------------------------------------------------------


class TestUserJourneyHttp:
    @staticmethod
    def test_full_user_journey(client: TestClient, config) -> None:
        captured: list[dict] = []
        browser_visible: list[str] = []  # 旅程点 6：全部浏览器可见响应

        # ---- 打开 WebUI（旅程起点；FEAT-001）----
        page = client.get("/")
        assert page.status_code == 200, "FEAT-001: WebUI 页面可打开"
        page_html = page.text
        browser_visible.append(page_html)
        assert 'id="send-btn"' in page_html, "FEAT-004: 单一自然语言入口"
        assert 'id="cancel-btn"' in page_html, "FEAT-005: 控制栏取消入口"

        # ---- 文件需求清单与模版下载（FEAT-003 数据源；Issue #4 交付替代路径）----
        build_types = client.get("/api/build-types")
        assert build_types.status_code == 200, "FEAT-003: 文件需求清单可见"
        browser_visible.append(build_types.text)
        assert "意图清单" in build_types.text
        template = client.get("/api/templates/intents-template.csv")
        assert template.status_code == 200, "FEAT-003: 模版可下载"
        browser_visible.append(template.text)

        # ---- 创建会话并上传工作区材料（FEAT-002 + FEAT-003）----
        install_fake_orchestrator(client, _journey_handler(captured), token=_TRUSTED_TOKEN)
        session_id = create_session(client)
        sessions_list = client.get("/api/sessions")
        browser_visible.append(sessions_list.text)
        assert any(s["session_id"] == session_id for s in sessions_list.json()["sessions"]), (
            "FEAT-002: 新会话出现在用户可见历史"
        )

        first_upload = _upload(
            client,
            session_id,
            "requirements/intents.csv",
            b"intent\nquery_balance\n",
        )
        assert first_upload.status_code == 201, "FEAT-003: 对话区上传材料"
        browser_visible.append(first_upload.text)
        tree = client.get(f"/api/sessions/{session_id}/workspace/tree")
        assert tree.status_code == 200, "FEAT-003: 工作区树可见"
        browser_visible.append(tree.text)
        assert any(e["path"] == "requirements/intents.csv" for e in tree.json()["entries"]), (
            "FEAT-003: 上传材料出现在工作区视图"
        )

        # ---- 旅程点 1：自然语言创建端到端任务 → 反问（旅程点 3 前半）----
        sse1_text, frames1 = _query_raw(client, session_id, "帮我构建意图识别 Agent")
        browser_visible.append(sse1_text)
        kinds1 = [(f["role"], f["kind"]) for f in frames1]
        assert ("user", "message") in kinds1, "FEAT-004: 用户输入经 WebUI 落库"
        ask = [f for f in frames1 if f["kind"] == "ask"]
        assert ask and ask[-1]["payload"]["waiting_input"] is True, "FEAT-004: 反问经事件流到达"
        detail_after_ask = client.get(f"/api/sessions/{session_id}").json()
        assert detail_after_ask["session"]["lifecycle_state"] == "waiting_input", (
            "FEAT-004: 反问后会话停在 waiting_input"
        )

        # 旅程点 1 证据：材料 + 自然语言一起到达 Orchestrator（经后端转发）。
        workspace_root = Path(config.workspace_root)
        assert (workspace_root / session_id / "requirements/intents.csv").exists(), "FEAT-003: 材料写入会话工作区"
        assert len(captured) == 1, "VER-003: 旅程经 WebUI 后端转发至 Orchestrator"
        assert captured[0]["path"] == "/query"
        assert captured[0]["auth"] == f"Bearer {_TRUSTED_TOKEN}", "VER-003: 受信凭据由后端注入，浏览器侧不可见"
        assert captured[0]["payload"]["messages"] == [{"role": "user", "content": "帮我构建意图识别 Agent"}], (
            "FEAT-004: 提交的是当前增量输入"
        )
        assert Path(captured[0]["payload"]["space_id"]) == (workspace_root / session_id), (
            "FEAT-003/004: 工作区上下文随请求进入受信通道"
        )

        # ---- 旅程点 3 后半：补材料后，在原 Session 回复并继续 ----
        second_upload = _upload(
            client,
            session_id,
            "requirements/intents.csv",
            "intent,description\nquery_balance,查询账户余额\n".encode(),
        )
        assert second_upload.status_code == 201, "FEAT-003: 反问后补传材料（覆盖）"
        browser_visible.append(second_upload.text)

        # ---- 旅程点 2 + 4：持续进度 → 未达标 → 自动修正 → 复评通过 ----
        sse2_text, frames2 = _query_raw(client, session_id, "清单已上传，请继续构建")
        browser_visible.append(sse2_text)
        # 旅程点 2：控制栏当前运行 Agent 持续可见。
        agents = [f["payload"]["agent"] for f in frames2 if f["kind"] == "progress"]
        assert agents == [
            "intent-ingestion",
            "intent-agent-developer",
            "evaluation",
            "intent-agent-developer",
            "evaluation",
        ], "FEAT-004: 当前运行 Agent 随进度持续展示"

        # 旅程点 4：评估修正视图数据源（落库可回放）。
        events = client.get(f"/api/sessions/{session_id}").json()["events"]

        def _seq_of(predicate) -> int:
            return next(e["seq"] for e in events if predicate(e))

        seq_unmet = _seq_of(lambda e: e["kind"] == "message" and e["payload"].get("evaluation_passed") is False)
        seq_passed = _seq_of(lambda e: e["kind"] == "message" and e["payload"].get("evaluation_passed") is True)
        assert seq_unmet < seq_passed, "FEAT-004: 未达标结论先于通过结论"
        fix_progress = []
        for event in events:
            is_between_evaluations = seq_unmet < event["seq"] < seq_passed
            is_developer_progress = (
                event["kind"] == "progress" and event["payload"].get("agent") == "intent-agent-developer"
            )
            if is_between_evaluations and is_developer_progress:
                fix_progress.append(event)
        assert fix_progress, "FEAT-004: 自动修正过程在评估修正视图可追踪"
        eval_progress = []
        for event in events:
            is_evaluation_progress = event["kind"] == "progress" and event["payload"].get("agent") == "evaluation"
            if is_evaluation_progress:
                eval_progress.append(event)
        assert len(eval_progress) >= 2, "FEAT-004: 首评与复评进度均落库"

        session_after_build = client.get(f"/api/sessions/{session_id}").json()["session"]
        assert session_after_build["lifecycle_state"] == "passed", "FEAT-004: 复评通过后会话终态为 passed"

        # ---- 产物下载（Issue #4 交付替代路径：工作区下载，FEAT-003）----
        download = client.get(
            f"/api/sessions/{session_id}/workspace/files",
            params={"path": "requirements/intents.csv"},
        )
        assert download.status_code == 200, "FEAT-003: 工作区文件可下载"
        browser_visible.append(download.text)
        assert "query_balance" in download.text, "FEAT-003: 下载内容与上传一致"

        # ---- VER-002：失败可归因（FEAT-004 编排通道不可用的脱敏呈现）----
        def broken(request: httpx.Request) -> httpx.Response:
            raise httpx.ConnectError("orchestrator down at 127.0.0.1:8090")

        install_fake_orchestrator(client, broken)
        sse3_text, frames3 = _query_raw(client, session_id, "服务中断时提交")
        browser_visible.append(sse3_text)
        errors = [f for f in frames3 if f["kind"] == "error"]
        assert errors, "FEAT-004: 编排不可用呈现为可重试错误事件"
        assert errors[0]["payload"]["code"] == "webui.orchestrator_unavailable"
        assert "127.0.0.1" not in errors[0]["payload"]["text"], "FEAT-004: 错误提示脱敏（无内部地址/异常细节）"
        session_after_error = client.get(f"/api/sessions/{session_id}").json()["session"]
        assert session_after_error["lifecycle_state"] == "technical_error", (
            "FEAT-004: 失败归因为编排通道（FEAT-001/004），会话可观察可重试"
        )

        # ---- 旅程点 6 + VER-001：全旅程无泄露扫描 ----
        detail_text = client.get(f"/api/sessions/{session_id}").text
        browser_visible.append(detail_text)
        _assert_no_secrets(browser_visible, config)

        # VER-003 后半：前端资源无 Orchestrator/专业 Agent 直连地址。
        frontend_dir = Path(__file__).resolve().parents[2] / "src" / "webui" / "frontend"
        app_js = (frontend_dir / "app.js").read_text(encoding="utf-8")
        assert "8090" not in app_js and absolute_url_prefix("http") not in app_js, (
            "VER-003: 浏览器不直连专业 Agent/Orchestrator"
        )
        # 替身只收到后端转发的 /query（带 Bearer）：旅程路径全程
        # WebUI → WebUI 后端 → Orchestrator。
        assert [r["path"] for r in captured] == ["/query", "/query"]


# ---------------------------------------------------------------------------
# 核心层：控制旅程——取消可用，且 SSE 断线不等于取消（旅程点 5）
# ---------------------------------------------------------------------------


# asyncio.run 直驱 SessionOrchestrator：取消/断线时序在同步 TestClient
# 传输模型下不可靠，旅程点 5 在此覆盖。
class TestControlJourneyCore:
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

    def test_cancel_then_disconnect_is_not_cancel(self, tmp_path: Path) -> None:
        """旅程点 5：第一轮取消 → control 终态（取消可用）；第二轮浏览器 断线 → 消费继续到 passed（断线≠取消），control 仅因取消出现。"""
        progress_chunk = std_chunks()[0]
        released = asyncio.Event()
        calls = {"n": 0}

        async def handler(request):
            calls["n"] += 1
            if calls["n"] == 1:
                # 第一轮：持续块流（长任务在途，等待取消）。
                async def raw():
                    while True:
                        yield self._sse_frames([progress_chunk])
                        await asyncio.sleep(0.02)

                return httpx.Response(
                    200,
                    headers={"content-type": "text/event-stream"},
                    content=raw(),
                )
            # 第二轮：浏览器断线后完整收尾（评测通过）。
            await released.wait()
            return sse_response(std_chunks(evaluation_passed=True))

        async def scenario():
            store, _, orch = self._build(tmp_path, handler)
            session_id = store.create_session().session_id

            # —— 旅程点 5a：取消可用 ——
            handle1 = await orch.submit(session_id, text="构建请求")
            await self._wait_for(lambda: len(store.list_events(session_id)) >= 2)
            status = await orch.cancel(session_id)
            assert status == "accepted", "FEAT-005: 取消意图被受理"
            await self._wait_for(lambda: store.get_session(session_id).lifecycle_state == "cancelled")
            events = store.list_events(session_id)
            assert events[-1].kind == "control"
            assert events[-1].role == "user"
            assert events[-1].payload["control"] == "cancel", "FEAT-005: 取消确认状态由后端收尾写入"
            assert events[-1].seq > handle1.user_seq

            # —— 旅程点 5b：SSE 断线不等于取消 ——
            handle2 = await orch.submit(session_id, text="重新提交")
            stream = orch.stream_turn(session_id, user_seq=handle2.user_seq)
            try:
                async for _event in stream:
                    break  # 浏览器收到首个事件即离开（仅断开传输）
            finally:
                await stream.aclose()  # 退订（不触及消费任务）
            released.set()  # 替身返回完整流

            await self._wait_for(lambda: store.get_session(session_id).lifecycle_state == "passed")
            final_events = store.list_events(session_id)
            control_events = [e for e in final_events if e.kind == "control"]
            assert len(control_events) == 1, "FEAT-005: 断线不产生取消——control 仅因主动取消出现"
            assert final_events[-1].kind == "message"
            assert final_events[-1].payload["evaluation_passed"] is True, (
                "FEAT-004: 断线后终态由事件流权威给出（passed）"
            )

            # 收尾卫生：消费任务与活跃注册表均已清理，事件循环干净退出。
            await self._wait_for(lambda: not orch.workers)
            assert session_id not in orch.active
            assert session_id not in orch.client.active_streams

        asyncio.run(scenario())
