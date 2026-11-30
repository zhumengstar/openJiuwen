from pathlib import Path

from conftest import load_case_files, post_json

CASE_DIR = Path(__file__).parent


def test_case_003_run_pipeline_demo(factor_upstream):
    inp, exp = load_case_files(CASE_DIR)
    resp = post_json(factor_upstream, "/api/factor-mining/run", inp, timeout=180)
    assert resp.status_code == exp["http_status"]
    body = resp.json()
    assert body.get("code") == exp["code"]
    data = body.get("data") or {}
    if exp.get("require_factor_code"):
        assert (data.get("factor_code") or "").strip()
    if exp.get("require_metrics"):
        metrics = data.get("metrics") or {}
        assert metrics.get("total_return") is not None
        assert metrics.get("sharpe") is not None
