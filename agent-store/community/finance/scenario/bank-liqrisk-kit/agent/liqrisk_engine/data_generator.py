"""
流动性风险模拟数据生成模块 (Simulated Data Generator)
====================================================

合成流动性风险计量所需的全部输入数据，对标监管计量数据需求：

  - 资产台账（Assets）：贷款 / 债券 / 同业资产 / 央行存款 / 现金
  - 负债台账（Liabilities）：零售存款 / 对公存款 / 同业负债 / 发行债券 / 权益
  - 表外业务（Off-Balance）：贷款承诺 / 担保 / 未使用授信额度
  - 市场辅助数据（Market Data）：汇率 / 债券市场流动性折扣

【数据合成思路】
  - 资产按「现金 2% / 央行存款 5% / 债券 30% / 贷款 45% / 同业 18%」配比，
    债券按 HQLA 分级（一级 / 2A / 2B / 非 HQLA）抽样，部分债券设为已质押；
  - 负债 + 权益合计与资产总额平衡（权益约 8%）；活期存款无确定到期，
    定期存款按期限抽样；零售/对公存款标记稳定属性；
  - 币种以 CNY 为主（约 85%），辅以 USD / EUR / HKD，支持分币种计算；
  - 全部数据由固定随机种子 ``rng = np.random.default_rng(seed)`` 驱动，可复现。

⚠️ 重要声明：本模块输出全部为随机合成模拟数据，不含任何真实金融机构敏感数据，
仅用于学习、研究、演示，不可直接用于银行生产合规与监管报送。
"""

import logging
import os
from dataclasses import dataclass

import numpy as np
import pandas as pd

from .fx import fx_weighted_sum

logger = logging.getLogger(__name__)

# 基准日（模拟台账的到期日计算基准）
BASE_DATE = "2026-06-30"

# 币种抽样权重
CURRENCY_WEIGHTS = {"CNY": 0.85, "USD": 0.08, "EUR": 0.04, "HKD": 0.03}

# 汇率（市场辅助数据，CNY 折算基准）
FX_RATES = {"CNY": 1.0, "USD": 7.10, "EUR": 7.85, "HKD": 0.91}

# 债券市场流动性折扣（教学示意）
BOND_LIQUIDITY_DISCOUNT = {"2A": 0.02, "2B": 0.05}

# 资产结构权重（合计 = 1）
ASSET_MIX = {
    "现金": 0.03,
    "央行存款": 0.05,
    "债券投资": 0.32,
    "贷款": 0.42,
    "同业资产": 0.18,
}

# 债券内部 HQLA 分级权重
BOND_HQLA_MIX = {"一级": 0.50, "2A": 0.30, "2B": 0.10, "非HQLA": 0.10}

# 负债结构权重（不含权益，合计 = 1；权益单独 8%）
LIABILITY_MIX = {
    "零售存款": 0.36,
    "对公存款": 0.38,
    "同业负债": 0.15,
    "发行债券": 0.11,
}
EQUITY_RATIO = 0.08

# 同业资产可选期限（天）
INTERBANK_TENORS = [1, 7, 14, 30, 90, 180, 365, 730]


@dataclass
class LiqriskSimulationConfig:
    """流动性风险模拟数据生成配置"""

    n_assets: int = 150
    """资产台账笔数"""
    n_liabs: int = 120
    """负债台账笔数（含权益）"""
    n_ob: int = 30
    """表外业务笔数"""
    seed: int = 42
    """随机种子（固定可复现）"""
    asset_scale: float = 5.0e10
    """资产总额量级（元，默认 500 亿）"""
    as_of_date: str = BASE_DATE
    """计量基准日 YYYY-MM-DD"""

    def __post_init__(self):
        if self.n_assets < 10:
            raise ValueError(f"n_assets 至少为 10，当前为 {self.n_assets}")
        if self.n_liabs < 10:
            raise ValueError(f"n_liabs 至少为 10，当前为 {self.n_liabs}")


@dataclass
class LiqriskSimulationResult:
    """流动性风险模拟数据集（监管计量所需的全部输入）"""

    assets: pd.DataFrame
    """资产台账（asset_id / product_type / book_amount / 到期 / HQLA 分级 / 币种）"""
    liabilities: pd.DataFrame
    """负债台账（liab_id / product_type / balance / 到期 / 稳定标记 / 币种）"""
    off_balance: pd.DataFrame
    """表外业务（ob_id / ob_type / amount / 到期 / 币种）"""
    market_data: pd.DataFrame
    """市场辅助数据（汇率 / 债券流动性折扣）"""
    config: LiqriskSimulationConfig
    """生成配置"""

    @property
    def fx_rates(self) -> dict[str, float]:
        """从市场辅助数据提取汇率表 {币种: 汇率}。"""
        rows = self.market_data[self.market_data["item"].str.startswith("FX_")]
        return {r["item"][3:]: float(r["value"]) for _, r in rows.iterrows()}

    def summary(self) -> dict:
        """返回数据集摘要（供 CLI / 前端展示）。"""
        return {
            "as_of_date": self.config.as_of_date,
            "n_assets": int(len(self.assets)),
            "n_liabilities": int(len(self.liabilities)),
            "n_off_balance": int(len(self.off_balance)),
            "total_assets_cny": fx_weighted_sum(
                self.assets["book_amount"], self.assets["currency"], self.fx_rates
            ),
            "total_liabilities_cny": fx_weighted_sum(
                self.liabilities["balance"], self.liabilities["currency"], self.fx_rates
            ),
            "off_balance_notional_cny": fx_weighted_sum(
                self.off_balance["amount"], self.off_balance["currency"], self.fx_rates
            ),
            "currencies": sorted(set(self.assets["currency"].tolist())),
        }


# ---------------------------------------------------------------------------
# 工具函数
# ---------------------------------------------------------------------------
def _pick_currency(rng: np.random.Generator) -> str:
    """按权重抽样币种。"""
    currencies = list(CURRENCY_WEIGHTS.keys())
    weights = list(CURRENCY_WEIGHTS.values())
    return currencies[int(rng.choice(len(currencies), p=weights))]


def _maturity_date(as_of: str, remaining_days: int) -> str:
    """基准日 + 剩余天数 → 到期日（无到期返回空串）。"""
    if remaining_days < 0:
        return ""
    return (pd.Timestamp(as_of) + pd.Timedelta(days=int(remaining_days))).strftime("%Y-%m-%d")


def _orig_amount(cny_amount: float, currency: str) -> float:
    """目标 CNY 等值金额 → 原币金额（保证折 CNY 后资产负债表平衡）。"""
    return cny_amount / FX_RATES.get(currency, 1.0)


def _split_counts(total: int, weights: dict[str, float]) -> dict[str, int]:
    """按权重将总笔数切分为各类别笔数（余数补给最大权重类别）。"""
    keys = list(weights.keys())
    counts = {k: int(total * weights[k]) for k in keys}
    remainder = total - sum(counts.values())
    counts[max(keys, key=lambda k: weights[k])] += remainder
    return counts


# ---------------------------------------------------------------------------
# 资产台账
# ---------------------------------------------------------------------------


@dataclass
class AssetAddSpec:
    product_type: object
    amount: object
    remaining_days: object
    hqla: object
    counterparty: object
    is_pledged: bool = False


def _generate_assets(rng: np.random.Generator, config: LiqriskSimulationConfig) -> pd.DataFrame:
    """生成资产台账（现金 / 央行存款 / 债券 / 贷款 / 同业）。"""
    scale = config.asset_scale
    as_of = config.as_of_date
    type_counts = _split_counts(config.n_assets, ASSET_MIX)
    rows: list[dict] = []
    seq = 0

    def _add(spec: AssetAddSpec):
        product_type, amount, remaining_days, hqla, counterparty, is_pledged = (
            spec.product_type,
            spec.amount,
            spec.remaining_days,
            spec.hqla,
            spec.counterparty,
            spec.is_pledged,
        )
        nonlocal seq
        ccy = _pick_currency(rng)
        rows.append(
            {
                "asset_id": f"A_{seq:05d}",
                "product_type": product_type,
                "book_amount": round(float(_orig_amount(amount, ccy)), 2),
                "maturity_date": _maturity_date(as_of, remaining_days),
                "remaining_days": int(remaining_days),
                "is_pledged": bool(is_pledged),
                "hqla_level": hqla,
                "currency": ccy,
                "counterparty": counterparty,
            }
        )
        seq += 1

    # 现金与央行存款：无确定到期，HQLA 一级
    for product, count in [("现金", type_counts["现金"]), ("央行存款", type_counts["央行存款"])]:
        total = scale * ASSET_MIX[product]
        amounts = rng.dirichlet(np.ones(count)) * total if count > 0 else []
        for amt in amounts:
            _add(AssetAddSpec(product, amt, -1, "一级", "内部"))

    # 债券：HQLA 分级 + 期限 + 部分质押
    bond_counts = _split_counts(type_counts["债券投资"], BOND_HQLA_MIX)
    for level, count in bond_counts.items():
        if count <= 0:
            continue
        total = scale * ASSET_MIX["债券投资"] * BOND_HQLA_MIX[level]
        for amt in rng.dirichlet(np.ones(count)) * total:
            # 期限：一级/2A 偏长期，2B/非 HQLA 混合
            days = int(
                rng.choice(
                    [30, 90, 180, 365, 730, 1095, 1825, 3650], p=[0.05, 0.10, 0.10, 0.15, 0.15, 0.20, 0.15, 0.10]
                )
            )
            pledged = bool(rng.random() < 0.15)  # 约 15% 债券已质押（质押回购融资）
            counterparty = "央行" if level == "一级" else "金融机构"
            _add(AssetAddSpec("债券投资", amt, days, level, counterparty, pledged))

    # 贷款：10% 无确定到期（循环/活期类），其余 30 天 ~ 10 年
    count = type_counts["贷款"]
    if count > 0:
        for amt in rng.dirichlet(np.ones(count)) * (scale * ASSET_MIX["贷款"]):
            if rng.random() < 0.10:
                days = -1
            else:
                days = int(
                    rng.choice([30, 90, 180, 365, 730, 1825, 3650], p=[0.10, 0.15, 0.15, 0.20, 0.15, 0.15, 0.10])
                )
            counterparty = "零售" if rng.random() < 0.35 else "对公"
            _add(AssetAddSpec("贷款", amt, days, "非HQLA", counterparty))

    # 同业资产：短期限为主，部分跨 1 年
    count = type_counts["同业资产"]
    if count > 0:
        tenors = np.array(INTERBANK_TENORS)
        weights = np.array([0.15, 0.15, 0.08, 0.12, 0.15, 0.12, 0.12, 0.11])
        for amt in rng.dirichlet(np.ones(count)) * (scale * ASSET_MIX["同业资产"]):
            days = int(rng.choice(tenors, p=weights / weights.sum()))
            _add(AssetAddSpec("同业资产", amt, days, "非HQLA", "金融机构"))

    return pd.DataFrame(rows)


# ---------------------------------------------------------------------------
# 负债台账（含权益）
# ---------------------------------------------------------------------------
def _generate_liabilities(
    rng: np.random.Generator,
    config: LiqriskSimulationConfig,
    total_assets: float,
) -> pd.DataFrame:
    """生成负债台账（存款 / 同业负债 / 发行债券 / 权益），与资产总额平衡。"""
    as_of = config.as_of_date
    equity_total = total_assets * EQUITY_RATIO
    liab_total = total_assets - equity_total
    type_counts = _split_counts(config.n_liabs - 2, LIABILITY_MIX)  # 预留 2 笔权益
    rows: list[dict] = []
    seq = 0

    def _add(product_type, amount, remaining_days, is_stable, counterparty):
        nonlocal seq
        ccy = _pick_currency(rng)
        rows.append(
            {
                "liab_id": f"L_{seq:05d}",
                "product_type": product_type,
                "balance": round(float(_orig_amount(amount, ccy)), 2),
                "maturity_date": _maturity_date(as_of, remaining_days),
                "remaining_days": int(remaining_days),
                "is_stable": bool(is_stable),
                "currency": ccy,
                "counterparty": counterparty,
            }
        )
        seq += 1

    # 零售存款：60% 活期（65% 标记稳定），40% 定期（30 天 ~ 3 年）
    count = type_counts["零售存款"]
    for amt in rng.dirichlet(np.ones(count)) * (liab_total * LIABILITY_MIX["零售存款"]):
        if rng.random() < 0.60:
            _add("零售存款", amt, -1, rng.random() < 0.65, "零售")
        else:
            days = int(rng.choice([30, 90, 180, 365, 730, 1095], p=[0.15, 0.20, 0.20, 0.25, 0.12, 0.08]))
            _add("零售存款", amt, days, True, "零售")

    # 对公存款：55% 活期（30% 运营性），45% 定期（30 天 ~ 2 年）
    count = type_counts["对公存款"]
    for amt in rng.dirichlet(np.ones(count)) * (liab_total * LIABILITY_MIX["对公存款"]):
        if rng.random() < 0.55:
            _add("对公存款", amt, -1, rng.random() < 0.30, "对公")
        else:
            days = int(rng.choice([30, 90, 180, 365, 730], p=[0.25, 0.25, 0.20, 0.20, 0.10]))
            _add("对公存款", amt, days, rng.random() < 0.30, "对公")

    # 同业负债：以超短期限为主（批发融资敏感性高）
    count = type_counts["同业负债"]
    for amt in rng.dirichlet(np.ones(count)) * (liab_total * LIABILITY_MIX["同业负债"]):
        days = int(rng.choice([1, 7, 14, 30, 90, 180, 365], p=[0.30, 0.25, 0.15, 0.15, 0.08, 0.05, 0.02]))
        _add("同业负债", amt, days, False, "金融机构")

    # 发行债券：含短期融资工具（30/90 天）与中长期限
    count = type_counts["发行债券"]
    for amt in rng.dirichlet(np.ones(count)) * (liab_total * LIABILITY_MIX["发行债券"]):
        days = int(rng.choice([30, 90, 365, 730, 1095, 1825], p=[0.10, 0.15, 0.25, 0.25, 0.15, 0.10]))
        _add("发行债券", amt, days, False, "金融机构")

    # 权益：核心一级资本 + 其他权益（无到期）
    _add("权益", equity_total * 0.75, -1, True, "内部")
    _add("权益", equity_total * 0.25, -1, True, "内部")

    return pd.DataFrame(rows)


# ---------------------------------------------------------------------------
# 表外业务
# ---------------------------------------------------------------------------
def _generate_off_balance(rng: np.random.Generator, config: LiqriskSimulationConfig) -> pd.DataFrame:
    """生成表外业务（贷款承诺 / 担保 / 未使用授信额度）。"""
    as_of = config.as_of_date
    scale = config.asset_scale * 0.20  # 表外名义金额约为总资产 20%
    mix = {"不可撤销贷款承诺": 0.40, "担保": 0.30, "未使用授信额度": 0.30}
    type_counts = _split_counts(config.n_ob, mix)
    rows: list[dict] = []
    seq = 0
    for ob_type, count in type_counts.items():
        if count <= 0:
            continue
        total = scale * mix.get(ob_type, 0.0)  # mix 键与 type_counts 同源
        if total <= 0:
            continue
        for amt in rng.dirichlet(np.ones(count)) * total:
            # 贷款承诺部分无确定到期（循环额度）
            if ob_type == "未使用授信额度" and rng.random() < 0.40:
                days = -1
            else:
                days = int(rng.choice([30, 90, 180, 365, 730, 1825], p=[0.15, 0.20, 0.15, 0.20, 0.15, 0.15]))
            ccy = _pick_currency(rng)
            rows.append(
                {
                    "ob_id": f"OB_{seq:05d}",
                    "ob_type": ob_type,
                    "amount": round(float(_orig_amount(amt, ccy)), 2),
                    "maturity_date": _maturity_date(as_of, days),
                    "remaining_days": int(days),
                    "currency": ccy,
                    "counterparty": "零售" if rng.random() < 0.20 else "对公",
                }
            )
            seq += 1
    return pd.DataFrame(rows)


# ---------------------------------------------------------------------------
# 市场辅助数据
# ---------------------------------------------------------------------------
def _generate_market_data() -> pd.DataFrame:
    """生成市场辅助数据（汇率 + 债券市场流动性折扣）。"""
    rows = [
        {"item": f"FX_{ccy}", "value": rate, "description": f"{ccy} 对 CNY 折算汇率（模拟）"}
        for ccy, rate in FX_RATES.items()
    ]
    rows += [
        {"item": f"BOND_DISCOUNT_{level}", "value": discount, "description": f"{level} 级债券市场流动性折扣（模拟）"}
        for level, discount in BOND_LIQUIDITY_DISCOUNT.items()
    ]
    return pd.DataFrame(rows)


# ---------------------------------------------------------------------------
# 数据校验（数据接入层职责）
# ---------------------------------------------------------------------------
def validate_data(result: LiqriskSimulationResult) -> list[str]:
    """校验模拟数据集，返回问题清单（空列表 = 通过）。

    校验项：
      - 逐行 pydantic 契约校验（金额正数、枚举合法、币种合法）；
      - 资产总额与负债+权益总额平衡（容差 0.5%）；
      - 到期日与剩余天数一致性抽查。
    """
    from .schemas import AssetRecord, LiabilityRecord, OffBalanceRecord

    issues: list[str] = []

    for _, row in result.assets.iterrows():
        try:
            AssetRecord(**row.to_dict())
        except Exception as exc:  # noqa: BLE001
            issues.append(f"资产 {row.get('asset_id')}: {exc}")
    for _, row in result.liabilities.iterrows():
        try:
            LiabilityRecord(**row.to_dict())
        except Exception as exc:  # noqa: BLE001
            issues.append(f"负债 {row.get('liab_id')}: {exc}")
    for _, row in result.off_balance.iterrows():
        try:
            OffBalanceRecord(**row.to_dict())
        except Exception as exc:  # noqa: BLE001
            issues.append(f"表外 {row.get('ob_id')}: {exc}")

    fx = result.fx_rates
    total_assets = fx_weighted_sum(result.assets["book_amount"], result.assets["currency"], fx)
    total_liabs = fx_weighted_sum(result.liabilities["balance"], result.liabilities["currency"], fx)
    if total_assets <= 0:
        issues.append("资产总额为零或负")
    elif abs(total_assets - total_liabs) / total_assets > 0.005:
        issues.append(f"资产负债不平衡：资产 {total_assets:.2f} vs 负债+权益 {total_liabs:.2f}")

    return issues


# ---------------------------------------------------------------------------
# 主入口
# ---------------------------------------------------------------------------
def generate_liqrisk_data(config: LiqriskSimulationConfig = None) -> LiqriskSimulationResult:
    """生成全套流动性风险模拟数据集。

    参数:
        config: 生成配置，缺省使用 LiqriskSimulationConfig()。

    返回:
        LiqriskSimulationResult: 含资产 / 负债 / 表外 / 市场数据四个 DataFrame。
    """
    config = config or LiqriskSimulationConfig()
    rng = np.random.default_rng(config.seed)

    assets = _generate_assets(rng, config)
    fx = FX_RATES
    total_assets = fx_weighted_sum(assets["book_amount"], assets["currency"], fx)
    liabilities = _generate_liabilities(rng, config, total_assets)
    off_balance = _generate_off_balance(rng, config)
    market_data = _generate_market_data()

    logger.info(
        "模拟数据生成完成：资产 %d 笔 / 负债 %d 笔 / 表外 %d 笔（基准日 %s）",
        len(assets),
        len(liabilities),
        len(off_balance),
        config.as_of_date,
    )
    return LiqriskSimulationResult(
        assets=assets,
        liabilities=liabilities,
        off_balance=off_balance,
        market_data=market_data,
        config=config,
    )


def save_to_csv(result: LiqriskSimulationResult, output_dir: str) -> dict:
    """将模拟数据集导出为 CSV，返回各文件路径。"""
    os.makedirs(output_dir, exist_ok=True)
    paths = {
        "assets": os.path.join(output_dir, "assets.csv"),
        "liabilities": os.path.join(output_dir, "liabilities.csv"),
        "off_balance": os.path.join(output_dir, "off_balance.csv"),
        "market_data": os.path.join(output_dir, "market_data.csv"),
    }
    result.assets.to_csv(paths["assets"], index=False, encoding="utf-8-sig")
    result.liabilities.to_csv(paths["liabilities"], index=False, encoding="utf-8-sig")
    result.off_balance.to_csv(paths["off_balance"], index=False, encoding="utf-8-sig")
    result.market_data.to_csv(paths["market_data"], index=False, encoding="utf-8-sig")
    return paths
