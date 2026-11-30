"""分层低时延（FEAT-004）：三通道路由、确定性时延瀑布、预算与运行级统计。

- 通道：safe（FEAT-003 中断，零大模型，恒不超时）/ regular（FEAT-002 规则
  引擎）/ complex（复杂理解模拟位——真实大模型接入时仅替换该阶段实现）；
- 时延为确定性模拟值（按通道×阶段配置），瀑布各阶段之和 = 总时延；
- 预算：complex 超预算 → 受控降级到 approved 澄清/结束话术（调用方执行）；
- 统计：P50/P95（线性插值取整）、超时率、降级率。
"""

from __future__ import annotations

import json
import math
from pathlib import Path
from typing import Literal, Optional

from pydantic import Field, model_validator

from .errors import DialogueGovernanceError, RESOLUTION_FAILED
from .models import DataMarker, GovernanceModel

Channel = Literal["safe", "regular", "complex"]

PHASE_ORDER = ("segmentation", "asr", "complex_understanding",
               "situation", "policy", "script_selection", "playback_prep")


class ChannelLatencyConfig(GovernanceModel):
    """单通道时延配置：budget_ms 为 None 表示恒不超时（safe）。"""

    budget_ms: Optional[int] = Field(default=None, ge=1)
    phases: dict[str, int] = Field(min_length=1)

    def total_ms(self) -> int:
        return sum(self.phases.values())


class LatencyConfig(GovernanceModel):
    """时延配置（版本化）：每通道预算与阶段模拟值。"""

    version: int = Field(ge=1)
    data_marker: DataMarker = "synthetic"
    channels: dict[str, ChannelLatencyConfig] = Field(min_length=1)

    @model_validator(mode="after")
    def _channels_present(self) -> "LatencyConfig":
        for required in ("safe", "regular", "complex"):
            if required not in self.channels:
                raise DialogueGovernanceError(
                    RESOLUTION_FAILED, f"时延配置缺少通道 {required}")
        return self


class LatencyRecord(GovernanceModel):
    """一轮的时延瀑布：各阶段模拟值 + 总时延 + 预算与超时标记。"""

    channel: Channel
    phases: dict[str, int]
    total_ms: int = Field(ge=0)
    budget_ms: Optional[int] = None
    exceeded: bool = False


def route_channel(event_hit: bool, has_strong_winner: bool,
                  has_candidates: bool) -> Channel:
    """通道路由纯函数：事件→safe；强意图→regular；其余→complex。"""
    if event_hit:
        return "safe"
    if has_strong_winner:
        return "regular"
    if has_candidates:
        return "complex"
    return "complex"


def simulate_latency(channel_cfg: ChannelLatencyConfig,
                     channel: Channel) -> LatencyRecord:
    """按配置构造确定性时延瀑布（阶段按 PHASE_ORDER 稳定输出）。"""
    phases = {name: int(channel_cfg.phases[name])
              for name in PHASE_ORDER if name in channel_cfg.phases}
    total = sum(phases.values())
    budget = channel_cfg.budget_ms
    exceeded = budget is not None and total > budget
    return LatencyRecord(channel=channel, phases=phases, total_ms=total,
                         budget_ms=budget, exceeded=exceeded)


def percentile(values: list[int], pct: float) -> int:
    """分位数（线性插值后取整）：values 为空时返回 0。"""
    if not values:
        return 0
    ordered = sorted(values)
    if len(ordered) == 1:
        return ordered[0]
    rank = (len(ordered) - 1) * pct / 100.0
    lower = int(math.floor(rank))
    upper = int(math.ceil(rank))
    if lower == upper:
        return ordered[lower]
    frac = rank - lower
    return int(round(ordered[lower] + (ordered[upper] - ordered[lower]) * frac))


class LatencyMetrics(GovernanceModel):
    """运行级时延统计：P50/P95、超时率、降级率（分母=轮数）。"""

    turns: int = Field(ge=0)
    p50_ms: int = Field(ge=0)
    p95_ms: int = Field(ge=0)
    timeout_rate: float = Field(ge=0, le=1)
    degradation_rate: float = Field(ge=0, le=1)


def summarize(latency_records: list[LatencyRecord],
              degraded_flags: list[bool]) -> LatencyMetrics:
    totals = [r.total_ms for r in latency_records]
    timeouts = [r.exceeded for r in latency_records]
    count = len(totals)
    timeout_rate = (sum(1 for t in timeouts if t) / count) if count else 0.0
    degradation_rate = (sum(1 for d in degraded_flags if d) / count) \
        if count else 0.0
    return LatencyMetrics(
        turns=count, p50_ms=percentile(totals, 50),
        p95_ms=percentile(totals, 95), timeout_rate=timeout_rate,
        degradation_rate=degradation_rate)


def load_latency_config(path: Path) -> LatencyConfig:
    payload = json.loads(Path(path).read_text(encoding="utf-8"))
    return LatencyConfig.model_validate(payload)
