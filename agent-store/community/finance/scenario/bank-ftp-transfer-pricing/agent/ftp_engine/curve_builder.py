"""
FTP 收益率曲线构建模块 (Yield Curve Builder)
==========================================

构建银行内部资金收益率曲线（模拟），并提供期限插值与利率场景扰动能力。

【什么是 FTP 收益率曲线？】
FTP 收益率曲线表示银行资金中心在不同期限上「买入 / 卖出」内部资金的基准价格。
它是 FTP 定价的锚：一笔业务先按自身期限取曲线上的基准利率，再叠加业务点差。

【模块能力】
  - 定义期限点（0D/1M/3M/6M/1Y/3Y/5Y）及对应的内部资金基准利率
  - 线性插值：任意期限（年）映射到曲线上的基准利率
  - 场景扰动：升息（+bps）/ 降息（-bps），观察利率变动对客户盈利的冲击
  - 现金流拆分法所需的逐期贴现率查询

【说明】
本工程使用模拟曲线，基准利率为手写的合成数值，非真实市场行情。
"""

import logging
from dataclasses import (
    dataclass,
    field,
)

import numpy as np

logger = logging.getLogger(__name__)

# 标准期限点标签与对应的期限（单位：年）
# 0D（隔夜）≈ 1/365，其余按月/年折算
TENOR_LABELS = ["0D", "1M", "3M", "6M", "1Y", "3Y", "5Y"]
TENORS_YEARS = [1.0 / 365.0, 1.0 / 12.0, 3.0 / 12.0, 6.0 / 12.0, 1.0, 3.0, 5.0]

# 基准内部资金利率（小数），模拟一条正常上倾的收益率曲线
BASE_RATES = [0.0150, 0.0180, 0.0200, 0.0220, 0.0250, 0.0300, 0.0330]


@dataclass
class YieldCurve:
    """FTP 收益率曲线 —— 期限与基准利率的对应关系"""

    tenors: list[float] = field(default_factory=lambda: list(TENORS_YEARS))
    """期限点（单位：年），与 rates 一一对应，必须升序排列"""
    rates: list[float] = field(default_factory=lambda: list(BASE_RATES))
    """各期限点对应的内部资金基准利率（小数，如 0.025 表示 2.5%）"""
    labels: list[str] = field(default_factory=lambda: list(TENOR_LABELS))
    """期限点中文/英文标签（0D/1M/3M/6M/1Y/3Y/5Y）"""
    scenario: str = "base"
    """当前场景标识: base / up / down"""

    def __post_init__(self):
        if len(self.tenors) != len(self.rates):
            raise ValueError(f"期限点与利率数量不一致: tenors={len(self.tenors)}, rates={len(self.rates)}")
        # 保证期限升序（插值依赖单调递增）；用切片原位更新，避免在 __init__ 外新建实例属性
        order = np.argsort(self.tenors)
        self.tenors[:] = [self.tenors[i] for i in order]
        self.rates[:] = [self.rates[i] for i in order]

    def interpolate(self, term_years: float) -> float:
        """线性插值获取任意期限的基准利率。

        参数:
            term_years: 业务期限（单位：年），如 0.5 表示半年、3.0 表示 3 年。

        返回:
            该期限对应的基准利率（小数）。

        边界处理：期限落在曲线两端之外时，取最近端点的利率（平延外推）。
        """
        term = max(0.0, float(term_years))
        tenors = np.asarray(self.tenors, dtype=float)
        rates = np.asarray(self.rates, dtype=float)

        # 两端外推
        if term <= tenors[0]:
            return float(rates[0])
        if term >= tenors[-1]:
            return float(rates[-1])

        # 线性插值
        return float(np.interp(term, tenors, rates))

    def shift(self, bps: float) -> "YieldCurve":
        """对整条曲线做平行移动（升息 / 降息）。

        参数:
            bps: 移动幅度（基点）。正数升息，负数降息。如 +50 表示 +50bps。

        返回:
            平移后的新曲线（不修改原曲线）。
        """
        delta = bps / 10000.0
        new_rates = [r + delta for r in self.rates]
        return YieldCurve(
            tenors=list(self.tenors),
            rates=new_rates,
            labels=list(self.labels),
            scenario=self.scenario,
        )

    def to_records(self) -> list[dict]:
        """转为记录列表，便于 DataFrame / 报表 / 图表输出。"""
        return [
            {"tenor": label, "years": round(y, 6), "rate": r}
            for label, y, r in zip(self.labels, self.tenors, self.rates)
        ]

    def rate_table(self) -> "pd.DataFrame":  # noqa: F821
        """返回 DataFrame 形态的曲线表（供报表导出）。"""
        import pandas as pd

        return pd.DataFrame(self.to_records())


def build_base_curve(seed: int = 42) -> YieldCurve:
    """构建基准收益率曲线（确定性，可复现）。

    参数:
        seed: 保留参数，本实现返回固定基准曲线，保证测试与演示可复现。
              如需模拟带微小随机扰动的曲线，可在此处基于 seed 叠加噪声。

    返回:
        YieldCurve: 基准曲线（scenario="base"）。
    """
    del seed  # 当前实现为确定性基准曲线
    return YieldCurve(
        tenors=list(TENORS_YEARS),
        rates=list(BASE_RATES),
        labels=list(TENOR_LABELS),
        scenario="base",
    )


def build_scenario_curve(base: YieldCurve, bps: float, name: str = "") -> YieldCurve:
    """基于基准曲线生成场景曲线（升息 / 降息）。

    参数:
        base: 基准曲线。
        bps: 平行移动基点（正升负降）。
        name: 场景标识，如 "up" / "down"，缺省按 bps 正负推断。

    返回:
        YieldCurve: 平移后的曲线。
    """
    if not name:
        name = "up" if bps > 0 else ("down" if bps < 0 else "base")
    shifted = base.shift(bps)
    shifted.scenario = name
    return shifted


def tenor_years(term: float, unit: str = "years") -> float:
    """单位换算辅助：将常见期限单位统一折算为「年」。

    参数:
        term: 数值。
        unit: 单位，支持 "years"/"months"/"days"。

    返回:
        折算后的年数。
    """
    unit = unit.lower()
    if unit == "years":
        return float(term)
    if unit == "months":
        return float(term) / 12.0
    if unit == "days":
        return float(term) / 365.0
    raise ValueError(f"不支持的期限单位: {unit}")
