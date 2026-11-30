"""端到端 API 测试：Flask test_client 走 simulate → analyze → trace → 下载 全链路。"""


def test_analyze_requires_simulate(client):
    """未先生成数据时 /api/analyze 返回 400。"""
    import app as backend

    backend.reset_session()
    resp = client.post("/api/analyze", json={})
    assert resp.status_code == 400
    assert resp.get_json()["success"] is False


def test_full_api_flow(client):
    """完整链路：health → simulate → analyze → trace → charts → 下载 → wiki。"""
    # 健康检查
    resp = client.get("/api/health")
    assert resp.status_code == 200
    assert resp.get_json()["success"] is True

    # 生成数据
    resp = client.post(
        "/api/simulate",
        json={
            "n_events": 200,
            "n_units": 6,
            "n_kris": 20,
            "n_scenarios": 6,
            "seed": 42,
        },
    )
    assert resp.status_code == 200
    sim_json = resp.get_json()
    assert sim_json["success"] is True
    assert sim_json["summary"]["n_events"] == 200

    # 运行分析（小模拟次数，加速测试）
    resp = client.post("/api/analyze", json={"n_simulations": 2000, "confidence_level": 0.999})
    assert resp.status_code == 200
    data = resp.get_json()
    assert data["success"] is True
    summary = data["summary"]
    for key in ("ldc", "rcsa", "kri", "scenario", "bia", "tsa", "logistic", "anomaly"):
        assert key in summary, f"缺少 {key} 摘要"
    assert summary["tsa"]["orc"] > 0
    assert summary["bia"]["capital"] > 0
    assert len(data["report_sections"]) == 8
    assert len(data["charts"]) == 4

    # 计算中间过程 trace：8 步，第 6 步含 TSA 明细表
    resp = client.get("/api/debug/trace")
    assert resp.status_code == 200
    trace = resp.get_json()
    assert trace["success"] is True
    assert len(trace["steps"]) == 8
    step6 = trace["steps"][5]
    assert step6["step"] == 6
    assert len(step6["tables"]) >= 3

    # 图表
    for name in ("loss_distribution", "risk_heatmap", "capital_comparison", "kri_status"):
        resp = client.get(f"/api/charts/{name}")
        assert resp.status_code == 200
        assert resp.mimetype == "image/png"

    # 下载
    resp = client.get("/api/data/download")
    assert resp.status_code == 200
    assert resp.mimetype == "application/zip"
    assert len(resp.data) > 0

    resp = client.get("/api/report/download")
    assert resp.status_code == 200
    assert resp.mimetype == "text/markdown"

    resp = client.get("/api/report/download?type=xlsx")
    assert resp.status_code == 200
    assert "spreadsheetml" in resp.mimetype

    # 前端页面
    resp = client.get("/")
    assert resp.status_code == 200

    resp = client.get("/wiki")
    assert resp.status_code == 200
