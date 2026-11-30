"""TEST-003/004 · VER-001/004/005：真实 Agent 进程的可信注入、隔离与重置边界。

两个独立 Evaluation Agent 子进程（FEAT-001 装配机制真实启动）扮演同一
Builder Session 下的两个独立 Agent Session，共享工作区 W1：

- VER-001：同一可信 Builder Context 经适配层注入两个 Agent（A 走 A2A
  ``contextId``、B 走 AgentApp ``conversation_id``），注入探针观测到二者
  收到相同绑定；分别恢复时只能读回各自写入的状态，跨 Agent 读取为 None；
- VER-004：非流式响应、流式事件、进程日志与产物内容均不含 W1 绝对路径，
  产物位于语义目录且以相对路径被引用；
- VER-005：只重置 Agent A 后其 Session 上下文清空，Agent B 的状态、
  Builder Session 关联与 W1 文件保持不变；重置后 A 可在同一 Builder
  Session 下重新开始（Builder Session 本身不受影响）。
"""

from __future__ import annotations

import json
from pathlib import Path

import httpx

from deployment.context.adapter import (
    InjectionProbe,
    a2a_send_envelope,
    inject_a2a_send,
    inject_agent_app_query,
    receive_builder_context,
)
from deployment.context.session_probe import (
    AgentSessionHandle,
    evaluation_state_reader,
    persisted_session_state,
    verify_reset_boundary,
    verify_restore_isolation,
)
from deployment.context.workspace import SessionWorkspace
from evaluation_agent.config import load_deployment_config as load_evaluation_config
from tests.deployment.context.conftest import AGENT_A, AGENT_B

SESSION_VER001 = "bs-feat002-ver001"
SESSION_XREAD = "bs-feat002-xread"
SESSION_VER005 = "bs-feat002-ver005"
MARKER_A = "注入探针标记-alpha-7f3c"
MARKER_B = "注入探针标记-beta-9d21"

SHELL_PROGRESS = "evaluations/shell-progress.txt"


def _reader(agent) -> object:
    config = load_evaluation_config(agent.derived_config_path)
    return evaluation_state_reader(config)


def _handle(agent) -> AgentSessionHandle:
    return AgentSessionHandle(
        name=agent.name,
        app_base_url=agent.app_base_url,
        state_reader=_reader(agent),
    )


def _context(workspace: Path, session_id: str):
    return receive_builder_context(
        session_id=session_id,
        workspace_root=str(workspace),
        source="webui-backend",
    )


class TestVer001TrustedInjectionAndRestoreIsolation:
    async def test_two_agents_receive_same_trusted_context(self, running_two_agents):
        agents, w1 = running_two_agents
        context = _context(w1, SESSION_VER001)
        probe = InjectionProbe()

        evidence_a = await inject_a2a_send(agents[AGENT_A].a2a_rpc_url, context, MARKER_A, agent=AGENT_A, probe=probe)
        evidence_b = await inject_agent_app_query(
            agents[AGENT_B].app_base_url, context, MARKER_B, agent=AGENT_B, probe=probe
        )

        # 两个 Agent 的应答回显都是同一 builder_session_id（A2A contextId /
        # AgentApp conversation_id 两种映射实测一致）。
        assert evidence_a["observed_session"] == SESSION_VER001
        assert evidence_b["observed_session"] == SESSION_VER001
        # 注入探针观测：两个 Agent 收到相同可信 Context。
        assert probe.observed_same_context(AGENT_A, AGENT_B) is True
        entries = {item.agent: item.entry for item in probe.observations()}
        assert entries == {AGENT_A: "a2a", AGENT_B: "agent_app"}

        # 分别恢复：各自只能读回自己写入的可辨识状态。
        handles = {AGENT_A: _handle(agents[AGENT_A]), AGENT_B: _handle(agents[AGENT_B])}
        isolation = await verify_restore_isolation(handles, context)
        state_a = isolation.states[AGENT_A]
        state_b = isolation.states[AGENT_B]
        assert state_a is not None and state_a["last_query"] == MARKER_A
        assert state_b is not None and state_b["last_query"] == MARKER_B
        assert state_a["last_query"] != state_b["last_query"]

    async def test_agent_cannot_read_other_agents_session_state(self, running_two_agents):
        agents, w1 = running_two_agents
        # Agent B 在另一 Session 写入私有状态；Agent A 的存储中必须不存在。
        context_x = _context(w1, SESSION_XREAD)
        await inject_agent_app_query(agents[AGENT_B].app_base_url, context_x, MARKER_B, agent=AGENT_B)
        reader_a = _reader(agents[AGENT_A])
        reader_b = _reader(agents[AGENT_B])
        assert await persisted_session_state(reader_b, SESSION_XREAD) is not None
        assert await persisted_session_state(reader_a, SESSION_XREAD) is None
        # 反向同样成立：A 在 VER-001 Session 的状态对 B 的存储不可读……
        # （B 自己也写过该 Session，故改用 A 独有的 XREAD 反向验证。）
        context_a_only = _context(w1, "bs-feat002-a-only")
        await inject_a2a_send(agents[AGENT_A].a2a_rpc_url, context_a_only, MARKER_A, agent=AGENT_A)
        assert await persisted_session_state(reader_a, "bs-feat002-a-only") is not None
        assert await persisted_session_state(reader_b, "bs-feat002-a-only") is None


class TestVer004NoAbsolutePathLeak:
    async def test_responses_stream_logs_and_artifacts_have_no_absolute_path(self, running_two_agents):
        agents, w1 = running_two_agents
        context = _context(w1, "bs-feat002-ver004")
        forbidden = (str(w1), str(w1.parent))

        # 非流式响应（A2A message/send 结果 + AgentApp /query 块）。
        evidence = await inject_a2a_send(agents[AGENT_A].a2a_rpc_url, context, "脱敏检查-非流式", agent=AGENT_A)
        serialized = json.dumps(evidence["result"], ensure_ascii=False)
        for path in forbidden:
            assert path not in serialized
        app_evidence = await inject_agent_app_query(
            agents[AGENT_B].app_base_url, context, "脱敏检查-应用", agent=AGENT_B
        )
        chunks_text = json.dumps(app_evidence["chunks"], ensure_ascii=False)
        for path in forbidden:
            assert path not in chunks_text

        # 流式事件（A2A message/stream，驱动 Agent 在语义目录真实写文件）。
        envelope = a2a_send_envelope(context, "脱敏检查-流式", method="message/stream")
        stream_raw = ""
        async with httpx.AsyncClient() as client:
            async with client.stream(
                "POST",
                agents[AGENT_A].a2a_rpc_url,
                json=envelope,
                timeout=httpx.Timeout(20.0, read=20.0),
            ) as response:
                assert response.status_code == 200
                async for line in response.aiter_lines():
                    stream_raw += line + "\n"
        for path in forbidden:
            assert path not in stream_raw
        # 流式事件以相对路径引用产物。
        assert SHELL_PROGRESS in stream_raw

        # 产物真实落在语义目录，内容为相对路径表述，不含绝对路径。
        workspace = SessionWorkspace(w1)
        artifact = workspace.read_text(SHELL_PROGRESS)
        assert artifact.strip()
        for path in forbidden:
            assert path not in artifact
        ref = workspace.resource_ref(SHELL_PROGRESS)
        assert ref.locator == SHELL_PROGRESS

        # 进程日志不含工作区绝对路径。
        for agent in agents.values():
            log_text = agent.process_log_path.read_text(encoding="utf-8", errors="replace")
            for path in forbidden:
                assert path not in log_text, f"{agent.name} 进程日志泄露绝对路径"


class TestVer005SingleAgentResetBoundary:
    async def test_reset_one_agent_preserves_others_and_workspace(self, running_two_agents):
        agents, w1 = running_two_agents
        context = _context(w1, SESSION_VER005)
        probe = InjectionProbe()
        # 两个 Agent 在同一 Builder Session 下各自写入可辨识状态。
        await inject_a2a_send(agents[AGENT_A].a2a_rpc_url, context, MARKER_A, agent=AGENT_A, probe=probe)
        await inject_agent_app_query(agents[AGENT_B].app_base_url, context, MARKER_B, agent=AGENT_B, probe=probe)
        assert probe.observed_same_context(AGENT_A, AGENT_B) is True

        # W1 写入保留文件。
        workspace = SessionWorkspace(w1)
        workspace.ensure_semantic_directories()
        keep_ref = workspace.write_text("requirements/keep.md", "重置后必须保留")
        keep_content = workspace.read_text(keep_ref.locator)

        handle_a = _handle(agents[AGENT_A])
        handle_b = _handle(agents[AGENT_B])
        before = await verify_restore_isolation({AGENT_A: handle_a, AGENT_B: handle_b}, context)
        assert before.states[AGENT_A] is not None
        assert before.states[AGENT_B] is not None

        # 只重置 Agent A。
        evidence = await verify_reset_boundary(
            reset_handle=handle_a,
            other_handles={AGENT_B: handle_b},
            context=context,
            workspace_file=w1 / keep_ref.locator,
            workspace_file_content=keep_content,
        )
        assert evidence.reset_acknowledged is True
        # Agent A 的该 Session 上下文已清空。
        assert evidence.reset_agent_state_after is None
        # Agent B 的状态保持不变。
        assert evidence.other_states_after[AGENT_B] is not None
        assert evidence.other_states_after[AGENT_B]["last_query"] == MARKER_B
        # 工作区文件保持不变。
        assert evidence.workspace_file_intact is True

        # Builder Session 本身不受影响：A 可在同一 Session 下重新开始，
        # 工作区相对路径交换照常可用。
        await inject_a2a_send(agents[AGENT_A].a2a_rpc_url, context, "重置后新一轮", agent=AGENT_A)
        restarted = await persisted_session_state(handle_a.state_reader, SESSION_VER005)
        assert restarted is not None
        assert restarted["turns"] == 1
        assert restarted["last_query"] == "重置后新一轮"
        assert workspace.read_text(keep_ref.locator) == keep_content
