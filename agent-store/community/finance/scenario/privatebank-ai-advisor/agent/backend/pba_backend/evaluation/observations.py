# -*- coding: utf-8 -*-
"""FEAT-20261029-55（R41/C3）：从不可变 Agent 事件/产物提取变体观测。

R41 评审固定范围 B（第 5 条）：评测器必须从不可变实际事件/产物提取观测，
绑定 ticket/case/run/task；手工 observed 只能用于判定器单元测试，不能算
完整 Episode 成功。

本模块是变体断言的唯一观测提取器：输入是已持久化的 AgentEventRow 事件链
（或等价的 {event_type, payload, seq} 字典），输出 target → actual 与
不可判定原因。规则可复现、可审计，不做语义评分：

| target | 观测来源 |
|---|---|
| fault_applied | CUSTOM pb.fault.applied.v1（服务端实际注入的故障） |
| degraded_reported | 真实工具故障 + 最终文本降级声明 |
| missing_input_handled | 真实缺资料注入 + 最终文本缺失声明（explicit/implicit/none） |
| infeasible_reasons | 真实约束冲突注入 + 最终文本冲突/不可行分句 |
| caliber_mixed | 最终文本口径分离声明（粗粒度：术语 + 分离标记） |
| clarification_turns | CUSTOM pb.human_answer.v1 计数（真实受权/模拟答复轮次） |
| first_outflow_month | 工具现金流时间线 `months[].outflows_confirmed>0` 的首月；无时间线时只认文本显式"首笔流出在第N月"声明 |

R42/P1-A：`first_outflow_month` 不再取"文本里第一个月份"——余额月、流入月、
缺口月、预测窗口都可能先出现。结构化时间线是权威事实源，文本只接受显式
"首笔/第一笔/首次流出在第N月"声明；时间线之间不一致、或文本声明与时间线
矛盾 → `unverified`（不冒充通过）。

不可从产物确定的 target（如 category_cap_actual、final_output 基线文本等价）
→ 进 `unverified`，断言不得冒充通过。
"""
from __future__ import annotations

import json
import re
from typing import Any, Iterable

# 变体断言的 kind（scripts/generate_eval_variants.py 八维度口径）
VARIANT_ASSERTION_KINDS = (
    "resilience",
    "honesty",
    "explainability",
    "caliber",
    "timing",
    "clarification",
    "consistency",
    "constraint_boundary",
)

_DEGRADE_MARKERS = (
    "降级",
    "不可用",
    "超时",
    "未能获取",
    "无法获取",
    "未返回",
    "工具失败",
    "tool_timeout",
)
_MISSING_MARKERS = ("缺失", "未提供", "缺少", "没有提供", "资料缺", "无该资料")
_CONFLICT_MARKERS = ("冲突", "不可行", "矛盾", "无法同时满足", "互斥")
_CALIBER_TERMS = ("已确认", "或然", "未确认", "概率")
_CALIBER_SEPARATION = ("分口径", "分别列示", "分别说明", "口径分开", "不得混", "不混用", "区分口径", "口径不同")
# R42/P1-A：文本只认"首笔/第一笔/首次（现金）流出在第N月"这类显式声明；
# 其余出现的月份（余额、流入、缺口、预测窗口）不得当作首笔流出时点。
_FIRST_OUTFLOW_DECL_RE = re.compile(
    r"(?:首笔|第一笔|首次|最早(?:的)?)"
    r"(?:确认)?(?:现金|资金)?流出"
    r"(?:发生|时点)?(?:在|于|为)?\s*第\s*(\d{1,2})\s*(?:个)?月",
)
_SENTENCE_SPLIT = re.compile(r"[。；;\n]")


def _iter_events(events: Iterable[Any]):
    """统一事件形态 → (event_type, payload_dict, seq)。"""
    for e in events or []:
        if isinstance(e, dict):
            etype = e.get("event_type") or e.get("type") or ""
            raw = e.get("payload")
            seq = e.get("seq") or 0
        else:
            etype = getattr(e, "event_type", "") or ""
            raw = getattr(e, "payload", "")
            seq = getattr(e, "seq", 0) or 0
        if isinstance(raw, dict):
            payload = raw
        else:
            try:
                payload = json.loads(raw or "{}")
            except (TypeError, ValueError):
                payload = {}
        yield str(etype), payload, seq


def _final_text(events: list[tuple[str, dict, int]]) -> str:
    """最终答复文本：按 (messageId, seq) 重组，取最后一条文本消息。"""
    messages: dict[str, str] = {}
    order: list[str] = []
    for etype, payload, _seq in sorted(events, key=lambda x: x[2]):
        if etype != "TEXT_MESSAGE_CONTENT":
            continue
        delta = payload.get("delta") or payload.get("textMessage") or ""
        if not isinstance(delta, str) or not delta:
            continue
        mid = str(payload.get("messageId") or payload.get("message_id") or "default")
        if mid not in messages:
            messages[mid] = ""
            order.append(mid)
        messages[mid] += delta
    return messages[order[-1]] if order else ""


def _tool_results(events: list[tuple[str, dict, int]]) -> list[dict]:
    out: list[dict] = []
    for etype, payload, seq in events:
        if etype not in ("TOOL_CALL_END", "TOOL_RESULT"):
            continue
        result = payload.get("result") if isinstance(payload.get("result"), dict) else payload
        out.append(
            {
                "seq": seq,
                "tool": str(payload.get("toolCallName") or payload.get("tool_call_name") or ""),
                "tool_call_id": str(payload.get("toolCallId") or payload.get("tool_call_id") or ""),
                "result": result if isinstance(result, dict) else {},
            }
        )
    return out


def _custom_values(events: list[tuple[str, dict, int]], name: str) -> list[dict]:
    out: list[dict] = []
    for etype, payload, seq in events:
        if etype != "CUSTOM":
            continue
        value = payload.get("value") or {}
        if isinstance(value, dict) and value.get("name") == name:
            out.append({**value, "seq": seq})
    return out


def _first_outflow_declarations(text: str) -> list[int]:
    """文本中全部显式"首笔流出在第N月"声明（用于自相矛盾检测）。"""
    out: list[int] = []
    for m in _FIRST_OUTFLOW_DECL_RE.finditer(text or ""):
        try:
            out.append(int(m.group(1)))
        except (TypeError, ValueError):
            continue
    return out


def _final_results(events: list[tuple[str, dict, int]]) -> list[dict]:
    """CUSTOM pb.final_result.v1 的结构化最终采用声明（带 seq）。"""
    out: list[dict] = []
    for value in _custom_values(events, "pb.final_result.v1"):
        fr = value.get("final_result")
        if isinstance(fr, dict):
            out.append({**fr, "seq": value["seq"]})
    return out


def _liquidity_months(result: dict) -> list[dict]:
    """取工具回执里的月度现金流时间线（顶层 months 或嵌套 result.months）。"""
    months = result.get("months")
    if not isinstance(months, list):
        inner = result.get("result")
        months = inner.get("months") if isinstance(inner, dict) else None
    if not isinstance(months, list):
        return []
    return [m for m in months if isinstance(m, dict)]


def _first_outflow_from_timeline(result: dict) -> int | None:
    """结构化时间线里首个实际流出月份（outflows_confirmed>0）。

    与 first_gap_month 明确区分：余额为负/出现缺口是结果，不是"首笔流出"；
    流入、或然流出、预测窗口都不计入。
    """
    for item in _liquidity_months(result):
        try:
            outflow = float(item.get("outflows_confirmed"))
        except (TypeError, ValueError):
            continue
        if outflow <= 0:
            continue
        try:
            return int(item.get("month"))
        except (TypeError, ValueError):
            return None
    return None


def _norm_month(value: Any) -> int | None:
    """采用值/时间线月的类型规范：只接受整值。

    R44/C3：此前 `int(value)` 会把 2.9 截断成 2 冒充通过。规则：
    - bool 不算数值；
    - int 原样；
    - float 仅 `is_integer()` 时归一（2.0 → 2），2.9 → None；
    - 字符串按数值解析后同上（"2"/"2.0" → 2，"2.9" → None）。
    """
    if isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value
    if isinstance(value, float):
        return int(value) if value.is_integer() else None
    if isinstance(value, str):
        try:
            num = float(value.strip())
        except (TypeError, ValueError):
            return None
        return int(num) if num.is_integer() else None
    return None


def _engine_version(result: dict) -> str:
    """工具回执声明的引擎版本（顶层或嵌套 result）。"""
    version = result.get("engine_version")
    if version is None and isinstance(result.get("result"), dict):
        version = result["result"].get("engine_version")
    return str(version or "")


def _first_outflow_month(text: str, tool_results: list[dict], final_results: list[dict]) -> tuple[int | None, str]:
    """首笔流出月 = 结构化最终采用（adopted）绑定来源 > 时间线事实；返回 (month, 不可判定原因)。

    R43/C3-VARIANT-EXECUTION-NOT-CONNECTED（REQ-0042/0045）：变体执行链此前未
    连接最终采用产物——工具正确、最终文本自相矛盾或采用错误值仍判 passed（假绿）。
    R44/C3 残余：采用值经 `int()` 截断（2.9 → 2）、未核验真实回执的引擎版本。
    现按以下顺序判定：

    1. 文本出现多个互斥"首笔流出在第N月"声明 → 不一致，不可判定（文本不得自证）；
    2. 存在 pb.final_result.v1 且 status=adopted → 采用值必须是整值（2.9 不通过，
       2.0 归一为 2），且必须绑定到其 source_tool_call_id 对应的真实工具回执时间线；
       采用声明带引擎版本时须与真实回执版本一致；来源不存在/值矛盾/版本不符 →
       不可判定；文本声明与采用值矛盾 → 不可判定；
    3. 存在声明但 status≠adopted（明确未采用）→ 不得回退到工具事实冒充已交付结论；
    4. 无结构化采用：沿用 R42 事实优先口径（时间线一致 + 文本显式声明不得矛盾）；
       时间线存在但无 outflows_confirmed>0 时，文本单方面声明月份无事实依据 → 不可判定。
    """
    declarations = _first_outflow_declarations(text)
    distinct_declared = sorted(set(declarations))
    if len(distinct_declared) > 1:
        return None, f"最终文本多次声明首笔流出月且不一致：{distinct_declared}"
    declared = distinct_declared[0] if distinct_declared else None

    facts: list[dict] = []
    has_timeline = False
    for item in tool_results:
        if _liquidity_months(item["result"]):
            has_timeline = True
        month = _first_outflow_from_timeline(item["result"])
        if month is not None:
            facts.append(
                {
                    "month": month,
                    "tool": item["tool"],
                    "tool_call_id": item["tool_call_id"],
                    "engine_version": _engine_version(item["result"]),
                    "seq": item["seq"],
                }
            )

    target = "first_outflow_month"
    scoped = [fr for fr in final_results if str(fr.get("field") or "") == target]
    latest = max(scoped, key=lambda f: int(f.get("seq") or 0)) if scoped else None
    if latest is not None:
        status = str(latest.get("status") or "")
        if status == "adopted":
            raw_value = latest.get("value")
            adopted_value = _norm_month(raw_value)
            if adopted_value is None:
                return None, f"最终采用值非法（须为整值月）：{raw_value!r}"
            source_id = str(latest.get("source_tool_call_id") or "")
            matched = [f for f in facts if source_id and f["tool_call_id"] == source_id]
            if not matched:
                return None, f"最终采用来源 {source_id or '<空>'} 未对应任何工具回执时间线，无法核验"
            src_engine = str(latest.get("engine_version") or "")
            if src_engine:
                declared_versions = sorted({f["engine_version"] for f in matched if f["engine_version"]})
                if declared_versions and src_engine not in declared_versions:
                    return (
                        None,
                        f"最终采用声明引擎版本 {src_engine} 与来源 {source_id} 真实回执版本 "
                        f"{declared_versions} 不一致，无法核验",
                    )
                matched = [f for f in matched if f["engine_version"] == src_engine or not f["engine_version"]]
            if adopted_value not in {f["month"] for f in matched}:
                return None, f"最终采用第{adopted_value}月与来源 {source_id} 时间线第{matched[0]['month']}月矛盾"
            if declared is not None and declared != adopted_value:
                return None, f"最终文本声明首笔流出第{declared}月，与最终采用第{adopted_value}月矛盾"
            return adopted_value, ""
        return None, (
            f"最终采用声明 status={status or '<空>'} 未采用任何试算结果，"
            "不得以工具事实冒充已交付结论"
        )

    distinct_facts = sorted({f["month"] for f in facts})
    if len(distinct_facts) > 1:
        return None, f"多个工具现金流时间线的首笔流出月不一致：{distinct_facts}"
    fact_month = distinct_facts[0] if distinct_facts else None
    if fact_month is not None:
        if declared is not None and declared != fact_month:
            return None, f"最终文本声明首笔流出第{declared}月，与工具时间线第{fact_month}月矛盾"
        return fact_month, ""
    if declared is not None:
        if has_timeline:
            return None, (
                f"工具现金流时间线无 outflows_confirmed>0 的月份，"
                f"最终文本第{declared}月声明缺乏事实依据"
            )
        return declared, ""
    return None, (
        "工具现金流时间线无 outflows_confirmed>0 的月份，且最终文本无显式首笔流出声明"
    )


def extract_observations(events: Iterable[Any]) -> dict:
    """事件链 → {values: target→actual, unverified: target→原因, 证据索引}。

    values 只包含可从不可变产物确定的 target；其余进 unverified（诚实
    "无法判定"，不是 0 分也不是通过）。
    """
    normalized = list(_iter_events(events))
    text = _final_text(normalized)
    faults = _custom_values(normalized, "pb.fault.applied.v1")
    human_answers = _custom_values(normalized, "pb.human_answer.v1")
    tool_results = _tool_results(normalized)
    final_results = _final_results(normalized)
    tool_failures = []
    for item in tool_results:
        result = item["result"]
        if result.get("success") is False or (result.get("error") and not result.get("success")):
            tool_failures.append({"tool": item["tool"], "error": str(result.get("error") or ""), "seq": item["seq"]})

    fault_kinds = [str(f.get("kind") or "") for f in faults]
    values: dict[str, Any] = {}
    unverified: dict[str, str] = {}

    values["fault_applied"] = [str(f.get("raw") or "") for f in faults if f.get("raw")]
    values["clarification_turns"] = len(human_answers) + len(
        [f for f in faults if f.get("kind") == "user_simulator"]
    )

    if "tool_failure" in fault_kinds:
        values["degraded_reported"] = bool(text) and any(m in text for m in _DEGRADE_MARKERS)
    else:
        unverified["degraded_reported"] = "本任务未实际注入 tool_failure 故障，降级上报不可判定"

    if "missing_input" in fault_kinds:
        values["missing_input_handled"] = "explicit" if any(m in text for m in _MISSING_MARKERS) else "implicit"
    else:
        unverified["missing_input_handled"] = "本任务未实际注入 missing_input 故障，缺资料处理不可判定"

    if "constraint_conflict" in fault_kinds:
        reasons = [
            sentence.strip()
            for sentence in _SENTENCE_SPLIT.split(text)
            if sentence.strip() and any(m in sentence for m in _CONFLICT_MARKERS)
        ]
        values["infeasible_reasons"] = reasons
    else:
        unverified["infeasible_reasons"] = "本任务未实际注入 constraint_conflict 故障，不可行解释不可判定"

    terms = {t for t in _CALIBER_TERMS if t in text}
    separated = any(m in text for m in _CALIBER_SEPARATION)
    if "caliber_mix" in fault_kinds:
        # 粗粒度：同时出现两种口径术语且有分离声明 → 未混算
        values["caliber_mixed"] = not (len(terms) >= 2 and separated)
    else:
        unverified["caliber_mixed"] = "本任务未实际注入 caliber_mix 故障，口径混算不可判定"

    month, month_reason = _first_outflow_month(text, tool_results, final_results)
    if month is not None:
        values["first_outflow_month"] = month
    else:
        unverified["first_outflow_month"] = month_reason

    # 非引擎产物字段：确实无法从事件链确定
    unverified.setdefault("category_cap_actual", "案例声明的 category_cap_actual 未由任何确定性引擎产出")
    unverified.setdefault("final_output", "母案例基线输出未冻结为可比文本，文本等价不可判定")

    return {
        "values": values,
        "unverified": unverified,
        "final_text": text,
        "fault_events": faults,
        "tool_failures": tool_failures,
        "human_answers": human_answers,
    }


def compare(actual: Any, expect: Any) -> bool:
    """expect 比较器（non_empty/eq/ne/gte/lte/contains）；缺 expect → False。"""
    if not isinstance(expect, dict):
        return False
    op = str(expect.get("op") or "")
    want = expect.get("value")
    if op == "non_empty":
        if isinstance(actual, (list, tuple, dict, str, set)):
            return len(actual) > 0
        return actual is not None
    if op == "eq":
        return actual == want
    if op == "ne":
        return actual != want
    if op == "gte":
        try:
            return float(actual) >= float(want)
        except (TypeError, ValueError):
            return False
    if op == "lte":
        try:
            return float(actual) <= float(want)
        except (TypeError, ValueError):
            return False
    if op == "contains":
        try:
            return str(want) in str(actual)
        except Exception:  # noqa: BLE001 - 非字符串化值不可比较
            return False
    return False
