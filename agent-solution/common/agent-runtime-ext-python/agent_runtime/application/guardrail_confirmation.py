# coding: utf-8

"""护栏确认的手动剥离与受理（Feat-DFX-003b，§4.6，应用层）。

A2A 的公开恢复入口只受理「恢复继续」与「取消并结束」两种恢复输入，客户端
把确认载荷放进自定义恢复键时，执行器会按未知键**静默丢键**（§2.1 C11）——
框架不认识自定义键，丢键是框架行为，不是配置错误。本件在编排器（``Task
Orchestrator``，§4.4.5）把恢复输入传给框架之前，从最后一条用户消息里把确认
载荷手动剥离、校验、交给护栏受理件，并把清洗后的内容替换回请求/恢复输入。

## 本件只做「识别、剥除与三条来路校验」

动作判定归护栏侧（出站适配层的确认受理件，对应上游
``PermissionConfirmResume``），动作集合演进不触及 runtime 应用层
（``CL-fa945b4e1455``：「允许与拒绝的语义由中断发起方受理」）。本件不解析
动作词、不判断允许/拒绝/取消的语义，只：

- **剥除**（§4.6.3）：只在最后一条用户消息的数据片段里找键
  ``guardrail_confirm``，剥除所有找到的片段（不遇首份即停，T57），返回清洗后
  的片段与文本；
- **三条来路校验**（§4.6.2）：须是续接请求；目标调用在 Task 存储的待决清单
  内；挂起的须是权限确认。任一不满足则不受理，只记警告、不抛错、不向客户端
  发帧（客户端只看见无变化的恢复语义）。

受理成功时（§4.6.3），最后一条用户消息里内容恰为所受理动作名（去空白、小写
化后比对）的文本片段一并清除——真客户端每次发「占位文本片段（动作名）加
guardrail_confirm 数据片段」，要求确认后不进入模型（T91）。

## 文本通道的显式封堵

SDK 客户端发空文本，不依赖本件；不接 SDK 的通用客户端可能把确认 JSON 直接
当文本发——受理件在剥除数据片段之外，还把整段恰为 JSON 对象且含
approved/persist_allow/auto_confirm/cancel 任一键的文本置空并记警告
（§4.6.6）。``close_text_channel`` 仅在护栏启用时置真（未启用时不挂本件，
无警告、无零开销）。
"""
from __future__ import annotations

import json
import logging
from dataclasses import asdict, dataclass
from typing import Any, Mapping, Optional, Sequence, Tuple

from agent_runtime.domain.message_part import KIND_DATA, KIND_TEXT
from agent_runtime.ports.guardrail import (
    INTERRUPT_KIND_TOOL_PERMISSION_ASK,
    ConfirmationAcceptor,
    HandoffOutcome,
)

_logger = logging.getLogger(__name__)

#: 客户端携带确认载荷的键（自定义恢复键，§2.1 C11）。
CONFIRM_KEY = "guardrail_confirm"

#: 文本通道封堵时判「确认 JSON」的键集合（§4.6.6）：整段恰为 JSON 对象且含
#: 任一键即视为客户端把确认 JSON 直接当文本发。
_CONFIRM_TEXT_KEYS = ("approved", "persist_allow", "auto_confirm", "cancel")

#: U+0020 及以下的空白字符集（与受理件同一字符集，用于占位文本比对）。
_WS_LE_U0020 = "".join(chr(code) for code in range(0x21))


def _trim(text: str) -> str:
    """按 U+0020 字符集去首尾空白（区别于 ``str.strip()`` 的 Unicode 空白）。"""
    return text.strip(_WS_LE_U0020)


def _is_data_fragment(fragment: Mapping[str, Any]) -> bool:
    return (
        fragment.get("kind") == KIND_DATA
        and isinstance(fragment.get("data"), Mapping)
    )


def _is_text_fragment(fragment: Mapping[str, Any]) -> bool:
    return fragment.get("kind") == KIND_TEXT


def _text_of(fragment: Mapping[str, Any]) -> str:
    value = fragment.get("text")
    return value if isinstance(value, str) else ""


def _is_placeholder_text(fragment: Mapping[str, Any], action: str) -> bool:
    """内容恰为所受理动作名的文本片段（受理成功时清除的占位文本，T91）。"""
    return _is_text_fragment(fragment) and _trim(_text_of(fragment)).lower() == action


def _guardrail_confirm_of(fragment: Mapping[str, Any]) -> Optional[Mapping[str, Any]]:
    """数据片段里 ``guardrail_confirm`` 的值（没有返回 ``None``）。"""
    if not _is_data_fragment(fragment):
        return None
    data = fragment["data"]
    confirm = data.get(CONFIRM_KEY)
    return confirm if isinstance(confirm, Mapping) else None


def is_confirm_fragment(fragment: Mapping[str, Any]) -> bool:
    """片段是不是确认载荷片段（§4.6.3）：数据片段里 ``guardrail_confirm`` 的值是映射。

    ``apply`` 对最后一条用户消息的剥除与编排层对其余消息的剥除共用这一条判据，
    两处认的是同一种片段。
    """
    return _guardrail_confirm_of(fragment) is not None


def _is_confirm_like_json(text: str) -> bool:
    """整段（去首尾空白后）恰为 JSON 对象且含确认键任一个（§4.6.6）。"""
    if not isinstance(text, str):
        return False
    stripped = text.strip()
    if not stripped or not (stripped.startswith("{") and stripped.endswith("}")):
        return False
    try:
        parsed = json.loads(stripped)
    except (ValueError, TypeError):
        return False
    return isinstance(parsed, dict) and any(key in parsed for key in _CONFIRM_TEXT_KEYS)


@dataclass(frozen=True)
class HandoffResult:
    """``apply`` 的产出（§2.3.1）：清洗后的最后一条用户消息文本与片段、受理结局、
    交给框架的确认终局映射。

    ``confirmations`` 以 ``toolCallId`` 为键、值为该调用的恢复输入映射
    （``approved``/``feedback``/``cancel``，受理件已归一、转为映射形式供编排器
    原样传给框架，§4.6.5）；编排器把它作为恢复输入的待决确认传给框架。不受理
    时为空。
    """

    text: str
    parts: Tuple[Mapping[str, Any], ...]
    outcome: HandoffOutcome
    confirmations: Mapping[str, Mapping[str, Any]]


class GuardrailConfirmationHandoff:
    """确认的手动剥离与受理（§4.6.4 的装配点）。

    ``acceptor`` 缺省为 ``None``：只剥除、不受理（发现载荷时记警告，警告不含
    载荷内容），用于护栏启用但客户端确认链未接的场景。``close_text_channel``
    仅在护栏启用时置真（§4.6.6）。
    """

    def __init__(
        self,
        acceptor: Optional[ConfirmationAcceptor] = None,
        *,
        close_text_channel: bool = False,
    ) -> None:
        self._acceptor = acceptor
        self._close_text_channel = close_text_channel

    @property
    def accepting(self) -> bool:
        """是否挂受理件（挂上才受理；缺省只剥除，§4.6.4）。"""
        return self._acceptor is not None

    def apply(
        self,
        *,
        text: str,
        parts: Sequence[Mapping[str, Any]],
        is_resume: bool,
        pending: Mapping[str, str],
    ) -> HandoffResult:
        """剥离最后一条用户消息里的确认载荷并校验受理（纯函数，不碰存储与协议库）。

        ``parts`` 为最后一条用户消息的全部片段（文本+数据）的映射形式；
        ``pending`` 为 Task 存储里的待决中断清单 ``{toolCallId: 中断种类}``；
        ``is_resume`` 区分公开恢复入口（真）与非续接请求（假，只剥除）。
        """
        parts = tuple(parts)
        confirms = [c for c in (_guardrail_confirm_of(f) for f in parts) if c is not None]
        # 剥除所有找到的 guardrail_confirm 片段（不遇首份即停，T57）。
        parts_without_confirms = tuple(f for f in parts if not is_confirm_fragment(f))

        confirmations: Mapping[str, Mapping[str, Any]] = {}
        outcome = HandoffOutcome.NONE
        placeholder_action: Optional[str] = None

        if len(confirms) > 1:
            # 一份消息里多于一条确认载荷是非法输入：一律不受理，仍把全部片段剥除。
            _logger.warning("护栏确认：一条消息里出现多于一份确认载荷，一律不受理（只剥除）")
        elif len(confirms) == 1:
            if self._acceptor is None:
                # 缺省不挂受理件：只剥除、不受理，发现载荷记警告（不含载荷内容）。
                _logger.warning("护栏确认：发现确认载荷但未挂受理件，只剥除不受理")
            else:
                confirmations, outcome, placeholder_action = self._validate_and_accept(
                    neutral=confirms[0], is_resume=is_resume, pending=pending
                )

        # 占位文本：受理成功时清除内容恰为所受理动作名的文本片段（T91）。
        if placeholder_action is not None:
            final_parts = tuple(
                f
                for f in parts_without_confirms
                if not _is_placeholder_text(f, placeholder_action)
            )
        else:
            final_parts = parts_without_confirms

        # 文本通道的显式封堵（§4.6.6，仅护栏启用时）。
        cleaned_text = self.seal_text(text)

        return HandoffResult(
            text=cleaned_text,
            parts=final_parts,
            outcome=outcome,
            confirmations=confirmations,
        )

    def seal_text(self, text: str) -> str:
        """文本通道封堵（§4.6.6）：护栏启用且文本整段恰为确认 JSON 时置空并记警告，否则原样返回。

        最后一条用户消息的正文与续接块的 `user_supplement` **用同一条规则**：只清前者时，续接轮
        交给框架的恰是后者，形如确认的 JSON 照样被框架当恢复应答消费，客户端以纯文本就能打开
        `auto_confirm`。沿革见台账 NAR-0486。
        """
        if self._close_text_channel and _is_confirm_like_json(text):
            _logger.warning("护栏确认：文本通道封堵——文本恰为确认 JSON，置空并记警告")
            return ""
        return text

    def _validate_and_accept(
        self, *, neutral: Mapping[str, Any], is_resume: bool, pending: Mapping[str, str]
    ) -> Tuple[Mapping[str, Mapping[str, Any]], HandoffOutcome, Optional[str]]:
        """三条来路校验 + 受理件判定（§4.6.2/§4.6.3）。

        返回 ``(confirmations, outcome, placeholder_action)``；校验不过时返回
        ``({}, NONE, None)`` 并记警告（只描述发生了什么，不内嵌载荷内容）。
        """
        if not is_resume:
            _logger.warning("护栏确认：非续接请求携带确认载荷，不受理（只剥除）")
            return {}, HandoffOutcome.NONE, None
        if not isinstance(neutral, Mapping):
            _logger.warning("护栏确认：确认载荷不是映射，不受理（只剥除）")
            return {}, HandoffOutcome.NONE, None

        id_raw = neutral.get("tool_call_id")
        tool_call_id = _trim(id_raw) if isinstance(id_raw, str) else ""
        if not tool_call_id or tool_call_id not in pending:
            _logger.warning(
                "护栏确认：确认载荷的工具调用标识不在待决清单内，不受理（标识=%s）",
                tool_call_id or "<空>",
            )
            return {}, HandoffOutcome.NONE, None
        if pending.get(tool_call_id) != INTERRUPT_KIND_TOOL_PERMISSION_ASK:
            _logger.warning(
                "护栏确认：目标调用的待决种类不是权限确认，不受理（标识=%s）",
                tool_call_id,
            )
            return {}, HandoffOutcome.NONE, None

        accepted = self._acceptor.accept(neutral)
        if not accepted:
            _logger.warning(
                "护栏确认：受理件判定载荷不适用，不受理（标识=%s）", tool_call_id
            )
            return {}, HandoffOutcome.NONE, None

        first = next(iter(accepted.values()))
        placeholder_action = (
            "cancel" if first.cancel else ("allow" if first.approved else "reject")
        )
        outcome = HandoffOutcome.CANCELLED if first.cancel else HandoffOutcome.RESUMED
        # 恢复输入映射形式（approved/feedback/cancel）供编排器原样传给框架。
        confirmations = {tool_id: asdict(conf) for tool_id, conf in accepted.items()}
        return confirmations, outcome, placeholder_action


__all__ = [
    "CONFIRM_KEY",
    "GuardrailConfirmationHandoff",
    "HandoffOutcome",
    "HandoffResult",
    "is_confirm_fragment",
]
