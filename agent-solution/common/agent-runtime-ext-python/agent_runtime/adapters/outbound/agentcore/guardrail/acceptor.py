# coding: utf-8

"""确认受理件（Feat-DFX-003b，§4.6.3，对应上游 ``PermissionConfirmResume``）。

应用层的 ``GuardrailConfirmationHandoff`` 只做识别、剥除与三条来路校验；动作
判定归护栏侧（本件），动作集合演进不触及 runtime 应用层（``CL-fa945b4e1455``：
「允许与拒绝的语义由中断发起方受理」）。

本件把剥除出来的**中立映射**（看不到请求对象）识别为恢复输入：

- ``action`` 去空白、小写化后须属于 ``GUARDRAIL_CONFIRM_ACTIONS``，否则不适用；
- ``tool_call_id`` 去空白后须非空，否则不适用；
- ``allow`` 产出 ``approved=True``；``reject`` 产出 ``approved=False``；
  ``cancel`` 产出 ``approved=False`` 且 ``cancel=True``；
- ``feedback`` 按 U+0020 字符集去首尾空白（**不用默认的 ``str.strip()``**——它
  还会去全角空格等 Unicode 空白），不截断；全空白视同未给：取消落到上游缺省
  话术，拒绝与允许落空串（T94 钉住）；
- 归一：产出的恢复输入只含 ``approved``、``feedback``、``cancel`` 三项，
  ``auto_confirm`` 与 ``persist_allow`` 恒为默认假（不进结果，T59 钉住）。

无状态，可被并发调用（同一会话上两份确认并发到达，入口按 Task 状态判续跑）。
"""
from __future__ import annotations

from typing import Any, Mapping, Optional

from agent_runtime.ports.guardrail import GUARDRAIL_CONFIRM_ACTIONS, ResumeConfirmation

#: 上游缺省取消话术（``PermissionConfirmResume`` 的常量）：取消未给原因（含
#: 全空白）时取它。拒绝未给原因不填缺省——由框架给缺省
#: ``[PERMISSION_REJECTED] User rejected the request.``（§4.6.3）。
CANCELLED_DEFAULT_TEXT = "[PERMISSION_CANCELLED] The user cancelled this task."

#: U+0020 及以下的可打印/控制空白字符集（上游 ``trim()`` 的空白集合）。
#: 全角空格（U+3000）等 Unicode 空白**不**在此集合内，故被保留（T94）。
_WS_LE_U0020 = "".join(chr(code) for code in range(0x21))


def _trim(text: str) -> str:
    """按 U+0020 字符集去首尾空白（区别于 ``str.strip()`` 的 Unicode 空白）。"""
    return text.strip(_WS_LE_U0020)


class PermissionConfirmAcceptor:
    """确认受理件：中立映射 → 以工具调用标识为键的恢复输入（§4.6.3）。

    ``accept`` 返回 ``{tool_call_id: ResumeConfirmation}``；不适用（动作未知、
    缺工具调用标识、动作/标识空白）返回 ``None``。
    """

    @staticmethod
    def accept(payload: Mapping[str, Any]) -> Optional[Mapping[str, ResumeConfirmation]]:
        if not isinstance(payload, Mapping):
            return None

        action_raw = payload.get("action")
        if not isinstance(action_raw, str):
            return None
        action = _trim(action_raw).lower()
        if action not in GUARDRAIL_CONFIRM_ACTIONS:
            return None

        id_raw = payload.get("tool_call_id")
        if not isinstance(id_raw, str):
            return None
        tool_call_id = _trim(id_raw)
        if not tool_call_id:
            return None

        feedback_raw = payload.get("feedback")
        feedback = _trim(feedback_raw) if isinstance(feedback_raw, str) else ""

        if action == "cancel":
            # 全空白（trim 后空）视同未给，落到上游缺省话术；非空白原样保留。
            feedback = feedback if feedback else CANCELLED_DEFAULT_TEXT
            confirmation = ResumeConfirmation(
                approved=False, feedback=feedback, cancel=True
            )
        elif action == "reject":
            # 拒绝未给原因落空串，由框架给缺省。
            confirmation = ResumeConfirmation(
                approved=False, feedback=feedback, cancel=False
            )
        else:  # allow
            confirmation = ResumeConfirmation(
                approved=True, feedback=feedback, cancel=False
            )

        return {tool_call_id: confirmation}


__all__ = [
    "CANCELLED_DEFAULT_TEXT",
    "PermissionConfirmAcceptor",
]
