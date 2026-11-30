from pathlib import Path

from conftest import load_case_files
from quant_factor_mining.factor_core.pipeline import DEMO_FACTOR_CODE, run_local_pipeline

CASE_DIR = Path(__file__).parent


def test_case_003_run_local_pipeline_demo():
    inp, exp = load_case_files(CASE_DIR)
    result = run_local_pipeline(
        factor_code=DEMO_FACTOR_CODE,
        factor_explanation="e2e demo",
        risk_reminder="synthetic",
        prompt=inp.get("prompt") or "",
    )
    assert result.get("code") == exp["code"]
    data = result.get("data") or {}
    if exp.get("require_factor_code"):
        assert (data.get("factor_code") or "").strip()
    if exp.get("require_metrics"):
        metrics = data.get("metrics") or {}
        assert metrics.get("total_return") is not None
        assert metrics.get("sharpe") is not None
