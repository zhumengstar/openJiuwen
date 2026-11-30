"""
限额监测模块 (Limit Monitoring)
==============================

模块 6：内置限额监测——

  - VaR 限额 / sVaR 限额；
  - 各风险类别净敞口限额（利率 / 汇率 / 股票 / 商品）；
  - 日损益止损限额（负向）。

状态三态：正常（≤90% 阈值）/ 预警（90%~100%）/ 超限（>100%），
超限输出告警标记。

⚠️ 重要声明：限额阈值为教学示意值（见 config.yaml），结果仅供
学习、研究、演示，不可直接用于银行生产合规与监管报送。
"""

import logging
from dataclasses import dataclass

import pandas as pd

from .exposure import ExposureResult
from .params import ParamSet
from .var import VarResult

logger = logging.getLogger(__name__)

WARNING_RATIO = 0.90


@dataclass
class LimitsResult:
    """限额监测结果"""

    table: pd.DataFrame
    """限额明细表（限额 / 当前值 / 阈值 / 使用率 / 状态）"""
    alerts: pd.DataFrame
    """超限告警明细"""
    n_warnings: int
    """预警数"""
    n_breaches: int
    """超限数"""
    param_version: str = ""

    def summary(self) -> dict:
        """返回限额监测摘要。"""
        return {
            "n_limits": int(len(self.table)),
            "n_warnings": int(self.n_warnings),
            "n_breaches": int(self.n_breaches),
            "breached_limits": self.alerts["limit"].tolist(),
        }


def _status(value: float, threshold: float) -> str:
    """限额状态三态判定。"""
    if value > threshold:
        return "超限"
    if value > threshold * WARNING_RATIO:
        return "预警"
    return "正常"


def monitor_limits(
    var_result: VarResult,
    exposure: ExposureResult,
    params: ParamSet,
) -> LimitsResult:
    """执行限额监测，返回明细表与告警。"""
    limits = params.limits
    exp = exposure.summary()
    latest_pnl = float(var_result.pnl.iloc[-1])

    rows: list[dict] = [
        {"limit": "VaR 限额", "value": var_result.var_today, "threshold": float(limits["var_limit"])},
        {"limit": "sVaR 限额", "value": var_result.svar_today, "threshold": float(limits["svar_limit"])},
        {
            "limit": "利率净敞口限额",
            "value": abs(exp["interest_rate"]),
            "threshold": float(limits["exposure_limits"]["interest_rate"]),
        },
        {"limit": "汇率净敞口限额", "value": abs(exp["fx"]), "threshold": float(limits["exposure_limits"]["fx"])},
        {
            "limit": "股票净敞口限额",
            "value": abs(exp["equity"]),
            "threshold": float(limits["exposure_limits"]["equity"]),
        },
        {
            "limit": "商品净敞口限额",
            "value": abs(exp["commodity"]),
            "threshold": float(limits["exposure_limits"]["commodity"]),
        },
        {"limit": "日损益止损限额", "value": abs(min(latest_pnl, 0.0)), "threshold": float(limits["stop_loss"])},
    ]
    table = pd.DataFrame(rows)
    table["utilization"] = table["value"] / table["threshold"]
    table["status"] = table.apply(lambda r: _status(r["value"], r["threshold"]), axis=1)

    alerts = table[table["status"] == "超限"].reset_index(drop=True)
    n_warnings = int((table["status"] == "预警").sum())

    logger.info("限额监测完成：%d 项限额，预警 %d / 超限 %d", len(table), n_warnings, len(alerts))
    return LimitsResult(
        table=table,
        alerts=alerts,
        n_warnings=n_warnings,
        n_breaches=int(len(alerts)),
        param_version=params.param_version,
    )
