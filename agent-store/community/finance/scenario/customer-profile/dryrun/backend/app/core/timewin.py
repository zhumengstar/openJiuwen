"""半开有效窗口 [from, until) 与确定性时间呈现。"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime

from app.core.clock import to_utc


@dataclass(frozen=True)
class Window:
    """半开窗口 [valid_from, valid_to)。valid_to=None 表示无上界。"""

    valid_from: datetime
    valid_to: datetime | None = None

    def __post_init__(self) -> None:
        object.__setattr__(self, "valid_from", to_utc(self.valid_from))
        if self.valid_to is not None:
            object.__setattr__(self, "valid_to", to_utc(self.valid_to))

    def contains(self, moment: datetime) -> bool:
        """`== until` 不 active；`== from` 已生效。"""
        m = to_utc(moment)
        if m < self.valid_from:
            return False
        return self.valid_to is None or m < self.valid_to

    def is_active_at(self, moment: datetime) -> bool:
        return self.contains(moment)

    def expired_at(self, moment: datetime) -> bool:
        return self.valid_to is not None and to_utc(moment) >= self.valid_to


UNBOUNDED = None  # 语义占位，避免误用 None 作窗口
