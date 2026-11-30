"""治理包：固定值域词典批准声明（权威定义见 dictionary_approvals.py）。"""

from __future__ import annotations

from app.governance.dictionary_approvals import (
    DICTIONARY_APPROVALS,
    DICTIONARY_PENDING,
    dictionary_approval_evidence,
)

__all__ = ["DICTIONARY_APPROVALS", "DICTIONARY_PENDING", "dictionary_approval_evidence"]
