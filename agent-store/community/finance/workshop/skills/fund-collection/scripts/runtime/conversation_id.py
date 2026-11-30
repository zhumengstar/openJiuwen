"""Conversation ID: YYYYMMDD + HHMMSS + 14 random digits."""
from __future__ import annotations

import secrets
from datetime import datetime, timezone


def new_conversation_id(now: datetime | None = None) -> str:
    dt = now or datetime.now(timezone.utc)
    date_part = dt.strftime("%Y%m%d")
    time_part = dt.strftime("%H%M%S")
    rand_part = "".join(str(secrets.randbelow(10)) for _ in range(14))
    return f"{date_part}{time_part}{rand_part}"
