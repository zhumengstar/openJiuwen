"""
VaR 回测模块 (Backtesting)
=========================

模块 5：对比每日实际损益与 1 日 VaR 预测（使用前一日预测值），
统计突破次数，按监管框架输出绿区 / 黄区 / 红区与附加资本乘数：

  - 绿区（≤4 次）：附加 +0.00；
  - 黄区（5~9 次）：附加 +0.40 ~ +0.85（按次数查表）；
  - 红区（≥10 次）：模型不被接受，需重检。

回测使用理论损益（线性重定价口径）；真实机构应对比实际损益与
干净损益并分别统计。

⚠️ 重要声明：本模块基于模拟数据，仅供学习、研究、演示，
不可直接用于银行生产合规与监管报送。
"""

import logging
from dataclasses import dataclass

import pandas as pd

from .params import ParamSet
from .var import VarResult

logger = logging.getLogger(__name__)


@dataclass
class BacktestResult:
    """VaR 回测结果"""

    horizon_days: int
    """回测窗口（交易日）"""
    n_exceptions: int
    """突破次数"""
    exception_rate: float
    """突破频率"""
    zone: str
    """监管分区（绿区/黄区/红区）"""
    plus_factor: float
    """附加资本乘数"""
    model_rejected: bool
    """模型是否不被接受（红区）"""
    exceptions_detail: pd.DataFrame
    """逐日明细（日期 / 损益 / 1d-VaR 预测 / 是否突破）"""
    param_version: str = ""

    def summary(self) -> dict:
        """返回回测摘要。"""
        return {
            "horizon_days": int(self.horizon_days),
            "n_exceptions": int(self.n_exceptions),
            "exception_rate": float(self.exception_rate),
            "zone": self.zone,
            "plus_factor": float(self.plus_factor),
            "model_rejected": bool(self.model_rejected),
        }


def run_backtest(var_result: VarResult, params: ParamSet) -> BacktestResult:
    """执行 VaR 回测（1 日口径，滚动历史模拟预测）。"""
    bt = params.backtest
    horizon = int(bt["horizon_days"])
    confidence = var_result.confidence
    q = 1 - confidence

    pnl = var_result.pnl
    # 1d-VaR 预测：过去 250 日损益的 1% 分位数（使用前一日信息 → shift）
    var_1d = -(pnl.rolling(horizon).quantile(q)).shift(1)

    detail = pd.DataFrame(
        {
            "date": pnl.index,
            "pnl": pnl.to_numpy(),
            "var_1d": var_1d.to_numpy(),
        }
    ).dropna()
    detail = detail.iloc[-horizon:]
    detail["exception"] = detail["pnl"] < -detail["var_1d"]

    n_exceptions = int(detail["exception"].sum())
    exception_rate = n_exceptions / max(len(detail), 1)

    # 监管分区与附加乘数
    red_min = int(bt["red_zone_min_exceptions"])
    if n_exceptions >= red_min:
        zone = bt["red_zone_label"]
        plus = 0.0
        rejected = True
    else:
        zone = bt["plus_factors"][0]["zone"]
        plus = float(bt["plus_factors"][0]["plus"])
        rejected = False
        for rule in bt["plus_factors"]:
            if n_exceptions <= int(rule["max_exceptions"]):
                zone = rule["zone"]
                plus = float(rule["plus"])
                break

    logger.info("回测完成：%d 日窗口突破 %d 次（%s，附加 +%.2f）", len(detail), n_exceptions, zone, plus)
    return BacktestResult(
        horizon_days=len(detail),
        n_exceptions=n_exceptions,
        exception_rate=exception_rate,
        zone=zone,
        plus_factor=plus,
        model_rejected=rejected,
        exceptions_detail=detail.reset_index(drop=True),
        param_version=params.param_version,
    )
