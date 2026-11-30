# coding: utf-8

"""工具安全护栏的框架无关端口（Feat-DFX-003b，洋葱内圈，零框架依赖）。

本文件只声明护栏特性的**跨层契约**——决策摘要、审计记录、审计监听/落地
协议、确认受理协议、恢复确认、以及两个纯常量（shell 工具名集合、确认动作
集合）。它不引用 agent-core 与协议库的任何类型：

- 出站适配层（`adapters/outbound/agentcore/guardrail/` 的 `rail`/`engine`/
  `acceptor`/`audit`）实现或消费这些端口；
- 装配层（`bootstrap/guardrail_wiring.py`）按这些端口组装对象图；
- 应用层（`application/guardrail_confirmation.py`）的受理件把剥除后的中立
  映射交给 `ConfirmationAcceptor`。

## 为什么这些类型在端口层而不是适配层

决策摘要与审计记录在**回调任务内**产生（适配子类）、经**有界队列**在消费
任务里补齐运行时标识、再送落地——这条链跨适配层、应用层与装配层。把它的
数据类型与协议放端口层，是让两侧各自只依赖抽象（依赖倒置），而不是适配层
把自己的引擎结果对象直接递到装配层。

## 两个纯常量

- ``SHELL_TOOL_NAMES``：作者面五个 shell 工具名的单一归属。配置转换器把
  ``tools`` 与 ``rules.*.tools`` 里出现的任一个展开为 ``ENGINE_SHELL_NAMES``，
  白名单对这五个名字同样展开。新增 shell 工具名只改这里（引擎入口的
  ``execute_cmd → mcp_exec_command`` 别名是另一处，见 ``engine.py``）。
- ``GUARDRAIL_CONFIRM_ACTIONS``：确认动作集合（allow/reject/cancel），确认
  载荷的 ``actions`` 字段与受理件的动作校验出自这同一常量（§4.5.7、§4.6.3）。
"""
from __future__ import annotations

from dataclasses import dataclass
from enum import Enum
from typing import Any, Mapping, Optional, Protocol, Sequence


class GuardrailDecisionKind(str, Enum):
    """一次护栏判定或确认终局的结论种类。

    ``error_deny`` 是 Python 独有：引擎评估抛普通异常时失败关闭转成的拒绝
    （§4.5.5），上游 Java 没有这一格（上游把异常留到回调框架吞掉，等于放行）。
    """

    ALLOW = "allow"
    DENY = "deny"
    #: 白名单短路拒绝（工具不在 ``allowed-tools`` 内，引擎之前拦截，§4.5.4）。
    SHORT_CIRCUIT_DENY = "short_circuit_deny"
    ASK = "ask"
    #: 引擎评估抛普通异常，失败关闭转成的拒绝（Python 独有，§4.5.5）。
    ERROR_DENY = "error_deny"


@dataclass(frozen=True)
class GuardrailDecision:
    """一次判定或确认终局的摘要（回调任务内产生，§4.5.6）。

    ``tool_call_id`` 是同一次调用的「请求确认」与「确认终局」两条记录的唯一
    关联键：消费方按它聚合，所以记录条数不等于工具调用次数。
    """

    kind: GuardrailDecisionKind
    #: 工具调用的原名（不做家族归一）。
    tool_name: str
    tool_call_id: str
    #: 引擎原串（如 ``tools.bash``、``tiered_policy:rules:deny:rules[no_rm]``）；
    #: 白名单拒绝为 ``allowed_tools``；无则空串。
    matched_rule: str
    #: 墙钟毫秒。
    timestamp_ms: int
    #: ``"evaluation"``（引擎判定）或 ``"confirmation"``（确认终局）。
    origin: str


@dataclass(frozen=True)
class RuntimeGuardrailAuditRecord:
    """一条审计记录（决策摘要 + 五个归属字段 + 会话标识 + 降级标记）。

    五个归属字段的缺失/降级处置见 §4.8.1：租户与客户端引用缺省生成默认值并
    标记，``trace_id`` 缺失留空并标记；``degraded`` 列出被降级生成默认值或留空
    的记录键名（蛇形，如 ``tenant_id``），无则空元组。
    """

    decision: GuardrailDecision
    tenant_id: str
    trace_id: str
    task_id: str
    runtime_id: str
    client_ref: str
    conversation_id: str
    degraded: tuple[str, ...]


class GuardrailConfigView(Protocol):
    """作者面护栏配置段的结构视图（§4.3）。

    转换器（适配层）只**读**这些字段，不构造也不改它，故依赖一个结构协议而不是
    `bootstrap.config.runtime_config.GuardrailConfig` 那个具体类——适配层在洋葱里
    比装配层内，反向 import 装配层就是依赖方向违规（arch 门禁 DEP-DIRECTION）。

    各字段的语义与校验在 `GuardrailConfig` 与设计 §4.3.2：`enabled` 总开关、
    `allowed_tools` 白名单、`defaults` 缺省动作、`tools` 工具级动作、`rules` 命令级
    规则（标识 → 规则对象）、`file_guard` 文件护栏条目、`workspace_root` 工作区根。
    shell 工具名清单（`shell_tools`）在宿主侧是可选的派生字段，取不到按库内五个
    作者面名字处理。
    """

    enabled: bool
    allowed_tools: Sequence[str]
    defaults: str
    tools: Mapping[str, str]
    rules: Mapping[str, Any]
    file_guard: Mapping[str, Any]
    workspace_root: str


class GuardrailAuditListener(Protocol):
    """护栏判定发生时的监听器（适配子类调用）。

    ``on_decision`` 同步、在护栏回调所在任务内调用；实现必须不阻塞、不抛出
    （抛出被调用方吞掉并记警告）——审计绝不能拖住工具调用。
    """

    def on_decision(self, decision: GuardrailDecision) -> None:
        ...


class GuardrailAuditSink(Protocol):
    """审计落地位（分派器的消费者任务调用）。

    抛出的异常被消费者隔离（记警告、不影响决策与执行）。
    """

    async def write(self, record: RuntimeGuardrailAuditRecord) -> None:
        ...


@dataclass(frozen=True)
class ResumeConfirmation:
    """一条确认的归一结果（受理件产出，§4.6.3）。

    ``auto_confirm`` 与 ``persist_allow`` 在归一里恒为默认假，不在此对象里
    出现——产出的恢复输入只含 ``approved``、``feedback``、``cancel`` 三项。
    """

    #: 允许为真；拒绝与取消为假。
    approved: bool
    #: 去首尾空白后的拒绝原因或取消提示；允许与未给原因的拒绝为空串；
    #: 取消未给原因（含全空白）时取上游缺省文本（§4.6.3）。
    feedback: str
    #: 取消为真。
    cancel: bool


class ConfirmationAcceptor(Protocol):
    """确认受理件：把剥除后的中立映射识别为恢复输入（出站适配层实现）。

    动作判定归护栏侧（对应上游 ``PermissionConfirmResume``），动作集合演进不
    触及 runtime 应用层（``CL-fa945b4e1455``）。
    """

    def accept(
        self, payload: Mapping[str, Any]
    ) -> Optional[Mapping[str, ResumeConfirmation]]:
        ...


#: 作者面五个 shell 工具名的单一归属（§4.3.5）。
#:
#: 引擎的 shell 工具集合只有 ``ENGINE_SHELL_NAMES``，工具名精确匹配——作者写
#: ``tools.bash`` 默认只匹配 ``bash``。配置转换器把这五个名字里出现的任一个
#: 展开为 ``ENGINE_SHELL_NAMES``，使作者的 shell 基线与命令级规则对 LLM 实际
#: 使用的任何 shell 名都生效。新增 shell 工具名只改这里。
SHELL_TOOL_NAMES: frozenset[str] = frozenset(
    {
        "bash",
        "exec_command",
        "execute_cmd",
        "mcp_exec_command",
        "create_terminal",
    }
)

#: 引擎认得的三个 shell 工具名（§4.3.5 的展开目标）。
ENGINE_SHELL_NAMES: frozenset[str] = frozenset(
    {
        "bash",
        "mcp_exec_command",
        "create_terminal",
    }
)

#: 确认动作集合：确认载荷的 ``actions`` 字段与受理件的动作校验共用（§4.5.7、
#: §4.6.3）。动作去空白、小写化后须属于此集合，否则受理件返回不适用。
GUARDRAIL_CONFIRM_ACTIONS: tuple[str, ...] = ("allow", "reject", "cancel")

#: 中断项 ``context._interrupt_kind`` 的取值，跨模块契约（§2.3.1）。
#:
#: **位置暂偏离 §2.3.1**：该常量设计写在领域层 ``domain/interrupt_anchor.py``
#: （热点文件，DFX-003 第二单落地），为了让出站适配层与应用层都能引用而不互
#: 跨模块契约常量，定义在领域层（domain/interrupt_anchor.py）。
#: 本处 re-export 供端口层消费者引用。
from agent_runtime.domain.interrupt_anchor import (  # noqa: E402
    INTERRUPT_KIND_TOOL_PERMISSION_ASK,
)


class HandoffOutcome(str, Enum):
    """一次确认 ``apply`` 的受理结局（§4.6）。

    落在端口层（而非应用层）：``application`` 层的源码里不出现存量的对外取值
    （``done``/``timeout``/``cancelled``/``status``/``reason``，分层判据），而
    ``CANCELLED`` 与存量 ``node_end`` 的落态同词——结局枚举放这，应用层受理件
    只引用不持有该字面量。
    """

    #: 未受理（非续接、缺受理件、校验不过、多份载荷等），只剥除。
    NONE = "none"
    #: 受理并恢复继续（allow 或 reject）。
    RESUMED = "resumed"
    #: 受理并取消结束（cancel，对应上游 ``Outcome.CANCELLED`` 的语义）。
    CANCELLED = "cancelled"

__all__ = [
    "ENGINE_SHELL_NAMES",
    "GUARDRAIL_CONFIRM_ACTIONS",
    "INTERRUPT_KIND_TOOL_PERMISSION_ASK",
    "HandoffOutcome",
    "GuardrailAuditListener",
    "GuardrailAuditSink",
    "GuardrailDecision",
    "GuardrailDecisionKind",
    "ConfirmationAcceptor",
    "ResumeConfirmation",
    "RuntimeGuardrailAuditRecord",
    "SHELL_TOOL_NAMES",
]
