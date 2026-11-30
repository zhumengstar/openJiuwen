"""
NSFR 净稳定资金比例计算器 (Net Stable Funding Ratio)
===================================================

    NSFR = 可用稳定资金 ASF / 所需稳定资金 RSF

【ASF】对全部负债及权益按监管系数加权（1 年期维度）：
  权益 100%；剩余期限 ≥1 年负债 100%；1 年内批发融资 0%；
  零售稳定存款 95% / 零售其他 90%；对公运营性存款 50% / 对公其他 0%。

【RSF】全部资产与表外敞口按对应系数加权：
  现金与央行存款 0%；HQLA 一级 0% / 2A 15% / 2B 50%；
  贷款按剩余期限 50% / 85%；同业与债券按期限 15%~100%；
  表外敞口 × 5%。

⚠️ 重要声明：折算系数为教学示意值（见 config.yaml），非监管正式阈值；
资产抵质押状态在 NSFR 中未差异化处理（教学简化）；
结果仅供学习、研究、演示，不可直接用于银行生产合规与监管报送。
"""

import logging
from dataclasses import dataclass

import pandas as pd

from .fx import fx_series, fx_weighted_sum
from .ledger_input import LedgerMetricInput

logger = logging.getLogger(__name__)

DAYS_6M = 180
DAYS_1Y = 365


@dataclass
class NsfrResult:
    """NSFR 计量结果"""

    asf: float
    """可用稳定资金合计"""
    asf_detail: pd.DataFrame
    """ASF 明细（类别 / 余额 / 系数 / 加权值）"""
    rsf: float
    """所需稳定资金合计"""
    rsf_detail: pd.DataFrame
    """RSF 明细"""
    nsfr: float
    """NSFR 指标值"""
    threshold: float
    """监管阈值（100%）"""
    breached: bool
    """是否低于监管阈值"""
    currency_scope: str = "all"
    """币种口径"""
    param_version: str = ""
    """参数版本"""

    def summary(self) -> dict:
        """返回 NSFR 摘要。"""
        return {
            "nsfr": float(self.nsfr),
            "asf": float(self.asf),
            "rsf": float(self.rsf),
            "threshold": float(self.threshold),
            "breached": bool(self.breached),
            "currency_scope": self.currency_scope,
        }


def _convert(df: pd.DataFrame, amount_col: str, fx_rates: dict[str, float], currency_scope: str) -> pd.Series:
    """按口径折算金额（all=折 CNY；单币种=原币；转发公共实现）。"""
    return fx_series(df, amount_col, fx_rates, currency_scope)


def _asf_category(row) -> str:
    """负债/权益 → ASF 系数类别。"""
    if row["product_type"] == "权益":
        return "equity"
    if row["remaining_days"] >= DAYS_1Y:
        return "liability_ge_1y"
    if row["product_type"] == "零售存款":
        return "retail_stable" if row["is_stable"] else "retail_other"
    if row["product_type"] == "对公存款":
        return "corporate_operational" if row["is_stable"] else "corporate_other"
    return "wholesale_lt_1y"


def _rsf_category(row) -> str:
    """资产 → RSF 系数类别。"""
    ptype = row["product_type"]
    days = int(row["remaining_days"])
    if ptype == "现金":
        return "cash"
    if ptype == "央行存款":
        return "central_bank_deposit"
    if ptype == "债券投资":
        level = row["hqla_level"]
        if level == "一级":
            return "hqla_level1"
        if level == "2A":
            return "hqla_level2a"
        if level == "2B":
            return "hqla_level2b"
        return "bond_non_hqla_ge_1y" if days >= DAYS_1Y else "bond_non_hqla_lt_1y"
    if ptype == "贷款":
        # 无确定到期贷款按持续业务关系视为 >1 年
        if days < 0 or days >= DAYS_1Y:
            return "loan_ge_1y"
        return "loan_lt_6m" if days < DAYS_6M else "loan_6m_1y"
    if ptype == "同业资产":
        return "interbank_ge_1y" if days >= DAYS_1Y else "interbank_lt_1y"
    return "other_asset"


_ASF_LABEL = {
    "equity": "权益",
    "liability_ge_1y": "负债（剩余期限≥1年）",
    "wholesale_lt_1y": "批发融资（1年内）",
    "retail_stable": "零售稳定存款",
    "retail_other": "零售其他存款",
    "corporate_operational": "对公运营性存款",
    "corporate_other": "对公其他存款",
}

_RSF_LABEL = {
    "cash": "现金",
    "central_bank_deposit": "央行存款",
    "hqla_level1": "HQLA一级资产",
    "hqla_level2a": "HQLA 2A资产",
    "hqla_level2b": "HQLA 2B资产",
    "loan_lt_6m": "贷款（<6个月）",
    "loan_6m_1y": "贷款（6个月~1年）",
    "loan_ge_1y": "贷款（>1年/无到期）",
    "interbank_lt_1y": "同业资产（1年内）",
    "interbank_ge_1y": "同业资产（>1年）",
    "bond_non_hqla_lt_1y": "非HQLA债券（1年内）",
    "bond_non_hqla_ge_1y": "非HQLA债券（>1年）",
    "other_asset": "其他资产",
    "off_balance": "表外敞口",
}


def compute_nsfr(
    inp: LedgerMetricInput,
) -> NsfrResult:
    """计算 NSFR 净稳定资金比例。

    参数:
        assets / liabilities / off_balance: 台账 DataFrame。
        fx_rates: 汇率表。
        params: 监管参数集。
        currency_scope: "all"=本外币合并；或单币种。

    返回:
        NsfrResult: 指标值 + ASF/RSF 明细。
    """
    assets = inp.assets
    liabilities = inp.liabilities
    off_balance = inp.off_balance
    fx_rates = inp.fx_rates
    params = inp.params
    currency_scope = inp.currency_scope
    asf_rates = params.nsfr["asf_rates"]
    rsf_rates = params.nsfr["rsf_rates"]

    liabs_s = liabilities if currency_scope == "all" else liabilities[liabilities["currency"] == currency_scope]
    assets_s = assets if currency_scope == "all" else assets[assets["currency"] == currency_scope]
    ob_s = off_balance if currency_scope == "all" else off_balance[off_balance["currency"] == currency_scope]

    # ---- ASF ----
    asf_rows: list[dict] = []
    if not liabs_s.empty:
        work = liabs_s.copy()
        work["cny_amount"] = _convert(liabs_s, "balance", fx_rates, currency_scope)
        work["category"] = work.apply(_asf_category, axis=1)
        for cat, grp in work.groupby("category"):
            balance = float(grp["cny_amount"].sum())
            rate = float(asf_rates.get(cat, 0.0))
            asf_rows.append(
                {"category": _ASF_LABEL.get(cat, cat), "balance": balance, "rate": rate, "weighted": balance * rate}
            )
    asf_detail = pd.DataFrame(asf_rows)
    asf_total = float(asf_detail["weighted"].sum()) if not asf_detail.empty else 0.0

    # ---- RSF ----
    rsf_rows: list[dict] = []
    if not assets_s.empty:
        work = assets_s.copy()
        work["cny_amount"] = _convert(assets_s, "book_amount", fx_rates, currency_scope)
        work["category"] = work.apply(_rsf_category, axis=1)
        for cat, grp in work.groupby("category"):
            balance = float(grp["cny_amount"].sum())
            rate = float(rsf_rates.get(cat, 1.0))
            rsf_rows.append(
                {"category": _RSF_LABEL.get(cat, cat), "balance": balance, "rate": rate, "weighted": balance * rate}
            )
    # 表外敞口所需稳定资金
    ob_amount = fx_weighted_sum(ob_s["amount"], ob_s["currency"], fx_rates, currency_scope)
    ob_rate = float(rsf_rates.get("off_balance", 0.05))
    rsf_rows.append(
        {"category": _RSF_LABEL["off_balance"], "balance": ob_amount, "rate": ob_rate, "weighted": ob_amount * ob_rate}
    )

    rsf_detail = pd.DataFrame(rsf_rows)
    rsf_total = float(rsf_detail["weighted"].sum())

    nsfr_value = asf_total / rsf_total if rsf_total > 0 else float("inf")
    threshold = float(params.thresholds.get("nsfr", 1.0))

    logger.info(
        "NSFR 计算完成（%s）：ASF=%.2f RSF=%.2f NSFR=%.2f%%",
        currency_scope,
        asf_total,
        rsf_total,
        nsfr_value * 100 if nsfr_value != float("inf") else float("inf"),
    )
    return NsfrResult(
        asf=asf_total,
        asf_detail=asf_detail,
        rsf=rsf_total,
        rsf_detail=rsf_detail,
        nsfr=nsfr_value,
        threshold=threshold,
        breached=nsfr_value < threshold,
        currency_scope=currency_scope,
        param_version=params.param_version,
    )
