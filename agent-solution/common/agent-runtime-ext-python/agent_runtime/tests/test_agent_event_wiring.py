# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pytest 类内判据保持实例方法：改 @staticmethod 后 coverage 的 test_function
# 动态上下文记不到它们——实测 35 条判据跑过且通过，覆盖数据里零上下文，
# 直接让 clause-evidence 上 76 条权威条款失去锚点。判据必须能被门禁看见。
# pylint: disable=no-self-use,add-staticmethod-or-classmethod-decorator,protected-access,redefined-outer-name


"""FEAT-027 从装配入口出发的可达性判据。

**为什么单独一份**：既有的三份判据都从内部直接构造 `AgentEventRail` 再验它的行为，
于是「有没有生产路径会创建它」这个问题，判据集里一条都没在问——独立复核实测：
该类在产品代码里零构造，装配点未传轨，65 条判据全绿而特性在生产中一帧都不产生。

本份判据的立足点因此不同：**从装配入口走下来**，验三类事件真的出现在对外帧上。
只验轨自身行为的判据无法发现那一类缺陷。
"""
from __future__ import annotations

import ast
import copy
import pathlib
from typing import Any

from agent_runtime.adapters.outbound.remote.batch_context import (
    current_batch_context,
    set_batch_context,
)
from agent_runtime.domain.agent_event import AGENT_EVENT_KEY


class TestBatchContextSharedModule:
    """批次上下文下沉为共享模块——两个同层件都要读它。

    门禁 `tools/layer_lateral_guard.py` 明写「正确处置是下沉，不是豁免」，
    故这里判的是「它确实被下沉了」，而不是「有人给它开了豁免」。
    """

    def test_context_is_isolated_per_flow(self) -> None:
        """并发执行流各持一份——实例字段会被并发批次互相覆盖。"""
        import asyncio

        async def one(value: str) -> str:
            set_batch_context({"parent_task_id": value, "agent_id": "a"})
            await asyncio.sleep(0)
            return current_batch_context().get("parent_task_id", "")

        async def main() -> tuple[str, ...]:
            return tuple(await asyncio.gather(one("task-1"), one("task-2")))

        got = asyncio.run(main())
        assert got == ("task-1", "task-2"), f"批次上下文串了：{got}"

    def test_default_is_empty_not_shared_dict(self) -> None:
        """默认值取空而非可变字典——共享的默认对象被就地改一次就漏给所有执行流。"""
        assert current_batch_context() == {}
        current_batch_context()["injected"] = 1     # 就地改返回值
        assert "injected" not in current_batch_context(), "默认字典被共享了"

    def test_batch_runner_imports_from_shared_module(self) -> None:
        """批次执行器从共享模块取，而不是自己再定义一个。

        判 AST 的 import 而非全文搜字符串——注释里出现模块名不构成依赖。
        两处各自定义会让两边看到不同的上下文，而那种错不会有任何东西报错。
        """
        src = pathlib.Path(
            "agent_runtime/adapters/outbound/remote/batch_runner.py"
        ).read_text(encoding="utf-8")
        imported = {
            node.module
            for node in ast.walk(ast.parse(src))
            if isinstance(node, ast.ImportFrom) and node.module
        }
        assert any(m.endswith("remote.batch_context") for m in imported), (
            f"批次执行器没有从共享模块取批次上下文：{sorted(imported)}"
        )
        assert "_BATCH_CONTEXT: contextvars.ContextVar" not in src, (
            "批次执行器仍在自己定义上下文变量——两处定义即两份上下文"
        )


class TestRailProducesEventsOnTheMemberPath:
    """轨在**成员调用这一段**真的产出事件——走真实的调用编排件与成员调用件。

    ## 本类的覆盖边界（实测确认，不是推断）

    本类收的是成员调用件的 `on_output` 回调帧，**不是对外帧**。两者差一次重构：
    编排层拿到回调帧后重新构造远端输出帧再送往入站层。实测：把编排层的转发闭包
    整个禁用（`serve.py` 的 `_forward` 首行 `return`），本类 16 条一条都不红。

    **那一段由 `TestLabelSurvivesBatchForwarding` 与部署级 E2E 覆盖**，
    不由本类覆盖——写清楚是为了不让「本类全绿」被读成「标签到了 wire」。

    ## 这几条此前是假绿，写下来免得再犯

    更早的版本判「产品代码里有没有构造点」「源码里有没有 event_rail 这个词」——
    三发变异（装配处不转交轨、成员调用件不建轨、agentName 空时回退工具名）
    **一条都没红**：默认参数让那个词永远在，函数体里的构造让 AST 永远命中。
    检查「代码里有这个字符串」与检查「跑起来行为对不对」是两件事。

    现在只判**帧**：真实的 `RemoteCallCoordinator` 调真实的 `RemoteMemberCaller`，
    替身只替下游 Agent 的传输（它不在本机），其余全走产品代码。
    """

    #: 由本类的驱动方法回填、多条判据读取。**在类上声明**：只在方法里赋值
    #: 会被上游 CodeCheck 判「类属性在 __init__ 外定义」。
    outcome: Any = None

    def _run(self, *, agent_name: str = "agent-b1", parent: str = "task-parent",
             register_as: str | None = None,
             downstream_metadata: dict | None = None,
             emit_final_answer: bool = True,
             emit_artifact: bool = True,
             second_task_id: str | None = None):
        """驱动一次真实的成员调用，返回对外帧。

        参数 downstream_metadata：**下游产物自带的 metadata**。默认空——本跳注入
        `output` 标签。置成 `{"agentEvent": {...}}` 时走「已有标签原样透传」那一支。

        参数 second_task_id：让下游在首个事件之后**再报一个不同的 taskId**，
        触发远端协议错误。**这是现行权威留下的那个触发口**——同文逐字：
        「下游 Task 型事件的 taskId 缺失或不一致仍归类为远端协议错误；
        **已有 `agentEvent` 的内部结构不作为远端调用成败判据**」。
        归类判据此前用的是后者（残缺标签），那条已经不成立了。
        """
        import asyncio

        from agent_runtime.adapters.outbound.remote.batch_context import reset_batch_context
        from agent_runtime.adapters.outbound.remote.config import RemoteAgentConfig
        from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator
        from agent_runtime.adapters.outbound.remote.directory import RemoteAgentDirectory
        from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller
        from agent_runtime.domain.remote.delegation import RemoteDelegation

        directory = RemoteAgentDirectory()
        directory.mark_available(
            register_as or agent_name or "unnamed", "https://downstream", [{"id": "query"}]
        )

        class _Downstream:
            """替身只替**远端传输**：产出一帧下游产物，走真实的投射链路。"""

            def __init__(self, event_rail=None):  # noqa: ANN001
                self._rail = event_rail

            async def stream(self, text, *, context_id="", metadata=None, **_):  # noqa: ANN001
                from agent_runtime.adapters.outbound.remote.agent_event_rail import (
                    RemoteArtifact,
                )
                from agent_runtime.domain.result import QueryChunk

                if self._rail is not None:
                    for chunk in self._rail.observe_remote_task("task-downstream"):
                        yield chunk
                    if second_task_id is not None:
                        # 同一调用关系的后续事件换了 taskId → 远端协议错误。
                        for chunk in self._rail.observe_remote_task(second_task_id):
                            yield chunk
                    if emit_artifact:
                        projected = self._rail.project_artifact(
                            RemoteArtifact(
                                task_id="task-downstream",
                                artifact_id="a1",
                                content="账单共 12 笔",
                                #: 下游自带的标签。默认空=本跳注入 output；
                                #: 置成残缺的已知类型即走投射轨的校验分支。
                                metadata=downstream_metadata or {},
                            )
                        )
                        if projected is not None:
                            yield projected
                        # **真实链路以终态状态帧收尾**：A2A 流式响应最后一帧是
                        # `TaskStatusUpdateEvent`，`client.py` 会把它投成状态帧。
                        # 夹具不发的话，测的是一个真实下游不会产生的形态。
                        for chunk in self._rail.observe_status(
                            "task-downstream", "completed", parts=["账单共 12 笔"]
                        ):
                            yield chunk
                        # 真实传输件随终态状态帧产完成信号，正文是上游算好的结果文本（待修清单 N94）。
                        yield QueryChunk.of_completion("账单共 12 笔")
                    else:
                        # **只发终态状态帧**：模拟下游没产 artifact、
                        # 只以 COMPLETED 的状态消息承载结果的那一路。
                        for chunk in self._rail.observe_status(
                            "task-downstream", "completed", parts=["账单查询完成"]
                        ):
                            yield chunk
                        # 真实传输件随终态状态帧产完成信号，没有产物时正文是状态消息文本（待修清单 N94）。
                        yield QueryChunk.of_completion("账单查询完成")
                if emit_final_answer:
                    yield QueryChunk.of_final_answer("账单共 12 笔")

        coordinator = RemoteCallCoordinator(
            RemoteAgentConfig(), directory,
            lambda url, *, event_rail=None: _Downstream(event_rail),
        )
        caller = RemoteMemberCaller(coordinator)
        delegation = RemoteDelegation(
            tool_call_id="call-1", agent_id=agent_name, tool_name="query_bill"
        )
        seen: list = []
        token = set_batch_context({"parent_task_id": parent, "agent_id": "agent-a"})
        try:
            self.outcome = asyncio.run(
                caller(delegation, "ctx-1", on_output=lambda _d, c: seen.append(c))
            )
        finally:
            reset_batch_context(token)
        return seen

    def test_delegation_and_output_reach_the_wire(self) -> None:
        """TC-027-045 委派边与生产者标签经真实装配路径到达对外帧。

        **编号从 TC-027-020 改来**：那个号在详设 §12 里指的是
        「下游以独立 Message 返回结果」，与本条不是一件事。
        详设自己立过规矩——不同含义不共用编号，共用会让「顺着编号核判据」失效，
        而那正是那张表的用途。独立复核 2026-08-19（027b 的 J-3）实测到这处冲突。

        **这条能失败**：装配处不转交轨、成员调用件不建轨，任一处断开即转红——
        上一版的字符串检查在这两种变异下都是绿的。
        """
        kinds = [
            f.data[AGENT_EVENT_KEY]["type"]
            for f in self._run()
            if AGENT_EVENT_KEY in f.data
        ]
        assert "delegation" in kinds, f"委派边没到对外帧：{kinds}"
        assert "output" in kinds, f"生产者标签没到对外帧：{kinds}"
        assert kinds[0] == "delegation", f"委派边不是第一帧：{kinds}"

    def test_source_ids_come_from_batch_context(self) -> None:
        """委派边的 source 取自批次上下文的父任务与本地身份（`FEAT-027:36`）。"""
        events = [
            f.data[AGENT_EVENT_KEY]
            for f in self._run(parent="task-XYZ")
            if AGENT_EVENT_KEY in f.data
        ]
        delegation = next(e for e in events if e["type"] == "delegation")
        assert delegation["source"] == {"agentId": "agent-a", "taskId": "task-XYZ"}
        assert delegation["target"]["agentId"] == "agent-b1"

    def test_blank_agent_name_builds_no_rail(self) -> None:
        """TC-027-021a agentName 缺失时建不出轨，且**不回退到工具名**。

        权威 `FEAT-027:45` 末句：tool name 回退不是 `source.agentId` 的合法取值。

        **判在建轨这一步，不判帧**：走完整链路时，空 `agent_id` 在目录查找阶段就
        使调用失败，投射根本不会被触及——那样的判据「没有事件」是因为调用没发生，
        与本条要验的「不回退」无关。变异验证实测过这个假锚点：把回退写回去，
        走链路的那版判据照样全绿。

        **这条能失败**：`delegation.agent_id or delegation.tool_name` 写回去即转红。
        """
        from agent_runtime.adapters.outbound.remote.batch_context import reset_batch_context
        from agent_runtime.adapters.outbound.remote.member_caller import (
            build_event_rail_for,
        )
        from agent_runtime.domain.remote.delegation import RemoteDelegation

        token = set_batch_context({"parent_task_id": "t", "agent_id": "agent-a"})
        try:
            rail = build_event_rail_for(
                RemoteDelegation(tool_call_id="c", agent_id="", tool_name="query_bill")
            )
        finally:
            reset_batch_context(token)
        assert rail is None, "agentName 缺失却建出了轨——很可能回退用了工具名"

    def test_rail_needs_batch_context(self) -> None:
        """不在批次执行期内时建不出轨——没有父任务可作 source（`FEAT-027:36`）。"""
        from agent_runtime.adapters.outbound.remote.member_caller import (
            build_event_rail_for,
        )
        from agent_runtime.domain.remote.delegation import RemoteDelegation

        assert build_event_rail_for(
            RemoteDelegation(tool_call_id="c", agent_id="agent-b1")
        ) is None

    def test_a_whitespace_local_identity_also_falls_back_to_agent(self) -> None:
        """本地身份全空白同样回落到 `agent`（上游 `agentId.isBlank()`）。

        此前只判空串，`"   "` 原样当成本地身份。**能失败**：判空改回只看真值，本条转红。
        """
        from agent_runtime.adapters.outbound.remote.batch_context import reset_batch_context
        from agent_runtime.adapters.outbound.remote.member_caller import build_event_rail_for
        from agent_runtime.domain.remote.delegation import RemoteDelegation

        token = set_batch_context({"parent_task_id": "task-p", "agent_id": "   "})
        try:
            rail = build_event_rail_for(RemoteDelegation(tool_call_id="c", agent_id="agent-b1"))
        finally:
            reset_batch_context(token)
        assert rail is not None
        assert rail._local_agent_id == "agent", rail._local_agent_id

    def test_blank_local_identity_falls_back_to_agent_not_to_no_rail(self) -> None:
        """本地身份为空时回落到 `agent`，**不是不投射**（`CL-7b37559001c3`）。

        同一条条款对两侧身份的规定相反，这是本条存在的理由：
        本地身份「使用 spring.application.name，未配置或为空时使用合法默认值 agent」；
        远端 `agentName` 缺失或为空则按配置错误拒绝调用，且不得用父 Task 的 agentId、
        本 Runtime 自身 agentId 或 tool name 填补（上一条判据钉的正是后者）。

        **此前落错了半句**：建轨处把本地身份与父任务标识并成一个判断一起返回 None，
        等于给本地身份套了远端那半句——配置没写应用名的部署方，投射整条静默消失，
        而权威要的是它以默认身份继续投射。

        **这条能失败**：把回落去掉、改回 `if not parent_task_id or not local_agent_id:
        return None`，本条立刻转红。
        """
        from agent_runtime.adapters.outbound.remote.batch_context import reset_batch_context
        from agent_runtime.adapters.outbound.remote.member_caller import (
            build_event_rail_for,
        )
        from agent_runtime.domain.remote.delegation import RemoteDelegation

        token = set_batch_context({"parent_task_id": "task-p", "agent_id": ""})
        try:
            rail = build_event_rail_for(
                RemoteDelegation(tool_call_id="c", agent_id="agent-b1")
            )
        finally:
            reset_batch_context(token)

        assert rail is not None, "本地身份为空被当成不投射——权威要的是回落到 agent"
        assert rail._local_agent_id == "agent", (
            f"回落值不是条款点名的 agent，实为 {rail._local_agent_id!r}"
        )

    def test_blank_agent_name_is_local_config_error_not_unavailable(self) -> None:
        """TC-027-021b agentName 缺失落**本地配置错误**码位，与远端不可达、远端协议错误三者互不相同。

        `FEAT-027:244` 明写它「属于本地远端调用配置错误，应在调用成员解析阶段拒绝，
        **不是下游返回事件造成的远端协议错误**」——要点在**归类可分辨**，不只是「失败了」。

        **上一版是假锚点**：只断言 `outcome != OUTCOME_COMPLETED`，而该成员实际落的是
        `REMOTE_UNAVAILABLE`（目录里查不到空 agent_id），恰是权威要求区分开的另一类。
        独立复核实测：把 tool name 回退写回去，那一版判据纹丝不动——它锚的是目录检查，
        不是本条款。
        """
        from agent_runtime.domain.remote.delegation import (
            CATEGORY_LOCAL_CONFIG_ERROR,
        )

        self._run(agent_name="")
        assert self.outcome.error_code == CATEGORY_LOCAL_CONFIG_ERROR, (
            f"agentName 缺失落的码位是 {self.outcome.error_code!r}，"
            f"权威要求它与远端故障可分辨（FEAT-027:244）"
        )
        # **不断言三个常量互不相等**——那是三个字符串字面量的比较，永远为真，
        # 独立复核点名过它。要验的是「同一条链路在三种输入下落到三个不同码位」，
        # 由本条与下面两条各驱动一次真实调用来验。
        assert self.outcome.outcome != "completed", (
            f"配置错误却报了完成：{self.outcome}"
        )

    def test_downstream_task_id_mismatch_is_protocol_error(self) -> None:
        """下游后续事件换了 taskId 落**远端协议错误**码位。

        **触发口 2026-09-10 换过**：原来用「下游返回残缺 `agentEvent`」触发，
        锚的是权威旧版那句「`agentEvent` 字段缺失……归类为远端协议错误」。
        **现行权威把这一半删了**，同一段现在写的是「下游 Task 型事件的 taskId
        缺失或不一致**仍**归类为远端协议错误；**已有 `agentEvent` 的内部结构
        不作为远端调用成败判据**」。故换成 taskId 不一致——它是这条留下来的触发口。
        三个码位必须互不相同。

        **断言对象是成员结果的对外码位，不是内层抛了什么异常**——这是本仓第五次
        撞上「只验到内部边界」：降级件对 `RemoteProtocolError` 原样抛出只让它活着
        离开那一层，对外叫什么由成员调用件的归类决定。独立复核实测：只改降级件时，
        探针读到的仍是 `REMOTE_UNAVAILABLE`。

        **这条能失败**：把归类函数里的协议错误分支去掉即转红。
        """
        from agent_runtime.domain.remote.delegation import (
            CATEGORY_LOCAL_CONFIG_ERROR,
            CATEGORY_PROTOCOL_ERROR,
            CATEGORY_UNAVAILABLE,
        )

        # 后续事件换了 taskId —— 现行权威留下的那个协议错误触发口
        self._run(second_task_id="task-downstream-2")
        assert self.outcome.error_code == CATEGORY_PROTOCOL_ERROR, (
            f"下游后续事件换了 taskId，落的码位是 {self.outcome.error_code!r}，"
            f"权威 FEAT-027:244 要求它是 {CATEGORY_PROTOCOL_ERROR!r}——"
            f"落成 {CATEGORY_UNAVAILABLE!r} 时集成方分不出「下游违约」与「下游联不上」"
        )
        assert self.outcome.error_code != CATEGORY_LOCAL_CONFIG_ERROR

    def test_an_incomplete_downstream_label_does_not_fail_the_member(self) -> None:
        """残缺的下游标签**不得把远端调用成员判成失败**（`CL-915efcf791a1` 的后半）。

        权威那条 MUST 有两半：下游已有标签**原样保留**，以及
        「**已有标签即使不完整，也不得因此把远端调用成员判定为失败或改变
        fan-in 业务结果**」。投射轨那一层已有判据断前半；**后半只有走真实成员
        路径才断得到**——成员结果由成员调用件产出，投射轨看不到它。

        **为什么此前没人守这一半**：本层把归类的触发口从「下游残缺标签」换成
        「taskId 不一致」之后，`downstream_metadata` 这个形参一度**没有任何
        调用方**（复核时读出来的：537 个文件里
        三处命中全在定义处）。参数还在、路没人走，于是后半条 MUST 无人看着。

        **这条能失败**：把投射轨透传分支改回「已知类型残缺 → 抛协议错误」，
        成员结果会落 `CATEGORY_PROTOCOL_ERROR`，本条当场转红。
        """
        from agent_runtime.domain.remote.delegation import (
            CATEGORY_PROTOCOL_ERROR,
            CATEGORY_UNAVAILABLE,
        )

        #: 已知类型但缺 `source` —— 正是旧实现判「残缺」并抛协议错误的那一种。
        broken = {"type": "output"}
        events = [
            f.data.get(AGENT_EVENT_KEY)
            for f in self._run(downstream_metadata={AGENT_EVENT_KEY: copy.deepcopy(broken)})
            if AGENT_EVENT_KEY in f.data
        ]

        assert self.outcome.error_code != CATEGORY_PROTOCOL_ERROR, (
            f"残缺标签把成员判成了远端协议错误（{self.outcome.error_code!r}）——"
            f"权威明写已有标签的内部结构不作为远端调用成败判据"
        )
        assert self.outcome.error_code != CATEGORY_UNAVAILABLE, (
            f"残缺标签落了不可达码位：{self.outcome.error_code!r}"
        )
        assert self.outcome.outcome == "completed", (
            f"残缺标签改变了这次远端调用的成败：{self.outcome}"
        )
        #: 顺带钉前半：那个残缺标签**逐字**出现在对外帧上，一个字段都没被补。
        assert broken in events, f"残缺标签没有原样带出：{events}"

    def test_three_categories_come_from_three_real_runs(self) -> None:
        """TC-027-043 三个码位由**三次真实调用**分别产出，互不相同（`FEAT-027:244`）。

        单看每一条都可能是「碰巧落对了」；本条把三次调用的读数摆在一起，
        任意两类被归成一类即转红。**它替代的是那条三常量互不相等的恒真断言**。
        """
        from agent_runtime.domain.remote.delegation import (
            CATEGORY_LOCAL_CONFIG_ERROR,
            CATEGORY_PROTOCOL_ERROR,
            CATEGORY_UNAVAILABLE,
        )

        self._run(agent_name="")
        config_code = self.outcome.error_code
        self._run(second_task_id="task-downstream-2")
        protocol_code = self.outcome.error_code
        # 目录里没登记这个 agent → 远端不可达
        self._run(agent_name="agent-b1", register_as="someone-else")
        unavailable_code = self.outcome.error_code

        assert {config_code, protocol_code, unavailable_code} == {
            CATEGORY_LOCAL_CONFIG_ERROR, CATEGORY_PROTOCOL_ERROR, CATEGORY_UNAVAILABLE
        }, (
            "三种输入没有落到三个不同码位："
            f"配置缺失={config_code!r} 下游残缺={protocol_code!r} 联不上={unavailable_code!r}"
        )

    def test_config_error_wins_over_directory_check(self) -> None:
        """目录里明明有该 agent、只是委派的 agent_id 为空时，仍落配置错误码。

        **不加这条，上一条会被目录检查顶掉**：空 agent_id 在目录里天然查不到，
        于是「落了不可达码」与「落了配置错误码」两种实现都能让上一条通过——
        除非把目录这个变量控制住。
        """
        from agent_runtime.domain.remote.delegation import CATEGORY_LOCAL_CONFIG_ERROR

        self._run(agent_name="", register_as="agent-b1")
        assert self.outcome.error_code == CATEGORY_LOCAL_CONFIG_ERROR

    def test_configured_agent_completes_normally(self) -> None:
        """配好 agentName 时业务结果照常回来——投射不夺走终答。"""
        from agent_runtime.domain.remote.delegation import OUTCOME_COMPLETED

        self._run()
        assert self.outcome.outcome == OUTCOME_COMPLETED
        assert "12 笔" in self.outcome.content

    def test_a_labelled_output_alone_falls_back_to_the_terminal_status_text(self) -> None:
        """下游只发带标签的产物、不发终答时，结果由**终态状态文本**兜住。

        ## 这条替代了「output 帧要保留」那条

        此前判别式按 `type` 三分、保留 `output`，本条断言的是「业务正文进结果」。
        改为与上游同法（带标签一律排除）之后，业务结果改由回落取值承载——
        上游 `taskText.isBlank() ? outcome.statusText() : taskText` 正是这个结构。

        **两侧同构之后，这条判据锁的是回落这一级真的在起作用**：
        产物被排掉了，而成员仍归结为成功、正文来自终态状态消息。
        撤掉回落即转红（变异实测）。

        **回落的载体 2026-09-25 改为完成信号**（待修清单 N94）：此前取投射轨终态状态帧的正文，而那一帧在状态消息
        为空时的正文是状态名，远端流了产物、完成时不带文本，回灌的是「completed」这个词。现在状态消息文本随
        完成信号带到（传输件照上游 `taskText.isBlank() ? statusText : taskText` 算好），替身照真实传输件同时产它。

        独立复核 2026-08-18 促成这次改法（第七轮·生态融入 1.1）。
        """
        self._run(emit_final_answer=False)
        assert self.outcome.outcome == "completed", (
            f"下游产出了结果却被归结为 {self.outcome.outcome}：{self.outcome.content!r}"
        )
        assert self.outcome.content, "回落没取到文本，成员结果正文为空"

    def test_only_terminal_status_text_is_taken_as_the_fallback(self) -> None:
        """回落只取**终态**状态帧的文本，中间状态不算（`FEAT-027` 语义）。

        中间状态的文本是过程描述（「正在查询账单」），拿它当业务结果
        等于把过程当答案。上游的回落取的也是 COMPLETED 状态消息
        （`outcome.state() == TASK_STATE_COMPLETED` 那一支）。

        **这条守的是判定式的收窄面**：把 `_is_terminal_status_frame` 放宽成
        「任何状态帧都算」时，本条转红——独立复核前的版本没有任何判据
        守这一维（变异实测零命中）。
        """
        from agent_runtime.adapters.outbound.remote.member_caller import (
            _is_terminal_status_frame,
        )

        class _Frame:
            def __init__(self, state: str) -> None:
                self.data = {AGENT_EVENT_KEY: {"type": "status", "state": state}}
                self.content = "正在查询账单"

        verdicts = {
            s: _is_terminal_status_frame(_Frame(s))
            for s in ("working", "submitted", "input_required", "completed", "failed")
        }
        assert verdicts == {
            "working": False, "submitted": False, "input_required": False,
            "completed": True, "failed": True,
        }, f"终态判定的取值面不对：{verdicts}——中间状态的文本会被当成业务结果"

    def test_status_text_is_the_fallback_when_no_business_artifact_arrives(self) -> None:
        """下游只发状态帧、没有业务产物时，**回落取状态文本**（上游同法）。

        ## 上游是两级取值，我方此前只有一级

        上游 `openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
        com/openjiuwen/service/app/controller/a2a/client/` 的远端调用收束处：

            String taskText = A2aPartContent.extractTaskResult(outcome.task());
            String resultText = outcome.state() == TASK_STATE_COMPLETED
                    ? (taskText.isBlank() ? outcome.statusText() : taskText)
                    : (outcome.statusText().isBlank() ? taskText : outcome.statusText());

        **artifacts 优先，空了回落 COMPLETED 状态消息的文本。**
        正因为有这一级回落，上游才敢把带 `agentEvent` 标签的 artifact 全排掉——
        业务结果丢不了。

        我方此前只有一级（`texts`），没有回落，所以全排掉就等于丢结果——
        那正是「投射帧判别」那条冲突登记的第 3 项判定所依赖的前提。
        独立复核 2026-08-18 指出该前提不成立（第七轮·生态融入 1.1）：
        **我方也有状态文本这条通道**（`client.py` 的 `_status_text` → 轨的
        `observe_status`），只是没在归结时用它回落。

        补上这一级之后两侧同构，冲突登记随之撤销。
        """
        self._run(emit_final_answer=False, emit_artifact=False)
        assert self.outcome.outcome == "completed", (
            f"只有状态帧时被归结为 {self.outcome.outcome}——缺回落取值"
        )
        assert self.outcome.content, (
            "回落没取到状态文本，成员结果正文为空"
        )


class TestWiringFunctionForwardsRail:
    """装配函数产出的客户端工厂真的把轨转交给传输件。

    **单独一条，且必须走 `build_remote_coordinator` 本身**：上一版判「装配文件里
    有没有 `event_rail` 这个词」，而签名里的默认参数让那个词永远在——变异实测
    把转交删掉后判据仍全绿。这一条改为**调装配函数产出的工厂**，验它转交的是同一个对象。
    """

    def test_factory_from_wiring_passes_rail_to_client(self, monkeypatch) -> None:  # noqa: ANN001
        """TC-027-045a 装配处的工厂把轨交给传输件（可达性链路的末段）。

        **这条能失败**：把 `RemoteAgentClient(clients[url], event_rail=event_rail)`
        改回 `RemoteAgentClient(clients[url])` 即转红。
        """
        import asyncio

        from agent_runtime.adapters.outbound.remote import card_resolver as _cr
        from agent_runtime.adapters.outbound.remote.agent_event_rail import AgentEventRail
        from agent_runtime.adapters.outbound.remote.config import (
            RemoteAgentConfig,
            RemoteEndpoint,
        )
        from agent_runtime.bootstrap import remote_wiring as _rw

        captured: dict = {}

        class _FakeResolver:
            def __init__(self, *_a, **_k) -> None:
                ...

            @staticmethod
            async def fetch(base_url: str):  # noqa: ANN201
                return {"skills": ["query"]}

        class _FakeClientFactory:
            def __init__(self, *_a, **_k) -> None:
                ...

            @staticmethod
            def register(_label: str, _generator: object) -> None:
                """本判据只核事件轨转交；协议生产器在真实wire判据里执行。"""

            @staticmethod
            async def create_from_url(url: str):  # noqa: ANN201
                return object()

        async def _go() -> None:
            coordinator, _directory = await _rw.build_remote_coordinator(
                RemoteAgentConfig(
                    endpoints=(RemoteEndpoint(agent_id="b1", url="https://b1"),)
                ),
                httpx_client=object(),
            )
            # 装配函数把工厂闭在 coordinator 里；从它的调用面取回来验转交
            factory = coordinator.client_factory  # noqa: SLF001
            rail = AgentEventRail(
                local_agent_id="agent-a",
                parent_task_id="task-a",
                remote_agent_id="agent-b1",
            )
            client = factory("https://b1", event_rail=rail)
            captured["rail"] = getattr(client, "_event_rail", None)

        import a2a.client as _a2a

        # **替换的是装配模块引用的那个名字**，不是定义处——装配函数在自己的命名空间
        # 里查找它，改定义处对已导入的引用无效。
        monkeypatch.setattr(_rw, "RemoteCardResolver", _FakeResolver)
        monkeypatch.setattr(_a2a, "ClientFactory", _FakeClientFactory)
        asyncio.run(_go())
        _ = _cr

        assert captured["rail"] is not None, "装配处的工厂没把投射轨转交给传输件"


class TestProjectionSwitch:
    """事件投射的独立开关（详设 §6.2）。

    绞杀者迁移原则要求切流时这部分能独立开关、独立回滚——`agentEvent` 是新增对外面，
    若某个客户端对未知 metadata 键处理不当，须能在不回滚整个版本的前提下关掉它。
    """

    #: 由本类的驱动方法回填、多条判据读取。**在类上声明**：只在方法里赋值
    #: 会被上游 CodeCheck 判「类属性在 __init__ 外定义」。
    outcome: Any = None

    def test_config_defaults_to_enabled(self) -> None:
        """默认开启——特性做出来就是要生效的，关是例外不是常态。"""
        from agent_runtime.adapters.outbound.remote.config import RemoteAgentConfig

        assert RemoteAgentConfig().agent_event_enabled is True

    def test_switch_stops_rail_at_the_coordinator(self) -> None:
        """TC-027-025 关掉开关后，调用编排件不把轨转交给传输件。

        **开关在编排件生效，不在建轨那一层**：配置由编排件持有；把布尔值经批次
        上下文捎给建轨方要求「发布早于建轨」，而真实调用顺序恰好相反（成员调用件
        先建轨、再进编排件），那样的开关关不掉任何东西——**实测确认过，不是推断**。

        **这条能失败**：把 `if self._config.agent_event_enabled` 去掉即转红。
        """
        seen_rail: list = []

        class _Probe:
            def __init__(self, event_rail=None):  # noqa: ANN001
                seen_rail.append(event_rail)

            @staticmethod
            async def stream(text, *, context_id="", metadata=None, **_):  # noqa: ANN001
                from agent_runtime.domain.result import QueryChunk

                yield QueryChunk.of_final_answer("结果")

        for enabled in (True, False):
            seen_rail.clear()
            self._drive(_Probe, enabled)
            got = seen_rail[-1] if seen_rail else "工厂没被调用"
            if enabled:
                assert got is not None, "开关是开的，编排件却没把轨转交给传输件"
            else:
                assert got is None, f"开关已关，编排件却仍转交了轨：{got}"

    def test_switch_off_keeps_business_call_working(self) -> None:
        """关掉投射不影响业务调用——它是可观测面，不是执行路径。

        与 agentName 缺失那条的区别：那是**配置错误**（权威要求拒绝），
        这是**主动关停**（要求照常跑，只是不投事件）。两者归类不同，处置也不同。
        """
        from agent_runtime.domain.remote.delegation import OUTCOME_COMPLETED

        frames = self._run_with_switch(False)
        assert self.outcome.outcome == OUTCOME_COMPLETED, "关掉投射把业务调用也停了"
        labelled = [f for f in frames if AGENT_EVENT_KEY in f.data]
        assert labelled == [], f"开关已关却仍投了事件：{[f.data for f in labelled]}"

    def _drive(self, transport_cls, enabled: bool):
        """按给定开关跑一次真实成员调用，传输件由调用方给。"""
        import asyncio

        from agent_runtime.adapters.outbound.remote.batch_context import reset_batch_context
        from agent_runtime.adapters.outbound.remote.config import RemoteAgentConfig
        from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator
        from agent_runtime.adapters.outbound.remote.directory import RemoteAgentDirectory
        from agent_runtime.adapters.outbound.remote.member_caller import RemoteMemberCaller
        from agent_runtime.domain.remote.delegation import RemoteDelegation

        directory = RemoteAgentDirectory()
        directory.mark_available("agent-b1", "https://downstream", [{"id": "query"}])

        caller = RemoteMemberCaller(
            RemoteCallCoordinator(
                RemoteAgentConfig(agent_event_enabled=enabled), directory,
                lambda url, *, event_rail=None: transport_cls(event_rail),
            )
        )
        seen: list = []
        # **只设批次执行器会设的那两项**，不手工摆开关——开关必须由
        # `RemoteAgentConfig` 经调用编排件发布到上下文，判据自己摆等于
        # 把生产路径整段绕过去（变异实测：绕过后编排件不发布也照样全绿）。
        token = set_batch_context({"parent_task_id": "task-p", "agent_id": "agent-a"})
        try:
            self.outcome = asyncio.run(
                caller(
                    RemoteDelegation(tool_call_id="c", agent_id="agent-b1"),
                    "ctx-1",
                    on_output=lambda _d, c: seen.append(c),
                )
            )
        finally:
            reset_batch_context(token)
        return seen

    def _run_with_switch(self, enabled: bool):
        """按给定开关跑一次真实成员调用，传输件会消费轨产出三类事件。"""

        class _Downstream:
            def __init__(self, event_rail=None):  # noqa: ANN001
                self._rail = event_rail

            async def stream(self, text, *, context_id="", metadata=None, **_):  # noqa: ANN001
                from agent_runtime.domain.result import QueryChunk
                from agent_runtime.ports.remote import RemoteArtifact

                if self._rail is not None:
                    for chunk in self._rail.observe_remote_task("task-downstream"):
                        yield chunk
                    projected = self._rail.project_artifact(
                        RemoteArtifact(task_id="task-downstream", artifact_id="a1", content="结果")
                    )
                    if projected is not None:
                        yield projected
                yield QueryChunk.of_final_answer("结果")
                yield QueryChunk.of_completion(content="结果")

        return self._drive(_Downstream, enabled)


class TestLabelReachesOutboundFramesThroughOrchestrator:
    """标签经**编排层完整流**到达对外帧——覆盖回调帧到对外帧那一段。

    这一段此前没有任何判据覆盖：成员侧判据收的是回调帧，装配侧判据只到轨的构造，
    而编排层的转发闭包在两者之间。实测：把它整个禁用，其余判据一条都不红。

    **本条驱动真实的 `ServeOrchestrator.stream_query`**，替身只替批次执行器
    （下游 Agent 不在本机），编排层的转发与重构全走产品代码。
    """

    def test_agent_event_appears_on_orchestrator_output(self) -> None:
        """TC-027-027b 编排层产出的对外帧带 agentEvent。

        **这条能失败**：编排层转发闭包禁用、或转发时不带 `agent_event=`，任一即转红。
        """
        import asyncio

        from agent_runtime.application.serve import ServeOrchestrator
        from agent_runtime.domain.context import ServeRequest
        from agent_runtime.domain.remote.delegation import (
            OUTCOME_COMPLETED,
            MemberOutcome,
            RemoteDelegation,
        )
        from agent_runtime.domain.result import QueryChunk
        from agent_runtime.tests.doubles import ConformingHandler

        label = {"type": "output", "source": {"agentId": "agent-b1", "taskId": "task-b1"}}

        class _Handler(ConformingHandler):
            """覆写 `stream_query` 产出一个委派帧，其余方法面由共享替身提供。

            **不自造 handler 替身**：各写一份会让口径漂移，且每份可能宽松得不一样——
            门禁 `harness` 按「自建同名设施的判据文件数」盯这件事。
            """

            def __init__(self) -> None:
                super().__init__()
                #: **只委派一次**：批次结算后编排层把结果交回执行链路，
                #: handler 若再产同一个委派帧就又发起一轮——实测栈溢出。
                #: 真实 Agent 由模型决定要不要再委派，这里用标记替代那个决策。
                self.delegated = False

            async def stream_query(self, request):  # noqa: ANN001, ANN202
                if self.delegated:
                    yield QueryChunk.of_final_answer("账单")
                    return
                self.delegated = True
                yield QueryChunk.of_interrupt(
                    delegation=RemoteDelegation(
                        tool_call_id="call-1", agent_id="agent-b1", tool_name="query_bill"
                    )
                )

        class _Batch:
            """替身批次执行器：把带标签的成员帧交给编排层的转发回调。"""

            @staticmethod
            async def complete_resume(  # noqa: ANN205
                *, parent_task_id: str, agent_id: str, tool_call_ids: tuple[str, ...],
            ):
                """签名与端口一致；本替身不写影子，没有可删的。"""
                return None

            @staticmethod
            async def run_batch(delegations, **kwargs):  # noqa: ANN001, ANN003, ANN202
                on_output = kwargs.get("on_member_output")
                d = list(delegations)[0]
                if on_output is not None:
                    on_output(
                        d,
                        QueryChunk(
                            type=QueryChunk.TYPE_REMOTE_AGENT_OUTPUT,
                            data={"content": "账单", AGENT_EVENT_KEY: copy.deepcopy(label)},
                        ),
                    )
                return {
                    d.tool_call_id: MemberOutcome(
                        tool_call_id=d.tool_call_id, outcome=OUTCOME_COMPLETED, content="账单"
                    )
                }

        async def _collect():  # noqa: ANN202
            orchestrator = ServeOrchestrator(_Handler(), batch_runner=_Batch())
            stream = orchestrator.stream_query(
                ServeRequest(conversation_id="conv-1", messages=[])
            )
            return [c async for c in stream]

        frames = asyncio.run(_collect())
        labelled = [f for f in frames if AGENT_EVENT_KEY in (f.data or {})]
        assert labelled, (
            "编排层产出的对外帧里一个 agentEvent 都没有——"
            f"实收帧类型：{[f.type for f in frames]}"
        )
        assert labelled[0].data[AGENT_EVENT_KEY] == label


class TestLabelSurvivesBatchForwarding:
    """标签活过批次转发，到达**对外帧**（`FEAT-027:102`：承载于 Artifact.metadata）。

    ## 为什么单列一类

    既有的可达性判据收的是成员调用件的 `on_output` 回调帧——**那不是对外帧**。
    回调帧要经批次执行器交给编排层，编排层重新构造一个远端输出帧再送往入站层，
    标签能不能活过那次重构，回调帧这一侧看不见。独立复核实测：轨产出的帧带
    `agentEvent`，经编排层转发后 `data` 只剩 `content` 与 `projection`，标签整个丢掉——
    **而所有判据全绿**，因为没有一条越过回调那一层去看。

    本类因此只判一件事：**转发之后还在不在**。
    """

    def test_agent_event_survives_the_forwarding_rebuild(self) -> None:
        """TC-027-027 标签活过编排层的转发重构，到达对外帧。

        **必须驱动编排层真实的转发路径**：编排层转发成员帧时是重新构造一个远端
        输出帧，不是原样透传。上一版判据自己调工厂并把标签当参数传进去，测的是
        「工厂收到参数会不会保留」，而不是「编排层会不会传这个参数」——变异实测：
        把编排层那行删掉，判据仍全绿。

        **这条能失败**：删掉编排层转发处的 `agent_event=` 即转红。
        """
        import asyncio

        from agent_runtime.adapters.outbound.remote.agent_event_rail import AgentEventRail
        from agent_runtime.domain.remote.delegation import RemoteDelegation

        rail = AgentEventRail(
            local_agent_id="agent-a", parent_task_id="task-p", remote_agent_id="agent-b1"
        )
        member_frame = rail.observe_remote_task("task-b1")[0]
        #: 深拷贝留底：转发若就地改写标签，拿同一个对象比较会两边一起变。
        label = copy.deepcopy(member_frame.data[AGENT_EVENT_KEY])
        delegation = RemoteDelegation(
            tool_call_id="call-1", agent_id="agent-b1", tool_name="query_bill"
        )

        forwarded = asyncio.run(_drive_orchestrator_forward(delegation, member_frame))
        assert forwarded is not None, "编排层一帧都没转发出来"
        assert forwarded.data.get(AGENT_EVENT_KEY) == label, (
            f"编排层转发时把标签丢了，对外帧上没有它：{sorted(forwarded.data)}"
        )

    def test_forwarding_without_label_stays_clean(self) -> None:
        """没有标签的成员帧转发后不凭空长出这个键——本特性引入前的形态保持原样。"""
        from agent_runtime.domain.result import QueryChunk

        forwarded = QueryChunk.of_remote_agent_output(
            "普通输出", batch_id="t", tool_call_id="c", target="agent-b1"
        )
        assert AGENT_EVENT_KEY not in forwarded.data


async def _drive_orchestrator_forward(delegation, member_frame):
    """驱动编排层**真实的** `stream_query`，返回它产出的第一帧远端输出。

    ## 为什么不能用源码文本匹配

    上一版在这里断言 `_relay` 的源码里含 `"agent_event=chunk.data.get(...)"`，
    然后**自己重新构造一帧**当作「编排层的产物」。两个毛病叠在一起：

    - 文本匹配对语义等价改写假红（改成 `.get(KEY, None)` 即红，而行为没变）
    - 自造帧根本没经过编排层，断言的是「工厂收到参数会不会保留」

    现在只替批次执行器（下游 Agent 不在本机），编排层的转发与重构全走产品代码。
    """
    from agent_runtime.application.serve import ServeOrchestrator
    from agent_runtime.domain.context import ServeRequest
    from agent_runtime.domain.remote.delegation import (
        OUTCOME_COMPLETED,
        MemberOutcome,
    )
    from agent_runtime.domain.result import QueryChunk
    from agent_runtime.tests.doubles import ConformingHandler

    class _Handler(ConformingHandler):
        def __init__(self) -> None:
            super().__init__()
            #: 只委派一次——再产同一个委派帧会让编排层又发起一轮，实测栈溢出。
            self.delegated = False

        async def stream_query(self, request):  # noqa: ANN001, ANN202
            if self.delegated:
                yield QueryChunk.of_final_answer("done")
                return
            self.delegated = True
            yield QueryChunk.of_interrupt(delegation=delegation)

    class _Batch:
        """把**投射轨真实产出的那一帧**交给编排层的转发回调。"""

        @staticmethod
        async def complete_resume(  # noqa: ANN205
            *, parent_task_id: str, agent_id: str, tool_call_ids: tuple[str, ...],
        ):
            """签名与端口一致；本替身不写影子，没有可删的。"""
            return None

        @staticmethod
        async def run_batch(delegations, **kwargs):  # noqa: ANN001, ANN003, ANN202
            on_output = kwargs.get("on_member_output")
            d = list(delegations)[0]
            if on_output is not None:
                on_output(d, member_frame)
            return {
                d.tool_call_id: MemberOutcome(
                    tool_call_id=d.tool_call_id, outcome=OUTCOME_COMPLETED, content="done"
                )
            }

    orchestrator = ServeOrchestrator(_Handler(), batch_runner=_Batch())
    async for chunk in orchestrator.stream_query(ServeRequest(conversation_id="c-fwd")):
        if chunk.type == QueryChunk.TYPE_REMOTE_AGENT_OUTPUT:
            return chunk
    return None


class TestTransportLayerWiring:
    """传输件的两处接线有判据守着（`RemoteAgentClient` 的 `_project` 与 `_label`）。

    ## 为什么单列一类

    其余判据用的都是**替身传输件**——它们从 `_Downstream.stream` 直接产出领域帧，
    而真实链路上帧来自 a2a-sdk 的 `StreamResponse`，由 `client.py` 的两处接线
    翻译并贴标签。独立复核实测：把这两处置空（`_project` 返回空列表、`_label` 原样返回），
    **142 条判据加部署级 E2E 全绿**——那一层零覆盖。

    本类因此构造**真 protobuf 载荷**驱动它们，不用鸭子替身：形态由协议库决定，
    与我方任何代码无关，这正是这一层要验的东西。
    """

    @staticmethod
    def _client_with_rail():  # noqa: ANN202
        from agent_runtime.adapters.outbound.remote.agent_event_rail import AgentEventRail
        from agent_runtime.adapters.outbound.remote.client import RemoteAgentClient

        rail = AgentEventRail(
            local_agent_id="agent-a", parent_task_id="task-p", remote_agent_id="agent-b1"
        )
        return RemoteAgentClient(object(), event_rail=rail), rail

    def test_status_response_produces_delegation_and_status(self) -> None:
        """TC-027-035 真 protobuf 的状态响应经传输件产出委派边与状态帧。

        **这条能失败**：`_project` 返回空列表即转红——那正是复核实测到的零覆盖点。
        """
        from a2a.types.a2a_pb2 import (
            TASK_STATE_WORKING,
            Message,
            Part,
            StreamResponse,
            Task,
            TaskStatus,
            TaskStatusUpdateEvent,
        )

        client, _rail = self._client_with_rail()
        part = Part()
        part.text = "处理中"
        resp = StreamResponse(
            status_update=TaskStatusUpdateEvent(
                task_id="task-b1",
                context_id="ctx-1",
                status=TaskStatus(
                    state=TASK_STATE_WORKING,
                    message=Message(message_id="m1", parts=[part]),
                ),
            )
        )
        frames = client._project(resp)  # noqa: SLF001
        kinds = [f.data[AGENT_EVENT_KEY]["type"] for f in frames if AGENT_EVENT_KEY in f.data]
        assert kinds == ["delegation", "status"], (
            f"传输件没把真 protobuf 状态响应翻成事件：{kinds}"
        )
        _ = Task  # 保留导入以示这些类型来自协议库而非我方定义

    def test_artifact_response_gets_labelled(self) -> None:
        """TC-027-036 真 protobuf 的产物响应经传输件贴上生产者标签。

        **这条能失败**：`_label` 原样返回即转红。
        """
        from a2a.types.a2a_pb2 import (
            Artifact,
            Part,
            StreamResponse,
            TaskArtifactUpdateEvent,
        )

        from agent_runtime.domain.result import QueryChunk

        client, _rail = self._client_with_rail()
        part = Part()
        part.text = "账单"
        resp = StreamResponse(
            artifact_update=TaskArtifactUpdateEvent(
                task_id="task-b1",
                context_id="ctx-1",
                artifact=Artifact(artifact_id="down-1", parts=[part]),
            )
        )
        client._project(resp)  # noqa: SLF001  先让轨捕获下游标识
        labelled = client._label(resp, QueryChunk.of_event("remote_output", content="账单"))  # noqa: SLF001
        assert AGENT_EVENT_KEY in labelled.data, (
            f"传输件没给产物帧贴标签：{sorted(labelled.data)}"
        )
        assert labelled.data[AGENT_EVENT_KEY]["source"] == {
            "agentId": "agent-b1",
            "taskId": "task-b1",
        }
        assert labelled.data["artifactId"] == "remote:agent-b1:task-b1:down-1"


class TestSwitchIsReachableFromHost:
    """投射开关对宿主可达——「可独立开关回滚」在部署面成立（绞杀者迁移）。

    ## 这条判的是通道，不是行为

    行为面由 `TestProjectionSwitch` 覆盖（关掉后编排件不转交轨）。本类判的是
    **宿主到底能不能拨动它**：独立复核指出详设声称的配置类与 YAML 键全仓零命中，
    若开关只是 dataclass 的默认值而没有任何注入通道，那么「可独立回滚」在部署面
    不成立——改它就得改代码重新发版，那不叫回滚。

    本仓的配置范式是**宿主构造配置对象、经装配入口注入**（与 `WebhookSettings` 同法），
    不是 runtime 自己读 YAML：runtime 是嵌入宿主的 SDK，读配置文件是宿主的关切。
    """

    def test_host_can_turn_projection_off_through_the_wiring_entry(self) -> None:
        """TC-027-038 宿主经装配入口传入关闭的配置，轨即不被转交。

        **这条能失败**：编排件不读配置里的开关即转红；开关字段从配置对象上消失亦转红。
        """
        import asyncio
        import inspect

        from agent_runtime.adapters.outbound.remote.config import RemoteAgentConfig
        from agent_runtime.bootstrap import remote_wiring

        # 通道一：装配入口收的就是宿主构造的配置对象
        sig = inspect.signature(remote_wiring.build_remote_coordinator)
        assert "config" in sig.parameters, (
            f"装配入口不收配置对象，宿主无从注入：{sorted(sig.parameters)}"
        )
        assert "agent_event_enabled" in set(vars(RemoteAgentConfig())), (
            "配置对象上没有投射开关字段"
        )

        # 通道二：宿主关掉它之后，编排件确实不转交轨
        seen: list = []

        class _Probe:
            def __init__(self, event_rail=None) -> None:  # noqa: ANN001
                seen.append(event_rail)

            @staticmethod
            async def stream(text, *, context_id="", metadata=None, **_):  # noqa: ANN001
                from agent_runtime.domain.result import QueryChunk

                yield QueryChunk.of_final_answer("ok")

        from agent_runtime.adapters.outbound.remote.agent_event_rail import AgentEventRail
        from agent_runtime.adapters.outbound.remote.coordinator import RemoteCallCoordinator
        from agent_runtime.adapters.outbound.remote.directory import RemoteAgentDirectory

        for enabled in (True, False):
            seen.clear()
            directory = RemoteAgentDirectory()
            directory.mark_available("agent-b1", "https://downstream", [{"id": "query"}])
            coordinator = RemoteCallCoordinator(
                RemoteAgentConfig(agent_event_enabled=enabled),
                directory,
                lambda url, *, event_rail=None: _Probe(event_rail),
            )

            async def _drive(coord=coordinator):  # noqa: ANN001, ANN202
                # **绑定为默认参数**：闭包捕获循环变量时，两轮跑的会是同一个对象
                rail = AgentEventRail(
                    local_agent_id="agent-a", parent_task_id="task-p", remote_agent_id="agent-b1"
                )
                async for _ in coord.call("agent-b1", "查询", event_rail=rail):
                    pass

            asyncio.run(_drive())
            got = seen[-1] if seen else "工厂未被调用"
            if enabled:
                assert got is not None, "宿主开着开关，编排件却没转交轨"
            else:
                assert got is None, f"宿主关掉了开关，编排件却仍转交了轨：{got}"
