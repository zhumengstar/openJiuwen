"""
LCR 流动性覆盖率计算器 (Liquidity Coverage Ratio)
================================================

    LCR = 优质流动性资产 HQLA / 未来 30 天净现金流出 NCOF

【分子 HQLA】
  一级 / 2A / 2B 资产，执行扣减系数（0% / 15% / 50%）；剔除已抵质押资产；
  执行二级资产 40% 上限与 2B 资产 15% 上限的简化瀑布（超出先扣 2B）。

【分母 NCOF】
  压力情景现金流出 − min(现金流入, 75% × 现金流出)（**流入封顶 75%**，强制约束）：
  - 流出：零售/对公存款（稳定/运营分类）、30 天内到期同业负债与发行债券、
    表外项目（承诺/担保/未使用授信，表内外全覆盖）；
  - 流入：30 天内到期贷款（50%）、同业资产（100%）、非 HQLA 债券（100%）。

⚠️ 重要声明：折算系数为教学示意值（见 config.yaml），非监管正式阈值；
结果仅供学习、研究、演示，不可直接用于银行生产合规与监管报送。
"""

import logging
import math
from dataclasses import dataclass

import pandas as pd

from .fx import fx_factor, fx_weighted_sum
from .ledger_input import LedgerMetricInput
from .params import ParamSet

logger = logging.getLogger(__name__)

# 表外业务类型 → LCR 流出折算率配置键
_OB_RATE_KEY = {
    "不可撤销贷款承诺": "loan_commitment",
    "担保": "guarantee",
    "未使用授信额度": "unused_credit",
}


@dataclass
class LcrResult:
    """LCR 计量结果"""

    hqla: float
    """优质流动性资产合计（扣减与上限调整后）"""
    hqla_detail: pd.DataFrame
    """HQLA 分层明细（原始金额 / 扣减 / 上限调整 / 计入值）"""
    outflow: float
    """30 天现金流出合计"""
    outflow_detail: pd.DataFrame
    """现金流出明细（类别 / 基数 / 折算率 / 流出）"""
    inflow: float
    """30 天现金流入合计（未封顶）"""
    inflow_capped: float
    """封顶后计入的现金流入"""
    inflow_detail: pd.DataFrame
    """现金流入明细"""
    inflow_cap_applied: bool
    """是否触发 75% 流入封顶"""
    ncof: float
    """净现金流出 NCOF"""
    lcr: float
    """LCR 指标值（NCOF≤0 时为 inf）"""
    threshold: float
    """监管阈值（100%）"""
    breached: bool
    """是否低于监管阈值"""
    currency_scope: str = "all"
    """币种口径（all=本外币合并）"""
    param_version: str = ""
    """参数版本"""

    def summary(self) -> dict:
        """返回 LCR 摘要。"""
        return {
            "lcr": None if math.isinf(self.lcr) else float(self.lcr),
            "hqla": float(self.hqla),
            "outflow": float(self.outflow),
            "inflow": float(self.inflow),
            "inflow_capped": float(self.inflow_capped),
            "ncof": float(self.ncof),
            "threshold": float(self.threshold),
            "breached": bool(self.breached),
            "currency_scope": self.currency_scope,
        }


def _filter_scope(df: pd.DataFrame, currency_scope: str) -> pd.DataFrame:
    """按币种口径过滤台账（all=全部）。"""
    if currency_scope == "all":
        return df
    return df[df["currency"] == currency_scope]


def _fx_of(currency: str, fx_rates: dict[str, float], currency_scope: str) -> float:
    """口径内折算汇率：合并口径折 CNY，单币种口径不折算（转发公共实现）。"""
    return fx_factor(currency, fx_rates, currency_scope)


def compute_hqla(
    assets: pd.DataFrame, fx_rates: dict[str, float], params: ParamSet, currency_scope: str = "all"
) -> tuple:
    """计算 HQLA（分子），返回 (合计值, 分层明细表)。

    简化瀑布（教学口径）：
      1. 各层按扣减系数扣减：一级 0% / 2A 15% / 2B 50%；剔除已质押资产；
      2. 二级资产（2A+2B）合计上限 = level2_cap/(1−level2_cap) × 一级，超出先扣 2B；
      3. 2B 上限 = level2b_cap/(1−level2b_cap) × (一级 + 2A 计入值)。
    """
    haircut = params.hqla_haircut
    assets = _filter_scope(assets, currency_scope)
    eligible = assets[
        (assets["hqla_level"] != "非HQLA") & (~(assets["is_pledged"] if params.exclude_pledged else False))
    ]

    raw = {}
    for level, key in [("一级", "level1"), ("2A", "level2a"), ("2B", "level2b")]:
        subset = eligible[eligible["hqla_level"] == level]
        raw_val = fx_weighted_sum(
            subset["book_amount"], subset["currency"], fx_rates, currency_scope
        )
        raw[level] = (raw_val, float(haircut.get(key, 0.0)))

    # 用 .get 取各层（dict 由上方固定三键写入，缺省回退 0）
    l1_raw, l1_haircut = raw.get("一级", (0.0, 0.0))
    l2a_raw, l2a_haircut = raw.get("2A", (0.0, 0.0))
    l2b_raw, l2b_haircut = raw.get("2B", (0.0, 0.0))

    l1 = l1_raw * (1 - l1_haircut)
    l2a = l2a_raw * (1 - l2a_haircut)
    l2b = l2b_raw * (1 - l2b_haircut)

    # 二级资产 40% 上限（超出先扣 2B）
    level2_cap_amount = params.level2_cap / (1 - params.level2_cap) * l1
    level2_used = min(l2a + l2b, level2_cap_amount)
    l2a_used = min(l2a, level2_used)
    l2b_used = level2_used - l2a_used

    # 2B 资产 15% 上限
    cap_2b = params.level2b_cap / (1 - params.level2b_cap) * (l1 + l2a_used)
    l2b_used = min(l2b_used, cap_2b)

    detail = pd.DataFrame(
        [
            {"level": "一级", "raw_amount": l1_raw, "haircut": l1_haircut, "after_haircut": l1, "recognized": l1},
            {
                "level": "2A",
                "raw_amount": l2a_raw,
                "haircut": l2a_haircut,
                "after_haircut": l2a,
                "recognized": l2a_used,
            },
            {
                "level": "2B",
                "raw_amount": l2b_raw,
                "haircut": l2b_haircut,
                "after_haircut": l2b,
                "recognized": l2b_used,
            },
            {
                "level": "上限扣减合计",
                "raw_amount": 0.0,
                "haircut": 0.0,
                "after_haircut": 0.0,
                "recognized": (l2a + l2b) - (l2a_used + l2b_used),
            },
        ]
    )
    return l1 + l2a_used + l2b_used, detail


def compute_lcr(
    inp: LedgerMetricInput,
) -> LcrResult:
    """计算 LCR 流动性覆盖率。

    参数:
        assets / liabilities / off_balance: 台账 DataFrame。
        fx_rates: 汇率表。
        params: 监管参数集。
        currency_scope: "all"=本外币合并（折 CNY）；或单币种（原币）。

    返回:
        LcrResult: 指标值 + 分子分母明细。
    """
    assets = inp.assets
    liabilities = inp.liabilities
    off_balance = inp.off_balance
    fx_rates = inp.fx_rates
    params = inp.params
    currency_scope = inp.currency_scope
    lcr_cfg = params.lcr
    out_rates = lcr_cfg["outflow_rates"]
    in_rates = lcr_cfg["inflow_rates"]
    ob_rates = lcr_cfg["off_balance_outflow_rates"]
    inflow_cap = float(lcr_cfg["inflow_cap"])

    assets_s = _filter_scope(assets, currency_scope)
    liabs_s = _filter_scope(liabilities, currency_scope)
    ob_s = _filter_scope(off_balance, currency_scope)

    def _amt(col_amount: pd.Series, col_ccy: pd.Series) -> float:
        return fx_weighted_sum(col_amount, col_ccy, fx_rates, currency_scope)

    # ---- 分子：HQLA ----
    hqla_total, hqla_detail = compute_hqla(assets, fx_rates, params, currency_scope)

    # ---- 分母：现金流出 ----
    out_rows = []

    def _out(category, base, rate):
        out_rows.append({"category": category, "base_amount": base, "rate": rate, "outflow": base * rate})

    retail = liabs_s[liabs_s["product_type"] == "零售存款"]
    for stable, key in [(True, "retail_stable"), (False, "retail_other")]:
        subset = retail[retail["is_stable"] == stable]
        # 活期全额 + 30 天内到期定期
        base = subset[(subset["remaining_days"] < 0) | (subset["remaining_days"] <= 30)]
        _out(f"零售存款-{'稳定' if stable else '其他'}", _amt(base["balance"], base["currency"]), float(out_rates[key]))

    corp = liabs_s[liabs_s["product_type"] == "对公存款"]
    op = corp[corp["is_stable"]]
    _out("对公存款-运营性", _amt(op["balance"], op["currency"]), float(out_rates["corporate_operational"]))
    other_corp = corp[~corp["is_stable"]]
    base = other_corp[(other_corp["remaining_days"] < 0) | (other_corp["remaining_days"] <= 30)]
    _out("对公存款-其他", _amt(base["balance"], base["currency"]), float(out_rates["corporate_other"]))

    ib = liabs_s[(liabs_s["product_type"] == "同业负债") & (liabs_s["remaining_days"].between(0, 30))]
    _out("同业负债（30 天内到期）", _amt(ib["balance"], ib["currency"]), float(out_rates["interbank_30d"]))

    bond_liab = liabs_s[(liabs_s["product_type"] == "发行债券") & (liabs_s["remaining_days"].between(0, 30))]
    _out(
        "发行债券（30 天内到期）",
        _amt(bond_liab["balance"], bond_liab["currency"]),
        float(out_rates["issued_bond_30d"]),
    )

    for ob_type, key in _OB_RATE_KEY.items():
        subset = ob_s[ob_s["ob_type"] == ob_type]
        _out(f"表外-{ob_type}", _amt(subset["amount"], subset["currency"]), float(ob_rates[key]))

    outflow_detail = pd.DataFrame(out_rows)
    outflow_total = float(outflow_detail["outflow"].sum())

    # ---- 分母：现金流入（30 天内到期）----
    in_rows = []

    def _in(category, base, rate):
        in_rows.append({"category": category, "base_amount": base, "rate": rate, "inflow": base * rate})

    loan_in = assets_s[(assets_s["product_type"] == "贷款") & (assets_s["remaining_days"].between(0, 30))]
    _in("贷款（30 天内到期）", _amt(loan_in["book_amount"], loan_in["currency"]), float(in_rates["loan"]))

    ib_in = assets_s[(assets_s["product_type"] == "同业资产") & (assets_s["remaining_days"].between(0, 30))]
    _in("同业资产（30 天内到期）", _amt(ib_in["book_amount"], ib_in["currency"]), float(in_rates["interbank"]))

    bond_in = assets_s[
        (assets_s["product_type"] == "债券投资")
        & (assets_s["hqla_level"] == "非HQLA")
        & (assets_s["remaining_days"].between(0, 30))
    ]
    _in("非HQLA债券（30 天内到期）", _amt(bond_in["book_amount"], bond_in["currency"]), float(in_rates["bond"]))

    inflow_detail = pd.DataFrame(in_rows)
    inflow_total = float(inflow_detail["inflow"].sum())

    # ---- NCOF：流入封顶 75% ----
    inflow_capped = min(inflow_total, inflow_cap * outflow_total)
    cap_applied = inflow_total > inflow_cap * outflow_total
    ncof = outflow_total - inflow_capped
    lcr_value = hqla_total / ncof if ncof > 0 else math.inf
    threshold = float(params.thresholds.get("lcr", 1.0))

    logger.info(
        "LCR 计算完成（%s）：HQLA=%.2f 流出=%.2f 流入=%.2f(封顶后 %.2f) NCOF=%.2f LCR=%.2f%%",
        currency_scope,
        hqla_total,
        outflow_total,
        inflow_total,
        inflow_capped,
        ncof,
        lcr_value * 100 if not math.isinf(lcr_value) else float("inf"),
    )
    return LcrResult(
        hqla=hqla_total,
        hqla_detail=hqla_detail,
        outflow=outflow_total,
        outflow_detail=outflow_detail,
        inflow=inflow_total,
        inflow_capped=inflow_capped,
        inflow_detail=inflow_detail,
        inflow_cap_applied=cap_applied,
        ncof=ncof,
        lcr=lcr_value,
        threshold=threshold,
        breached=lcr_value < threshold,
        currency_scope=currency_scope,
        param_version=params.param_version,
    )
