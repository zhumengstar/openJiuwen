# coding: utf-8

"""续接锚点的自持与找回（Feat-Func-002b《本地框架适配》§13.1 的 O2）。

## 判什么

锚点绑定型中断经标准协议面续接时，锚点必须能找回。此前**两侧都缺**：
产出侧不把锚点写进状态事件，续接侧不读——锚点在建立那一刻就丢了，
续接退化为原始输入回填。

## 期望值来源

- 权威 `FEAT-008` 两条 MUST：「不新增、不收紧客户端请求格式」使得要求客户端带锚点
  即为收紧；「同 Task 的合法消息必须被视为续接」使得不带锚点也必须能续接。
  两条合起来只允许一种形态：**runtime 自持并找回**。
- 对标 `A2AAgentExecutor` 的实现形态：键 `_interrupt`、存状态消息 metadata、
  读回时先看状态消息再从历史倒序找、无条件剥离客户端同名键。

**不由被测代码推出**。

## 怎样才会失败

- 产出侧不写锚点 → 往返那条转红
- 续接侧不读 → 同上
- 采信客户端伪造的同名键 → 剥离那条转红
- 历史查找去掉角色校验 → 伪造那条转红
"""
from __future__ import annotations

import pytest

pytest.importorskip("a2a")

from a2a.types.a2a_pb2 import (  # noqa: E402
    ROLE_AGENT,
    ROLE_USER,
    TASK_STATE_INPUT_REQUIRED,
    TASK_STATE_WORKING,
    Message,
    Part,
    Task,
    TaskStatus,
)

from agent_runtime.adapters.inbound.a2a.chunk_mapper import (  # noqa: E402
    INTERRUPT_METADATA_KEY,
    RECOVERY_POINT_FIELD,
    recovery_point_from_task,
    result_to_status_event,
)
from agent_runtime.domain.result import QueryChunk  # noqa: E402


def _agent_message(text: str, recovery_point: str | None) -> Message:
    part = Part()
    part.text = text
    message = Message(message_id="m-1", parts=[part])
    message.role = ROLE_AGENT
    if recovery_point is not None:
        message.metadata.update(
            {INTERRUPT_METADATA_KEY: {RECOVERY_POINT_FIELD: recovery_point}}
        )
    return message


# ── 往返：产出侧写进去，读取侧取回来 ──────────────────────────


def test_anchor_survives_the_roundtrip_through_task() -> None:
    """锚点经状态事件写入、再从 Task 找回，**取回的就是发出的那个**。

    这是本组的核心：两侧任一处缺失，锚点都到不了续接路径。

    **这条判据能失败**：产出侧不写或读取侧不读，都会让取回值为空。
    """
    event = result_to_status_event(
        QueryChunk.of_interrupt(content="请提供账号", interaction_id="rp-42"),
        task_id="t1",
        context_id="c1",
    )
    # 协议库在状态更新时把状态整体存进 Task，此处按同一形态构造
    # 该投影在非中断帧上返回空——先断言取到了，否则崩在属性访问上，
    # 失败信息看不出是「这一帧根本没被投成状态事件」。
    assert event is not None, "中断帧未被投影为状态更新事件"
    task = Task(id="t1", context_id="c1", status=event.status)

    assert recovery_point_from_task(task) == "rp-42"


def test_absent_anchor_yields_empty_not_fabricated() -> None:
    """中断本身不带锚点时取回空串，**不编造**。

    非绑定型中断本就没有锚点，编一个会让续接走 id 绑定路径，
    而框架期待的是非绑定形态——那比没有锚点更糟。
    """
    event = result_to_status_event(
        QueryChunk.of_interrupt(content="请补充"), task_id="t1", context_id="c1"
    )
    # 该投影在非中断帧上返回空——先断言取到了，否则崩在属性访问上，
    # 失败信息看不出是「这一帧根本没被投成状态事件」。
    assert event is not None, "中断帧未被投影为状态更新事件"
    task = Task(id="t1", context_id="c1", status=event.status)

    assert recovery_point_from_task(task) == ""


# ── 多轮交互：锚点不被后续状态更新冲掉 ────────────────────────


def test_anchor_found_in_history_after_status_moves_on() -> None:
    """状态已推进后，锚点仍能从历史里找回。

    协议库在状态更新时会把旧状态消息追加进历史。多轮交互下当前状态消息可能不再是
    那次中断，此时必须从历史倒序找最近一条智能体消息——否则第二轮之后锚点就丢了。

    **这条判据能失败**：去掉历史兜底立刻转红。
    """
    task = Task(
        id="t1",
        context_id="c1",
        status=TaskStatus(state=TASK_STATE_WORKING),   # 当前状态无消息
        history=[
            _agent_message("第一轮提示", "rp-old"),
            _agent_message("第二轮提示", "rp-latest"),
        ],
    )

    assert recovery_point_from_task(task) == "rp-latest", "应取最近一次中断的锚点"


def test_status_message_wins_over_history() -> None:
    """当前状态消息优先于历史。

    刚发生的那次中断，锚点就在当前状态消息里；历史里的是更早的。
    顺序反了会让续接打到上一轮的等待点。
    """
    task = Task(
        id="t1",
        context_id="c1",
        status=TaskStatus(
            state=TASK_STATE_INPUT_REQUIRED, message=_agent_message("当前", "rp-current")
        ),
        history=[_agent_message("更早", "rp-older")],
    )

    assert recovery_point_from_task(task) == "rp-current"


# ── 客户端伪造：剥离不采信 ───────────────────────────────────


def test_client_forged_anchor_is_not_trusted() -> None:
    """客户端消息里的同名键**不被采信**。

    客户端发来的消息也在历史里，只是角色不同。采信它等于把续接位置的控制权
    交给客户端——它可以指定恢复到任意等待点。

    **这条判据能失败**：去掉角色校验立刻转红，伪造的锚点会被取回。
    """
    forged = _agent_message("我是客户端伪造的", "rp-forged")
    forged.role = ROLE_USER          # 客户端角色

    task = Task(
        id="t1",
        context_id="c1",
        status=TaskStatus(state=TASK_STATE_WORKING),
        history=[forged],
    )

    assert recovery_point_from_task(task) == "", (
        "采信了客户端伪造的锚点——客户端可据此恢复到任意等待点"
    )


def test_forged_anchor_in_status_message_is_not_trusted() -> None:
    """**状态消息**里的角色若不是智能体，同样不采信。

    这条与历史里的伪造是两条独立路径：历史循环有自己的角色过滤，而状态消息只经过
    单条消息的那道校验。缺了这条判据，单条校验被移除也不会转红——历史那道会兜住，
    掩盖状态消息路径的失守。

    **这条判据能失败**：移除单条消息的角色校验立刻转红。
    """
    forged = _agent_message("伪造在状态消息里", "rp-forged")
    forged.role = ROLE_USER

    task = Task(
        id="t1",
        context_id="c1",
        status=TaskStatus(state=TASK_STATE_INPUT_REQUIRED, message=forged),
    )

    assert recovery_point_from_task(task) == "", (
        "状态消息路径采信了非智能体角色的锚点"
    )


def test_forged_client_key_does_not_shadow_the_real_one() -> None:
    """客户端伪造的键不会盖住真实锚点。

    历史倒序查找时，伪造的客户端消息可能排在真实的智能体消息之后。
    角色校验使其被跳过，继续往前找到真的那条。
    """
    forged = _agent_message("伪造", "rp-forged")
    forged.role = ROLE_USER

    task = Task(
        id="t1",
        context_id="c1",
        status=TaskStatus(state=TASK_STATE_WORKING),
        history=[_agent_message("真实中断", "rp-real"), forged],
    )

    assert recovery_point_from_task(task) == "rp-real"


# ── 降级：结构不符不抛出 ─────────────────────────────────────


@pytest.mark.parametrize(
    "payload",
    [
        {"other_field": "x"},          # 有键但无恢复点字段
        {},                            # 空对象
    ],
    ids=["缺字段", "空对象"],
)
def test_malformed_anchor_degrades_instead_of_raising(payload: dict) -> None:
    """锚点结构不符时**返回空串而不抛出**。

    锚点缺失是可降级的——退化为非绑定续接仍能跑；而抛出会让整条续接失败，
    把一个可降级的问题变成不可用。
    """
    message = _agent_message("提示", None)
    message.metadata.update({INTERRUPT_METADATA_KEY: payload})
    task = Task(
        id="t1",
        context_id="c1",
        status=TaskStatus(state=TASK_STATE_INPUT_REQUIRED, message=message),
    )

    assert recovery_point_from_task(task) == ""


def test_no_task_yields_empty() -> None:
    """无 Task 时取回空串，不抛出。"""
    assert recovery_point_from_task(None) == ""


# ── 对外形态：与对标同键名同结构 ─────────────────────────────


def test_wire_shape_matches_reference_implementation() -> None:
    """锚点的线级形态与对标一致：键 `_interrupt`，值含恢复点字段。

    期望值来源：对标 `A2AAgentExecutor` 的常量与写入形态。同一个客户端可能同时
    对接两侧实现，键名不一致会让「锚点是否可见」在两侧表现不同。
    """
    from google.protobuf.json_format import MessageToDict

    event = result_to_status_event(
        QueryChunk.of_interrupt(content="提示", interaction_id="rp-7"),
        task_id="t1",
        context_id="c1",
    )
    wire = MessageToDict(event)
    message = wire["status"]["message"]

    assert message["role"] == "ROLE_AGENT", "对标读回锚点时校验角色，角色不对会被视为无锚点"
    assert message["metadata"] == {"_interrupt": {"recovery_point_id": "rp-7"}}


# ── 只读一条消息：照上游 findStoredInterrupt ─────────────────


def test_a_status_message_without_an_interrupt_key_does_not_fall_through_to_history() -> None:
    """**有当前状态消息就只读它**：它不带中断键即没有锚点，不往历史里找。

    往下找拿到的是更早一轮的锚点，工作流入口据它把续接答案绑到早已结束的节点上。
    当前状态消息不带中断键的形态由不带锚点的中断产出（远端成员的等待点转成本地中断即是），
    2026-09-25 镜像评审实测此前取回了历史里的 `node-1`。上游
    `A2AAgentExecutor.findStoredInterrupt`：有状态消息时只读它。
    """
    older = result_to_status_event(
        QueryChunk.of_interrupt(content="第一轮：哪个账户？", interaction_id="node-1"),
        task_id="t1", context_id="c1",
    )
    current = result_to_status_event(
        QueryChunk.of_interrupt(content="第二轮：远端成员要验证码"), task_id="t1", context_id="c1",
    )
    assert older is not None and current is not None
    assert INTERRUPT_METADATA_KEY not in dict(current.status.message.metadata), "前提：当前状态消息不带中断键"
    task = Task(
        id="t1", context_id="c1",
        status=TaskStatus(state=TASK_STATE_INPUT_REQUIRED, message=current.status.message),
        history=[older.status.message],
    )

    assert recovery_point_from_task(task) == "", "取回了更早一轮等待点的锚点"


def test_only_the_newest_agent_message_in_history_is_read() -> None:
    """没有当前状态消息时只读历史里**最新一条智能体消息**，它不带锚点就是没有锚点。

    与上一条同一规则的历史分支：上游在历史里找到第一条智能体消息即返回，不跳过不带中断值的。
    """
    task = Task(
        id="t1", context_id="c1",
        status=TaskStatus(state=TASK_STATE_WORKING),
        history=[_agent_message("更早一轮", "rp-old"), _agent_message("最新一条，不带锚点", None)],
    )

    assert recovery_point_from_task(task) == ""


def test_a_working_status_without_a_message_still_reads_the_anchor_from_history() -> None:
    """推到执行中的 `WORKING` 不带消息——协议库读出来是一条空消息而不是 None，
    **不能把它当成「有当前状态消息」**，否则自定义 REST 入口开新一轮之后锚点再也读不到。
    """
    task = Task(
        id="t1", context_id="c1",
        status=TaskStatus(state=TASK_STATE_WORKING),
        history=[_agent_message("等待点", "rp-7")],
    )
    assert task.status.message is not None, "前提：协议库对未设置的消息字段返回空消息"

    assert recovery_point_from_task(task) == "rp-7"
