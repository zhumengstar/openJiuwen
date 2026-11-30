"""
薄封装：`run_factor_mining` → `run_factor_mining_pipeline`（供外部脚本或旧调用方保留函数名）。
主站路由与 HTTP 层直接使用 `runner.run_factor_mining_pipeline`。
"""

try:
    from factor_mining.runner import FactorMiningOptions, run_factor_mining_pipeline
except ImportError:
    try:
        from backend.factor_mining.runner import FactorMiningOptions, run_factor_mining_pipeline
    except ImportError:
        from systems.factor_mining.runner import FactorMiningOptions, run_factor_mining_pipeline


def run_factor_mining(user_prompt, start_date=None, end_date=None, max_stocks=None):
    """与 run_factor_mining_pipeline 一致（save_task=True）。"""
    return run_factor_mining_pipeline(
        user_prompt,
        FactorMiningOptions(
            start_date=start_date,
            end_date=end_date,
            max_stocks=max_stocks,
            save_task=True,
        ),
    )
