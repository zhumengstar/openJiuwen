"""
风险与控制自评估模块 (Risk and Control Self-Assessment, RCSA)
============================================================

操作风险计量四大工具之一。由各业务单元对「固有风险」与「控制有效性」进行自评估，
计算「残余风险 = 固有风险 × 控制保留系数」，识别控制薄弱的高风险单元。

【模块能力】
  - 控制有效性 1~5 → 控制保留系数（5=最强控制 → 残余风险保留比例最低）
  - 计算残余风险等级（1~5），产出固有风险 × 残余风险矩阵
  - 识别高风险单元（残余风险等级 ≥ 阈值）

【残余风险公式（教学简化）】
    保留系数 = CONTROL_RETENTION[控制有效性]
    残余风险分值 = 固有风险等级 × 保留系数
    残余风险等级 = ceil(残余风险分值)，并 clamp 到 [1,5]

⚠️ 重要声明：本模块输出仅供学习演示，评估口径为教学简化，不可直接用于银行生产合规。
"""

import logging
from dataclasses import dataclass, field

import numpy as np
import pandas as pd

logger = logging.getLogger(__name__)

# 控制有效性（1~5）→ 控制保留系数（残余风险占固有风险的比例）
# 控制越强（5）保留比例越低（风险被缓释越多）
CONTROL_RETENTION: dict[int, float] = {
    1: 0.90,
    2: 0.75,
    3: 0.60,
    4: 0.45,
    5: 0.30,
}


@dataclass
class RcsaConfig:
    """RCSA 评估配置"""

    high_risk_threshold: int = 4
    """高风险判定阈值（残余风险等级 ≥ 此值视为高风险）"""
    retention_map: dict[int, float] = field(default_factory=lambda: dict(CONTROL_RETENTION))
    """控制有效性 → 保留系数映射"""


@dataclass
class RcsaResult:
    """RCSA 评估结果"""

    assessments: pd.DataFrame
    """评估明细（原始字段 + retention_factor / residual_score / residual_level）"""
    risk_matrix: pd.DataFrame
    """固有风险 × 残余风险 计数矩阵（5×5）"""
    high_risk_units: pd.DataFrame
    """高风险单元（残余风险等级 ≥ 阈值）"""
    avg_residual: float
    """平均残余风险等级"""

    def summary(self) -> dict:
        """返回 RCSA 摘要。"""
        return {
            "n_records": int(len(self.assessments)),
            "n_units": int(self.assessments["unit_id"].nunique()),
            "n_high_risk_units": int(self.high_risk_units["unit_id"].nunique()),
            "avg_residual": round(self.avg_residual, 4),
        }


def _residual_level(inherent_risk: int, retention: float) -> int:
    """计算残余风险等级：ceil(固有风险 × 保留系数)，clamp 到 [1,5]。"""
    score = float(inherent_risk) * retention
    level = int(np.ceil(score))
    return max(1, min(5, level))


def run_rcsa(rcsa_records: pd.DataFrame, config: RcsaConfig = None) -> RcsaResult:
    """执行风险与控制自评估（RCSA）。

    参数:
        rcsa_records: 自评估明细（含 unit_id / biz_line / risk_category /
            inherent_risk / control_effectiveness 列）。
        config: 评估配置。

    返回:
        RcsaResult: 含残余风险等级、风险矩阵与高风险单元。
    """
    config = config or RcsaConfig()

    df = rcsa_records.copy()
    df["retention_factor"] = df["control_effectiveness"].map(config.retention_map)
    df["residual_score"] = df["inherent_risk"] * df["retention_factor"]
    df["residual_level"] = [
        _residual_level(int(inh), float(ret)) for inh, ret in zip(df["inherent_risk"], df["retention_factor"])
    ]

    # 风险矩阵：固有风险(行) × 残余风险(列) 计数
    risk_matrix = pd.crosstab(
        df["inherent_risk"],
        df["residual_level"],
    ).reindex(index=range(1, 6), columns=range(1, 6), fill_value=0)

    # 高风险单元：任一风险类别的残余风险等级 ≥ 阈值
    high = df[df["residual_level"] >= config.high_risk_threshold]
    high_risk_units = (
        high[["unit_id", "biz_line", "risk_category", "inherent_risk", "control_effectiveness", "residual_level"]]
        .sort_values("residual_level", ascending=False)
        .reset_index(drop=True)
    )

    avg_residual = float(df["residual_level"].mean())

    logger.info(
        "RCSA 完成：评估 %d 条，平均残余风险 %.2f，高风险单元 %d 个",
        len(df),
        avg_residual,
        high_risk_units["unit_id"].nunique(),
    )
    return RcsaResult(
        assessments=df,
        risk_matrix=risk_matrix,
        high_risk_units=high_risk_units,
        avg_residual=avg_residual,
    )
