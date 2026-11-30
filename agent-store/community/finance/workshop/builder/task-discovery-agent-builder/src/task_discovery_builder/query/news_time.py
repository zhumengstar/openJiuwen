"""Explicit, auditable news time interpretation; separate from future schedules."""

from __future__ import annotations

import re
from dataclasses import dataclass
from datetime import date, datetime, time, timedelta
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from .models import QueryRequest


NEWS_RECENT_PROFILE = "news-recent-past-seven-days-v1"
_DATE = re.compile(r"(?<!\d)(20\d{2})[-年/](\d{1,2})[-月/](\d{1,2})日?(?!\d)")


@dataclass(frozen=True)
class NewsTimeResolution:
    base_time: str
    timezone: str
    published_from: str | None = None
    published_before: str | None = None
    reason_code: str = "no-time-condition"
    sort_mode: str | None = None

    def constraints(self) -> tuple[str, ...]:
        window = () if self.published_from is None or self.published_before is None else (
            f"news.published_from={self.published_from}",
            f"news.published_before={self.published_before}",
            f"news.timezone={self.timezone}",
            f"news.base_time={self.base_time}",
        )
        if self.sort_mode:
            return (*window, f"news.sort_mode={self.sort_mode}")
        return window


def _local_midnight(day: date, zone: ZoneInfo) -> str:
    return datetime.combine(day, time.min, tzinfo=zone).isoformat()


def _explicit_bound(value: str, zone: ZoneInfo) -> str:
    value = value.strip()
    match = _DATE.fullmatch(value)
    if match is not None:
        return _local_midnight(date(*(int(part) for part in match.groups())), zone)
    parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if parsed.utcoffset() is None:
        raise ValueError("explicit news time requires timezone")
    return parsed.astimezone(zone).isoformat()


def resolve_news_time(
    request: QueryRequest, *, profile: str | None = NEWS_RECENT_PROFILE
) -> NewsTimeResolution:
    """Use explicit bounds first; otherwise resolve the accepted local-date profile."""

    try:
        zone = ZoneInfo(request.timezone)
    except ZoneInfoNotFoundError as exc:
        raise ValueError("unknown-news-timezone") from exc
    base = datetime.fromisoformat(request.created_at.replace("Z", "+00:00"))
    if base.utcoffset() is None:
        raise ValueError("news-base-time-requires-offset")
    base_local = base.astimezone(zone)
    common = {
        "base_time": base_local.isoformat(), "timezone": request.timezone,
        "sort_mode": "published_at_desc" if "最新" in request.question else None,
    }

    if request.time_range is not None:
        start, before = (_explicit_bound(value, zone) for value in request.time_range)
        if datetime.fromisoformat(start) >= datetime.fromisoformat(before):
            raise ValueError("invalid-news-time-range")
        return NewsTimeResolution(**common, published_from=start, published_before=before,
                                  reason_code="explicit-request-range")

    dates = tuple(date(*(int(part) for part in match)) for match in _DATE.findall(request.question))
    if len(dates) >= 2:
        start, end = dates[:2]
        if start > end:
            raise ValueError("invalid-news-time-range")
        return NewsTimeResolution(
            **common, published_from=_local_midnight(start, zone),
            published_before=_local_midnight(end + timedelta(days=1), zone),
            reason_code="explicit-question-range",
        )
    if len(dates) == 1:
        return NewsTimeResolution(
            **common, published_from=_local_midnight(dates[0], zone),
            published_before=_local_midnight(dates[0] + timedelta(days=1), zone),
            reason_code="explicit-question-date",
        )
    if "近期" in request.question or "最近" in request.question:
        if profile != NEWS_RECENT_PROFILE:
            return NewsTimeResolution(**common, reason_code="time-profile-unavailable")
        day = base_local.date()
        return NewsTimeResolution(
            **common, published_from=_local_midnight(day - timedelta(days=6), zone),
            published_before=_local_midnight(day + timedelta(days=1), zone),
            reason_code=NEWS_RECENT_PROFILE,
        )
    return NewsTimeResolution(**common)
