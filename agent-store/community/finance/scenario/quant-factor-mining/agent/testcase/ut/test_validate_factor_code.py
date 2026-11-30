"""Agent 侧因子代码校验 UT（本地 factor_core，无外部服务）。"""

from __future__ import annotations

from quant_factor_mining.factor_core.validate import validate_factor_code

VALID_MOMENTUM = "df['factor'] = df['close'].pct_change(5)"
BANNED_EVAL = "df['factor'] = eval('1')"
ESCAPE_DUNDER = "df['factor'] = ().__class__.__bases__[0]"


def test_valid_momentum_factor():
    assert validate_factor_code(VALID_MOMENTUM) is None


def test_banned_eval_keyword():
    err = validate_factor_code(BANNED_EVAL)
    assert err is not None
    assert "eval(" in err


def test_banned_dunder_attribute_escape():
    err = validate_factor_code(ESCAPE_DUNDER)
    assert err is not None
    assert "__" in err
