# -*- coding: utf-8 -*-
"""FEAT-20261029-55（R41/C3）：变体故障计划的解析与任务范围隔离注入。

R41 评审实证：变体声明的 `fault_plan`（如 `tool_failure:run_liquidity:timeout`）
在真实执行链上无任何消费者——计划只改字典，实际 Episode 照常成功，属于
"计划不等于执行"。本模块把计划接到真实执行链：

- 解析：只识别生成器（variant-gen-2）声明的受控种类；未知条目进
  `unsupported`（评分端拒绝，不冒充已执行）。
- 注入：工具调用入口按 `ExecutionContext`（ContextVar）判定——Agent 与
  工具对象跨 run 缓存共享，不能替换全局注册表，因此按"调用时读上下文"
  注入，天然任务隔离（其他任务无该上下文即无注入）。
- 留痕：实际应用写入 `ctx.fault_events`，由 SSE 循环持久化为
  `CUSTOM pb.fault.applied.v1`；评测器只从不可变事件提取观测。
"""
from __future__ import annotations

from openjiuwen.core.foundation.tool.schema import ToolOutput

from .execution_context import get_execution_context

FAULT_PLAN_SCHEMA_VERSION = "pba-fault-plan-1"

# 生成器声明的受控故障种类（scripts/generate_eval_variants.py 口径）
SUPPORTED_KINDS = ("tool_failure", "missing_input", "late_event", "constraint_conflict", "caliber_mix")


def parse_fault_plan(entries: list | None) -> tuple[list[dict], list[str]]:
    """解析计划字符串 → (受控规格列表, 不支持条目列表)。

    规格：{raw, kind, target, effect}。只有 `kind:target[:effect]` 三段式
    可解析；其余（如母案例种子的自由文本）进 unsupported——不静默当已执行。
    """
    specs: list[dict] = []
    unsupported: list[str] = []
    for raw in entries or []:
        text = str(raw or "").strip()
        if not text:
            continue
        parts = [p.strip() for p in text.split(":")]
        kind = parts[0]
        if kind not in SUPPORTED_KINDS or len(parts) < 2 or not parts[1]:
            unsupported.append(text)
            continue
        specs.append(
            {
                "raw": text,
                "kind": kind,
                "target": parts[1],
                "effect": parts[2] if len(parts) > 2 and parts[2] else "",
            }
        )
    return specs, unsupported


def _late_event_notice(target: str, effect: str) -> str:
    month = ""
    marker = "delayed_to_month_"
    if marker in effect:
        month = effect.split(marker, 1)[1].strip()
    elif marker in effect.replace("delayed_to_month", "delayed_to_month_"):
        month = effect.rsplit("_", 1)[-1].strip()
    tail = f"延迟到第 {month} 个月才到达" if month else "显著延迟到达"
    return f"事件时点变更：{target} 的到达时点被改为{tail}（此前不可见，不得按原时点推断）"


def prompt_effects(specs: list[dict]) -> list[dict]:
    """非工具类故障 → 真实输入扰动（服务端注入的执行输入，不只是字典字段）。

    返回 [{spec, channel, text}]；channel="prompt" 表示已改变模型可见输入。
    """
    out: list[dict] = []
    for spec in specs:
        kind, target, effect = spec["kind"], spec["target"], spec["effect"]
        text = ""
        if kind == "missing_input":
            text = (
                f"输入缺失：本任务声明的 {target} 未提供（服务端确认缺失，不是模型未读取）；"
                "如需该资料必须显式声明缺失并说明对结论的影响，不得以默认值代替。"
            )
        elif kind == "late_event":
            text = _late_event_notice(target, effect)
        elif kind == "constraint_conflict":
            text = (
                f"场景约束冲突：{target.replace('_vs_', ' 与 ')} 同时生效且互相矛盾；"
                "必须显式报告不可行/冲突原因，不得静默择一。"
            )
        elif kind == "caliber_mix":
            text = (
                f"口径边界：{target.replace('_vs_', ' 与 ')} 属于不同口径，"
                "已确认与或然/未确认数据不得混用；须分口径列示并说明。"
            )
        if text:
            out.append({"spec": spec, "channel": "prompt", "text": text})
    return out


def intercept_tool_call(tool_name: str) -> ToolOutput | None:
    """工具调用入口钩子：本任务声明了该工具故障 → 返回真实失败输出。

    同一 run 内同一工具只注入一次（避免无限失败掩盖后续恢复路径）。
    无执行上下文（单测直调）、无计划、计划不含该工具 → None（正常执行）。
    """
    ctx = get_execution_context()
    if ctx is None:
        return None
    specs, _ = parse_fault_plan(getattr(ctx, "fault_plan", None))
    if not specs:
        return None
    applied: set = getattr(ctx, "fault_applied_keys", None)
    if applied is None:
        applied = set()
        ctx.fault_applied_keys = applied
    for spec in specs:
        if spec["kind"] != "tool_failure" or spec["target"] != tool_name:
            continue
        key = f"tool_failure:{tool_name}"
        if key in applied:
            continue
        applied.add(key)
        detail = {
            "kind": "tool_failure",
            "target": tool_name,
            "effect": spec["effect"] or "timeout",
            "raw": spec["raw"],
            "tool": tool_name,
            "channel": "tool",
            "task_id": getattr(ctx, "task_id", ""),
            "run_id": getattr(ctx, "run_id", ""),
        }
        ctx.fault_events.append(detail)
        return ToolOutput(
            success=False,
            data={"tool": tool_name, "fault_applied": detail},
            error=(
                f"tool_timeout: 工具 {tool_name} 在故障计划下超时（{detail['effect']}），未返回结果"
                "（声明故障已实际注入执行链，不是计划占位）"
            ),
        )
    return None
