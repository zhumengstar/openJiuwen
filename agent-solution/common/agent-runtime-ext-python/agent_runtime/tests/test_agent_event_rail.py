# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long,no-self-use,add-staticmethod-or-classmethod-decorator,redefined-outer-name


"""FEAT-027 投射轨的判据。

详设：`internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/Feat-Func-027b-standard-streaming-response-data-protocol.md` §4.2–§4.6。

**期望值的事实源是权威原文与上游实现**：artifactId 的两套构造规则、剥内部键、
成员标识回退、去重与终态保护的判定条件，逐项取自
`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
com/openjiuwen/service/app/orchestrator/RemoteInvocationBatchCoordinator.java`
的 `forwardRemoteArtifact` / `publishDelegation` / `observeRemoteTask` / `onStatus`。
"""
from __future__ import annotations

import asyncio
import copy

import pytest

from agent_runtime.adapters.outbound.remote.agent_event_rail import (
    AgentEventRail,
    RemoteArtifact,
    RemoteProtocolError,
)
from agent_runtime.domain.agent_event import AGENT_EVENT_KEY, AgentEventMalformed, AgentEventType
from agent_runtime.domain.result import QueryChunk


def _rail(**kw: object) -> AgentEventRail:
    params: dict[str, object] = {
        "local_agent_id": "agent-a",
        "parent_task_id": "task-a",
        "remote_agent_id": "agent-b1",
    }
    params.update(kw)
    return AgentEventRail(**params)  # type: ignore[arg-type]


def _event_of(chunk: QueryChunk) -> dict:
    return chunk.data[AGENT_EVENT_KEY]


def _projected(rail: AgentEventRail, artifact: RemoteArtifact) -> QueryChunk:
    """投射一帧并断言它没被挡下。

    **断言留在这里而不是省掉**：`project_artifact` 会在终态保护下返回 None，
    而绝大多数判据的前提是「这帧应该被投出来」——前提不成立时要立刻红，
    不能让它以 None 的形态流到下一句去撞一个含义不明的属性错误。
    """
    chunk = rail.project_artifact(artifact)
    assert chunk is not None, "该帧本应被投射，实际被挡下"
    return chunk


class TestDelegationGeneration:
    def test_first_observation_publishes_delegation(self) -> None:
        """TC-027-001 首次获知下游 taskId 生成 delegation（`FEAT-027:36`、`FEAT-027:232`、`FEAT-027:233`）。"""
        rail = _rail()
        out = rail.observe_remote_task("task-b1")
        assert len(out) == 1
        ev = _event_of(out[0])
        assert ev["type"] == AgentEventType.DELEGATION.value
        assert ev["source"] == {"agentId": "agent-a", "taskId": "task-a"}
        assert ev["target"] == {"agentId": "agent-b1", "taskId": "task-b1"}

    def test_delegation_published_exactly_once(self) -> None:
        """TC-027-003 同一成员不重复生成 delegation（`FEAT-027:47`）。

        多帧输入下若每帧都发，客户端会在调用树上看到同一条边被反复建立。
        """
        rail = _rail()
        first = rail.observe_remote_task("task-b1")
        second = rail.observe_remote_task("task-b1")
        third = rail.observe_remote_task("task-b1")
        assert len(first) == 1
        assert second == []
        assert third == []

    def test_delegation_artifact_id_follows_upstream(self) -> None:
        """delegation 的 Artifact identity 照上游 `publishDelegation`：
        `delegation:<父 TaskId>:<下游 TaskId>`。
        """
        rail = _rail()
        chunk = rail.observe_remote_task("task-b1")[0]
        assert chunk.data["artifactId"] == "delegation:task-a:task-b1"

    def test_delegation_text_is_never_the_business_message(self) -> None:
        """TC-027-029 委派边正文是固定控制面文案，**不承载业务正文**（`FEAT-027:36` 末句）。

        ## 这条此前钉着权威的反面

        上一版断言正文**就是**调用消息，依据写的是上游 `publishDelegation`——
        而权威末句逐字为「delegation 是控制面消息，不承载业务数据正文」，
        详设 §4.2 也照权威写了。**判据锁住了被权威收紧掉的那一侧**，
        与 tool name 回退是同一族错误：入口还在、判据钉反面。

        **不承载业务正文的理由在权威之外也独立成立**：委派边经任意多跳原样透传到客户端，
        正文里带着用户的原始查询，等于让调用链上每一跳的客户端都看到它——
        而那份查询本该只到它被委派去的那个 Agent。

        **这条能失败**：给轨加回调用消息入口并让正文取它，即转红。
        """
        rail = _rail()
        text = rail.observe_remote_task("task-b1")[0].data["content"]
        assert text == "任务已委派给 agent-b1", f"委派边正文不是控制面文案：{text!r}"

    def test_rail_takes_no_call_message_at_all(self) -> None:
        """轨的构造面上**没有调用消息入口**——不给业务正文留门。

        判构造签名而非行为：只要参数还在，将来某个调用点传了它，业务正文就上了 wire，
        而那时行为判据未必覆盖到那条路径。**把门拆掉比在门口立牌子牢靠**——
        与 `remote_tool_name` 那处同法。
        """
        import inspect

        params = set(inspect.signature(AgentEventRail.__init__).parameters)
        assert "call_message" not in params, (
            f"轨仍接受调用消息参数，业务正文随时可能上 wire：{sorted(params)}"
        )

    def test_delegation_precedes_first_artifact(self) -> None:
        """TC-027-002 delegation 先于该子 Task 的首个 Artifact 投射（`FEAT-027:121`、`FEAT-027:163`、`FEAT-027:241`）。

        判的是**产出顺序**，不是「两个函数都被调过」——顺序错了客户端会先收到
        一段不知归属的输出，再收到建立归属的那条边。
        """
        rail = _rail()
        emitted: list[QueryChunk] = []
        emitted.extend(rail.observe_remote_task("task-b1"))
        emitted.append(_projected(rail, RemoteArtifact(task_id="task-b1", artifact_id="a1")))
        types = [_event_of(c)["type"] for c in emitted]
        assert types == ["delegation", "output"]


class TestTaskIdConsistency:
    def test_mismatched_task_id_raises(self) -> None:
        """TC-027-004 后续事件的 taskId 与首次记录不符 → 远端协议错误（`FEAT-027:122`）。"""
        rail = _rail()
        rail.observe_remote_task("task-b1")
        with pytest.raises(RemoteProtocolError, match="task-b2"):
            rail.observe_remote_task("task-b2")

    def test_blank_task_id_raises(self) -> None:
        """空 taskId 直接是协议错误——`FEAT-027:209` 要求 source.taskId 非空，
        而它正是从这里取的。
        """
        rail = _rail()
        with pytest.raises(RemoteProtocolError):
            rail.observe_remote_task("")


class TestLabelPreservationAndInjection:
    def test_absent_label_gets_output_injected(self) -> None:
        """TC-027-006 无标签的下游输出注入 output 标签（`FEAT-027:38`、`FEAT-027:235`）。"""
        rail = _rail()
        rail.observe_remote_task("task-b1")
        chunk = _projected(rail, RemoteArtifact(task_id="task-b1", artifact_id="a1"))
        ev = _event_of(chunk)
        assert ev == {"type": "output", "source": {"agentId": "agent-b1", "taskId": "task-b1"}}

    def test_absent_label_rewrites_artifact_id(self) -> None:
        """注入标签时 artifactId 改写为 `remote:<agentId>:<taskId>:<原 id>`
        （上游 `forwardRemoteArtifact` 的 `projectedArtifactId` 分支）。
        """
        rail = _rail()
        rail.observe_remote_task("task-b1")
        chunk = _projected(rail, RemoteArtifact(task_id="task-b1", artifact_id="a1"))
        assert chunk.data["artifactId"] == "remote:agent-b1:task-b1:a1"

    def test_existing_label_preserved_verbatim(self) -> None:
        """TC-027-005a 已有标签原样保留（`FEAT-027:39`、`FEAT-027:236`）。

        下游标签指向 C1，本跳是 B1——保留意味着 source 仍是 C1。
        """
        rail = _rail()
        rail.observe_remote_task("task-b1")
        downstream = {"type": "output", "source": {"agentId": "agent-c1", "taskId": "task-c1"}}
        chunk = _projected(rail, RemoteArtifact(task_id="task-b1", artifact_id="a1", metadata={AGENT_EVENT_KEY: copy.deepcopy(downstream)}))
        assert _event_of(chunk) == downstream

    def test_existing_label_keeps_artifact_identity(self) -> None:
        """TC-027-005b 保留标签时 artifactId **不改写**（`FEAT-027:129` 的「Artifact identity」）。

        改写等于把 C1 产出的产物在本跳换了身份，客户端的去重与拼接会错乱。
        """
        rail = _rail()
        rail.observe_remote_task("task-b1")
        downstream = {"type": "output", "source": {"agentId": "agent-c1", "taskId": "task-c1"}}
        chunk = _projected(rail, RemoteArtifact(task_id="task-b1", artifact_id="orig-id", metadata={AGENT_EVENT_KEY: copy.deepcopy(downstream)}))
        assert chunk.data["artifactId"] == "orig-id"

    def test_existing_delegation_label_preserved(self) -> None:
        """TC-027-007 多跳保留：下游的 delegation 边逐跳透传，source 与 target 均不改写（`FEAT-027:234`）。

        多层嵌套下经任意中间 Runtime 都不得覆盖 source（`FEAT-027:37`、`FEAT-027:44`）。
        """
        rail = _rail()
        rail.observe_remote_task("task-b1")
        downstream = {
            "type": "delegation",
            "source": {"agentId": "agent-b1", "taskId": "task-b1"},
            "target": {"agentId": "agent-c1", "taskId": "task-c1"},
        }
        chunk = _projected(rail, RemoteArtifact(task_id="task-b1", artifact_id="d1", metadata={AGENT_EVENT_KEY: copy.deepcopy(downstream)}))
        assert _event_of(chunk) == downstream

    def test_valid_existing_label_preserved_without_reinterpretation(self) -> None:
        """合法的已有标签原样保留，本跳不重新解释它（`FEAT-027:39`）。

        钉住的是多跳承诺：C1 的标签经 B1、A 透传后客户端仍看到 C1。
        """
        rail = _rail()
        rail.observe_remote_task("task-b1")
        downstream = {
            "type": "output",
            "source": {"agentId": "agent-c1", "taskId": "task-c1"},
        }
        chunk = _projected(rail, RemoteArtifact(task_id="task-b1", artifact_id="a1", metadata={AGENT_EVENT_KEY: copy.deepcopy(downstream)}))
        assert _event_of(chunk) == downstream

    def test_an_incomplete_existing_label_is_passed_through_not_failed(self) -> None:
        """已有标签即使不完整，也要原样透传，**不得据此把该成员判为失败**。

        **本条的方向 2026-09-10 又翻了一次，这次是跟着权威翻的。**

        上一版断言「已知类型但必填字段缺失 → 远端协议错误、不向父流投射」，
        依据的「已知类型字段校验」一条**已从 FEAT-027 里删掉**：「刷新 Runtime
        远端 Agent 编排与流式事件契约」那次修订把它换成了现在这条相反的要求——
        「不区分已知或未知 `type`，不解析或校验内部结构，原样保留 metadata 和
        Artifact identity。已有标签即使不完整，**也不得因此把远端调用成员判定为
        失败或改变 fan-in 业务结果**」。

        怎样才会失败：本跳若又去解析已有标签并据此拒投，本条即红。
        """
        broken = {"type": "output"}          # 已知类型，缺 source
        assert self._passthrough_event(broken) == broken, (
            "残缺标签必须原样透传，不得修补也不得拒投")

    @staticmethod
    def _passthrough_event(existing_label: dict):
        """把一个自带标签的下游产物投一遍，取回它到达父流时的标签。几条透传判据共用。"""
        rail = _rail()
        rail.observe_remote_task("task-b1")
        chunk = _projected(
            rail,
            RemoteArtifact(task_id="task-b1", artifact_id="a1",
                           metadata={AGENT_EVENT_KEY: copy.deepcopy(existing_label)}),
        )
        #: **送进去的是深拷贝**：元数据只做浅拷贝，送原件进去，取回的就是同一个对象——
        #: 本跳就地改写了标签，比较两边一起变，判据照样绿。
        return _event_of(chunk)

    def test_unknown_type_passes_through_unchecked(self) -> None:
        """TC-027-017b 未知类型在**透传路径**上不校验、原样放行（现行权威 `CL-915efcf791a1`：「不区分已知或未知 `type`，不解析或校验内部结构」）。

        拒绝未知类型会让本 runtime 成为链路上的降级点——它可能来自更新版本的下游。
        """
        rail = _rail()
        rail.observe_remote_task("task-b1")
        future = {"type": "future_kind", "whatever": 1}
        chunk = _projected(rail, RemoteArtifact(task_id="task-b1", artifact_id="a1",
                                                metadata={AGENT_EVENT_KEY: copy.deepcopy(future)}))
        assert _event_of(chunk) == future  # 送进去的是深拷贝，就地改写也看得见

    def test_internal_terminal_key_stripped(self) -> None:
        """投射时剥除终态标记键（上游 `forwardRemoteArtifact` 的
        `metadata.remove(TERMINAL_RESULT_METADATA)`）——它是本跳的标记，不该外泄。

        键**逐字用上游取值** `_agentcore_terminal`：此前这条与产品代码各持一份写作
        `_terminal_result` 的副本，判据与代码互相同意、却都不等于上游——我方入站侧打的
        真实标记在多跳投射时一个都剥不掉（独立复核 2026-08-25 抓出）。
        """
        from agent_runtime.adapters.a2a_wire import TERMINAL_RESULT_META_KEY  # noqa: PLC0415

        assert TERMINAL_RESULT_META_KEY == "_agentcore_terminal"
        rail = _rail()
        rail.observe_remote_task("task-b1")
        chunk = _projected(rail, RemoteArtifact(
                task_id="task-b1", artifact_id="a1",
                metadata={"_agentcore_terminal": True, "keep": "yes"},
            ))
        assert "_agentcore_terminal" not in chunk.data["metadata"]
        assert chunk.data["metadata"]["keep"] == "yes"


class TestAgentIdHasNoToolNameFallback:
    """成员标识**不回退到工具名**（`FEAT-027:45` 末句）。

    ## 这一类此前是反的

    上一版有一条 `test_falls_back_to_tool_name_when_agent_name_blank`，断言
    agentName 为空时 `source.agentId` 取工具名，docstring 还引 `FEAT-027:244` 作依据——
    而那一条恰恰是禁止它的。产品侧的 `remote_agent_id or remote_tool_name` 被它锁住：
    独立复核实测，把回退撤掉后那条判据立刻转红，**即判据在阻止按权威修复**。

    上游确有该回退（`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
    com/openjiuwen/service/app/orchestrator/RemoteInvocationBatchCoordinator.java` 的
    `remoteAgentId`），权威对它作了收紧。按权威分层取文档，差异登记在
    `internal/ledger/ISSUE-LEDGER.md` 的「FEAT-027 承接与上游的两条差异」。
    """

    def test_blank_agent_name_is_construction_error_not_tool_name(self) -> None:
        """TC-027-026 agentName 为空时构造失败，**不取工具名**（`FEAT-027:45`）。

        当前版本的 agentId 来自配置型逻辑标识、不接注册中心（`FEAT-027:27`）——
        故「取不到配置值」时没有第二个来源可退，只能失败。

        **这条能失败**：把 `remote_agent_id or remote_tool_name` 写回去即转红。
        """
        with pytest.raises(AgentEventMalformed):
            rail = _rail(remote_agent_id="")
            rail.observe_remote_task("task-b1")

    def test_rail_takes_no_tool_name_at_all(self) -> None:
        """轨的构造面上**没有工具名这个入口**——不给回退留门。

        判构造签名而不是判行为：只要参数还在，将来某个调用点传了它，回退就复活，
        而那时行为判据未必覆盖到那条路径。**把门拆掉比在门口立牌子牢靠。**
        """
        import inspect

        params = set(inspect.signature(AgentEventRail.__init__).parameters)
        assert "remote_tool_name" not in params, (
            f"轨仍接受工具名参数，回退随时可复活：{sorted(params)}"
        )


class TestStatusProjection:
    def test_status_projected_with_normalized_state(self) -> None:
        """TC-027-008b 远端 status 投射为 type=status，state 归一（`FEAT-027:98`）。"""
        rail = _rail()
        rail.observe_remote_task("task-b1")
        out = rail.observe_status("task-b1", "TASK_STATE_WORKING", parts=["处理中"])
        assert len(out) == 1
        ev = _event_of(out[0])
        assert ev["type"] == "status"
        assert ev["state"] == "working"
        assert ev["source"] == {"agentId": "agent-b1", "taskId": "task-b1"}

    def test_duplicate_status_suppressed(self) -> None:
        """TC-027-009 相同 state 且 message 相同者只投一次（`FEAT-027:155`）。"""
        rail = _rail()
        rail.observe_remote_task("task-b1")
        first = rail.observe_status("task-b1", "TASK_STATE_WORKING", parts=["处理中"])
        second = rail.observe_status("task-b1", "TASK_STATE_WORKING", parts=["处理中"])
        assert len(first) == 1
        assert second == []

    def test_same_state_different_message_both_projected(self) -> None:
        """TC-027-010 同名 state 带不同 message 各投一次（`FEAT-027:155` 明写）。

        进度文案变化是有信息量的——按 state 去重会把进度更新全吃掉。
        """
        rail = _rail()
        rail.observe_remote_task("task-b1")
        first = rail.observe_status("task-b1", "TASK_STATE_WORKING", parts=["进度 30%"])
        second = rail.observe_status("task-b1", "TASK_STATE_WORKING", parts=["进度 70%"])
        assert len(first) == 1
        assert len(second) == 1

    def test_status_text_falls_back_to_state_name(self) -> None:
        """parts 为空时正文用归一后的 state 名（上游 `List.of(new TextPart(normalized))`）。"""
        rail = _rail()
        rail.observe_remote_task("task-b1")
        out = rail.observe_status("task-b1", "TASK_STATE_WORKING", parts=[])
        assert out[0].data["content"] == "working"

    def test_status_artifact_ids_are_unique(self) -> None:
        """同一 source 会投多帧 status，artifactId 必须互不相同（上游带 uuid 段）。"""
        rail = _rail()
        rail.observe_remote_task("task-b1")
        a = rail.observe_status("task-b1", "TASK_STATE_WORKING", parts=["1"])[0]
        b = rail.observe_status("task-b1", "TASK_STATE_WORKING", parts=["2"])[0]
        assert a.data["artifactId"] != b.data["artifactId"]
        assert a.data["artifactId"].startswith("status:agent-b1:task-b1:")


class TestTerminalProtection:
    def test_status_after_terminal_suppressed(self) -> None:
        """TC-027-011a 已投终态后不再投该 source 的 status（`FEAT-027:156`）。"""
        rail = _rail()
        rail.observe_remote_task("task-b1")
        rail.observe_status("task-b1", "TASK_STATE_COMPLETED", parts=["完成"])
        late = rail.observe_status("task-b1", "TASK_STATE_WORKING", parts=["迟到的进度"])
        assert late == []

    def test_output_after_terminal_suppressed(self) -> None:
        """TC-027-011b 终态后迟到的 output 同样不投（`FEAT-027:156` 明写含 output）。"""
        rail = _rail()
        rail.observe_remote_task("task-b1")
        rail.observe_status("task-b1", "TASK_STATE_FAILED", parts=["失败"])
        assert rail.project_artifact(RemoteArtifact(task_id="task-b1", artifact_id="late")) is None

    @pytest.mark.parametrize("state", ["COMPLETED", "FAILED", "CANCELED", "REJECTED"])
    def test_all_four_terminal_states_protect(self, state: str) -> None:
        """四个终态逐个验（`FEAT-027:156`、`FEAT-027:240` 的 `state ∈ {completed, failed, canceled, rejected}`）。

        逐个跑而不是只测一个——漏掉某个终态时，那条路径上的迟到事件会照投。
        """
        rail = _rail()
        rail.observe_remote_task("task-b1")
        rail.observe_status("task-b1", f"TASK_STATE_{state}", parts=["终"])
        assert rail.observe_status("task-b1", "TASK_STATE_WORKING", parts=["迟到"]) == []

    def test_terminal_protection_is_per_source_task(self) -> None:
        """TC-027-012 终态保护粒度是 source.taskId，不影响其他成员（`FEAT-027:157`）。

        两个成员各自一条轨，一个进终态不该让另一个哑掉。
        """
        b1 = _rail(remote_agent_id="agent-b1")
        b2 = _rail(remote_agent_id="agent-b2")
        b1.observe_remote_task("task-b1")
        b2.observe_remote_task("task-b2")
        b1.observe_status("task-b1", "TASK_STATE_COMPLETED", parts=["完成"])
        still = b2.observe_status("task-b2", "TASK_STATE_WORKING", parts=["还在跑"])
        assert len(still) == 1


class TestConcurrentInterleaving:
    def test_each_frame_carries_own_source(self) -> None:
        """TC-027-013 并发两成员交织，每帧保留自身 source（`FEAT-027:161`、`FEAT-027:40`、`FEAT-027:237`）。

        用真并发跑而不是顺序调两次——顺序调测不到「两条轨共享了状态」这类缺陷。
        """
        b1 = _rail(remote_agent_id="agent-b1")
        b2 = _rail(remote_agent_id="agent-b2")
        started = asyncio.Event()

        async def drive(rail: AgentEventRail, task_id: str) -> list[str]:
            rail.observe_remote_task(task_id)
            started.set()
            await started.wait()
            out = []
            for i in range(20):
                chunk = _projected(rail, RemoteArtifact(task_id=task_id, artifact_id=f"a{i}"))
                out.append(_event_of(chunk)["source"]["agentId"] if chunk else "")
                await asyncio.sleep(0)
            return out

        async def main() -> tuple[list[str], ...]:
            return await asyncio.gather(drive(b1, "task-b1"), drive(b2, "task-b2"))

        # **断言写在函数体层，不写进上面的协程里**：嵌套函数里的断言，
        # 只要那个函数没被调用就一次都不跑，判据看起来在验、实际什么都没验。
        got = asyncio.run(main())
        assert set(got[0]) == {"agent-b1"}, "b1 的帧串到了别的成员"
        assert set(got[1]) == {"agent-b2"}, "b2 的帧串到了别的成员"


class TestFanInUntouched:
    def test_rail_never_touches_batch_settlement(self) -> None:
        """TC-027-014 投射轨零调用批次结算接口（`FEAT-027:43`、`FEAT-027:41`、`FEAT-027:242`）。

        **先真跑一遍完整投射，再做静态判定**，两半缺一不可：静态判定看的是
        「源码里有没有调结算」，真跑看的是「这条路径确实活着」。只留静态那半时，
        判据连产品代码都不会执行——它验的是一份文本，而文本可以整个被绕过。
        """
        import ast
        import pathlib

        # 上半：把三类事件全跑一遍，确保被判定的那条路径真在执行
        rail = _rail()
        emitted = list(rail.observe_remote_task("task-b1"))
        emitted.append(_projected(rail, RemoteArtifact(task_id="task-b1", artifact_id="a1")))
        emitted.extend(rail.observe_status("task-b1", "TASK_STATE_COMPLETED", parts=["完成"]))
        assert [_event_of(c)["type"] for c in emitted] == ["delegation", "output", "status"]

        # 下半：判 AST 里调在别人身上的方法名，而不是全文搜字符串——
        # 文档字符串里出现「结算」不构成调用，而全文搜会把说明文字当成命中。
        src = pathlib.Path(
            "agent_runtime/adapters/outbound/remote/agent_event_rail.py"
        ).read_text(encoding="utf-8")
        called: set[str] = set()
        for node in ast.walk(ast.parse(src)):
            if isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute):
                owner = node.func.value
                # 只看调在别人身上的方法：`self.*` 是本件自己的内部结构
                if isinstance(owner, ast.Name) and owner.id == "self":
                    continue
                called.add(node.func.attr)
        # **黑名单从本仓真实符号机械枚举，不照抄对标实现的命名**：
        # 上一版抄的是上游 Java 的方法名（settle／failBatch／complete…），
        # 本仓一个都不存在，于是这条断言恒为真——独立复核实测：
        # 往投射轨植入三句真实结算调用，全量判据 0 红。
        # **黑名单里的名字一个都不存在时，这不是「没抓到违规」，是根本没有考核面。**
        settlement = _batch_settlement_symbols()
        assert settlement, "结算符号枚举为空——考核面不存在，本条判据形同虚设"
        assert not (called & settlement), f"投射轨碰了批次结算：{called & settlement}"


class TestSwitch:
    def test_disabled_rail_emits_nothing_new(self) -> None:
        """TC-027-019 开关关闭时不生成 delegation、不注入 output、不投 status。"""
        rail = _rail(enabled=False)
        assert rail.observe_remote_task("task-b1") == []
        assert rail.observe_status("task-b1", "TASK_STATE_WORKING", parts=["x"]) == []
        chunk = _projected(rail, RemoteArtifact(task_id="task-b1", artifact_id="a1"))
        assert AGENT_EVENT_KEY not in chunk.data

    def test_disabled_rail_still_forwards_existing_label(self) -> None:
        """TC-027-019b 关闭开关仍透传已有标签——透传的是下游已经产生的事实，
        本地开关不该抹掉它（详设 §6.2）。
        """
        rail = _rail(enabled=False)
        downstream = {"type": "output", "source": {"agentId": "agent-c1", "taskId": "task-c1"}}
        chunk = _projected(rail, RemoteArtifact(task_id="task-b1", artifact_id="a1", metadata={AGENT_EVENT_KEY: copy.deepcopy(downstream)}))
        assert chunk is not None
        assert _event_of(chunk) == downstream


class TestOrderResponsibility:
    """顺序责任边界的另外两半（`FEAT-027:163`、`FEAT-027:47`）。

    委派边在先那一半由 `TestDelegationGeneration` 覆盖；本类覆盖剩下两半——
    **不要求 status 先于 output**、**同源不重排**。
    """

    def test_output_may_precede_status(self) -> None:
        """TC-027-024a output 先于 status 到达时，投射轨照序投，不等 status。

        **这条钉住的是一条否定式承诺**：客户端若把 status 当成 output 的前置栅栏去等，
        遇到先出 output 的下游就会一直等下去，而那一侧没有任何东西会报错。
        """
        rail = _rail()
        emitted = list(rail.observe_remote_task("task-b1"))
        emitted.append(_projected(rail, RemoteArtifact(task_id="task-b1", artifact_id="a1")))
        emitted.extend(rail.observe_status("task-b1", "TASK_STATE_WORKING", parts=["进行中"]))
        kinds = [_event_of(c)["type"] for c in emitted]
        assert kinds == ["delegation", "output", "status"], (
            f"投射轨重排了同源事件或等待了 status：{kinds}"
        )

    def test_same_source_order_is_preserved_verbatim(self) -> None:
        """TC-027-024b 同一来源的到达序原样保持——投射轨不缓冲、不排序。

        构造一个交替序列，断言产出序与到达序逐项相等。
        """
        rail = _rail()
        rail.observe_remote_task("task-b1")
        out: list[str] = []
        arrival = ["artifact", "status", "artifact", "status", "artifact"]
        for i, kind in enumerate(arrival):
            if kind == "artifact":
                chunk = _projected(rail, RemoteArtifact(task_id="task-b1", artifact_id=f"a{i}"))
                out.append(_event_of(chunk)["type"])
            else:
                for chunk in rail.observe_status("task-b1", "TASK_STATE_WORKING", parts=[f"第 {i} 步"]):
                    out.append(_event_of(chunk)["type"])
        assert out == ["output", "status", "output", "status", "output"], (
            f"产出序与到达序不一致：{out}"
        )


class TestDelegationOutsideTerminalGate:
    """委派边不受终态门禁影响（`FEAT-027:156` 末句、`FEAT-027:240` 末项）。

    终态门禁挡的是**该 source 后续迟到的 status 与 output**，不挡 delegation——
    委派边在首个事件前就已生成，它描述的是「这条调用边存在」，与子任务跑到哪一步无关。

    **这条能失败**：在 `observe_remote_task` 首行加终态早退即转红。
    独立复核实测过：不加本判据时，那个变异下 83 条判据全绿——门禁挡住委派边这件事
    没有任何东西看着。
    """

    def test_delegation_still_emitted_after_a_terminal_status(self) -> None:
        """TC-027-028 先投终态、再首次获知 taskId 时，委派边照常产出。

        这个次序在真实链路上会出现：下游先回一个终态 status（例如立即失败），
        而委派边正是在处理那一帧时才第一次拿到下游 taskId。
        若终态门禁把它一起挡掉，客户端就永远看不到这条调用边，
        调用树上会缺一个节点——而那次调用确实发生过。
        """
        rail = _rail()
        rail.observe_remote_task("task-b1")          # 首发委派边
        rail.observe_status("task-b1", "TASK_STATE_FAILED", parts=["下游失败"])

        # 终态之后：status 与 output 都被挡下
        assert rail.observe_status("task-b1", "TASK_STATE_WORKING", parts=["迟到"]) == []
        assert rail.project_artifact(
            RemoteArtifact(task_id="task-b1", artifact_id="late")
        ) is None

        # 而另一条轨在终态之后首次获知 taskId 时，委派边仍须产出
        fresh = _rail()
        fresh.observe_status("task-b1", "TASK_STATE_FAILED", parts=["下游失败"])
        out = fresh.observe_remote_task("task-b1")
        assert len(out) == 1, "终态门禁把委派边也挡掉了（FEAT-027:156 末句）"
        assert _event_of(out[0])["type"] == "delegation"


class TestProtocolErrorSurvivesResilience:
    """协议错误不被断流降级吞掉（`FEAT-027:244` 的归类闭包）。

    权威把远端故障分成两类，要求可分辨：**远端协议错误**（下游返回的 agentEvent 字段
    缺失、结构错误、Task 型事件 taskId 不一致）与**远端不可达**。

    ## 这一条此前只验到轨内部

    独立复核实测：轨抛出的协议错误经断流降级件的 `except Exception` 捕获后，
    对外落成 `REMOTE_UNAVAILABLE`——**判据全绿，而它声称保住的分类在对外面上是错的**。
    协议错误重试多少次都还是错的，归成不可达会让调用方去重试一件永远不会成功的事。
    """

    def test_protocol_error_is_not_swallowed_as_unavailable(self) -> None:
        """TC-027-030 轨抛的协议错误穿过断流降级件，不被改写成远端不可达。

        **这条能失败**：降级件把协议错误一起当断流捕获即转红。
        """

        from agent_runtime.adapters.outbound.remote.resilient_stream import (
            stream_with_fallback,
        )

        async def _open():  # noqa: ANN202
            for _ in ():  # pragma: no cover - 使其成为异步生成器
                yield
            raise RemoteProtocolError("下游 agentEvent 的必填字段缺失")

        async def _run():  # noqa: ANN202
            out = []
            try:
                async for chunk in stream_with_fallback(
                    open_stream=_open,
                    remote_task_id_of=lambda: "task-b1",
                    sleep=lambda _s: asyncio.sleep(0),
                ):
                    out.append(chunk)
            except RemoteProtocolError:
                return "raised"
            return out

        got = asyncio.run(_run())
        if got == "raised":
            return                                  # 原样抛出即符合要求
        codes = [c.data.get("code") for c in got if c.type == QueryChunk.TYPE_ERROR]
        assert "REMOTE_UNAVAILABLE" not in codes, (
            f"协议错误被降级件改写成了远端不可达：{codes}——"
            "两类须可分辨（FEAT-027:244），前者重试多少次都还是错的"
        )


def _batch_settlement_symbols() -> set[str]:
    """从本仓真实代码机械枚举批次结算面的方法名。

    枚举源是**结算规则与回调认领所在的两个件**：应用层的批次准入与回填规则、
    出站适配层的批次执行器。取它们的公开方法名——投射轨碰其中任何一个，
    就意味着它参与了结算，而 `FEAT-027:242` 要求流式投射不改变 fan-in 语义。
    """
    import ast
    import pathlib

    names: set[str] = set()
    for rel in (
        "agent_runtime/application/remote_batch.py",
        "agent_runtime/adapters/outbound/remote/batch_runner.py",
        "agent_runtime/ports/callback.py",
    ):
        path = pathlib.Path(rel)
        # **文件缺失即红，不静默跳过**：`continue` 会让考核面在改名或挪走文件时
        # 悄悄缩小，而读数上看不出来——独立复核点名过这个逃逸口。
        # 本仓通则：凡「具备某特征才纳入」的考核面，都能靠不具备特征逃。
        assert path.is_file(), (
            f"结算符号的枚举源 {rel} 不存在——考核面会静默缩小。"
            "该件若已改名或挪走，请同步更新本函数的枚举源清单"
        )
        for node in ast.walk(ast.parse(path.read_text(encoding="utf-8"))):
            if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)) and not node.name.startswith("_"):
                names.add(node.name)
    # 投射轨自身也有的通用名字要去掉，否则恒红
    return names - {"project_artifact", "observe_status", "observe_remote_task", "to_wire", "get"}


class TestRailStateSurface:
    """轨的状态面与详设 A.6 的自检对得上（状态外置原则的落地依据）。

    详设按「五个成员级可变状态、四个构造期只读字段」论证了「不外置」这个结论。
    **论证的前提是那个数字**：多一个可变状态就多一份要问「它跨不跨请求」的东西，
    而自检若还写着旧数字，读者无从发现。独立复核实测出过这处偏差（写四个、实为五个）。
    """

    #: 构造期写入、此后只读的字段——它们是本次调用的参数，不是状态。
    _READONLY = {"_local_agent_id", "_parent_task_id", "_remote_agent_id", "_enabled"}

    def test_mutable_state_count_matches_the_design(self) -> None:
        """TC-027-033 轨的可变状态恰好五个，与详设 A.6 的自检一致。

        **这条能失败**：给轨加一个实例状态而不更新详设，即转红。
        """
        rail = _rail()
        rail.observe_remote_task("task-b1")
        fields = {k for k in vars(rail) if k.startswith("_")}
        mutable = fields - self._READONLY
        assert mutable == {
            "_remote_task_id",
            "_delegation_published",
            "_last_state",
            "_last_parts",
            "_terminal_reached",
        }, (
            f"轨的可变状态面变了：{sorted(mutable)}——"
            "详设 A.6 的「不外置」结论建立在这个集合上，改动须同步更新那一节"
        )

    def test_readonly_fields_never_change_after_construction(self) -> None:
        """构造期字段在整个生存期内不变——它们被当作参数看待的前提。"""
        rail = _rail()
        before = {k: getattr(rail, k) for k in self._READONLY}
        rail.observe_remote_task("task-b1")
        rail.observe_status("task-b1", "TASK_STATE_WORKING", parts=["x"])
        _projected(rail, RemoteArtifact(task_id="task-b1", artifact_id="a1"))
        after = {k: getattr(rail, k) for k in self._READONLY}
        assert before == after, f"构造期字段被改写了：{before} → {after}"


class TestMultiHopPreservation:
    """多层嵌套：C 的输出经 B、A 两跳后仍标记为 C（`FEAT-027:44`）。

    ## 为什么单跳判据不够

    既有的保留判据都只验一跳——B1 收到 C1 的标签后不改写。而权威要的是
    **经任意多个中间 Runtime 后仍不变**：一跳正确不蕴含两跳正确，
    若某一跳的保留分支依赖「标签是本跳直接下游产生的」这类隐含前提，
    第二跳就会失效，而单跳判据看不见。

    本类把两跳链路真的串起来：C1 产出 → B1 投射 → A 投射，断言终点仍是 C1。
    """

    def test_source_survives_two_hops(self) -> None:
        """TC-027-034 C1 的生产者标签经 B1、A 两跳后仍指向 C1。

        **这条能失败**：任一跳的保留分支改成注入本跳标签，即转红。
        """
        # 第一跳：B1 收到 C1 产出的无标签产物，注入 C1 的生产者标签
        b1 = AgentEventRail(
            local_agent_id="agent-b1", parent_task_id="task-b1", remote_agent_id="agent-c1"
        )
        b1.observe_remote_task("task-c1")
        at_b1 = _projected(b1, RemoteArtifact(task_id="task-c1", artifact_id="c-art-1"))
        assert _event_of(at_b1)["source"]["agentId"] == "agent-c1"

        # 第二跳：A 收到 B1 转来的**已带标签**产物，须原样保留
        a = AgentEventRail(
            local_agent_id="agent-a", parent_task_id="task-a", remote_agent_id="agent-b1"
        )
        a.observe_remote_task("task-b1")
        at_a = _projected(
            a,
            RemoteArtifact(
                task_id="task-b1",
                artifact_id=at_b1.data["artifactId"],
                metadata={AGENT_EVENT_KEY: _event_of(at_b1)},
            ),
        )
        assert _event_of(at_a)["source"] == {"agentId": "agent-c1", "taskId": "task-c1"}, (
            f"两跳后生产者身份变了：{_event_of(at_a)['source']}——"
            "权威要求 C 的输出经 B、A 后仍标记为 C（FEAT-027:44）"
        )

    def test_artifact_identity_survives_two_hops(self) -> None:
        """TC-027-034b 两跳后 Artifact identity 也不变（`FEAT-027:37`）。

        **标签与身份要一起验**：只验标签的话，某一跳把 artifactId 改写了
        仍会通过，而客户端据它做跨跳去重与拼接。
        """
        b1 = AgentEventRail(
            local_agent_id="agent-b1", parent_task_id="task-b1", remote_agent_id="agent-c1"
        )
        b1.observe_remote_task("task-c1")
        at_b1 = _projected(b1, RemoteArtifact(task_id="task-c1", artifact_id="c-art-1"))
        first_id = at_b1.data["artifactId"]

        a = AgentEventRail(
            local_agent_id="agent-a", parent_task_id="task-a", remote_agent_id="agent-b1"
        )
        a.observe_remote_task("task-b1")
        at_a = _projected(
            a,
            RemoteArtifact(
                task_id="task-b1",
                artifact_id=first_id,
                metadata={AGENT_EVENT_KEY: _event_of(at_b1)},
            ),
        )
        assert at_a.data["artifactId"] == first_id, (
            f"第二跳改写了产物身份：{first_id} → {at_a.data['artifactId']}"
        )

    def test_each_hop_generates_its_own_delegation(self) -> None:
        """TC-027-034c 每一层 Runtime 独立生成自己的委派边（`FEAT-027:44` 末句）。

        B1 生成 B1→C1 的边，A 生成 A→B1 的边；两条边的 source／target 各自成立。
        """
        b1 = AgentEventRail(
            local_agent_id="agent-b1", parent_task_id="task-b1", remote_agent_id="agent-c1"
        )
        a = AgentEventRail(
            local_agent_id="agent-a", parent_task_id="task-a", remote_agent_id="agent-b1"
        )
        edge_b1 = _event_of(b1.observe_remote_task("task-c1")[0])
        edge_a = _event_of(a.observe_remote_task("task-b1")[0])
        assert edge_b1["source"]["agentId"] == "agent-b1"
        assert edge_b1["target"]["agentId"] == "agent-c1"
        assert edge_a["source"]["agentId"] == "agent-a"
        assert edge_a["target"]["agentId"] == "agent-b1"


def test_protocol_errors_are_not_swallowed_by_the_fallback_chain() -> None:
    """**协议错误不被降级链吞掉**（`FEAT-027:244` 要求两类可分辨）。

    降级链有三级：重试开流、重订阅、查终态。它们对**断流**有意义——
    退避一下、换条路、问问最终状态。而**协议错误对这三样全都无效**：
    下游发来的东西本身不合契约，重来多少次都一样。

    一级（重试开流）已经先放行 `RemoteProtocolError` 再兜断流；
    **二级与三级的 `except Exception` 却会把它一起吞掉**，
    最终落到 `REMOTE_UNAVAILABLE`——调用方看到「远端不可用」，
    去查下游的健康状态，而真正的问题是它发的帧不合契约。
    两类的排查方向完全相反。

    **这条路径是上一轮补 `subscribe` 投射时打开的**：
    在那之前重订阅不做投射，也就不会抛协议错误
    （独立复核 2026-08-18，027b R4-1）。

    **判法按源码**：三级降级里每一处 `except Exception` 之前，
    都要有放行 `RemoteProtocolError` 的分支。
    """
    import ast
    import pathlib

    src = (
        pathlib.Path(__file__).resolve().parents[1]
        / "adapters/outbound/remote/resilient_stream.py"
    ).read_text(encoding="utf-8")

    unguarded: list[int] = []
    for node in ast.walk(ast.parse(src)):
        if not isinstance(node, ast.Try):
            continue
        names = [
            getattr(h.type, "id", None) or getattr(h.type, "attr", None)
            for h in node.handlers
            if h.type is not None
        ]
        catches_all = any(n == "Exception" for n in names)
        guards_protocol = any(n == "RemoteProtocolError" for n in names)
        if catches_all and not guards_protocol:
            unguarded.append(node.lineno)

    assert not unguarded, (
        f"这些 try 块吞掉了协议错误（行 {unguarded}）——"
        "调用方会看到「远端不可用」而去查下游健康状态，"
        "而真正的问题是它发的帧不合契约（FEAT-027:244）"
    )


def test_projection_frames_do_not_feed_the_member_text_aggregation() -> None:
    """**投射帧不参与成员业务内容聚合**（`FEAT-027:43`／`:242`）。

    权威逐字：流式事件投射**不得改变** FEAT-004 的 all-settled 汇聚与
    结果关联。详设 §4 也写「投射轨只产出投射帧，不参与批次结算」。

    **而实测相反**（独立复核 2026-08-18 的只读探针，027b R4-2）：
    下游只吐一帧空正文产物、无终态时——

        不带轨: outcome='failed'    error_code='REMOTE_PROTOCOL_ERROR'
        带  轨: outcome='completed' content='任务已委派给 B1'

    **一次失败被投射帧的正文掩盖成了成功**。委派边帧带正文
    （「任务已委派给 X」），状态帧带状态文本，它们被无差别收进 `texts`，
    而 `texts` 是成员归结的输入——空结果的判定因此不成立。

    **判法**：成员调用件收集业务正文时，必须先排除带 `agentEvent` 标签的帧。
    """
    import ast
    import pathlib

    src = (
        pathlib.Path(__file__).resolve().parents[1]
        / "adapters/outbound/remote/member_caller.py"
    ).read_text(encoding="utf-8")

    # **找 texts.append 那一行本身**：判别函数可能定义在模块级，
    # 按「含 texts 的函数体」找会漏掉它。
    def _appends_to_texts(n: ast.AST) -> bool:
        if not (isinstance(n, ast.Call) and isinstance(n.func, ast.Attribute)):
            return False
        target = n.func.value
        return n.func.attr == "append" and isinstance(target, ast.Name) and target.id == "texts"

    appends = [n for n in ast.walk(ast.parse(src)) if _appends_to_texts(n)]
    assert appends, "找不到业务正文的收集点——形态变了，本判据要跟着改"

    guarded = any(
        "_is_projection_frame" in (
            ast.get_source_segment(src, node) or ""
        )
        for node in ast.walk(ast.parse(src))
        if isinstance(node, (ast.If, ast.IfExp))
    )
    assert guarded, (
        "成员正文聚合没有排除投射帧——委派边与状态帧的正文会被当成业务结果，"
        "把一次失败掩盖成成功（FEAT-027:43）"
    )


def test_every_labelled_frame_is_excluded_from_business_aggregation() -> None:
    """带 `agentEvent` 标签的帧一律不进业务聚合（上游同法）。

    上游 `A2aPartContent.extractTaskResult` 对带标签的 artifact 一律 `continue`，
    `type` 不看——`type=output` 也排除。它敢这么做是因为另有一级回落：
    artifacts 空了就取 COMPLETED 状态消息的文本。

    我方补上同样的回落之后与它同构（判据见
    `test_agent_event_wiring.py` 的
    `test_status_text_is_the_fallback_when_no_business_artifact_arrives`）。

    此前按 `type` 三分（保留 `output`），据此还登记过一条冲突；
    独立复核 2026-08-18 判那条登记的四项判定第 1、3 项均不成立，已撤销
    （第七轮·生态融入 1.1）。
    """
    from agent_runtime.adapters.outbound.remote.member_caller import _is_projection_frame

    class _Frame:
        def __init__(self, event_type: str) -> None:
            self.data = {
                AGENT_EVENT_KEY: {"type": event_type, "source": {"agentId": "B1"}},
                "content": "正文",
            }
            self.content = "正文"

    verdicts = {t: _is_projection_frame(_Frame(t)) for t in ("delegation", "status", "output")}
    assert verdicts == {"delegation": True, "status": True, "output": True}, (
        f"带标签的帧未被一律排除：{verdicts}——与上游 extractTaskResult 不同法"
    )

    class _Bare:
        data = {"content": "无标签正文"}
        content = "无标签正文"

    assert not _is_projection_frame(_Bare()), "无标签的帧被误排除，业务正文会丢"



class TestNullLabelFollowsJava:
    """键在而值为空的标签按「没有标签」处理（此前实测与上游相反）。

    期望值取自上游 `RemoteInvocationBatchCoordinator.forwardRemoteArtifact`
    （`agent-runtime-java` `origin/develop` 4642486e）：`existingEvent == null` 时照常注入，
    产物标识改写为 `remote:<智能体>:<任务>:<原标识>`；非空（含空对象）才原样保留。
    此前本 runtime 判键在不在，把一个空值原样透传出去，产物标识也不改写。

    能失败：判据改回「键在不在」→ 本类前两条转红；不删空值键 → 第三条转红。
    """

    def test_a_null_label_is_injected_like_an_unlabelled_frame(self) -> None:
        rail = _rail()
        rail.observe_remote_task("task-b1")
        chunk = _projected(rail, RemoteArtifact(task_id="task-b1", artifact_id="a1",
                                                metadata={AGENT_EVENT_KEY: None}))
        label = _event_of(chunk)
        assert isinstance(label, dict), f"空值标签应被当作没有标签而注入，实为 {label!r}"
        assert label["source"]["agentId"] == "agent-b1", label

    def test_a_null_label_gets_the_remote_artifact_identity(self) -> None:
        rail = _rail()
        rail.observe_remote_task("task-b1")
        chunk = _projected(rail, RemoteArtifact(task_id="task-b1", artifact_id="a1",
                                                metadata={AGENT_EVENT_KEY: None}))
        assert chunk.data["artifactId"] == "remote:agent-b1:task-b1:a1"

    def test_a_null_label_key_is_not_carried_in_the_forwarded_metadata(self) -> None:
        rail = _rail()
        rail.observe_remote_task("task-b1")
        chunk = _projected(rail, RemoteArtifact(task_id="task-b1", artifact_id="a1",
                                                metadata={AGENT_EVENT_KEY: None, "k": "v"}))
        assert AGENT_EVENT_KEY not in chunk.data["metadata"], chunk.data["metadata"]
        assert chunk.data["metadata"].get("k") == "v"

    def test_an_empty_object_label_counts_as_existing_and_passes_through(self) -> None:
        rail = _rail()
        rail.observe_remote_task("task-b1")
        chunk = _projected(rail, RemoteArtifact(task_id="task-b1", artifact_id="a1",
                                                metadata={AGENT_EVENT_KEY: {}}))
        assert _event_of(chunk) == {}
        assert chunk.data["artifactId"] == "a1"


def test_the_member_caller_marks_projection_frames_by_key_presence() -> None:
    """成员调用件判「投射帧」按键在不在，照上游 `A2aPartContent.extractTaskResult` 的 `containsKey`。

    值为空对象或空值都算投射帧；没有这个键才不算。**能失败**：改回按真值判，前两条断言转红。
    """
    from agent_runtime.adapters.outbound.remote.member_caller import _is_projection_frame

    def frame(data: dict) -> QueryChunk:
        return QueryChunk(type=QueryChunk.TYPE_REMOTE_AGENT_OUTPUT, data=data)

    assert _is_projection_frame(frame({AGENT_EVENT_KEY: {}})) is True
    assert _is_projection_frame(frame({AGENT_EVENT_KEY: None})) is True
    assert _is_projection_frame(frame({"content": "业务结果"})) is False


def test_a_null_label_on_a_disabled_rail_is_dropped_not_forwarded() -> None:
    """投射轨关闭时，键在值空的标签同样按没有标签处理：不注入、也不把空值带出去。

    **能失败**：删空值键挪到开关判断之后，本条转红。
    """
    rail = _rail(enabled=False)
    chunk = _projected(rail, RemoteArtifact(task_id="task-b1", artifact_id="a1",
                                            metadata={AGENT_EVENT_KEY: None, "k": "v"}))
    assert AGENT_EVENT_KEY not in chunk.data, chunk.data
    assert AGENT_EVENT_KEY not in chunk.data["metadata"], chunk.data["metadata"]
    assert chunk.data["artifactId"] == "a1"
