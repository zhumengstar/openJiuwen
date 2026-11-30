# -*- coding: utf-8 -*-
"""12 个月流动性引擎（REQ-0026—0028）。

- 月度现金流时间轴（REQ-0026）：confirmed / probable 分列；每笔现金流可逐项追溯；
  缺失输入不按 0 假装确定（probable 事件带发生概率与来源）。
- 口径分离（REQ-0027）：`cashflow_12m`（现金流压力覆盖率）与 `asset_haircut`（资产变现折扣覆盖率）
  分开计算、命名、给分母；分母为 0 → "not_applicable"，不输出伪数值。
- E01 断言：期初现金100，第2月刚性支出80+资本调用60 → 第2月末余额 100−80−60=−40，
  缺口=40；第3月的可能赎回不能消除已到期缺口（不跨月抵扣）。
- 迟到/修订事件（REQ-0027）：现金流事件可携带 revision，历史月末余额不重写，
  修订以事件流追加并给出修订后口径。
- 预警状态机（REQ-0028）：open→acknowledged→assigned→action_in_progress→pending_verification→closed，
  reopened / false_positive 需理由；非法跳跃拒绝；无责任人/无验证不能静默关单。
"""
from __future__ import annotations

from dataclasses import dataclass, field
from datetime import date

ENGINE_VERSION = "liquidity-2"

# G06/R38-W3：输入参数域校验异常（非有限数拒绝计算，不产生伪结果）


class LiquidityInputError(ValueError):
    """流动性输入参数非法（NaN/±Inf 等非有限数，REQ-0026/0028/0069，G06）。"""


def validate_liquidity_inputs(req: "LiquidityRequest") -> None:
    """R38/W3：非有限数 fail-closed——NaN/±Inf 直接拒绝，不转 0 冒充合法结果。

    合法 0 不误伤（0 是合法期初现金/缺口阈值）；事件金额/概率与
    可变现资产 amount/haircut 同校验。
    """
    import math

    errors: list[str] = []
    if not math.isfinite(req.starting_cash):
        errors.append(f"starting_cash 非有限数：{req.starting_cash!r}")
    if not math.isfinite(req.gap_threshold):
        errors.append(f"gap_threshold 非有限数：{req.gap_threshold!r}")
    for e in req.events:
        if not math.isfinite(e.amount):
            errors.append(f"现金流事件 {e.event_id} amount 非有限数：{e.amount!r}")
        if not math.isfinite(e.probability):
            errors.append(f"现金流事件 {e.event_id} probability 非有限数：{e.probability!r}")
    for a in req.liquidatable_assets:
        amount = a.get("amount")
        haircut = a.get("haircut")
        if amount is not None and not math.isfinite(float(amount)):
            errors.append(f"可变现资产 {a.get('asset_id', '?')} amount 非有限数：{amount!r}")
        if haircut is not None and not math.isfinite(float(haircut)):
            errors.append(f"可变现资产 {a.get('asset_id', '?')} haircut 非有限数：{haircut!r}")
    if errors:
        raise LiquidityInputError("；".join(errors))


# 预警状态机（REQ-0028）
ALERT_STATES = ["open", "acknowledged", "assigned", "action_in_progress", "pending_verification", "closed"]
ALLOWED_TRANSITIONS: dict[str, list[str]] = {
    "open": ["acknowledged", "closed"],  # closed 仅允许 false_positive（需理由）
    "acknowledged": ["assigned", "closed"],
    "assigned": ["action_in_progress", "acknowledged", "closed"],
    "action_in_progress": ["pending_verification", "assigned"],
    "pending_verification": ["closed", "action_in_progress"],
    "closed": ["reopened"],
    "reopened": ["acknowledged", "assigned"],
}
CLOSE_REASONS = {"false_positive", "resolved", "duplicate", "superseded"}


@dataclass
class CashflowEvent:
    event_id: str
    month: int  # 1..12（相对当前月）
    amount: float  # 正=流入，负=流出
    category: str  # capital_call / expense / loan_maturity / dividend / exit / redemption / other
    certainty: str  # confirmed / probable
    probability: float = 1.0  # probable 事件发生概率
    description: str = ""
    revision: int = 0  # >0 表示修订/迟到事件
    supersedes: str | None = None  # 被修订的原事件 id


@dataclass
class LiquidityRequest:
    as_of_date: str
    starting_cash: float = 0.0
    events: list[CashflowEvent] = field(default_factory=list)
    # 资产变现侧（asset_haircut 口径）
    # {asset_id, amount, haircut, available_month, tradable}
    liquidatable_assets: list[dict] = field(default_factory=list)
    horizon_months: int = 12
    gap_threshold: float = 0.0  # 余额低于该值视为缺口（默认 0）


@dataclass
class MonthBalance:
    month: int
    confirmed_balance: float
    probable_balance: float  # 含 probable 事件的期望余额
    inflows_confirmed: float
    outflows_confirmed: float
    inflows_probable_expected: float
    outflows_probable_expected: float
    gap: float  # max(0, -confirmed_balance)
    event_ids: list[str] = field(default_factory=list)


@dataclass
class LiquidityResult:
    engine_version: str = ENGINE_VERSION
    months: list[MonthBalance] = field(default_factory=list)
    first_gap_month: int | None = None
    total_gap_amount: float = 0.0
    max_gap_amount: float = 0.0
    # 口径分离覆盖率（REQ-0027）
    cashflow_12m: dict = field(default_factory=dict)  # 现金流压力口径
    asset_haircut: dict = field(default_factory=dict)  # 资产变现折扣口径
    late_or_revised_events: list[dict] = field(default_factory=list)
    notes: list[str] = field(default_factory=list)


def _apply_revisions(events: list[CashflowEvent]) -> tuple[list[CashflowEvent], list[dict]]:
    """迟到/修订：revision 事件替代被其 supersedes 的原事件，不物理删除历史。"""
    superseded = {e.supersedes for e in events if e.supersedes}
    revised_events = [e for e in events if e.event_id not in superseded]
    late = [
        {
            "event_id": e.event_id,
            "supersedes": e.supersedes,
            "revision": e.revision,
            "amount": e.amount,
            "month": e.month,
        }
        for e in events
        if e.revision > 0 or e.supersedes
    ]
    return revised_events, late


def run_liquidity(req: LiquidityRequest) -> LiquidityResult:
    validate_liquidity_inputs(req)  # G06/R38-W3：非有限数直接拒绝，不产生伪结果
    result = LiquidityResult()
    events, late = _apply_revisions(req.events)
    result.late_or_revised_events = late
    if late:
        result.notes.append(f"{len(late)} 条迟到/修订事件已按修订后口径计算，历史不重写")

    balance_conf = req.starting_cash
    balance_prob = req.starting_cash
    for m in range(1, req.horizon_months + 1):
        mb = MonthBalance(
            month=m,
            confirmed_balance=0.0,
            probable_balance=0.0,
            inflows_confirmed=0.0,
            outflows_confirmed=0.0,
            inflows_probable_expected=0.0,
            outflows_probable_expected=0.0,
            gap=0.0)
        for e in events:
            if e.month != m:
                continue
            mb.event_ids.append(e.event_id)
            expected = e.amount if e.certainty == "confirmed" else e.amount * e.probability
            if e.amount >= 0:
                if e.certainty == "confirmed":
                    mb.inflows_confirmed += e.amount
                else:
                    mb.inflows_probable_expected += expected
            else:
                if e.certainty == "confirmed":
                    mb.outflows_confirmed += -e.amount
                else:
                    mb.outflows_probable_expected += -expected
        balance_conf += mb.inflows_confirmed - mb.outflows_confirmed
        balance_prob += mb.inflows_confirmed - mb.outflows_confirmed + \
            mb.inflows_probable_expected - mb.outflows_probable_expected
        mb.confirmed_balance = round(balance_conf, 10)
        mb.probable_balance = round(balance_prob, 10)
        mb.gap = round(max(0.0, -balance_conf), 10)
        if mb.gap > req.gap_threshold + 1e-9 and result.first_gap_month is None:
            result.first_gap_month = m
        result.max_gap_amount = max(result.max_gap_amount, mb.gap)
        result.total_gap_amount += mb.gap
        result.months.append(mb)

    # 口径分离覆盖率（REQ-0027）
    outflow_12m = sum(m.outflows_confirmed for m in result.months)
    # cashflow_12m：期初现金 + 确认流入 对 确认流出
    inflow_conf_12m = sum(m.inflows_confirmed for m in result.months)
    cashflow_denom = outflow_12m
    if cashflow_denom <= 1e-9:
        result.cashflow_12m = {"coverage": "not_applicable", "denominator": 0.0, "reason": "12个月确认流出为0，覆盖率不适用"}
    else:
        result.cashflow_12m = {
            "coverage": round((req.starting_cash + inflow_conf_12m) / cashflow_denom, 10),
            "numerator": round(req.starting_cash + inflow_conf_12m, 10),
            "denominator": round(cashflow_denom, 10),
            "metric": "cashflow_12m_coverage",
        }
    # asset_haircut：折后可变现资产对确认流出（分母同口径但命名独立）
    haircut_value = 0.0
    for a in req.liquidatable_assets:
        if not a.get("tradable", True):
            continue
        # 折价后价值（在可用月之前的流出不能指望它，覆盖率整体口径按 12 个月合并）
        haircut_value += float(a.get("amount", 0.0)) * (1.0 - float(a.get("haircut", 0.0)))
    if cashflow_denom <= 1e-9:
        result.asset_haircut = {"coverage": "not_applicable", "denominator": 0.0, "reason": "12个月确认流出为0，覆盖率不适用"}
    else:
        result.asset_haircut = {
            "coverage": round(haircut_value / cashflow_denom, 10),
            "numerator": round(haircut_value, 10),
            "denominator": round(cashflow_denom, 10),
            "metric": "asset_haircut_coverage",
        }
    return result


# ---------- 预警状态机（REQ-0028） ----------


class AlertTransitionError(ValueError):
    """非法状态转换：跳跃/无理由关单/无责任人。"""


def transition_alert(
    current: str,
    target: str,
    *,
    reason: str | None = None,
    assignee: str | None = None,
    verification_note: str | None = None,
) -> str:
    """预警状态迁移。

    - 非法跳跃抛 AlertTransitionError（不静默跳状态）
    - closed 需理由（false_positive/resolved/duplicate/superseded）
    - closed(false_positive) 需理由；resolved 关闭需经 pending_verification 且有验证记录
    - assigned 需责任人；action_in_progress→pending_verification 需行动记录
    - closed → reopened 需理由
    """
    if current not in ALLOWED_TRANSITIONS and current not in ALERT_STATES + ["reopened"]:
        raise AlertTransitionError(f"未知当前状态：{current}")
    if target == "reopened":
        if current != "closed":
            raise AlertTransitionError(f"仅 closed 可重开，当前 {current}")
        if not reason:
            raise AlertTransitionError("重开必须提供理由")
        return "reopened"
    if target == "closed":
        if current == "open":
            # open 直接关闭仅允许 false_positive 且需理由
            if reason != "false_positive" or not reason:
                raise AlertTransitionError("open 状态不能直接关闭；仅 false_positive（需理由）例外，且当前未提供有效理由")
            if not verification_note:
                raise AlertTransitionError("false_positive 关闭需验证说明")
            return "closed"
        if current != "pending_verification":
            raise AlertTransitionError(f"关闭必须经 pending_verification，当前 {current}（无验证不能静默关单）")
        if reason not in CLOSE_REASONS:
            raise AlertTransitionError(f"关闭理由必须是 {sorted(CLOSE_REASONS)} 之一")
        if not verification_note:
            raise AlertTransitionError("关闭需验证记录")
        return "closed"
    if target == "assigned":
        if current not in ("acknowledged", "assigned", "reopened", "action_in_progress"):
            raise AlertTransitionError(f"非法跳跃：{current} → assigned")
        if not assignee:
            raise AlertTransitionError("分派必须指定责任人")
        return "assigned"
    if target == "acknowledged":
        if current not in ("open", "reopened"):
            raise AlertTransitionError(f"非法跳跃：{current} → acknowledged")
        return "acknowledged"
    if target == "action_in_progress":
        if current != "assigned":
            raise AlertTransitionError(f"非法跳跃：{current} → action_in_progress（需先 assigned 且有责任人）")
        return "action_in_progress"
    if target == "pending_verification":
        if current != "action_in_progress":
            raise AlertTransitionError(f"非法跳跃：{current} → pending_verification")
        if not verification_note:
            raise AlertTransitionError("进入复核需行动记录")
        return "pending_verification"
    raise AlertTransitionError(f"未知目标状态：{target}")
