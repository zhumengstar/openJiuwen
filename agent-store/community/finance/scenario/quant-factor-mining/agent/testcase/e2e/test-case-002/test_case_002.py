from pathlib import Path

from conftest import load_case_files
from quant_factor_mining.factor_core.validate import validate_factor_code

CASE_DIR = Path(__file__).parent


def test_case_002_validate_banned_eval():
    inp, exp = load_case_files(CASE_DIR)
    err = validate_factor_code(inp.get("code") or "")
    ok = err is None
    assert ok is exp["ok"]
    assert exp["error_contains"] in (err or "")
