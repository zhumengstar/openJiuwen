"""
市场风险模拟数据生成模块 (Simulated Data Generator)
==================================================

合成市场风险计量所需的全部输入数据，对标监管计量数据需求：

  - 交易账户头寸（Trading Positions）：债券 / 利率衍生品 / 外汇敞口 / 股票 / 商品
  - 银行账户头寸（Banking Positions）：贷款 / 存款 / 持有至到期债券 / FTP 台账
  - 风险因子时间序列：利率 / 汇率 / 股指 / 商品日收益（含注入的压力窗口）
  - 市场辅助数据：汇率

【数据合成思路】
  - 交易头寸按「债券 32% / 利率衍生品 18% / 外汇 15% / 股票 22% / 商品 13%」配比，
    衍生品以 delta 映射底层风险因子（不直接使用名义本金），债券按期限映射利率因子；
  - 风险因子时序为带波动聚集的正态日收益，注入两段压力窗口
    （股灾与流动性危机 / 汇率剧烈波动）供 sVaR 自动选窗与历史压力测试使用；
  - 全部数据由固定随机种子驱动，可复现。

⚠️ 重要声明：本模块输出全部为随机合成模拟数据，不含任何真实金融机构敏感数据，
仅用于学习、研究、演示，不可直接用于银行生产合规与监管报送。
"""

import logging
import os
from dataclasses import dataclass

import numpy as np
import pandas as pd

logger = logging.getLogger(__name__)

# 基准日（风险因子时序的截止日）
BASE_DATE = "2026-06-30"

# 币种抽样权重与汇率（市场辅助数据）
CURRENCY_WEIGHTS = {"CNY": 0.80, "USD": 0.10, "EUR": 0.06, "HKD": 0.04}
FX_RATES = {"CNY": 1.0, "USD": 7.10, "EUR": 7.85, "HKD": 0.91}

# 交易账户产品结构（合计 = 1）
TRADING_MIX = {
    "债券": 0.32,
    "利率衍生品": 0.18,
    "外汇敞口": 0.15,
    "股票": 0.22,
    "商品": 0.13,
}

# 银行账户产品结构（合计 = 1）
BANKING_MIX = {"贷款": 0.45, "存款": 0.35, "持有至到期债券": 0.12, "FTP台账": 0.08}

# 风险因子初始水平（时序起点，教学示意）
FACTOR_INITIAL_LEVELS = {
    "RATE_3M": 0.020,
    "RATE_1Y": 0.025,
    "RATE_5Y": 0.032,
    "FX_USD": 7.10,
    "FX_EUR": 7.85,
    "EQ_INDEX": 3500.0,
    "CMD_GOLD": 550.0,
    "CMD_COPPER": 72000.0,
}

# 风险因子年化漂移（教学示意）
FACTOR_ANNUAL_MEAN = {
    "RATE_3M": 0.0,
    "RATE_1Y": 0.0,
    "RATE_5Y": 0.0,
    "FX_USD": 0.02,
    "FX_EUR": 0.01,
    "EQ_INDEX": 0.08,
    "CMD_GOLD": 0.05,
    "CMD_COPPER": 0.04,
}

TRADING_DAYS = 252


@dataclass
class MktriskSimulationConfig:
    """市场风险模拟数据生成配置"""

    n_trading: int = 90
    """交易账户头寸笔数"""
    n_banking: int = 80
    """银行账户头寸笔数"""
    seed: int = 42
    """随机种子（固定可复现）"""
    trading_scale: float = 5.0e9
    """交易账户总市值量级（元）"""
    banking_scale: float = 8.0e10
    """银行账户总余额量级（元）"""
    as_of_date: str = BASE_DATE
    """计量基准日 YYYY-MM-DD"""

    def __post_init__(self):
        if self.n_trading < 10:
            raise ValueError(f"n_trading 至少为 10，当前为 {self.n_trading}")
        if self.n_banking < 10:
            raise ValueError(f"n_banking 至少为 10，当前为 {self.n_banking}")


@dataclass
class MktriskSimulationResult:
    """市场风险模拟数据集（计量所需的全部输入）"""

    trading_positions: pd.DataFrame
    """交易账户头寸（position_id / product_type / 市值 / 因子 / delta / 方向 / 币种）"""
    banking_positions: pd.DataFrame
    """银行账户头寸（position_id / product_type / 余额 / 重定价天数 / 方向）"""
    factor_returns: pd.DataFrame
    """风险因子日收益时序（行=交易日，列=因子）"""
    factor_levels: pd.DataFrame
    """风险因子水平时序（收益率曲线 / 价格）"""
    market_data: pd.DataFrame
    """市场辅助数据（汇率）"""
    config: MktriskSimulationConfig
    """生成配置"""

    @property
    def fx_rates(self) -> dict[str, float]:
        """从市场辅助数据提取汇率表。"""
        rows = self.market_data[self.market_data["item"].str.startswith("FX_")]
        return {r["item"][3:]: float(r["value"]) for _, r in rows.iterrows()}

    def summary(self) -> dict:
        """返回数据集摘要（供 CLI / 前端展示）。"""
        fx = self.fx_rates
        return {
            "as_of_date": self.config.as_of_date,
            "n_trading": int(len(self.trading_positions)),
            "n_banking": int(len(self.banking_positions)),
            "trading_mv_cny": float(
                (self.trading_positions["market_value"] * self.trading_positions["currency"].map(fx)).sum()
            ),
            "banking_balance_cny": float(
                (self.banking_positions["balance"] * self.banking_positions["currency"].map(fx)).sum()
            ),
            "n_factor_days": int(len(self.factor_returns)),
            "risk_factors": list(self.factor_returns.columns),
        }


# ---------------------------------------------------------------------------
# 工具函数
# ---------------------------------------------------------------------------
def _pick_currency(rng: np.random.Generator) -> str:
    currencies = list(CURRENCY_WEIGHTS.keys())
    weights = list(CURRENCY_WEIGHTS.values())
    return currencies[int(rng.choice(len(currencies), p=weights))]


def _split_counts(total: int, weights: dict[str, float]) -> dict[str, int]:
    keys = list(weights.keys())
    counts = {k: int(total * weights[k]) for k in keys}
    remainder = total - sum(counts.values())
    counts[max(keys, key=lambda k: weights[k])] += remainder
    return counts


def _maturity_date(as_of: str, remaining_days: int) -> str:
    if remaining_days < 0:
        return ""
    return (pd.Timestamp(as_of) + pd.Timedelta(days=int(remaining_days))).strftime("%Y-%m-%d")


def rate_factor_by_days(days: int) -> str:
    """债券剩余期限 → 利率风险因子标签。"""
    if days < 0:
        return "RATE_5Y"
    if days <= 90:
        return "RATE_3M"
    if days <= 1095:
        return "RATE_1Y"
    return "RATE_5Y"


# ---------------------------------------------------------------------------
# 交易账户头寸
# ---------------------------------------------------------------------------


@dataclass
class TradingAddSpec:
    product_type: object
    risk_category: object
    mv: object
    notional: object
    days: object
    factor: object
    direction: object
    delta: object
    duration: float = 0.0
    convexity: float = 0.0


@dataclass
class BankingAddSpec:
    product_type: object
    balance: object
    rate_type: object
    repricing_days: object
    direction: object
    rate: object


def _generate_trading(rng: np.random.Generator, config: MktriskSimulationConfig) -> pd.DataFrame:
    """生成交易账户头寸（含衍生品 delta 映射）。"""
    scale = config.trading_scale
    as_of = config.as_of_date
    type_counts = _split_counts(config.n_trading, TRADING_MIX)
    rows: list[dict] = []
    seq = 0

    def _add(spec: TradingAddSpec):
        (product_type, risk_category, mv, notional, days, factor, direction, delta, duration, convexity) = (
            spec.product_type,
            spec.risk_category,
            spec.mv,
            spec.notional,
            spec.days,
            spec.factor,
            spec.direction,
            spec.delta,
            spec.duration,
            spec.convexity,
        )
        nonlocal seq
        ccy = _pick_currency(rng)
        rows.append(
            {
                "position_id": f"T_{seq:05d}",
                "account_type": "交易",
                "product_type": product_type,
                "risk_category": risk_category,
                "currency": ccy,
                "notional": round(float(notional / FX_RATES.get(ccy, 1.0)), 2),
                "market_value": round(float(mv / FX_RATES.get(ccy, 1.0)), 2),
                "duration": round(float(duration), 4),
                "convexity": round(float(convexity), 6),
                "maturity_date": _maturity_date(as_of, days),
                "remaining_days": int(days),
                "factor": factor,
                "direction": int(direction),
                "delta": round(float(delta), 6),
            }
        )
        seq += 1

    # 债券：期限映射利率因子，部分空头
    for amt in rng.dirichlet(np.ones(type_counts["债券"])) * (scale * TRADING_MIX["债券"]):
        days = int(rng.choice([60, 180, 365, 730, 1825, 3650], p=[0.10, 0.15, 0.20, 0.20, 0.20, 0.15]))
        duration = min(days / 365.0, 8.0) * float(rng.uniform(0.70, 0.90))
        _add(
            TradingAddSpec(
                "债券",
                "利率",
                amt,
                amt * float(rng.uniform(0.95, 1.10)),
                days,
                rate_factor_by_days(days),
                1 if rng.random() < 0.80 else -1,
                1.0,
                duration=duration,
                convexity=duration * duration * 0.5,
            )
        )

    # 利率衍生品：名义本金 ≫ 市值，delta 映射
    for amt in rng.dirichlet(np.ones(type_counts["利率衍生品"])) * (scale * TRADING_MIX["利率衍生品"]):
        factor = ["RATE_3M", "RATE_1Y", "RATE_5Y"][int(rng.integers(0, 3))]
        days = int(rng.choice([180, 365, 1095, 1825, 3650], p=[0.15, 0.25, 0.25, 0.20, 0.15]))
        _add(
            TradingAddSpec(
                "利率衍生品",
                "利率",
                amt,
                amt * float(rng.uniform(8.0, 20.0)),
                days,
                factor,
                1 if rng.random() < 0.55 else -1,
                float(rng.uniform(0.30, 0.90)),
            )
        )

    # 外汇敞口：远期/即期
    for amt in rng.dirichlet(np.ones(type_counts["外汇敞口"])) * (scale * TRADING_MIX["外汇敞口"]):
        factor = "FX_USD" if rng.random() < 0.65 else "FX_EUR"
        days = int(rng.choice([30, 90, 180, 365], p=[0.30, 0.30, 0.25, 0.15]))
        _add(TradingAddSpec("外汇敞口", "汇率", amt, amt, days, factor, 1 if rng.random() < 0.60 else -1, 1.0))

    # 股票：beta 映射股指因子
    for amt in rng.dirichlet(np.ones(type_counts["股票"])) * (scale * TRADING_MIX["股票"]):
        _add(
            TradingAddSpec(
                "股票",
                "股票",
                amt,
                amt,
                -1,
                "EQ_INDEX",
                1 if rng.random() < 0.85 else -1,
                float(rng.uniform(0.80, 1.30)),
            )
        )

    # 商品：黄金 / 铜
    for amt in rng.dirichlet(np.ones(type_counts["商品"])) * (scale * TRADING_MIX["商品"]):
        factor = "CMD_GOLD" if rng.random() < 0.55 else "CMD_COPPER"
        _add(
            TradingAddSpec(
                "商品",
                "商品",
                amt,
                amt * float(rng.uniform(1.0, 1.5)),
                -1,
                factor,
                1 if rng.random() < 0.70 else -1,
                1.0,
            )
        )

    return pd.DataFrame(rows)


# ---------------------------------------------------------------------------
# 银行账户头寸（IRRBB 输入）
# ---------------------------------------------------------------------------
def _generate_banking(rng: np.random.Generator, config: MktriskSimulationConfig) -> pd.DataFrame:
    """生成银行账户头寸（存贷款 / HTM 债券 / FTP）。"""
    scale = config.banking_scale
    type_counts = _split_counts(config.n_banking, BANKING_MIX)
    rows: list[dict] = []
    seq = 0

    def _add(spec: BankingAddSpec):
        product_type, balance, rate_type, repricing_days, direction, rate = (
            spec.product_type,
            spec.balance,
            spec.rate_type,
            spec.repricing_days,
            spec.direction,
            spec.rate,
        )
        nonlocal seq
        ccy = _pick_currency(rng)
        rows.append(
            {
                "position_id": f"B_{seq:05d}",
                "account_type": "银行",
                "product_type": product_type,
                "balance": round(float(balance / FX_RATES.get(ccy, 1.0)), 2),
                "rate_type": rate_type,
                "repricing_days": int(repricing_days),
                "currency": ccy,
                "direction": int(direction),
                "rate": round(float(rate), 6),
            }
        )
        seq += 1

    # 贷款：固定利率，重定价=剩余期限
    for amt in rng.dirichlet(np.ones(type_counts["贷款"])) * (scale * BANKING_MIX["贷款"]):
        days = int(rng.choice([90, 365, 730, 1825, 3650], p=[0.10, 0.20, 0.25, 0.25, 0.20]))
        _add(BankingAddSpec("贷款", amt, "固定", days, 1, float(rng.uniform(0.035, 0.055))))

    # 存款：浮动利率，短重定价
    for amt in rng.dirichlet(np.ones(type_counts["存款"])) * (scale * BANKING_MIX["存款"]):
        days = int(rng.choice([1, 7, 30, 60, 90], p=[0.25, 0.20, 0.25, 0.15, 0.15]))
        _add(BankingAddSpec("存款", amt, "浮动", days, -1, float(rng.uniform(0.015, 0.025))))

    # 持有至到期债券：固定利率
    for amt in rng.dirichlet(np.ones(type_counts["持有至到期债券"])) * (scale * BANKING_MIX["持有至到期债券"]):
        days = int(rng.choice([365, 1095, 1825, 3650], p=[0.25, 0.30, 0.25, 0.20]))
        _add(BankingAddSpec("持有至到期债券", amt, "固定", days, 1, float(rng.uniform(0.025, 0.035))))

    # FTP 台账：内部资金转移定价
    for amt in rng.dirichlet(np.ones(type_counts["FTP台账"])) * (scale * BANKING_MIX["FTP台账"]):
        days = int(rng.choice([30, 90, 180], p=[0.35, 0.40, 0.25]))
        _add(
            BankingAddSpec(
                "FTP台账", amt, "浮动", days, 1 if rng.random() < 0.5 else -1, float(rng.uniform(0.020, 0.030))
            )
        )

    return pd.DataFrame(rows)


# ---------------------------------------------------------------------------
# 风险因子时间序列（含压力窗口注入）
# ---------------------------------------------------------------------------
def _generate_factor_series(rng: np.random.Generator, params_sim: dict, as_of: str) -> tuple:
    """生成风险因子日收益与水平时序。

    返回:
        (factor_returns, factor_levels): 均为 DataFrame，行=交易日。
    """
    n_days = int(params_sim["n_days"])
    annual_vol = params_sim["annual_vol"]
    stress_mult = float(params_sim["stress_vol_multiplier"])
    mean_shift = float(params_sim["stress_mean_shift"])
    windows = params_sim["stress_windows"]

    end = pd.Timestamp(as_of)
    dates = pd.bdate_range(end=end, periods=n_days)
    factors = list(annual_vol.keys())

    returns = np.zeros((n_days, len(factors)))
    for j, f in enumerate(factors):
        daily_vol = float(annual_vol[f]) / np.sqrt(TRADING_DAYS)
        daily_mean = float(FACTOR_ANNUAL_MEAN.get(f, 0.0)) / TRADING_DAYS
        returns[:, j] = rng.normal(daily_mean, daily_vol, size=n_days)

    # 压力窗口注入：波动放大 + 负向漂移
    for win in windows:
        lo, hi = int(win["start"]), int(win["end"])
        lo, hi = max(lo, 0), min(hi, n_days)
        for j, f in enumerate(factors):
            if win["name"] == "汇率剧烈波动" and not f.startswith("FX_"):
                continue
            daily_vol = float(annual_vol[f]) / np.sqrt(TRADING_DAYS) * stress_mult
            segment = rng.normal(mean_shift, daily_vol, size=hi - lo)
            returns[lo:hi, j] = segment

    returns_df = pd.DataFrame(returns, index=dates, columns=factors)
    levels_df = pd.DataFrame(
        {f: FACTOR_INITIAL_LEVELS.get(f, 100.0) * (1 + returns_df[f]).cumprod() for f in factors},
        index=dates,
    )
    return returns_df, levels_df


def _generate_market_data() -> pd.DataFrame:
    """生成市场辅助数据（汇率）。"""
    rows = [
        {"item": f"FX_{ccy}", "value": rate, "description": f"{ccy} 对 CNY 折算汇率（模拟）"}
        for ccy, rate in FX_RATES.items()
    ]
    return pd.DataFrame(rows)


# ---------------------------------------------------------------------------
# 数据校验
# ---------------------------------------------------------------------------
def validate_data(result: MktriskSimulationResult) -> list[str]:
    """校验模拟数据集，返回问题清单（空列表 = 通过）。"""
    from .schemas import BankingPosition, TradingPosition

    issues: list[str] = []
    for _, row in result.trading_positions.iterrows():
        try:
            TradingPosition(**row.to_dict())
        except Exception as exc:  # noqa: BLE001
            issues.append(f"交易头寸 {row.get('position_id')}: {exc}")
    for _, row in result.banking_positions.iterrows():
        try:
            BankingPosition(**row.to_dict())
        except Exception as exc:  # noqa: BLE001
            issues.append(f"银行头寸 {row.get('position_id')}: {exc}")

    if result.trading_positions["market_value"].sum() <= 0:
        issues.append("交易账户总市值非正")
    if result.banking_positions["balance"].sum() <= 0:
        issues.append("银行账户总余额非正")
    unknown_factors = set(result.trading_positions["factor"]) - set(result.factor_returns.columns)
    if unknown_factors:
        issues.append(f"头寸映射了未知风险因子: {sorted(unknown_factors)}")
    return issues


# ---------------------------------------------------------------------------
# 主入口
# ---------------------------------------------------------------------------
def generate_mktrisk_data(
    config: MktriskSimulationConfig = None,
    params_sim: dict = None,
) -> MktriskSimulationResult:
    """生成全套市场风险模拟数据集。

    参数:
        config: 生成配置，缺省使用 MktriskSimulationConfig()。
        params_sim: 因子模拟参数（factor_simulation 段），缺省加载内置配置。

    返回:
        MktriskSimulationResult: 交易头寸 / 银行头寸 / 因子时序 / 市场数据。
    """
    config = config or MktriskSimulationConfig()
    rng = np.random.default_rng(config.seed)

    if params_sim is None:
        from .params import load_params

        params_sim = load_params().factor_simulation

    trading = _generate_trading(rng, config)
    banking = _generate_banking(rng, config)
    factor_returns, factor_levels = _generate_factor_series(rng, params_sim, config.as_of_date)
    market_data = _generate_market_data()

    logger.info(
        "模拟数据生成完成：交易头寸 %d 笔 / 银行头寸 %d 笔 / 因子 %d 天 × %d 个",
        len(trading),
        len(banking),
        len(factor_returns),
        factor_returns.shape[1],
    )
    return MktriskSimulationResult(
        trading_positions=trading,
        banking_positions=banking,
        factor_returns=factor_returns,
        factor_levels=factor_levels,
        market_data=market_data,
        config=config,
    )


def save_to_csv(result: MktriskSimulationResult, output_dir: str) -> dict:
    """将模拟数据集导出为 CSV，返回各文件路径。"""
    os.makedirs(output_dir, exist_ok=True)
    paths = {
        "trading_positions": os.path.join(output_dir, "trading_positions.csv"),
        "banking_positions": os.path.join(output_dir, "banking_positions.csv"),
        "factor_returns": os.path.join(output_dir, "factor_returns.csv"),
        "market_data": os.path.join(output_dir, "market_data.csv"),
    }
    result.trading_positions.to_csv(paths["trading_positions"], index=False, encoding="utf-8-sig")
    result.banking_positions.to_csv(paths["banking_positions"], index=False, encoding="utf-8-sig")
    result.factor_returns.reset_index().rename(columns={"index": "date"}).to_csv(
        paths["factor_returns"], index=False, encoding="utf-8-sig"
    )
    result.market_data.to_csv(paths["market_data"], index=False, encoding="utf-8-sig")
    return paths
