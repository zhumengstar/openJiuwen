"""三时钟与可注入时间。

分开：来源年龄（occurred_at→now）、计算年龄（computed_at→now）、状态有效窗口 [valid_from, valid_to)。
测试使用可注入时钟；业务时间以西六区无关，统一 UTC 存储，展示用北京时间。
"""

from __future__ import annotations

import os
from datetime import UTC, datetime, timedelta, timezone
from typing import Protocol

CN_TZ = timezone(timedelta(hours=8), name="Asia/Shanghai")


class Clock(Protocol):
    def now(self) -> datetime:
        ...


class SystemClock:
    """默认时钟：UTC。可用 CDP_AS_OF_CLOCK 冻结业务时间。"""

    def __init__(self, frozen: str | None = None) -> None:
        self._frozen = None
        if frozen is None:
            frozen = os.getenv("CDP_AS_OF_CLOCK", "")
        if frozen:
            self._frozen = parse_iso(frozen)

    def now(self) -> datetime:
        if self._frozen is not None:
            return self._frozen
        return datetime.now(UTC)


class FixedClock:
    """测试/回放用固定时钟。"""

    def __init__(self, moment: datetime) -> None:
        self._moment = to_utc(moment)

    def now(self) -> datetime:
        return self._moment

    def advance(self, **kwargs: float) -> None:
        self._moment = self._moment + timedelta(**kwargs)


def to_utc(dt: datetime) -> datetime:
    if dt.tzinfo is None:
        return dt.replace(tzinfo=UTC)
    return dt.astimezone(UTC)


def parse_iso(value: str | datetime) -> datetime:
    if isinstance(value, datetime):
        return to_utc(value)
    text = value.strip().replace("Z", "+00:00")
    return to_utc(datetime.fromisoformat(text))


def to_cn(dt: datetime) -> datetime:
    return to_utc(dt).astimezone(CN_TZ)


def iso_utc(dt: datetime | None) -> str | None:
    if dt is None:
        return None
    return to_utc(dt).isoformat()


def iso_cn(dt: datetime | None) -> str | None:
    """权威北京时间 display，模型/前端直接引用，不自行换算。"""
    if dt is None:
        return None
    return to_cn(dt).isoformat()
