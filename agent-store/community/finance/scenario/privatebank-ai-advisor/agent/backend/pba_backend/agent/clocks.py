# -*- coding: utf-8 -*-
"""四时钟管理（REQ-0072）：transport / meaningful_progress / human_wait / absolute budget。

- transport_idle：任何合法传输事件/心跳重置；不代表业务进展。
- meaningful_progress_idle：仅可信新阶段/工作量/工具真实进度/新产物重置；心跳与重放不重置。
- human_wait：等待有权人工时暂停相应业务空闲钟。
- absolute safety budget：墙钟/token/工具次数独立累计，有进展也不可绕过。
"""
from __future__ import annotations

import time
from dataclasses import dataclass, field

# 演示默认（非银行 SLO，规格§15.3）
DEFAULTS = {
    "transport_idle_warn_s": 30.0,
    "meaningful_progress_warn_s": 60.0,
    "meaningful_progress_pause_s": 120.0,
    "absolute_budget_s": 600.0,
    "max_tool_calls": 50,
}


@dataclass
class Clocks:
    transport_last: float = field(default_factory=time.monotonic)
    progress_last: float = field(default_factory=time.monotonic)
    human_wait_started: float | None = None  # None=未在人工等待
    human_wait_accum_s: float = 0.0
    absolute_start: float = field(default_factory=time.monotonic)
    tool_calls: int = 0
    paused: bool = False

    def touch_transport(self) -> None:
        """传输事件/心跳：只重置传输钟，不续业务钟（REQ-0072）。"""
        self.transport_last = time.monotonic()

    def touch_progress(self) -> None:
        """有效业务进度：新阶段/新工作量/工具真实进度/新产物。重放与心跳不得调用。"""
        self.progress_last = time.monotonic()

    def enter_human_wait(self) -> None:
        if self.human_wait_started is None:
            self.human_wait_started = time.monotonic()

    def exit_human_wait(self) -> None:
        if self.human_wait_started is not None:
            self.human_wait_accum_s += time.monotonic() - self.human_wait_started
            self.human_wait_started = None
        # 人工等待结束后业务钟从当下重新计（等待期不贡献业务空闲）
        self.progress_last = time.monotonic()

    def exit_human_wait_progress_only(self) -> None:
        """R31/HUMAN-WAIT-HANDSHAKE：模型 token 不解除人工等待语义。

        收到模型有效进度时业务钟恢复计秒（progress_idle 从当下起算，
        模型等待后产出的分析文本计入业务进度），但等待状态保持——
        human_waiting 仍为 True，等待期继续累计；只有交互层
        （答复/取消/失效）调用 exit_human_wait 才真正解除。
        """
        self.progress_last = time.monotonic()

    def count_tool_call(self) -> None:
        self.tool_calls += 1

    def transport_idle_s(self) -> float:
        return time.monotonic() - self.transport_last

    def progress_idle_s(self) -> float:
        """业务空闲：人工等待期间该钟暂停（E06）。"""
        if self.human_wait_started is not None:
            return self.progress_last and (self.human_wait_started - self.progress_last) or 0.0
        return time.monotonic() - self.progress_last

    def absolute_s(self) -> float:
        return time.monotonic() - self.absolute_start

    def status(self) -> dict:
        return {
            "transport_idle_s": round(self.transport_idle_s(), 3),
            "meaningful_progress_idle_s": round(self.progress_idle_s(), 3),
            "human_waiting": self.human_wait_started is not None,
            "human_wait_accum_s": round(self.human_wait_accum_s, 3),
            "absolute_elapsed_s": round(self.absolute_s(), 3),
            "tool_calls": self.tool_calls,
        }

    def evaluate(self) -> dict:
        """评级：ok / warn / pause。absolute 超限优先（有进展也阻断）。"""
        d = DEFAULTS
        if self.absolute_s() > d["absolute_budget_s"]:
            return {"level": "stop", "reason": "absolute_budget_exceeded", **self.status()}
        if self.tool_calls > d["max_tool_calls"]:
            return {"level": "stop", "reason": "tool_calls_exceeded", **self.status()}
        pi = self.progress_idle_s()
        if pi > d["meaningful_progress_pause_s"]:
            return {"level": "pause", "reason": "meaningful_progress_idle_exceeded", **self.status()}
        if pi > d["meaningful_progress_warn_s"]:
            return {"level": "warn", "reason": "meaningful_progress_idle_warning", **self.status()}
        if self.transport_idle_s() > d["transport_idle_warn_s"]:
            return {"level": "reconnect", "reason": "transport_idle", **self.status()}
        return {"level": "ok", "reason": "", **self.status()}
