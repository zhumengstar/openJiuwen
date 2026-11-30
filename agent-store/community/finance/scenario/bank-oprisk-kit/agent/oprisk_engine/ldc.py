"""
损失数据收集模块 (Loss Data Collection, LDC)
==========================================

操作风险计量四大工具之一。收集、清洗并汇总历史操作风险损失事件，
为情景分析与监管资本计量提供基础数据。

【模块能力】
  - 按「业务条线」「事件类型」聚合损失金额、频率与严重度
  - 计算净损失（损失 − 追回）、均值 / 中位数 / 99.9% 分位数
  - 识别 Top N 大额损失事件

⚠️ 重要声明：本模块仅处理模拟合成损失数据，不含真实金融机构敏感数据，
输出结果仅供学习演示，不可直接用于银行生产合规。
"""

import logging
from dataclasses import dataclass

import numpy as np
import pandas as pd

logger = logging.getLogger(__name__)


@dataclass
class LossDataStats:
    """损失数据收集汇总结果"""

    total_events: int
    """损失事件总笔数"""
    total_loss: float
    """损失总额（元）"""
    total_net_loss: float
    """净损失总额（损失 − 追回，元）"""
    by_biz_line: pd.DataFrame
    """按业务条线聚合（笔数 / 损失 / 净损失 / 均值 / 最大值）"""
    by_event_type: pd.DataFrame
    """按事件类型聚合（同上）"""
    severity_stats: dict[str, float]
    """严重度统计（均值 / 中位数 / 99.9% 分位 / 最大值）"""
    top_events: pd.DataFrame
    """Top N 大额损失事件（按损失金额降序）"""

    def summary(self) -> dict:
        """返回损失数据收集摘要。"""
        return {
            "total_events": int(self.total_events),
            "total_loss": float(self.total_loss),
            "total_net_loss": float(self.total_net_loss),
            "max_single_loss": float(self.severity_stats.get("max", 0.0)),
            "p999_loss": float(self.severity_stats.get("p999", 0.0)),
            "top_biz_line": self.by_biz_line.index[0] if len(self.by_biz_line) else None,
        }


def _aggregate(events: pd.DataFrame, group_col: str) -> pd.DataFrame:
    """按指定列聚合损失事件的笔数、金额与严重度统计。"""
    net = events["loss_amount"] - events["recovery_amount"]
    agg = (
        events.assign(net_loss=net)
        .groupby(group_col)
        .agg(
            count=("event_id", "size"),
            total_loss=("loss_amount", "sum"),
            net_loss=("net_loss", "sum"),
            mean_loss=("loss_amount", "mean"),
            max_loss=("loss_amount", "max"),
        )
        .sort_values("total_loss", ascending=False)
        .reset_index()
    )
    return agg


def collect_loss_data(loss_events: pd.DataFrame, top_n: int = 10) -> LossDataStats:
    """收集并汇总损失事件数据（LDC）。

    参数:
        loss_events: 损失事件明细 DataFrame（含 loss_amount / recovery_amount /
            biz_line / event_type / event_id 列）。
        top_n: 返回的 Top 大额损失事件条数。

    返回:
        LossDataStats: 汇总结果（分条线 / 分类型 / 严重度 / Top 事件）。
    """
    if loss_events is None or loss_events.empty:
        logger.warning("损失事件数据为空，返回空汇总")
        empty = pd.DataFrame()
        return LossDataStats(0, 0.0, 0.0, empty, empty, {}, empty)

    total_loss = float(loss_events["loss_amount"].sum())
    total_net_loss = float((loss_events["loss_amount"] - loss_events["recovery_amount"]).sum())

    by_biz_line = _aggregate(loss_events, "biz_line")
    by_event_type = _aggregate(loss_events, "event_type")

    amounts = loss_events["loss_amount"].to_numpy(dtype=float)
    severity_stats = {
        "mean": float(np.mean(amounts)),
        "median": float(np.median(amounts)),
        "p999": float(np.quantile(amounts, 0.999)),
        "max": float(np.max(amounts)),
    }

    top_events = loss_events.nlargest(top_n, "loss_amount").reset_index(drop=True)

    logger.info(
        "LDC 完成：事件 %d 笔，损失总额 %.2f，净损失 %.2f，Top1 条线 %s",
        len(loss_events),
        total_loss,
        total_net_loss,
        by_biz_line.iloc[0]["biz_line"] if len(by_biz_line) else "—",
    )
    return LossDataStats(
        total_events=int(len(loss_events)),
        total_loss=total_loss,
        total_net_loss=total_net_loss,
        by_biz_line=by_biz_line,
        by_event_type=by_event_type,
        severity_stats=severity_stats,
        top_events=top_events,
    )
