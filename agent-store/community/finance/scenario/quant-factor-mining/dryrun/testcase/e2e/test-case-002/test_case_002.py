from pathlib import Path

from conftest import load_case_files, post_json

CASE_DIR = Path(__file__).parent


def test_case_002_validate_banned_eval(factor_upstream):
    inp, exp = load_case_files(CASE_DIR)
    resp = post_json(factor_upstream, "/api/factor-mining/validate-code", inp, timeout=30)
    assert resp.status_code == exp["http_status"]
    body = resp.json()
    assert body.get("ok") is exp["ok"]
    err = body.get("error") or ""
    assert exp["error_contains"] in err
