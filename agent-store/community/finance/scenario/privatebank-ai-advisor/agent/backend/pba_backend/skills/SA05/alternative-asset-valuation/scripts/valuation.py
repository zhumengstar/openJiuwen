# -*- coding: utf-8 -*-
"""另类资产估值引擎（REQ-0022—0025）。

- 数据质量检查先行（REQ-0022）：NAV/财报/交易陈旧、现金流缺失、条款缺失 → quality_flags；
  缺输入返回"需补充/方法不适用"，不以默认数值伪装完整估值（E03）。
- 方法适配（REQ-0023）：可比倍数 / 退出倍数 / DCF / 二级转让折价，各自独立计算与适用性判定，
  按资产适用方法而非每项强套四法；权重归一。
- 调和区间（REQ-0024）：区间由方法分歧与输入范围驱动；"账面×固定系数"不产生区间（E04）；
  分歧大 / 质量差 → 区间放大并升级专家，不冒充可信区间。
- 追溯（REQ-0025）：输出区分引擎估值与"外部引用值"（引用不重算），人工调整单独记录；
  无事后实值时 calibration_status=not_calibrated。
"""
from __future__ import annotations

from dataclasses import dataclass, field

ENGINE_VERSION = "valuation-2"

# G06：输入参数域校验异常（非法数值拒绝计算，不产生伪结果）


class ValuationInputError(ValueError):
    """估值输入参数越界/非法（REQ-0023/0026/0069，G06）。"""


def validate_valuation_inputs(req: "ValuationRequest") -> None:
    """G06：输入参数边界校验——非法概率/期限/权重/折价/方法值直接拒绝。

    正常折价 20%、正常 DCF 必须继续通过（正向对照保留）。
    R38/W3：非有限数（NaN/±Inf）fail-closed——book_value/comps/exit/
    DCF 金额/折现率等数值输入统一 finite 校验，不转 0 冒充合法结果。
    """
    import math

    errors: list[str] = []
    # R38/W3：有限数校验（None 字段跳过；合法 0 不误伤）
    if not math.isfinite(req.book_value):
        errors.append(f"book_value 非有限数：{req.book_value!r}")
    for scalar_field in ("exit_multiple", "exit_metric_value", "entry_cost",
                         "discount_rate", "terminal_growth", "secondary_discount"):
        v = getattr(req, scalar_field)
        if v is not None and not math.isfinite(v):
            errors.append(f"{scalar_field} 非有限数：{v!r}")
    # 折扣率域：(0, 1)——二级折价 1.5 非法
    if req.secondary_discount is not None:
        d = req.secondary_discount
        if not (0.0 <= d <= 1.0):
            errors.append(f"二级转让折价必须在 [0,1]，当前 {d}")
    # DCF 折现率/终值增长域
    if req.discount_rate is not None:
        r = req.discount_rate
        if not (0.0 < r < 10.0):
            errors.append(f"DCF 折现率必须在 (0,10)，当前 {r}")
    if req.terminal_growth is not None:
        g = req.terminal_growth
        if not (-0.5 <= g < 1.0):
            errors.append(f"终值增长率必须在 [-0.5,1)，当前 {g}")
    # DCF 现金流期限：正整数、非空期限（horizon_months=0 之类空计算非法）
    for cf in req.dcf_cashflows:
        t = cf.get("period")
        if t is None or int(t) < 1:
            errors.append(f"DCF 现金流期限必须为正整数，当前 {t!r}")
        amt = cf.get("amount")
        if amt is not None:
            try:
                if not math.isfinite(float(amt)):
                    errors.append(f"DCF 现金流金额非有限数：{amt!r}")
            except (TypeError, ValueError):
                errors.append(f"DCF 现金流金额非数值：{amt!r}")
    # 可比倍数域：倍数>0、指标值有限
    for c in req.comps:
        m = c.get("multiple")
        if m is not None and float(m) <= 0:
            errors.append(f"可比倍数必须为正，当前 {m}")
        mv = c.get("metric_value")
        if mv is not None:
            try:
                if not math.isfinite(float(mv)):
                    errors.append(f"可比指标值非有限数：{mv!r}")
            except (TypeError, ValueError):
                errors.append(f"可比指标值非数值：{mv!r}")
    # 退出倍数域
    if req.exit_multiple is not None and float(req.exit_multiple) <= 0:
        errors.append(f"退出倍数必须为正，当前 {req.exit_multiple}")
    # 方法权重域：非负（权重 -1/2 非法）+ 有限
    for k, v in req.method_weights.items():
        if v is None or (isinstance(v, (int, float)) and (not math.isfinite(float(v)) or float(v) < 0)):
            errors.append(f"方法权重必须为非负有限数，{k}={v!r}")
    # 账面值域
    if req.book_value < 0:
        errors.append(f"账面值不能为负，当前 {req.book_value}")
    if errors:
        raise ValuationInputError("；".join(errors))


# 质量检查：每项一个 flag，缺失不视为 0（REQ-0022：缺失不是0）
QUALITY_CHECKS = {
    "nav_stale": "NAV 陈旧（超过 max_nav_age_days）",
    "financials_missing": "财务报表缺失",
    "cashflow_missing": "现金流缺失",
    "terms_missing": "权利/债务/退出条款缺失",
    "no_market_price": "无活跃市场报价",
}


@dataclass
class QualityCheckResult:
    asset_id: str
    quality_flags: list[str] = field(default_factory=list)
    data_complete: bool = True
    notes: list[str] = field(default_factory=list)


def check_quality(
    asset_id: str,
    nav_date: str | None,
    as_of_date: str,
    max_nav_age_days: int = 90,
    has_financials: bool = True,
    has_cashflow: bool = True,
    has_terms: bool = True,
    has_market_price: bool = False,
) -> QualityCheckResult:
    """另类数据质量检查（REQ-0022）。

    R38/W8：日期解析失败 → ValuationInputError（调用方 422 结构化拒绝，
    不再裸 ValueError → 500）。合法 ISO 日期保持原语义。
    """
    from datetime import datetime

    flags: list[str] = []
    if nav_date is None:
        flags.append("nav_stale")
    else:
        try:
            d_nav = datetime.fromisoformat(nav_date)
        except (TypeError, ValueError) as exc:
            raise ValuationInputError(f"nav_date 非法日期格式（须 ISO 8601）：{nav_date!r}") from exc
        try:
            d_asof = datetime.fromisoformat(as_of_date)
        except (TypeError, ValueError) as exc:
            raise ValuationInputError(f"as_of_date 非法日期格式（须 ISO 8601）：{as_of_date!r}") from exc
        if (d_asof - d_nav).days > max_nav_age_days:
            flags.append("nav_stale")
    if not has_financials:
        flags.append("financials_missing")
    if not has_cashflow:
        flags.append("cashflow_missing")
    if not has_terms:
        flags.append("terms_missing")
    if not has_market_price:
        flags.append("no_market_price")
    return QualityCheckResult(
        asset_id=asset_id,
        quality_flags=flags,
        data_complete=not flags,
        notes=[QUALITY_CHECKS[f] for f in flags],
    )


@dataclass
class MethodValuation:
    method: str  # comparables / exit_multiple / dcf / secondary_discount
    applicable: bool
    value: float | None = None
    inputs_used: dict = field(default_factory=dict)
    inapplicable_reason: str | None = None

    def to_dict(self) -> dict:
        return {
            "method": self.method,
            "applicable": self.applicable,
            "value": self.value,
            "inputs_used": self.inputs_used,
            "inapplicable_reason": self.inapplicable_reason,
        }


@dataclass
class ValuationRequest:
    asset_id: str
    quality: QualityCheckResult
    book_value: float = 0.0
    # 可比倍数法：comps = [{metric: "revenue", multiple: 2.0, metric_value: 500}] → 500*2
    comps: list[dict] = field(default_factory=list)
    # 退出倍数法：exit_multiple × exit_metric − entry_cost
    exit_multiple: float | None = None
    exit_metric_value: float | None = None
    entry_cost: float | None = None
    # DCF：cashflows = [{period, amount}]，折现率 r；可给现金流范围 [(low, high)]
    dcf_cashflows: list[dict] = field(default_factory=list)  # {period: t, amount, amount_low, amount_high}
    discount_rate: float | None = None
    terminal_growth: float | None = None
    # 二级转让折价：nav × (1 − discount)
    secondary_discount: float | None = None
    # 外部预计算值（引用，不重算，E03）
    external_reference: dict | None = None  # {value, source, recalculated: False}
    # 方法权重（可空 → 等权）
    method_weights: dict[str, float] = field(default_factory=dict)
    # 人工调整（REQ-0025）
    manual_adjustments: list[dict] = field(default_factory=list)  # {amount, reason}


@dataclass
class ValuationResult:
    engine_version: str = ENGINE_VERSION
    asset_id: str = ""
    methods: list[MethodValuation] = field(default_factory=list)
    weighted_central: float | None = None
    range_low: float | None = None
    range_high: float | None = None
    range_drivers: list[str] = field(default_factory=list)
    range_nature: str = "not_statistical"  # 区间性质：非统计（方法分歧/输入范围驱动）
    calibration_status: str = "not_calibrated"
    quality_flags: list[str] = field(default_factory=list)
    needs_expert_review: bool = False
    expert_review_reasons: list[str] = field(default_factory=list)
    external_reference: dict | None = None
    manual_adjustments: list[dict] = field(default_factory=list)
    book_value: float = 0.0
    notes: list[str] = field(default_factory=list)


def _method_comparables(req: ValuationRequest) -> MethodValuation:
    usable = [c for c in req.comps if c.get("multiple") is not None and c.get("metric_value") is not None]
    if not usable:
        return MethodValuation(method="comparables", applicable=False, inapplicable_reason="无可比交易/倍数数据")
    values = []
    ranges: list[tuple[float, float]] = []
    for c in usable:
        v = float(c["metric_value"]) * float(c["multiple"])
        values.append(v)
        lo = float(c.get("metric_value_low", c["metric_value"])) * float(c["multiple"])
        hi = float(c.get("metric_value_high", c["metric_value"])) * float(c["multiple"])
        ranges.append((min(lo, hi), max(lo, hi)))
    # 多个可比的中位数为中心，范围由输入范围极值驱动
    center = sorted(values)[len(values) // 2] if len(values) > 2 else float(sum(values) / len(values))
    lo = min(r[0] for r in ranges)
    hi = max(r[1] for r in ranges)
    return MethodValuation(
        method="comparables",
        applicable=True,
        value=center,
        inputs_used={
            "n_comps": len(usable),
            "value_low": lo,
            "value_high": hi,
            "multiples": [
                float(
                    c["multiple"]) for c in usable]},
    )


def _method_exit_multiple(req: ValuationRequest) -> MethodValuation:
    if req.exit_multiple is None or req.exit_metric_value is None:
        return MethodValuation(method="exit_multiple", applicable=False, inapplicable_reason="缺退出倍数或退出指标")
    v = float(req.exit_multiple) * float(req.exit_metric_value)
    lo = v
    hi = v
    if req.entry_cost is not None:
        v = v - float(req.entry_cost)
        lo = hi = v
    return MethodValuation(
        method="exit_multiple",
        applicable=True,
        value=v,
        inputs_used={
            "exit_multiple": float(req.exit_multiple),
            "exit_metric_value": float(req.exit_metric_value),
            "entry_cost": req.entry_cost,
            "value_low": lo,
            "value_high": hi,
        },
    )


def _method_dcf(req: ValuationRequest) -> MethodValuation:
    if not req.dcf_cashflows or req.discount_rate is None:
        return MethodValuation(method="dcf", applicable=False, inapplicable_reason="缺现金流或折现率（E03：不能伪装完整 DCF）")
    r = float(req.discount_rate)
    if r <= 0:
        return MethodValuation(method="dcf", applicable=False, inapplicable_reason="折现率非正")
    pv = 0.0
    pv_low = 0.0
    pv_high = 0.0
    for cf in req.dcf_cashflows:
        t = int(cf.get("period", 0))
        amt = float(cf.get("amount", 0.0))
        lo = float(cf.get("amount_low", amt))
        hi = float(cf.get("amount_high", amt))
        disc = 1.0 / (1.0 + r) ** t
        pv += amt * disc
        pv_low += min(lo, hi) * disc
        pv_high += max(lo, hi) * disc
    if req.terminal_growth is not None:
        # 永续终值（Gordon）：仅当提供终值增长时
        last_t = max(int(cf.get("period", 0)) for cf in req.dcf_cashflows)
        g = float(req.terminal_growth)
        if g >= r:
            return MethodValuation(method="dcf", applicable=False, inapplicable_reason="终值增长率 ≥ 折现率")
        last_amt = float(req.dcf_cashflows[-1].get("amount", 0.0))
        tv = last_amt * (1 + g) / (r - g)
        pv += tv / (1.0 + r) ** last_t
        pv_low += tv / (1.0 + r) ** last_t
        pv_high += tv / (1.0 + r) ** last_t
    return MethodValuation(
        method="dcf",
        applicable=True,
        value=pv,
        inputs_used={
            "discount_rate": r,
            "n_periods": len(
                req.dcf_cashflows),
            "value_low": pv_low,
            "value_high": pv_high,
            "terminal_growth": req.terminal_growth},
    )


def _method_secondary(req: ValuationRequest) -> MethodValuation:
    if req.secondary_discount is None:
        return MethodValuation(method="secondary_discount", applicable=False, inapplicable_reason="缺二级转让折价数据")
    if "nav_stale" in req.quality.quality_flags:
        return MethodValuation(method="secondary_discount", applicable=False, inapplicable_reason="NAV 陈旧，折价不可信（E04）")
    base = req.book_value if req.book_value > 0 else None
    if base is None:
        return MethodValuation(method="secondary_discount", applicable=False, inapplicable_reason="缺账面/NAV 基数")
    d = float(req.secondary_discount)
    v = base * (1 - d)
    return MethodValuation(
        method="secondary_discount",
        applicable=True,
        value=v,
        inputs_used={"base": base, "discount": d, "value_low": v, "value_high": v},
    )


def run_valuation(req: ValuationRequest) -> ValuationResult:
    validate_valuation_inputs(req)  # G06：非法参数直接拒绝，不产生伪结果
    result = ValuationResult(asset_id=req.asset_id, quality_flags=req.quality.quality_flags, book_value=req.book_value)
    result.manual_adjustments = list(req.manual_adjustments)
    result.external_reference = req.external_reference

    methods = [
        _method_comparables(req),
        _method_exit_multiple(req),
        _method_dcf(req),
        _method_secondary(req),
    ]
    result.methods = methods

    applicable = [m for m in methods if m.applicable]

    # E04：两种方法分歧极大且缺可靠校准 → 升级专家，不输出固定"可信区间"
    if applicable:
        values = [m.value for m in applicable]
        spread = max(values) - min(values)
        center = float(sum(values) / len(values))
        rel_spread = spread / center if center > 0 else float("inf")
        if rel_spread > 0.50:  # 分歧超过中心 ±50%
            result.needs_expert_review = True
            result.expert_review_reasons.append(
                f"方法分歧过大：最高 {max(values):.2f} / 最低 {min(values):.2f}，相对分歧 {rel_spread:.0%} > 50%，且缺可靠校准"
            )

    # 权重归一（REQ-0023）：只对适用方法分配权重
    if applicable:
        weights_raw = {m.method: float(req.method_weights.get(m.method, 1.0)) for m in applicable}
        wsum = sum(weights_raw.values())
        if wsum <= 0:
            result.notes.append("方法权重非正，无法调和；仅展示方法估值")
        else:
            weights = {k: v / wsum for k, v in weights_raw.items()}
            central = sum(m.value * weights[m.method] for m in applicable)
            # 区间：方法分歧跨度 + 输入范围共同驱动；必须覆盖 min/max 方法值（REQ-0024）
            drivers: list[str] = []
            lo_terms: list[float] = []
            hi_terms: list[float] = []
            for m in applicable:
                lo_terms.append(weights[m.method] * float(m.inputs_used.get("value_low", m.value)))
                hi_terms.append(weights[m.method] * float(m.inputs_used.get("value_high", m.value)))
            lo = sum(lo_terms)
            hi = sum(hi_terms)
            # 方法分歧跨度（min/max 方法估值）纳入区间下上界
            lo = min(lo, float(min(values)))
            hi = max(hi, float(max(values)))
            if hi < lo:
                lo, hi = hi, lo
            drivers.append(f"{len(applicable)} 个适用方法的加权分歧与输入范围（方法估值 {min(values):.2f}—{max(values):.2f}）")
            # 质量差 → 区间放大（REQ-0024：质量影响区间且有解释）
            q_penalty = 0.0
            if "nav_stale" in req.quality.quality_flags:
                q_penalty += 0.10
            if "cashflow_missing" in req.quality.quality_flags:
                q_penalty += 0.10
            if "terms_missing" in req.quality.quality_flags:
                q_penalty += 0.05
            if q_penalty > 0:
                widen = central * q_penalty
                lo -= widen
                hi += widen
                drivers.append(f"数据质量折宽 ±{q_penalty:.0%}（质量 flags: {req.quality.quality_flags}）")
            result.weighted_central = central
            result.range_low = lo
            result.range_high = hi
            result.range_drivers = drivers
            result.range_nature = "not_statistical"
    else:
        result.notes.append("无适用方法：需补充输入（REQ-0022），不以默认数值伪装完整估值")
        if req.external_reference:
            result.notes.append(
                f"仅可引用外部预计算值 {
                    req.external_reference.get('value')}（来源 {
                    req.external_reference.get('source')}），未独立重算（E03）"
            )

    if req.manual_adjustments:
        result.notes.append(f"人工调整 {len(req.manual_adjustments)} 项已单独存档（REQ-0025），不并入引擎估值")
    return result


# ---------- FEAT-20261028-52 C2（R38/REQ-0025）：事后回填校准闭环 ----------
#
# 合同（spec §7.2）：
# - 回填记录参照值目标类型/来源/时间/可比性/信息截止（avoid 事后信息泄漏
#   进当时输入——信息截止必须 ≥ 原估值 as_of 才算同口径可比）；
# - 原估值（weighted_central/range）与调整/实值分别存档，不改写历史；
# - 误差计算区分目标类型（GP NAV / 内部分析 / 专家批准 / 二级可变现 /
#   实际退出实值），不同目标不混算；
# - 区间覆盖（range_low ≤ actual ≤ range_high）与绝对/相对误差计算；
# - 无参照 → not_calibrated 保持（不上次结果冒充校准完成）。

CALIBRATION_VERSION = "valuation-calibration-1"

# 参照目标类型（spec §7.2：不同目标值不能混算误差）
CALIBRATION_TARGET_TYPES = (
    "gp_report_nav",        # GP 报告 NAV
    "internal_analysis",    # 内部分析估值
    "expert_approved",      # 专家批准估值
    "secondary_realizable",  # 潜在二级可变现价
    "actual_exit",          # 实际交易/退出实值
)


class CalibrationInputError(ValueError):
    """回填输入非法（目标类型/可比性/信息截止/数值域，REQ-0025/0069）。"""


def validate_calibration_backfill(record: dict) -> None:
    """C2 守卫：回填记录字段完整性与域校验（fail-closed）。"""
    import math

    errors: list[str] = []
    target_type = record.get("target_type")
    if target_type not in CALIBRATION_TARGET_TYPES:
        errors.append(f"target_type 必须是 {CALIBRATION_TARGET_TYPES}，当前 {target_type!r}")
    for req_field in ("source", "reference_time", "comparability", "information_cutoff", "actual_value"):
        if not record.get(req_field):
            errors.append(f"缺少必填字段 {req_field}（回填记录必须完整，REQ-0025）")
    actual = record.get("actual_value")
    if actual is not None:
        try:
            if not math.isfinite(float(actual)):
                errors.append(f"actual_value 非有限数：{actual!r}")
        except (TypeError, ValueError):
            errors.append(f"actual_value 非数值：{actual!r}")
    # 信息截止早于原估值时点 → 事后信息泄漏嫌疑，拒绝同口径校准
    info_cutoff = str(record.get("information_cutoff") or "")
    original_as_of = str(record.get("original_as_of") or "")
    if info_cutoff and original_as_of and info_cutoff[:10] < original_as_of[:10]:
        errors.append(
            f"信息截止 {info_cutoff} 早于原估值时点 {original_as_of}："
            "事后信息泄漏进当时输入的口径不成立（REQ-0025）"
        )
    if errors:
        raise CalibrationInputError("；".join(errors))


def compute_calibration(backfill: dict, result: "ValuationResult", *, original_as_of: str = "") -> dict:
    """C2：对既有估值结果应用事后回填——原值不动、误差/覆盖可计算。

    输入：
    - backfill：参照值记录（target_type/source/reference_time/comparability/
      information_cutoff/actual_value，可选 original_value/adjustment_note）
    - result：原估值结果（引擎估值历史不改写）
    输出：校准记录 dict（含误差、区间覆盖、原值快照、校准状态）。
    无 applicable 区间（range_low/high None）→ 区间覆盖按 null 报告，
    不伪造覆盖结论。
    """
    record = dict(backfill)
    record.setdefault("original_as_of", original_as_of)
    validate_calibration_backfill({**record, "original_as_of": record.get("original_as_of") or original_as_of})
    actual = float(record["actual_value"])
    original_central = result.weighted_central
    out = {
        "calibration_version": CALIBRATION_VERSION,
        "asset_id": result.asset_id,
        "target_type": record["target_type"],
        "source": record["source"],
        "reference_time": record["reference_time"],
        "information_cutoff": record["information_cutoff"],
        "comparability": record["comparability"],
        "actual_value": actual,
        # 原值分别存档（不改写历史）
        "original_central": original_central,
        "original_range_low": result.range_low,
        "original_range_high": result.range_high,
        "adjustment_note": record.get("adjustment_note"),
    }
    if original_central is None:
        # 原估值无中心（如 E03 仅外部引用）→ 误差不可计算，如实报告
        out.update(
            {
                "absolute_error": None,
                "relative_error": None,
                "range_covered": None,
                "status": "not_calibratable",
                "note": "原估值无适用方法中心（仅外部引用/缺输入），误差不可计算（REQ-0022 口径）",
            }
        )
        return out
    out["absolute_error"] = actual - original_central
    out["relative_error"] = (actual - original_central) / original_central if original_central != 0 else None
    if result.range_low is not None and result.range_high is not None:
        out["range_covered"] = bool(result.range_low <= actual <= result.range_high)
    else:
        out["range_covered"] = None
    out["status"] = "calibrated"
    return out
