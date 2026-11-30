# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pytest 类内判据保持实例方法：改 @staticmethod 后 coverage 的 test_function
# 动态上下文记不到它们——实测 35 条判据跑过且通过，覆盖数据里零上下文，
# 直接让 clause-evidence 上 76 条权威条款失去锚点。判据必须能被门禁看见。
# pylint: disable=no-self-use,add-staticmethod-or-classmethod-decorator,redefined-outer-name


"""FEAT-027 标签的 wire 落位判据（详设 §4.6）。

**判的是真实映射函数的产出，不是替身**：报文形态只有走完映射才成立，
拿构造好的期望值去比对构造它的那套代码，判据永远同意代码。
"""
from __future__ import annotations

from agent_runtime.adapters.inbound.a2a.chunk_mapper import remote_output_to_artifact_event
from agent_runtime.domain.agent_event import AGENT_EVENT_KEY, AgentEvent, AgentEventType, AgentRef
from agent_runtime.domain.result import QueryChunk


def _chunk_with_label(event: AgentEvent) -> QueryChunk:
    return QueryChunk(
        type=QueryChunk.TYPE_REMOTE_AGENT_OUTPUT,
        data={
            "content": "本月账单共 12 笔",
            "projection": {"kind": QueryChunk.TYPE_REMOTE_AGENT_OUTPUT},
            AGENT_EVENT_KEY: event.to_wire(),
        },
    )


class TestWirePlacement:
    def test_label_lands_on_artifact_metadata(self) -> None:
        """TC-027-044 标签落在 `Artifact.metadata` 的 agentEvent 键（`FEAT-027:102`、`FEAT-027:46`）。

        **编号几经辗转，记一下免得再撞**：本条最初是 018a，因与 018（外层 taskId
        归属父 Task）同号异义被改为 034——而 034 已被两跳链路那组占着，
        又撞了一次。现改为 044。**同一编号带 a／b／c 后缀的是同一条用例的多个断言面，
        不同含义不共用编号**（本篇 §12 的自订规则）。

        位置错了不会有东西报错——客户端只是读不到，静默退化成没有标签。
        本仓有过同型事故：键名对齐而位置没对齐，注释还声称已对齐。
        """
        event = AgentEvent(
            type=AgentEventType.OUTPUT,
            source=AgentRef(agent_id="agent-b1", task_id="task-b1"),
        )
        ev = remote_output_to_artifact_event(
            _chunk_with_label(event), task_id="task-a", context_id="ctx-1"
        )
        assert AGENT_EVENT_KEY in ev.artifact.metadata

    def test_label_content_survives_serialization(self) -> None:
        """标签内容穿过 protobuf 后逐字段不变。

        断言取序列化后的结构而非字符串包含——`in` 判断会被无关文本碰巧命中。
        """
        event = AgentEvent(
            type=AgentEventType.DELEGATION,
            source=AgentRef(agent_id="agent-a", task_id="task-a"),
            target=AgentRef(agent_id="agent-b1", task_id="task-b1"),
        )
        ev = remote_output_to_artifact_event(
            _chunk_with_label(event), task_id="task-a", context_id="ctx-1"
        )
        from google.protobuf.json_format import MessageToDict

        got = MessageToDict(ev.artifact.metadata)[AGENT_EVENT_KEY]
        assert got == {
            "type": "delegation",
            "source": {"agentId": "agent-a", "taskId": "task-a"},
            "target": {"agentId": "agent-b1", "taskId": "task-b1"},
        }

    def test_outer_task_id_is_parent_not_source(self) -> None:
        """TC-027-018 外层 taskId 是父 Task，与 source.taskId 是两个维度（`FEAT-027:170`、`FEAT-027:104`、`FEAT-027:243`）。

        混淆这两个会让客户端把子任务的输出挂到父任务的事件流身份上，
        而这两个 ID 在正常链路里本来就不同——判据用不同的值钉住这一点。
        """
        event = AgentEvent(
            type=AgentEventType.OUTPUT,
            source=AgentRef(agent_id="agent-b1", task_id="task-b1"),
        )
        ev = remote_output_to_artifact_event(
            _chunk_with_label(event), task_id="task-a", context_id="ctx-1"
        )
        from google.protobuf.json_format import MessageToDict

        assert ev.task_id == "task-a"
        assert MessageToDict(ev.artifact.metadata)[AGENT_EVENT_KEY]["source"]["taskId"] == "task-b1"

    def test_existing_type_key_untouched(self) -> None:
        """既有的产物分类位不动——它与标签各司其职，本特性不接管它。"""
        event = AgentEvent(
            type=AgentEventType.OUTPUT,
            source=AgentRef(agent_id="agent-b1", task_id="task-b1"),
        )
        ev = remote_output_to_artifact_event(
            _chunk_with_label(event), task_id="task-a", context_id="ctx-1"
        )
        from google.protobuf.json_format import MessageToDict

        assert MessageToDict(ev.artifact.metadata)["type"] == QueryChunk.TYPE_REMOTE_AGENT_OUTPUT

    def test_chunk_without_label_gets_no_key(self) -> None:
        """没有标签的帧不凭空长出一个键——本特性引入前的帧形态保持原样。"""
        plain = QueryChunk(
            type=QueryChunk.TYPE_REMOTE_AGENT_OUTPUT,
            data={"content": "x", "projection": {}},
        )
        ev = remote_output_to_artifact_event(plain, task_id="task-a", context_id="ctx-1")
        assert AGENT_EVENT_KEY not in ev.artifact.metadata


class TestPrivateOutletKeepsTheLabel:
    """私有 SSE 出口保留 agentEvent 的公共字段与语义（`FEAT-027:63`、`FEAT-027:247`）。

    ## 与对外兼容如何兼得

    私有出口的信封是存量冻结形态。冻结的是**内层四个键名**
    （`frozen_contract_facts.SUB_TASK_CUSTOM_RSP_DATA_FIELDS`），`data` 位的内容不在冻结面上。
    标签放进 `data`，键集不变、存量客户端读到的四个键一个不少——**可兼得，不构成冲突**，
    故不走「取兼容存量并登记冲突」那条路。

    权威 `FEAT-027:63` 对两种出口的措辞是「不要求两种 wire 表面完全一致，但要求远程事件
    来源语义一致」——保留的是**语义**，不要求私有出口长得和标准出口一样。
    """

    def test_private_outlet_carries_agent_event(self) -> None:
        """TC-027-023 标签经私有出口投射后仍在，公共字段逐项保留。

        **这条能失败**：私有出口的投射不带 agentEvent 即转红。
        """

        label = {
            "type": "output",
            "source": {"agentId": "agent-b1", "taskId": "task-b1"},
        }
        chunk = QueryChunk.of_remote_agent_output(
            "本月账单共 12 笔",
            batch_id="task-p",
            tool_call_id="call-1",
            target="agent-b1",
            source={"event": "node_end", "content": "本月账单共 12 笔"},
            agent_event=label,
        )
        envelope = _private_outlet_envelope(chunk)
        inner = envelope.get("data") or {}   # 冻结四键里的 data 位
        assert inner.get(AGENT_EVENT_KEY) == label, (
            f"私有出口把标签丢了：{sorted(inner)}"
        )

    def test_private_outlet_keeps_the_frozen_key_set(self) -> None:
        """带标签不改变冻结的内层键集——兼得的前提就在这里。

        **不加这条，把标签塞进任意位置也能让上一条通过**，而那可能已经破坏了存量契约。
        """
        from agent_runtime.tests.frozen_contract_facts import (
            SUB_TASK_CUSTOM_RSP_DATA_FIELDS,
        )

        chunk = QueryChunk.of_remote_agent_output(
            "结果", batch_id="t", tool_call_id="c", target="agent-b1",
            source={"event": "node_end", "content": "结果"},
            agent_event={"type": "output", "source": {"agentId": "b", "taskId": "t"}},
        )
        envelope = _private_outlet_envelope(chunk)
        assert tuple(envelope) == SUB_TASK_CUSTOM_RSP_DATA_FIELDS, (
            f"内层键集变了，存量契约被破坏：{tuple(envelope or {})}"
        )


def _private_outlet_envelope(chunk) -> dict:  # noqa: ANN001
    """把一帧领域结果送过私有 REST 出口，取回内层信封。

    **走真实的出口件**（`MobileBankChannel.format_event`），不自造投射——
    自造等于绕开被测的那一段。
    """
    from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel

    outer = MobileBankChannel().format_event(
        chunk, agent_id="agent-a", conversation_id="conv-1", elapsed=0.1
    )
    assert outer is not None, "私有出口一帧都没产出"
    return outer.get("custom_rsp_data") or {}


class TestArtifactIdentityReachesTheWire:
    """轨算出的 artifactId 到达 wire（`FEAT-027:37` 的「保留 Artifact identity」）。

    ## 这一族此前对真实 wire 无感

    五处 artifactId 断言锁的是 `chunk.data["artifactId"]` 这个内部字典键，
    而 wire 上的 artifactId 由入站映射的 `uuid.uuid4()` 决定——独立复核实测：
    轨算出的值在产品代码里**零消费方**，两套构造规则（保留原 id ／ 改写为
    `remote:<agentId>:<taskId>:<原 id>`）在对外面上一个都看不到。

    权威要的是**跨跳的 Artifact identity 保留**：C1 产出的产物经 B1、A 透传后，
    客户端据 artifactId 做去重与拼接。每跳换一个随机 id，这件事就做不成。
    """

    def test_projected_artifact_id_survives_to_the_wire(self) -> None:
        """TC-027-031 轨算出的 artifactId 出现在对外产物上，不被随机值覆盖。

        **这条能失败**：入站映射改回无条件 `uuid.uuid4()` 即转红。
        """

        chunk = QueryChunk(
            type=QueryChunk.TYPE_REMOTE_AGENT_OUTPUT,
            data={
                "content": "账单",
                "projection": {},
                "artifactId": "remote:agent-b1:task-b1:orig-1",
                AGENT_EVENT_KEY: {
                    "type": "output",
                    "source": {"agentId": "agent-b1", "taskId": "task-b1"},
                },
            },
        )
        ev = remote_output_to_artifact_event(chunk, task_id="task-a", context_id="ctx-1")
        assert ev.artifact.artifact_id == "remote:agent-b1:task-b1:orig-1", (
            f"轨算出的 artifactId 被覆盖了：{ev.artifact.artifact_id!r}"
        )

    def test_frames_without_projected_id_still_get_one(self) -> None:
        """没有投射标识的帧仍取到一个标识——不因本条改动而产出空 id。"""

        plain = QueryChunk(
            type=QueryChunk.TYPE_REMOTE_AGENT_OUTPUT,
            data={"content": "x", "projection": {}},
        )
        ev = remote_output_to_artifact_event(plain, task_id="task-a", context_id="ctx-1")
        assert ev.artifact.artifact_id, "产物标识为空"


class TestTaskArtifactAccumulation:
    """父 Task 上产物的累积量由 artifactId 的构造规则决定（DFX 容量面）。

    协议库的 `append_artifact_to_task` 按 artifactId 查找已有项：`append=False` 且
    id 已存在时**整体替换**，id 不存在时追加。**累积量因此由 id 构造决定，
    不由 append 标志单独决定**——这一点容易读反，故用判据钉住实测形状。

    本版 output 的标识含下游原始产物 id、status 的标识含随机段，两者逐帧不同，
    故随下游帧数线性增长。存量按事件类型复用标识则恒为常数；两者的取舍与理由
    见详设 §9 与 `internal/ledger/ISSUE-LEDGER.md` 的「远端输出出口与存量的 artifact 复用差异」。
    """

    def test_accumulation_is_linear_in_downstream_frames(self) -> None:
        """TC-027-032 下游 N 帧输出加 N 帧状态 → 父 Task 上 2N+1 个产物。

        **这条能失败**：把 output 或 status 的标识改成逐帧相同（例如去掉随机段），
        累积量即塌成常数，本条转红——那正是「跨跳身份丢失」的信号。
        """
        from a2a.server.tasks.task_manager import append_artifact_to_task
        from a2a.types.a2a_pb2 import Task

        from agent_runtime.adapters.outbound.remote.agent_event_rail import AgentEventRail
        from agent_runtime.ports.remote import RemoteArtifact

        for n in (10, 100):
            rail = AgentEventRail(
                local_agent_id="agent-a", parent_task_id="task-p", remote_agent_id="agent-b1"
            )
            task = Task(id="task-p", context_id="ctx-1")
            frames = list(rail.observe_remote_task("task-b1"))
            for i in range(n):
                chunk = rail.project_artifact(
                    RemoteArtifact(task_id="task-b1", artifact_id=f"a{i}", content="x")
                )
                if chunk is not None:
                    frames.append(chunk)
                frames.extend(
                    rail.observe_status("task-b1", "TASK_STATE_WORKING", parts=[f"第 {i} 步"])
                )
            for f in frames:
                forwarded = QueryChunk.of_remote_agent_output(
                    f.content,
                    batch_id="task-p",
                    tool_call_id="call-1",
                    target="agent-b1",
                    agent_event=f.data.get(AGENT_EVENT_KEY),
                    artifact_id=str(f.data.get("artifactId") or ""),
                )
                append_artifact_to_task(
                    task,
                    remote_output_to_artifact_event(
                        forwarded, task_id="task-p", context_id="ctx-1"
                    ),
                )
            assert len(task.artifacts) == 2 * n + 1, (
                f"下游 {n} 帧时父 Task 上有 {len(task.artifacts)} 个产物，"
                f"预期 {2 * n + 1}——累积形状变了，很可能 artifactId 的构造规则被改动"
            )
