"""评分规则（确定性，不由模型自由计算）。

分数作为类型化投影写入 ProfileProjection.summary["score"]；NBA/行动的 metric 门基于它。

缺数合同：官方分层与风险等级
任一缺失或字典外时，评分**不可计算**（返回 None）——不以无依据默认分
（旧默认 tier=55/risk=0）冒充已知分数；摘要、/score、投影 current_score
与指标资格消费者同口径消费 None。
"""

from __future__ import annotations

from decimal import Decimal
from typing import Protocol


class ScorableSubject(Protocol):
    """评分所需的最小主体投影（结构化，不依赖 ORM 类型）。

    官方分层/风险等级缺数时值为 None——正是"缺数不可计算"的输入来源，
    因此这里如实声明为可空，而不是用非空默认值掩盖缺数。
    """

    @property
    def official_tier(self) -> str | None:
        ...

    @property
    def official_risk_level(self) -> str | None:
        ...


TIER_BASE = {
    "私行": Decimal("92"),
    "白金": Decimal("78"),
    "金卡": Decimal("71"),
    "普通": Decimal("60"),
    "小微": Decimal("58"),
}

RISK_ADJUST = {
    "C1": Decimal("6"),
    "C2": Decimal("3"),
    "C3": Decimal("0"),
    "C4": Decimal("-5"),
    "C5": Decimal("-11"),
}


def compute_score(subject: ScorableSubject) -> Decimal | None:
    """官方分层与风险等级均可解析时按表计算并限幅；否则返回 None（不可计算）。

    None 不是 0 也不是 55：调用方必须把它作为"分数未知"处理
    （摘要显示缺数、投影写 None、metric 门拒绝），不得兜底默认分。
    """
    base = TIER_BASE.get(subject.official_tier or "")
    adjust = RISK_ADJUST.get(subject.official_risk_level or "")
    if base is None or adjust is None:
        return None
    score = base + adjust
    if score < 0:
        score = Decimal("0")
    if score > 100:
        score = Decimal("100")
    return score.quantize(Decimal("1"))
