"""端到端流水线测试：引擎全流程（不含 Flask），产出真实文件。"""

import os

import pytest
from oprisk_engine import (
    OpriskSimulationConfig,
    ReportData,
    ScenarioConfig,
    TsaConfig,
    annual_loss_totals,
    collect_loss_data,
    compute_bia,
    compute_tsa,
    detect_anomalies,
    evaluate_kri,
    export_excel,
    export_markdown_report,
    generate_all_charts,
    generate_oprisk_data,
    run_rcsa,
    run_scenario_analysis,
    save_to_csv,
    score_severity_probability,
)


def test_full_pipeline(tmp_path):
    """Step 1~8 全链路执行，并断言输出文件齐备、结果为正。"""
    sim = generate_oprisk_data(OpriskSimulationConfig(n_events=200, n_units=6, n_kris=20, n_scenarios=6, seed=42))

    loss_stats = collect_loss_data(sim.loss_events)
    rcsa = run_rcsa(sim.rcsa_records)
    kri = evaluate_kri(sim.kri_records)
    scenario = run_scenario_analysis(sim.scenarios, config=ScenarioConfig(n_simulations=2000))

    annual = annual_loss_totals(sim.loss_events)
    bia = compute_bia(sim.income_statement["gross_income"].tolist())
    tsa = compute_tsa(sim.income_statement, annual, config=TsaConfig())

    logistic = score_severity_probability(sim.loss_events, n_iterations=500)
    anomaly = detect_anomalies(sim.loss_events["loss_amount"].to_numpy())

    report_data = ReportData(
        loss_stats=loss_stats,
        rcsa=rcsa,
        kri=kri,
        scenario=scenario,
        bia=bia,
        tsa=tsa,
        logistic=logistic,
        anomaly=anomaly,
    )
    md_path = export_markdown_report(report_data, str(tmp_path / "oprisk_report.md"))
    xlsx_path = export_excel(report_data, str(tmp_path / "oprisk_report.xlsx"))
    csv_paths = save_to_csv(sim, str(tmp_path))
    charts = generate_all_charts(
        loss_amounts=sim.loss_events["loss_amount"].tolist(),
        risk_matrix=rcsa.risk_matrix,
        capital={"bia": bia.capital, "tsa": tsa.orc},
        status_counts=kri.status_counts,
        output_dir=str(tmp_path),
    )

    # 结果为正
    assert loss_stats.total_events == 200
    assert bia.capital > 0
    assert tsa.orc > 0
    assert tsa.bi == pytest.approx(tsa.ildc + tsa.sc + tsa.fc)
    assert tsa.orc == pytest.approx(tsa.bic * tsa.ilm)
    assert 0.0 <= logistic["accuracy"] <= 1.0

    # 输出文件齐备
    assert os.path.exists(md_path)
    assert os.path.exists(xlsx_path)
    assert len(csv_paths) == 5
    for path in csv_paths.values():
        assert os.path.exists(path)
    assert len(charts) == 4
    for path in charts.values():
        assert os.path.exists(path)
