"""引擎图表链路冒烟测试（generate_all_charts 的 ChartGenInput 契约）。

回归背景：bank-liqrisk-kit / bank-mktrisk-kit 的 ``generate_all_charts`` 已按
G.FNM.03 改为「单个 ``ChartGenInput`` 数据类」入参，而本仓适配层曾按旧的关键字
参数调用。由于 ``_charts_liqrisk`` / ``_charts_mktrisk`` 用宽泛的 ``except Exception``
兜底，签名漂移不会让引擎执行失败，只会让报告的 ``charts`` 静默变成空列表——
所以这里必须断言「产物里真的有图」，而不是只看引擎整体是否跑通。
"""

import json

import pytest

pytest.importorskip("matplotlib", reason="引擎图表依赖 matplotlib（bank-*-kit 的 requirements 已声明）")

from coach import executor  # noqa: E402


@pytest.mark.parametrize("engine_id", ["liqrisk", "mktrisk"])
def test_charts_generated_for_engine(engine_id, tmp_path):
    """跑一遍引擎教学流水线，断言图表非空且文件真实落盘。

    走公开入口 ``run_job_file``（与 runner spawn 子进程的调用方式一致），
    不直接触达模块私有 ``_execute``（G.CLS.11）。
    """
    job_path = tmp_path / "job.json"
    job_path.write_text(json.dumps({"engine_id": engine_id, "params": {}}), encoding="utf-8")

    assert executor.run_job_file(str(job_path), str(tmp_path)) == 0

    result = json.loads((tmp_path / "result.json").read_text(encoding="utf-8"))
    assert result.get("error") is None, result.get("error")

    charts = result.get("charts") or []
    assert charts, f"{engine_id} 图表为空：generate_all_charts 调用签名可能又漂移了"
    for item in charts:
        assert item.get("name"), item
        assert item.get("file"), item
        assert (tmp_path / item["file"]).is_file(), f"图表文件缺失：{item['file']}"
