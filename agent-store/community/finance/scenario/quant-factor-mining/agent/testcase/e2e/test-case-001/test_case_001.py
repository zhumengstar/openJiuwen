from pathlib import Path

from conftest import load_case_files
from quant_factor_mining.factor_core.validate import validate_factor_code

CASE_DIR = Path(__file__).parent


def test_case_001_validate_valid_momentum():
    inp, exp = load_case_files(CASE_DIR)
    err = validate_factor_code(inp.get("code") or "")
    ok = err is None
    assert ok is exp["ok"]
    assert (err or None) == exp.get("error")
