# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pytest 类内判据保持实例方法：改 @staticmethod 后 coverage 的 test_function
# 动态上下文记不到它们——实测 35 条判据跑过且通过，覆盖数据里零上下文，
# 直接让 clause-evidence 上 76 条权威条款失去锚点。判据必须能被门禁看见。
# pylint: disable=line-too-long,no-self-use,add-staticmethod-or-classmethod-decorator


"""FEAT-027 agentEvent 值语义与构造期校验的判据。

详设：`internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/Feat-Func-027b-standard-streaming-response-data-protocol.md` §4.1。

**期望值的事实源是权威原文与上游实现，不是本仓实现**：
键名与字段适用性取自 `FEAT-027:63`-`FEAT-027:105` 的最小公共契约表，
`to_wire` 的键集取自 `FEAT-027:96`-`FEAT-027:98` 的字段适用性三行，
状态归一规则取自上游 `openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
com/openjiuwen/service/app/orchestrator/RemoteInvocationBatchCoordinator.java` 的 `normalizeState`。
"""
from __future__ import annotations

import dataclasses
from enum import Enum
from typing import Mapping

import pytest

from agent_runtime.domain.agent_event import (
    AGENT_EVENT_KEY,
    AgentEvent,
    AgentEventMalformed,
    AgentEventType,
    AgentRef,
    has_agent_event,
    normalize_state,
)


def _src() -> AgentRef:
    return AgentRef(agent_id="agent-b1", task_id="task-b1")


def _tgt() -> AgentRef:
    return AgentRef(agent_id="agent-c1", task_id="task-c1")


def _ref_of(raw: object, *, field: str) -> AgentRef | None:
    if not isinstance(raw, Mapping):
        return None
    agent_id = raw.get("agentId")
    task_id = raw.get("taskId")
    if not isinstance(agent_id, str) or not isinstance(task_id, str):
        raise AgentEventMalformed(f"agentEvent.{field} 的 agentId 与 taskId 必须是字符串")
    return AgentRef(agent_id=agent_id, task_id=task_id)


def parse_agent_event(raw: object) -> AgentEvent | None:
    """解析一个 wire 形态的标签。

    返回 None 有两种情形，**都表示「本层不解析它」而非「它不合法」**：
    载荷不是映射，或 `type` 是未知类型。后者是有意的——拒绝未知类型会让本 runtime
    成为链路上的降级点（未知类型可能来自更新版本的下游）。

    抛 `AgentEventMalformed`：`type` 是已知类型但必填字段缺失（`CL-d80e43209be5`
    「生产者责任」）。

    **本函数服务的是生产者一侧**：Runtime **自己生成**标签时必须满足最小公共契约
    （MUST，`CL-d80e43209be5`）。对**下游已有的**标签，现行权威规定「已有 `agentEvent`
    的内部结构不作为远端调用成败判据」，不据它判成员失败。
    **它是判据，不是产品代码**：透传路径不调它
    （`adapters/outbound/remote/agent_event_rail.py`），
    生成路径由 `AgentEvent` 的构造保证最小结构。它只作**生产者侧的 wire 往返判据**：
    本 runtime 生成的标签必须能被按最小结构写的读取方读回来。沿革见台账 NAR-0630；
    原在 `domain/agent_event.py`，因零产品调用点于代码精简第 6 批搬到这里。
    """
    if not isinstance(raw, Mapping):
        return None
    kind = raw.get("type")
    if not isinstance(kind, str):
        return None
    try:
        event_type = AgentEventType(kind)
    except ValueError:
        return None

    source = _ref_of(raw.get("source"), field="source")
    if source is None:
        # 依据 `CL-d80e43209be5`（生产者责任）。
        raise AgentEventMalformed(
            f"agentEvent.type={kind} 缺少必填的 source（须含 agentId 与 taskId 两键）"
        )
    target = _ref_of(raw.get("target"), field="target")
    state_raw = raw.get("state")
    state = state_raw if isinstance(state_raw, str) else ""
    return AgentEvent(type=event_type, source=source, target=target, state=state)


class TestWireKeyName:
    def test_metadata_key_is_agent_event(self) -> None:
        """TC-027-015a 扩展位键名逐字取自权威（`FEAT-027:102`）。

        键名写错不会有任何东西报错——客户端只是读不到，静默退化成没有标签。
        """
        assert AGENT_EVENT_KEY == "agentEvent"

    def test_type_values_match_authority(self) -> None:
        """三个类型取值逐字取自权威的字段适用性表。

        三类事件靠 `type` 区分、不靠正文（`FEAT-027:103`、`FEAT-027:184`）。
        """
        assert AgentEventType.DELEGATION.value == "delegation"
        assert AgentEventType.OUTPUT.value == "output"
        assert AgentEventType.STATUS.value == "status"


class TestAgentRef:
    def test_wire_has_exactly_two_keys(self) -> None:
        """`source`／`target` 的对象形态只有 agentId 与 taskId 两键。

        取自上游 `agentRef`（`RemoteInvocationBatchCoordinator.java` 的 `agentRef`
        返回 `Map.of("agentId", agentId, "taskId", taskId)`）。**多一个键在按 Java runtime
        写的客户端上是未定义行为**，故这里判的是键集相等而非包含。
        """
        assert _src().to_wire() == {"agentId": "agent-b1", "taskId": "task-b1"}


class TestConstructionValidation:
    """构造期校验（`FEAT-027:209`）。放在构造期而非投射期，是因为投射期发现已经太晚。"""

    def test_empty_source_agent_id_rejected(self) -> None:
        """TC-027-015e source.agentId 必填且非空。"""
        with pytest.raises(AgentEventMalformed, match="agentId"):
            AgentEvent(type=AgentEventType.OUTPUT, source=AgentRef(agent_id="", task_id="t"))

    def test_empty_source_task_id_rejected(self) -> None:
        """TC-027-015f source.taskId 必填且非空。"""
        with pytest.raises(AgentEventMalformed, match="taskId"):
            AgentEvent(type=AgentEventType.OUTPUT, source=AgentRef(agent_id="a", task_id=""))

    def test_delegation_without_target_rejected(self) -> None:
        """TC-027-015g delegation 的 target 必填（`FEAT-027:96`）。"""
        with pytest.raises(AgentEventMalformed, match="target"):
            AgentEvent(type=AgentEventType.DELEGATION, source=_src())

    def test_delegation_with_blank_target_task_id_rejected(self) -> None:
        """target 存在但键为空同样不合法——「必填」判的是值非空，不是键在。"""
        with pytest.raises(AgentEventMalformed, match="target"):
            AgentEvent(
                type=AgentEventType.DELEGATION,
                source=_src(),
                target=AgentRef(agent_id="agent-c1", task_id=""),
            )

    def test_status_without_state_rejected(self) -> None:
        """TC-027-015h status 的 state 必填（`FEAT-027:98`）。"""
        with pytest.raises(AgentEventMalformed, match="state"):
            AgentEvent(type=AgentEventType.STATUS, source=_src())

    def test_output_needs_neither_target_nor_state(self) -> None:
        """output 只要 source——`FEAT-027:97` 的 target 与 state 两列均为「不使用」。"""
        ev = AgentEvent(type=AgentEventType.OUTPUT, source=_src())
        assert ev.source == _src()


class TestWireShape:
    """`to_wire` 的键集按 type 分三档（`FEAT-027:96`-`FEAT-027:98`）。

    **「不使用」的字段不出现，而非出现为空值**——上游三个工厂
    （`delegationMetadata`／`outputMetadata`／`statusMetadata`）各自只放适用的键。
    """

    def test_delegation_wire_keys(self) -> None:
        """TC-027-015b delegation 三键：type、source、target（`FEAT-027:48`、`FEAT-027:42`、`FEAT-027:103`）。"""
        ev = AgentEvent(type=AgentEventType.DELEGATION, source=_src(), target=_tgt())
        assert set(ev.to_wire()) == {"type", "source", "target"}

    def test_output_wire_keys(self) -> None:
        """TC-027-015c output 两键：type、source（`FEAT-027:49`、`FEAT-027:97`）。"""
        ev = AgentEvent(type=AgentEventType.OUTPUT, source=_src())
        assert set(ev.to_wire()) == {"type", "source"}

    def test_status_wire_keys(self) -> None:
        """TC-027-015d status 三键：type、source、state（`FEAT-027:50`、`FEAT-027:184`、`FEAT-027:238`）。"""
        ev = AgentEvent(type=AgentEventType.STATUS, source=_src(), state="working")
        assert set(ev.to_wire()) == {"type", "source", "state"}

    def test_wire_type_is_plain_string(self) -> None:
        """wire 上的 type 是字符串而非枚举对象——它要能被 JSON 序列化。"""
        ev = AgentEvent(type=AgentEventType.OUTPUT, source=_src())
        wire_type = ev.to_wire()["type"]
        assert wire_type == "output"
        # **要排掉的是「继承自 str 的枚举」**：它 `isinstance(_, str)` 为真，
        # 却带着枚举语义进不了 protobuf Struct。故两条一起判，不能只判前一条。
        assert isinstance(wire_type, str) and not isinstance(wire_type, Enum), (
            f"wire 上的 type 是 {type(wire_type).__name__} 而不是纯字符串"
        )

    def test_wire_nested_refs_are_plain_dicts(self) -> None:
        """嵌套的 source／target 也是普通字典，整体可直接进 protobuf Struct。"""
        ev = AgentEvent(type=AgentEventType.DELEGATION, source=_src(), target=_tgt())
        wire = ev.to_wire()
        assert wire["source"] == {"agentId": "agent-b1", "taskId": "task-b1"}
        assert wire["target"] == {"agentId": "agent-c1", "taskId": "task-c1"}


class TestNormalizeState:
    """状态归一取自上游 `normalizeState`：去 `TASK_STATE_` 前缀后转小写。"""

    @pytest.mark.parametrize(
        ("raw", "expected"),
        [
            ("TASK_STATE_COMPLETED", "completed"),
            ("TASK_STATE_FAILED", "failed"),
            ("TASK_STATE_WORKING", "working"),
            ("TASK_STATE_SUBMITTED", "submitted"),
            ("TASK_STATE_INPUT_REQUIRED", "input_required"),
        ],
    )
    def test_strips_prefix_and_lowercases(self, raw: str, expected: str) -> None:
        """TC-027-008a 状态名归一规则逐例对齐上游。"""
        assert normalize_state(raw) == expected

    def test_already_normalized_is_idempotent(self) -> None:
        """已归一的值再归一不变——透传下游已归一的 state 时会走到这条。"""
        assert normalize_state("working") == "working"


class TestParseAndDetect:
    def test_has_agent_event_reads_key_presence_only(self) -> None:
        """TC-027-005c 有无标签的判据是键在不在，**不是内容对不对**。

        按内容判会让多跳链路上 C1 的标签被 B1 判成不完整而覆盖，
        `FEAT-027:39` 的「经 B1、A 透传后仍看到 C1」就不成立。
        故这里用一个内容明显残缺的标签，仍须判为「有标签」。
        """
        assert has_agent_event({AGENT_EVENT_KEY: {"type": "output"}}) is True
        assert has_agent_event({"other": 1}) is False
        assert has_agent_event(None) is False

    def test_parse_known_type_with_missing_field_raises(self) -> None:
        """TC-027-015i 已知类型但必填字段缺失（解析期）→ 协议错误（`FEAT-027:210`、`FEAT-027:212`、`FEAT-027:239`）。"""
        with pytest.raises(AgentEventMalformed):
            parse_agent_event({"type": "delegation", "source": {"agentId": "a", "taskId": "t"}})

    def test_parse_unknown_type_returns_none_without_raising(self) -> None:
        """TC-027-017a 未知类型在**解析期**不校验、不抛错（`FEAT-027:210` 只约束已知类型）。

        拒绝未知类型会让本 runtime 成为链路上的降级点——未知类型可能来自更新版本的下游。
        返回 None 表示「本层不解析它」，调用方据此走原样透传。
        """
        assert parse_agent_event({"type": "future_kind", "whatever": 1}) is None

    def test_parse_non_mapping_returns_none(self) -> None:
        """非映射的载荷不是本层能解析的东西，同样交由原样透传。"""
        assert parse_agent_event("not a mapping") is None
        assert parse_agent_event(None) is None

    def test_parse_roundtrip(self) -> None:
        """解析与序列化互逆——透传路径上标签经过一次解析后必须能原样写回。"""
        ev = AgentEvent(type=AgentEventType.DELEGATION, source=_src(), target=_tgt())
        assert parse_agent_event(ev.to_wire()) == ev


class TestImmutability:
    def test_event_is_frozen(self) -> None:
        """值对象不可变——投射链路上多处读它，可变会让上游跳的标签被下游跳改掉。"""
        ev = AgentEvent(type=AgentEventType.OUTPUT, source=_src())
        with pytest.raises(dataclasses.FrozenInstanceError):
            ev.state = "working"  # type: ignore[misc]


class TestDomainPurity:
    def test_domain_module_imports_stdlib_only(self) -> None:
        """领域层不导入适配层或框架类型（详设 §3.1）。

        判 AST 的 import 而非全文搜字符串——散文里出现「a2a」不构成依赖，
        而全文搜会把本模块文档字符串里的说明当成依赖命中。
        """
        import ast
        import pathlib

        src = pathlib.Path(
            "agent_runtime/domain/agent_event.py"
        ).read_text(encoding="utf-8")
        mods: set[str] = set()
        for node in ast.walk(ast.parse(src)):
            if isinstance(node, ast.Import):
                mods.update(a.name.split(".")[0] for a in node.names)
            elif isinstance(node, ast.ImportFrom) and node.module:
                mods.add(node.module.split(".")[0])
        forbidden = {"a2a", "google", "pydantic", "redis", "httpx", "fastapi"}
        assert not (mods & forbidden), f"领域层导入了适配层类型：{mods & forbidden}"


class TestNoInternalClauseNumbersOnTheWire:
    """对外错误文案里不出现内部条款号（对外兼容）。

    ## 为什么这是对外兼容问题

    权威条款号是**我方文档的内部索引**：调用方拿不到那份文档，看到 `FEAT-027:209`
    既不知道它指什么，也无从据它修自己的报文。独立复核实测：残缺标签的错误经
    对外 error 与父智能体 message 两处上 wire，两处都带着条款号。

    **依据仍要写，但写在代码注释与文档字符串里**——那是给维护者看的；
    面向调用方的文案要说清「哪里不对、怎么改」。
    """

    def test_error_messages_carry_no_clause_numbers(self) -> None:
        """TC-027-037 领域层与投射轨抛出的异常文案不含权威条款号。

        **这条能失败**：把任一处 `（FEAT-027:NNN）` 写回文案即转红。
        判的是**异常实例的文本**，不是源码——注释里出现条款号是应该的。
        """
        import re

        from agent_runtime.adapters.outbound.remote.agent_event_rail import (
            AgentEventRail,
            RemoteProtocolError,
        )

        clause = re.compile(r"FEAT-\d{3}[:：]\d+")
        seen: list[str] = []

        with pytest.raises(AgentEventMalformed) as e1:
            AgentEvent(type=AgentEventType.OUTPUT, source=AgentRef(agent_id="", task_id="t"))
        seen.append(str(e1.value))

        with pytest.raises(AgentEventMalformed) as e2:
            AgentEvent(type=AgentEventType.STATUS, source=_src())
        seen.append(str(e2.value))

        rail = AgentEventRail(
            local_agent_id="agent-a", parent_task_id="task-p", remote_agent_id="agent-b1"
        )
        with pytest.raises(RemoteProtocolError) as e4:
            rail.observe_remote_task("")
        seen.append(str(e4.value))

        rail.observe_remote_task("task-b1")
        with pytest.raises(RemoteProtocolError) as e5:
            rail.observe_remote_task("task-b2")
        seen.append(str(e5.value))

        offenders = [m for m in seen if clause.search(m)]
        assert not offenders, (
            "对外错误文案里带了内部条款号，调用方拿不到那份文档：\n  "
            + "\n  ".join(offenders)
        )

    def test_error_messages_still_say_what_is_wrong(self) -> None:
        """去掉条款号不等于去掉信息——文案仍须说清哪个字段、什么要求。

        **不加这条，把文案清成空串也能让上一条通过**。
        """

        with pytest.raises(AgentEventMalformed) as e:
            AgentEvent(type=AgentEventType.OUTPUT, source=AgentRef(agent_id="", task_id="t"))
        text = str(e.value)
        assert "agentId" in text and ("必填" in text or "非空" in text), (
            f"文案没说清哪个字段不对：{text!r}"
        )
