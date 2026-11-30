# coding: utf-8

"""能力判定按契约、不按属性探测的判据（依赖倒置）。

## 这组判据防的是什么

`@runtime_checkable` 协议的 `isinstance` **只查成员存不存在**，不看它是不是方法、
签名对不对。实测两例都为真：

    class BogusRunner:  claim_callback = "我不是方法，只是个字符串"
    isinstance(BogusRunner(), CallbackBackfiller)   -> True

    class BogusSink:
        can_backfill_callback = True
        def accept_push_callback(self): return True   # 少两个参数
    isinstance(BogusSink(), CallbackSink)            -> True

而这个布尔位驱动 `push_capability_enabled`，后者驱动 Agent Card 的 `pushNotifications`
能力位与回调接收入口——**「对客户端声称支持完成回调」这件事，其判据是「有没有一个叫
这个名字的属性」**。

端口 `agent_runtime/ports/callback.py:55-57` 自己把属性探测写成了它要根除的缺陷：
「写进契约之后，『有没有这个能力』**由类型回答，不由探测回答**」。
把能力写进协议之后仍用 `isinstance` 判，回答它的还是探测。

## 顺带修掉的一处更深的洞

`bootstrap/contract_check.py` 的签名比对里有一句 `if not callable(got): return None`——
**协议要求可调用、实现方给了非可调用对象时判为「无问题」**。于是「用字符串冒充方法」
连装配期的 `require()` 这道门也能过，而它是四个注入物的第一道门。

## 每条判据怎样会失败

- 判定退回 `isinstance` → 第一、二条读到冒牌货被认下
- 非可调用成员重新被放行 → 第三条读到 `require()` 不抛
- 装配根的能力位改回属性探测 → 第四条读到卡片对客户端声称支持回调
"""
from __future__ import annotations

import pytest

from agent_runtime.bootstrap.contract_check import ContractViolation, require
from agent_runtime.ports.callback import CallbackBackfiller, CallbackSink
from agent_runtime.ports.contract import satisfies


class _StringPretendingToBeAMethod:
    """把方法位置放了一个字符串——`isinstance` 认它。"""

    claim_callback = "我不是方法，只是个字符串"


class _WrongSignature:
    """成员齐全但少两个参数——`isinstance` 也认它。"""

    can_backfill_callback = True

    @staticmethod
    def accept_push_callback():  # noqa: ANN201  故意少两个参数
        return True


def test_a_string_cannot_pretend_to_be_a_method() -> None:
    """字符串冒充方法时，契约判定不认——而 `isinstance` 认。

    **两个断言都要在**：只断言契约判定为假，测不出它与 `isinstance` 有何不同；
    先钉住「`isinstance` 确实会认」，这条判据才说明了它防的是什么。

    **这条判据能失败**：把判定退回 `isinstance` 立刻转红。
    """
    probe = _StringPretendingToBeAMethod()

    assert isinstance(probe, CallbackBackfiller), "前提不成立：本替身本应能骗过 isinstance"
    assert not satisfies(probe, CallbackBackfiller)


def test_a_wrong_signature_cannot_pass_as_the_capability() -> None:
    """签名不符时，契约判定不认——而 `isinstance` 认。

    签名不符的后果多是**静默失效**：调用当场抛而异常被上层吞，
    或方法不是协程于是副作用从不发生——两种情形下请求都照样成功返回。

    **这条判据能失败**：把判定退回 `isinstance` 立刻转红。
    """
    probe = _WrongSignature()

    assert isinstance(probe, CallbackSink), "前提不成立：本替身本应能骗过 isinstance"
    assert not satisfies(probe, CallbackSink)


def test_assembly_time_check_rejects_a_non_callable_member() -> None:
    """装配期那道门也拦得住「用字符串冒充方法」。

    此前签名比对里有一句「取到的不可调用就返回无问题」，于是这类注入物
    连 `require()` 都能过——而它是四个注入物的第一道门。

    **这条判据能失败**：把那一支改回返回「无问题」立刻转红。
    """
    with pytest.raises(ContractViolation) as detail:
        require(_StringPretendingToBeAMethod(), CallbackBackfiller, param="batch_runner")

    assert "claim_callback" in str(detail.value)


def test_the_orchestrator_declares_the_callback_sink_port() -> None:
    """编排器**显式声明**它实现的回调入口契约——按方法解析顺序判。

    此前它满足该协议纯靠鸭型：`application/serve.py` 不 import `ports.callback`，
    于是「谁实现了这份契约」这件事在代码里没有任何一处写着。
    换实现时也没有东西能告诉你要满足什么。

    **不用 `issubclass` 判**：该协议可运行时检查，`issubclass` 走结构化判定——
    只要有同名同签名的成员就为真，继承声明删不删读数一样（本会话已因此让一发变异逃过）。

    **这条判据能失败**：去掉继承声明立刻转红。
    """
    from agent_runtime.application.serve import ServeOrchestrator  # noqa: PLC0415

    assert CallbackSink in ServeOrchestrator.__mro__, (
        f"编排器没有显式声明回调入口契约，方法解析顺序是 {ServeOrchestrator.__mro__}"
    )
