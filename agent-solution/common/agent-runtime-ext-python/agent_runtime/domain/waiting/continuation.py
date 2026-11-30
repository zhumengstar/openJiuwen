# coding: utf-8

"""续接输入与续接判定（Feat-Func-008b §2.3.2 数据类型 / §4.2 同 Task 续接；纯 domain 规则）。

ResumeInput：客户端续接输入的框架中立表示——`user_supplement`（用户补充文本）+
`recovery_point_id`（框架续跑锚点/交互 id，空=非 id 绑定路径）。adapter 把它译为
agent-core `InteractiveInput`（raw_inputs 或 user_inputs[id]）。

续接判定：仅当 Task 处于 INPUT_REQUIRED 才可续接——runtime **不校验 message 业务语义**，
合法即交回，是否满足由 Agent 判断（可再中断／失败／完成）。
"""
from __future__ import annotations

from dataclasses import dataclass, field

from agent_runtime.domain.message_part import MessagePart
from agent_runtime.domain.task.state_machine import TaskState


@dataclass(frozen=True)
class ResumeInput:
    """续接输入（框架中立）。空 recovery_point_id → 非 id 绑定（raw_inputs）路径。

    `keyed_results`：**多键回灌**（FEAT-004 §4.3 单次批量回灌）——键是框架定位键
    （agent-core node_id），值是该成员的结果。与 `user_supplement` 互斥使用：
    前者是远端委派批次的结果回灌，后者是用户补充文本。二者都空即非 id 绑定路径。

    `parts`：**续接轮本轮消息自带的完整 Part 集合**（FEAT-036 R-RT-1）。
    续接消息与首轮消息是同一种入站报文，客户端同样可以在补充信息时附文件；
    权威 R-RT-1「不得将非文本 Part 丢弃」不区分首轮与续接轮，只有文本字段时续接轮的
    Part 会在这一步被整体丢弃。用元组而非列表：本类型冻结，
    可变容器会让「冻结」只挡住重新赋值、挡不住容器内改。

    `pending_calls`：**本等待点上待决的端侧工具调用**，`{调用标识: 工具名}`，保序（FEAT-009）。
    由入站层从存储里的 Task 找回（上游同样从原 Task 的中断元数据重建，客户端带来的同名键
    不采信）。它非空时，`keyed_results` 承载的是客户端按调用标识**定向**交回的结果——
    与远端委派批次的回灌是两种来源，靠本字段区分；空则一切照旧。

    `permission_pending`：**本等待点上待决的护栏权限确认**，`{调用标识: 中断种类}`（Feat-DFX-003b）。
    由入站层从存储里的 Task 中断元数据重建（同 pending_calls 的取法，不采信客户端同名键）。
    非空时，`keyed_results` 承载的是客户端按调用标识定向交回的确认结果（允许/拒绝/取消）。
    沿革见台账 NAR-0676。
    """

    user_supplement: str = ""
    recovery_point_id: str = ""
    keyed_results: dict = field(default_factory=dict)
    parts: tuple[MessagePart, ...] = ()
    pending_calls: dict = field(default_factory=dict)
    permission_pending: dict = field(default_factory=dict)

    def replaced(self, **kwargs: object) -> ResumeInput:
        """返回替换指定字段后的新副本（冻结数据类的标准做法）。"""
        import dataclasses
        return dataclasses.replace(self, **kwargs)


def can_continue(state: TaskState) -> bool:
    """Task 是否可续接：仅 INPUT_REQUIRED（不含 AUTH_REQUIRED——认证续接归其自身语义）。"""
    return state is TaskState.INPUT_REQUIRED
