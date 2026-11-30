"""时间工具：UTC 归一化、时长窗口解析与时间桶对齐。

统一约定：
- 所有落库/比较的时间均为 UTC aware datetime；
- naive datetime 视为 UTC，aware datetime 转换为 UTC；
- 时间窗口使用 ``30m`` / ``6h`` / ``7d`` / ``2w`` 形式的字符串。
"""

from __future__ import annotations

import re
from datetime import UTC, datetime, timedelta
from typing import Literal

from .errors import ErrorCode, ObserveError

Granularity = Literal["minute", "hour", "day", "week", "month"]

_WINDOW = re.compile(r"^(\d+(?:\.\d+)?)\s*([smhdwSMHDW])$")
_UNIT_SECONDS = {"s": 1, "m": 60, "h": 3600, "d": 86400, "w": 604800}
_GRANULARITIES = frozenset({"minute", "hour", "day", "week", "month"})


def utc_now() -> datetime:
    """当前 UTC 时间。"""

    return datetime.now(UTC)


def to_utc(value: datetime) -> datetime:
    """把 naive（按 UTC 解释）或任意时区的 datetime 归一为 UTC。"""

    if value.tzinfo is None:
        return value.replace(tzinfo=UTC)
    return value.astimezone(UTC)


def parse_window(value: str | int | float | timedelta) -> timedelta:
    """把窗口描述解析为时长：``30m`` / ``6h`` / ``7d`` / ``2w``，纯数字按秒。"""

    if isinstance(value, timedelta):
        window = value
    elif isinstance(value, (int, float)) and not isinstance(value, bool):
        window = timedelta(seconds=float(value))
    elif isinstance(value, str):
        match = _WINDOW.match(value.strip())
        if not match:
            raise ObserveError(
                ErrorCode.INVALID_ARGUMENT,
                f"非法时间窗口: {value!r}",
                detail={"supported": "如 30m / 6h / 7d / 2w"},
            )
        amount, unit = match.groups()
        window = timedelta(seconds=float(amount) * _UNIT_SECONDS[unit.lower()])
    else:
        raise ObserveError(
            ErrorCode.INVALID_ARGUMENT,
            f"非法时间窗口类型: {type(value).__name__}",
            detail={"supported": "如 30m / 6h / 7d / 2w"},
        )

    if window <= timedelta(0):
        raise ObserveError(
            ErrorCode.INVALID_ARGUMENT, f"时间窗口必须为正: {value!r}"
        )
    return window


def window_start(
    window: str | int | float | timedelta,
    *,
    now: datetime | None = None,
) -> datetime:
    """窗口起点：``now - window``（now 缺省取当前 UTC 时间）。"""

    return to_utc(now or utc_now()) - parse_window(window)


def align_bucket(value: datetime, unit: Granularity) -> datetime:
    """把时间对齐到所在时间桶的起点（week 以周一为起点，month 以 1 号为起点）。"""

    if unit not in _GRANULARITIES:
        raise ObserveError(
            ErrorCode.INVALID_ARGUMENT,
            f"非法时间粒度: {unit!r}",
            detail={"supported": sorted(_GRANULARITIES)},
        )

    moment = to_utc(value)
    if unit == "minute":
        return moment.replace(second=0, microsecond=0)
    if unit == "hour":
        return moment.replace(minute=0, second=0, microsecond=0)
    if unit == "day":
        return moment.replace(hour=0, minute=0, second=0, microsecond=0)
    if unit == "week":
        start_of_day = moment.replace(hour=0, minute=0, second=0, microsecond=0)
        return start_of_day - timedelta(days=start_of_day.weekday())
    return moment.replace(day=1, hour=0, minute=0, second=0, microsecond=0)


__all__ = [
    "Granularity",
    "align_bucket",
    "parse_window",
    "to_utc",
    "utc_now",
    "window_start",
]
