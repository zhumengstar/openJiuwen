# coding: utf-8

"""自定义 REST 同步信封的基础形态（Feat-Func-022b §4.7、§8.1）。

路由层的回落与参考通道共用这一份，避免两处各写一遍后漂移。

- 成功、取消、执行中：`{"success": true, "answer": …}`，与存量逐字节一致
  （取消与执行中态的 `success` 保持真，用户裁定、登记在册；要分辨用带状态位的通道）
- 中断：`{"success": true, "answer": …, "message": …}`，交互载荷带 `items` 时
  （批量等待点、远端批次成员等输入）末位再加 `items`；其余非空交互映射末位加 `_interrupt`，
  保留审批参数及续接锚点。没有提示时不加 `message`，但仍保留存在的结构化交互值——
  **对存量的有意偏离**：存量在中断时只给两键，中断正文进不到调用方；用户裁定这是缺陷、
  新版本修正。中断和失败互斥：失败追加 `error`，中断追加存在的 `message`、`items` 或
  `_interrupt`。`state` 不进默认信封——那是 `sync_state_fields` 的职责，有意放在通道开关之后。
- 执行失败：`{"success": false, "answer": …, "error": …}`——**对存量的有意偏离**：
  存量在执行失败时仍返回 `success: true`，用户裁定这是缺陷、新版本修正。`answer` 仍按
  三来源规则取值（失败前已有终答则保留，与存量同形）；`error` 位与流式失败帧的 `error`
  位同源：取错误块自带的文案（适配件产出）；没有错误块、只有异常时取固定文案，异常原文
  只进日志。

沿革见台账 NAR-0183。
"""
from __future__ import annotations

from collections.abc import Mapping
from typing import Any

from agent_runtime.adapters.inbound.rest.channel import SyncOutcome
from agent_runtime.domain.task.state_machine import TaskState

#: 失败但没有错误块可引用时上 wire 的固定文案，与 A2A 侧 `INTERNAL_ERROR_MESSAGE` 同一取值。
INTERNAL_ERROR_MESSAGE = "Internal error"


def legacy_sync_envelope(outcome: SyncOutcome) -> dict[str, Any]:
    """同步结果 → 基础信封。键序：`success`、`answer`、（失败时）`error` 或（中断时）`message`，
    中断的结构化字段由 `wait_payload_fields` 添加：批量 items 或单个 _interrupt。

    失败与中断互斥，故 error 与 message、items、_interrupt 不同时出现。
    """
    body: dict[str, Any] = {"success": not outcome.failed, "answer": outcome.answer}
    if outcome.failed:
        body["error"] = outcome.error_message
    elif outcome.state is TaskState.INPUT_REQUIRED:
        # **中断正文进默认信封**（用户裁定的缺陷修正）：同一份内容，存量流式路径给
        # （`interrupt_start` 事件带正文）、同步路径不给；上游同步响应是
        # `{result, conversation_id}`，`result` 带 events，不会丢。缺了它调用方拿不到智能体的
        # 反问，也分不清「已完成」与「在等你回话」。
        #
        # **正文为空时不加这个键**：空 `message` 与没有 `message` 在调用方那里含义相同，
        # 而多出一个空键会让「有没有中断」需要判空而不是判在不在。沿革见台账 NAR-0184。
        if outcome.interrupt_message:
            body["message"] = outcome.interrupt_message
        body.update(wait_payload_fields(outcome.interrupt))
    return body


def wait_payload_fields(interrupt: Any) -> dict[str, Any]:
    """等待点的最终客户端载荷：批量沿用 items，单个保留完整 _interrupt。

    提示文字不是交互值的替代品；工具参数及续接锚点不能在默认通道丢失。
    值已由入口按 Task 的 wire 规则规范化，本层只决定宿主信封的字段位置。
    """
    items = batch_wait_items(interrupt)
    if items is not None:
        return {"items": items}
    if isinstance(interrupt, Mapping) and interrupt:
        return {"_interrupt": dict(interrupt)}
    return {}


def batch_wait_items(interrupt: Any) -> list[Any] | None:
    """交互载荷里的交互项列表；不带 `items`（单个交互项、没有载荷）时返回 None。

    带 `items` 的有两种：多个中断合成的批量信封，以及编排层为远端批次等输入成员写的信封（一个成员也带）。
    """
    items = interrupt.get("items") if isinstance(interrupt, Mapping) else None
    return list(items) if isinstance(items, (list, tuple)) else None
