"""
关键风险指标模块 (Key Risk Indicators, KRI)
==========================================

操作风险计量四大工具之一。通过监控关键风险指标是否突破阈值，
对操作风险进行预警，支撑风险早发现、早处置。

【模块能力】
  - 三态判定：正常 / 预警 / 超限（value vs threshold_warning / threshold_critical）
  - 支持 direction=higher / lower 两种危险方向
  - 汇总违规指标（预警 + 超限）与分条线统计

⚠️ 重要声明：本模块输出仅供学习演示，阈值口径为教学示意，不可直接用于银行生产合规。
"""

import logging
from dataclasses import dataclass

import pandas as pd

logger = logging.getLogger(__name__)

# 指标状态常量
STATUS_NORMAL = "正常"
STATUS_WARNING = "预警"
STATUS_CRITICAL = "超限"


@dataclass
class KriResult:
    """KRI 评估结果"""

    indicators: pd.DataFrame
    """指标明细（含 status 列）"""
    status_counts: dict[str, int]
    """三态计数 {正常 / 预警 / 超限}"""
    breached: pd.DataFrame
    """违规指标（预警 + 超限）"""
    by_biz_line: pd.DataFrame
    """分条线违规统计"""

    def summary(self) -> dict:
        """返回 KRI 摘要。"""
        return {
            "n_kris": int(len(self.indicators)),
            "status_counts": self.status_counts,
            "n_breached": int(len(self.breached)),
            "n_critical": int(self.status_counts.get(STATUS_CRITICAL, 0)),
        }


def classify_kri(value: float, warning: float, critical: float, direction: str) -> str:
    """判定单个 KRI 的三态。

    参数:
        value: 当前观测值。
        warning: 预警阈值。
        critical: 严重阈值。
        direction: 危险方向（higher=越高越危险 / lower=越低越危险）。

    返回:
        状态字符串（正常 / 预警 / 超限）。
    """
    if direction == "lower":
        if value <= critical:
            return STATUS_CRITICAL
        if value <= warning:
            return STATUS_WARNING
        return STATUS_NORMAL
    # higher（默认）
    if value >= critical:
        return STATUS_CRITICAL
    if value >= warning:
        return STATUS_WARNING
    return STATUS_NORMAL


def evaluate_kri(kri_records: pd.DataFrame) -> KriResult:
    """评估关键风险指标（KRI）。

    参数:
        kri_records: 指标明细（含 value / threshold_warning / threshold_critical /
            direction / name / biz_line 列）。

    返回:
        KriResult: 含三态判定与违规指标汇总。
    """
    if kri_records is None or kri_records.empty:
        empty = pd.DataFrame()
        return KriResult(empty, {}, empty, empty)

    df = kri_records.copy()
    df["status"] = [
        classify_kri(row["value"], row["threshold_warning"], row["threshold_critical"], row["direction"])
        for _, row in df.iterrows()
    ]

    status_counts = {
        STATUS_NORMAL: int((df["status"] == STATUS_NORMAL).sum()),
        STATUS_WARNING: int((df["status"] == STATUS_WARNING).sum()),
        STATUS_CRITICAL: int((df["status"] == STATUS_CRITICAL).sum()),
    }

    breached = df[df["status"] != STATUS_NORMAL].sort_values("status", ascending=False).reset_index(drop=True)

    by_biz_line = (
        (
            breached.groupby("biz_line")
            .agg(
                warning=("status", lambda s: int((s == STATUS_WARNING).sum())),
                critical=("status", lambda s: int((s == STATUS_CRITICAL).sum())),
                total=("status", "size"),
            )
            .reset_index()
        )
        if not breached.empty
        else pd.DataFrame(columns=["biz_line", "warning", "critical", "total"])
    )

    logger.info(
        "KRI 完成：指标 %d 条，正常 %d / 预警 %d / 超限 %d",
        len(df),
        status_counts[STATUS_NORMAL],
        status_counts[STATUS_WARNING],
        status_counts[STATUS_CRITICAL],
    )
    return KriResult(
        indicators=df,
        status_counts=status_counts,
        breached=breached,
        by_biz_line=by_biz_line,
    )
