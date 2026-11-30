"""因子代码本地校验 UT。"""

from __future__ import annotations

import sys
from pathlib import Path

_ROOT = Path(__file__).resolve().parents[2]
_BACKEND = _ROOT / "backend"
if str(_BACKEND) not in sys.path:
    sys.path.append(str(_BACKEND))

from factor_mining.runner import validate_factor_code  # noqa: E402

VALID_MOMENTUM = "df['factor'] = df['close'].pct_change(5)"
BANNED_EVAL = "df['factor'] = eval('1')"
MISSING_FACTOR = "df['x'] = df['close']"


def test_valid_momentum_factor():
    r = validate_factor_code(VALID_MOMENTUM)
    assert r["ok"] is True
    assert r["error"] is None


def test_banned_eval_keyword():
    r = validate_factor_code(BANNED_EVAL)
    assert r["ok"] is False
    assert r["error"] and "eval(" in r["error"]


def test_missing_factor_column():
    r = validate_factor_code(MISSING_FACTOR)
    assert r["ok"] is False
    assert "factor" in (r["error"] or "")


def test_empty_code():
    r = validate_factor_code("")
    assert r["ok"] is False


def test_banned_dunder_attribute_escape():
    r = validate_factor_code("df['factor'] = ().__class__.__bases__[0]")
    assert r["ok"] is False
    assert r["error"] and "__" in r["error"]
