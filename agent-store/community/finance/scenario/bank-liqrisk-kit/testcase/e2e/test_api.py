"""端到端 API 测试：FastAPI TestClient 走 simulate → analyze → 查询 → whatif → 图表与报表下载全链路。"""

SIM_BODY = {"n_assets": 60, "n_liabs": 48, "n_ob": 18, "seed": 42, "asset_scale": 1.0e10}

CHART_NAMES = ("gap_stacked", "metrics_bar", "stress_lcr", "survival_curve")


def test_root_and_health(client, fresh_session):
    resp = client.get("/")
    assert resp.status_code == 200
    assert resp.json()["service"] == "bank-liqrisk-kit"

    resp = client.get("/api/health")
    assert resp.status_code == 200
    body = resp.json()
    assert body["status"] == "ok"
    assert body["session_active"] is False


def test_analyze_requires_simulate(client, fresh_session):
    resp = client.post("/api/analyze", json={})
    assert resp.status_code == 400


def test_whatif_requires_simulate(client, fresh_session):
    resp = client.post("/api/whatif", json={"actions": [{"type": "deposit_outflow", "amount": 1}]})
    assert resp.status_code == 400


def test_full_api_flow(client, fresh_session):
    """simulate → analyze → 指标/缺口查询 → whatif → 图表/报表/下载。"""
    # ---- 生成数据 ----
    resp = client.post("/api/simulate", json=SIM_BODY)
    assert resp.status_code == 200, resp.text
    sim_json = resp.json()
    assert sim_json["success"] is True
    assert sim_json["summary"]["n_assets"] == SIM_BODY["n_assets"]
    assert sim_json["fx_rates"]["CNY"] == 1.0
    assert len(sim_json["preview"]["assets"]) > 0

    # 未分析前 metrics 应 400
    assert client.get("/api/metrics").status_code == 400

    # ---- 运行分析 ----
    resp = client.post("/api/analyze", json={"currency_scope": "all"})
    assert resp.status_code == 200, resp.text
    data = resp.json()
    assert data["success"] is True
    assert data["param_version"]
    assert data["validate"]["passed"] is True
    assert data["cashflow"]["total_inflow"] > 0
    assert len(data["metrics"]) == 5
    assert data["stress"]["n_scenarios"] == 9
    assert data["buckets"]
    assert data["report_sections"]

    # ---- 结果查询 ----
    metrics = client.get("/api/metrics").json()
    assert metrics["success"] is True
    assert {m["key"] for m in metrics["metrics"]} == {"lcr", "nsfr", "liquidity_ratio", "match_ratio", "hqla_adequacy"}

    cashflows = client.get("/api/cashflows").json()
    assert cashflows["success"] is True
    assert len(cashflows["overall"]) == len(data["buckets"])
    assert cashflows["by_currency"]

    lcr = client.get("/api/lcr").json()
    assert lcr["success"] is True
    assert lcr["summary"]["hqla"] > 0
    assert lcr["hqla_detail"] and lcr["outflow_detail"]

    nsfr = client.get("/api/nsfr").json()
    assert nsfr["success"] is True
    assert nsfr["summary"]["asf"] > 0

    stress = client.get("/api/stress").json()
    assert stress["success"] is True
    assert len(stress["details"]) == 9

    # ---- What-If 仿真 ----
    resp = client.post(
        "/api/whatif",
        json={
            "actions": [
                {"type": "deposit_outflow", "amount": 1e8, "deposit_type": "retail"},
                {"type": "add_bond", "amount": 2e8, "hqla_level": "2A"},
            ]
        },
    )
    assert resp.status_code == 200, resp.text
    whatif = resp.json()
    assert whatif["success"] is True
    assert len(whatif["actions"]) == 2
    assert set(whatif["delta"]) == set(whatif["before"]) == set(whatif["after"])

    # 非法动作类型 → 400
    assert client.post("/api/whatif", json={"actions": [{"type": "bogus", "amount": 1}]}).status_code == 400

    # ---- 图表 ----
    for name in CHART_NAMES:
        resp = client.get(f"/api/charts/{name}")
        assert resp.status_code == 200
        assert resp.headers["content-type"].startswith("image/png")
    assert client.get("/api/charts/unknown").status_code == 400

    # ---- 报表 / 智能分析 ----
    report = client.get("/api/report").json()
    assert report["success"] is True
    assert "流动性风险计量报告" in report["markdown"] or report["markdown"]
    assert report["sections"]

    llm = client.get("/api/report/llm-analysis").json()
    assert llm["success"] is True
    assert llm["source"] in ("llm", "fallback")
    assert llm["word_count"] > 0

    # ---- 指标时序 ----
    history = client.get("/api/history").json()
    assert history["success"] is True
    assert history["count"] >= 5

    # ---- 下载 ----
    resp = client.get("/api/data/download", params={"table": "all"})
    assert resp.status_code == 200
    assert "zip" in resp.headers["content-type"]
    assert len(resp.content) > 0

    resp = client.get("/api/report/download")
    assert resp.status_code == 200

    resp = client.get("/api/excel/download")
    assert resp.status_code == 200
    assert "spreadsheetml" in resp.headers["content-type"]

    # ---- 会话状态 ----
    session = client.get("/api/session").json()
    assert session["has_data"] is True
    assert session["has_result"] is True
    assert session["has_stress"] is True
    assert session["has_whatif"] is True
