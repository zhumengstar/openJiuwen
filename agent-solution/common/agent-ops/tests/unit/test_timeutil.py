"""时间工具测试：UTC 归一、窗口解析与时间桶对齐。"""

from __future__ import annotations

from datetime import UTC, datetime, timedelta, timezone

import pytest

from agent_observe.common.errors import ErrorCode, ObserveError
from agent_observe.common.timeutil import (
    align_bucket,
    parse_window,
    to_utc,
    utc_now,
    window_start,
)


def test_to_utc_treats_naive_as_utc() -> None:
    naive = datetime(2026, 1, 1, 8, 0)
    assert to_utc(naive) == datetime(2026, 1, 1, 8, 0, tzinfo=UTC)


def test_to_utc_converts_offset_to_utc() -> None:
    moment = datetime(2026, 1, 1, 8, 0, tzinfo=timezone(timedelta(hours=8)))
    assert to_utc(moment) == datetime(2026, 1, 1, 0, 0, tzinfo=UTC)


def test_utc_now_is_aware() -> None:
    assert utc_now().tzinfo is UTC


@pytest.mark.parametrize(
    ("value", "expected"),
    [
        ("30m", timedelta(minutes=30)),
        ("6H", timedelta(hours=6)),
        ("7d", timedelta(days=7)),
        ("2w", timedelta(weeks=2)),
        ("1.5h", timedelta(minutes=90)),
        (90, timedelta(seconds=90)),
        (timedelta(minutes=1), timedelta(minutes=1)),
    ],
)
def test_parse_window(value: object, expected: timedelta) -> None:
    assert parse_window(value) == expected  # type: ignore[arg-type]


@pytest.mark.parametrize("value", ["7", "abc", "1y", "0d", "-3h", ""])
def test_parse_window_rejects_invalid(value: str) -> None:
    with pytest.raises(ObserveError) as err:
        parse_window(value)
    assert err.value.code is ErrorCode.INVALID_ARGUMENT


def test_window_start_subtracts_from_now() -> None:
    now = datetime(2026, 5, 14, 12, 0, tzinfo=UTC)
    assert window_start("6h", now=now) == datetime(2026, 5, 14, 6, 0, tzinfo=UTC)


@pytest.mark.parametrize(
    ("unit", "expected"),
    [
        ("minute", datetime(2026, 5, 14, 13, 45, tzinfo=UTC)),
        ("hour", datetime(2026, 5, 14, 13, 0, tzinfo=UTC)),
        ("day", datetime(2026, 5, 14, 0, 0, tzinfo=UTC)),
        ("week", datetime(2026, 5, 11, 0, 0, tzinfo=UTC)),
        ("month", datetime(2026, 5, 1, 0, 0, tzinfo=UTC)),
    ],
)
def test_align_bucket(unit: str, expected: datetime) -> None:
    moment = datetime(2026, 5, 14, 13, 45, 30, tzinfo=UTC)
    assert align_bucket(moment, unit) == expected  # type: ignore[arg-type]


def test_align_bucket_normalizes_and_rejects_unknown_unit() -> None:
    naive = datetime(2026, 5, 14, 13, 45, 30)
    assert align_bucket(naive, "hour") == datetime(2026, 5, 14, 13, 0, tzinfo=UTC)

    with pytest.raises(ObserveError) as err:
        align_bucket(naive, "year")  # type: ignore[arg-type]
    assert err.value.code is ErrorCode.INVALID_ARGUMENT
