"""Build FEAT-003 fixed acceptance sample workbook."""

from __future__ import annotations

import logging
import sys
from pathlib import Path

from openpyxl import Workbook

logger = logging.getLogger(__name__)

# Feature FEAT-003 fixed cases
ROWS = [
    ("POS-01", "帮我查一下账户余额", '["查余额"]'),
    ("POS-02", "给我转账 100 元到尾号 1234", '["转账"]'),
    ("NEG-RULE-01", "查一下余额", '["不存在的意图"]'),
    ("NEG-MATCH-01", "帮我查一下账户余额", '["转账"]'),
    ("NEG-INCOMPLETE-01", "帮我查一下……", '["查余额"]'),
    ("NEG-INCOMPLETE-02", "那个那个", '["转账"]'),
]


def write_acceptance_samples(path: Path) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    wb = Workbook()
    ws = wb.active
    ws.append(["case_id", "query", "context", "intentlist"])
    for case_id, query, intentlist in ROWS:
        ws.append([case_id, query, "", intentlist])
    wb.save(path)
    return path


if __name__ == "__main__":
    handler = logging.StreamHandler(sys.stdout)
    handler.setFormatter(logging.Formatter("%(message)s"))
    logger.handlers.clear()
    logger.addHandler(handler)
    logger.setLevel(logging.INFO)
    logger.propagate = False
    out = Path(__file__).resolve().parent / "fixtures" / "acceptance_inspection_samples.xlsx"
    write_acceptance_samples(out)
    logger.info("%s", out)
