"""
辅助监管指标计算器 (Auxiliary Regulatory Ratios)
===============================================

实现三个辅助监管指标（对标《商业银行流动性风险管理办法》）：

  - 流动性比例 = 流动性资产 / 流动性负债（≥25%），剩余期限 ≤1 年口径；
  - 流动性匹配率 = 加权资金来源 / 加权资金运用（≥100%），
    教学简化按剩余期限三档加权（正式办法按科目×期限细分，见 config.yaml）；
  - 优质流动性资产充足率 = HQLA / 短期现金流出（≥100%），
    教学简化以 30 天现金流出合计为分母。

并提供全指标汇总入口 compute_all_metrics(LedgerMetricInput())（LCR + NSFR + 三辅助指标 + 告警）。

⚠️ 重要声明：系数与口径为教学示意，非监管正式阈值；
结果仅供学习、研究、演示，不可直接用于银行生产合规与监管报送。
"""

import logging
from dataclasses import dataclass

import pandas as pd

from .fx import fx_weighted_sum
from .lcr import LcrResult, compute_hqla, compute_lcr
from .ledger_input import LedgerMetricInput
from .nsfr import NsfrResult, compute_nsfr
from .params import ParamSet

logger = logging.getLogger(__name__)

DAYS_3M = 90
DAYS_1Y = 365


@dataclass
class RatioResult:
    """单个监管比例指标结果"""

    name: str
    """指标名称"""
    value: float
    """指标值"""
    threshold: float
    """监管阈值"""
    breached: bool
    """是否低于监管阈值"""
    numerator: float
    """分子"""
    denominator: float
    """分母"""
    detail: pd.DataFrame = None
    """计算明细（可空）"""
    currency_scope: str = "all"
    """币种口径"""
    param_version: str = ""
    """参数版本"""

    def summary(self) -> dict:
        """返回指标摘要。"""
        return {
            "name": self.name,
            "value": float(self.value),
            "threshold": float(self.threshold),
            "breached": bool(self.breached),
            "numerator": float(self.numerator),
            "denominator": float(self.denominator),
            "currency_scope": self.currency_scope,
        }


def _scope_filter(df: pd.DataFrame, currency_scope: str) -> pd.DataFrame:
    if currency_scope == "all":
        return df
    return df[df["currency"] == currency_scope]


_WEIGHTED_COLUMNS = ["category", "balance", "weight", "weighted"]


def _weighted_detail(rows: list[dict]) -> pd.DataFrame:
    """加权明细聚合；空子集返回带列的空表，避免 groupby("category") 抛 KeyError。"""
    if not rows:
        return pd.DataFrame(columns=_WEIGHTED_COLUMNS)
    return pd.DataFrame(rows).groupby("category", as_index=False)[_WEIGHTED_COLUMNS[1:]].sum()


def compute_liquidity_ratio(
    assets: pd.DataFrame,
    liabilities: pd.DataFrame,
    fx_rates: dict[str, float],
    params: ParamSet,
    currency_scope: str = "all",
) -> RatioResult:
    """流动性比例 = 流动性资产 / 流动性负债（剩余期限 ≤1 年 + 现金类）。"""
    cfg = params.liquidity_ratio
    max_days = int(cfg.get("current_max_days", DAYS_1Y))
    threshold = float(params.thresholds.get("liquidity_ratio", cfg.get("threshold", 0.25)))

    assets_s = _scope_filter(assets, currency_scope)
    liabs_s = _scope_filter(liabilities, currency_scope)

    # 流动性资产：现金/央行存款 + 剩余期限 ≤1 年资产
    liquid_asset_mask = assets_s["product_type"].isin(["现金", "央行存款"]) | (
        (assets_s["remaining_days"] >= 0) & (assets_s["remaining_days"] <= max_days)
    )
    numerator = fx_weighted_sum(
        assets_s.loc[liquid_asset_mask, "book_amount"],
        assets_s.loc[liquid_asset_mask, "currency"],
        fx_rates,
        currency_scope,
    )

    # 流动性负债：活期负债 + 剩余期限 ≤1 年负债（权益除外）
    liabs_no_eq = liabs_s[liabs_s["product_type"] != "权益"]
    liquid_liab_mask = (liabs_no_eq["remaining_days"] < 0) | (
        (liabs_no_eq["remaining_days"] >= 0) & (liabs_no_eq["remaining_days"] <= max_days)
    )
    denominator = fx_weighted_sum(
        liabs_no_eq.loc[liquid_liab_mask, "balance"],
        liabs_no_eq.loc[liquid_liab_mask, "currency"],
        fx_rates,
        currency_scope,
    )

    value = numerator / denominator if denominator > 0 else float("inf")
    return RatioResult(
        name="流动性比例",
        value=value,
        threshold=threshold,
        breached=value < threshold,
        numerator=numerator,
        denominator=denominator,
        currency_scope=currency_scope,
        param_version=params.param_version,
    )


def compute_liquidity_match_ratio(
    assets: pd.DataFrame,
    liabilities: pd.DataFrame,
    fx_rates: dict[str, float],
    params: ParamSet,
    currency_scope: str = "all",
) -> RatioResult:
    """流动性匹配率 = 加权资金来源 / 加权资金运用（教学简化三档加权）。"""
    cfg = params.liquidity_match_ratio
    src_w = cfg["source_weights"]
    use_w = cfg["use_weights"]
    threshold = float(params.thresholds.get("liquidity_match_ratio", cfg.get("threshold", 1.0)))

    assets_s = _scope_filter(assets, currency_scope)
    liabs_s = _scope_filter(liabilities, currency_scope)

    def _term_key(days: int) -> str:
        if days < 0:
            return "ge_1y"  # 无确定到期按长期处理（教学简化）
        if days <= DAYS_3M:
            return "lt_3m"
        if days <= DAYS_1Y:
            return "m3_1y"
        return "ge_1y"

    # 加权资金来源（负债 + 权益）
    src_rows: list[dict] = []
    for _, r in liabs_s.iterrows():
        amt = float(r["balance"]) * (fx_rates.get(r["currency"], 1.0) if currency_scope == "all" else 1.0)
        if r["product_type"] == "权益":
            key, label = "equity", "权益"
        else:
            key = _term_key(int(r["remaining_days"]))
            label = {"lt_3m": "负债（≤3个月）", "m3_1y": "负债（3个月~1年）", "ge_1y": "负债（>1年/活期）"}[key]
        rate = float(src_w.get(key, 0.0))
        src_rows.append({"category": label, "balance": amt, "weight": rate, "weighted": amt * rate})
    src_detail = _weighted_detail(src_rows)
    numerator = float(src_detail["weighted"].sum()) if not src_detail.empty else 0.0

    # 加权资金运用（资产；现金权重 0）
    use_rows: list[dict] = []
    for _, r in assets_s.iterrows():
        amt = float(r["book_amount"]) * (fx_rates.get(r["currency"], 1.0) if currency_scope == "all" else 1.0)
        if r["product_type"] == "现金":
            key, label = "cash", "现金（不计权重）"
        else:
            key = _term_key(int(r["remaining_days"]))
            label = {"lt_3m": "资产（≤3个月）", "m3_1y": "资产（3个月~1年）", "ge_1y": "资产（>1年/无到期）"}[key]
        rate = float(use_w.get(key, 1.0))
        use_rows.append({"category": label, "balance": amt, "weight": rate, "weighted": amt * rate})
    use_detail = _weighted_detail(use_rows)
    denominator = float(use_detail["weighted"].sum()) if not use_detail.empty else 0.0

    value = numerator / denominator if denominator > 0 else float("inf")
    detail = pd.concat([src_detail.assign(side="资金来源"), use_detail.assign(side="资金运用")], ignore_index=True)
    return RatioResult(
        name="流动性匹配率",
        value=value,
        threshold=threshold,
        breached=value < threshold,
        numerator=numerator,
        denominator=denominator,
        detail=detail,
        currency_scope=currency_scope,
        param_version=params.param_version,
    )


def compute_hqla_adequacy(
    inp: LedgerMetricInput,
) -> RatioResult:
    """优质流动性资产充足率 = HQLA / 短期现金流出（教学简化：30 天流出合计为分母）。"""
    assets = inp.assets
    liabilities = inp.liabilities
    off_balance = inp.off_balance
    fx_rates = inp.fx_rates
    params = inp.params
    currency_scope = inp.currency_scope
    threshold = float(params.thresholds.get("hqla_adequacy", params.hqla_adequacy.get("threshold", 1.0)))
    hqla_total, hqla_detail = compute_hqla(assets, fx_rates, params, currency_scope)
    lcr = compute_lcr(LedgerMetricInput(assets, liabilities, off_balance, fx_rates, params, currency_scope))

    denominator = lcr.outflow
    value = hqla_total / denominator if denominator > 0 else float("inf")
    return RatioResult(
        name="优质流动性资产充足率",
        value=value,
        threshold=threshold,
        breached=value < threshold,
        numerator=hqla_total,
        denominator=denominator,
        detail=hqla_detail,
        currency_scope=currency_scope,
        param_version=params.param_version,
    )


@dataclass
class MetricsResult:
    """全指标汇总结果（含告警）"""

    lcr: LcrResult
    nsfr: NsfrResult
    liquidity_ratio: RatioResult
    match_ratio: RatioResult
    hqla_adequacy: RatioResult
    alerts: pd.DataFrame
    """告警明细（低于监管阈值的指标）"""
    currency_scope: str = "all"

    def summary(self) -> dict:
        """返回全指标摘要。"""
        return {
            "lcr": self.lcr.summary(),
            "nsfr": self.nsfr.summary(),
            "liquidity_ratio": self.liquidity_ratio.summary(),
            "match_ratio": self.match_ratio.summary(),
            "hqla_adequacy": self.hqla_adequacy.summary(),
            "n_alerts": int(len(self.alerts)),
            "currency_scope": self.currency_scope,
        }


def check_alerts(metrics: list) -> pd.DataFrame:
    """对指标列表生成告警明细表（低于阈值=告警）。"""
    rows = []
    for m in metrics:
        name = getattr(m, "name", None) or type(m).__name__
        value = m.value if hasattr(m, "value") else (m.lcr if hasattr(m, "lcr") else m.nsfr)
        threshold = m.threshold
        breached = m.breached
        rows.append(
            {"indicator": name, "value": value, "threshold": threshold, "status": "告警" if breached else "正常"}
        )
    df = pd.DataFrame(rows)
    return df[df["status"] == "告警"].reset_index(drop=True)


def compute_all_metrics(
    inp: LedgerMetricInput,
) -> MetricsResult:
    """计算全套监管指标：LCR / NSFR / 流动性比例 / 流动性匹配率 / 优质流动性资产充足率。"""
    assets = inp.assets
    liabilities = inp.liabilities
    off_balance = inp.off_balance
    fx_rates = inp.fx_rates
    params = inp.params
    currency_scope = inp.currency_scope
    lcr = compute_lcr(LedgerMetricInput(assets, liabilities, off_balance, fx_rates, params, currency_scope))
    nsfr = compute_nsfr(LedgerMetricInput(assets, liabilities, off_balance, fx_rates, params, currency_scope))
    lr = compute_liquidity_ratio(assets, liabilities, fx_rates, params, currency_scope)
    mr = compute_liquidity_match_ratio(assets, liabilities, fx_rates, params, currency_scope)
    ha = compute_hqla_adequacy(LedgerMetricInput(assets, liabilities, off_balance, fx_rates, params, currency_scope))

    alerts = check_alerts(
        [
            type(
                "M",
                (),
                {"name": "流动性覆盖率", "value": lcr.lcr, "threshold": lcr.threshold, "breached": lcr.breached},
            )(),
            type(
                "M",
                (),
                {"name": "净稳定资金比例", "value": nsfr.nsfr, "threshold": nsfr.threshold, "breached": nsfr.breached},
            )(),
            lr,
            mr,
            ha,
        ]
    )
    logger.info("全指标计算完成（%s）：告警 %d 项", currency_scope, len(alerts))
    return MetricsResult(
        lcr=lcr,
        nsfr=nsfr,
        liquidity_ratio=lr,
        match_ratio=mr,
        hqla_adequacy=ha,
        alerts=alerts,
        currency_scope=currency_scope,
    )
