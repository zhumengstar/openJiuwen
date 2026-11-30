from pathlib import Path

from conftest import load_case_files, post_json

CASE_DIR = Path(__file__).parent


def test_case_001_validate_valid_momentum(factor_upstream):
    inp, exp = load_case_files(CASE_DIR)
    resp = post_json(factor_upstream, "/api/factor-mining/validate-code", inp, timeout=30)
    assert resp.status_code == exp["http_status"]
    body = resp.json()
    assert body.get("ok") is exp["ok"]
    assert body.get("error") == exp.get("error")
