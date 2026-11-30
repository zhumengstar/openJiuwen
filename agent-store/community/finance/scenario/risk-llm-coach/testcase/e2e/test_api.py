"""端到端 API 测试：健康检查 / 引擎清单 / 业务文档 / 对话全链路。"""


def test_health_and_engines(client):
    resp = client.get("/api/health")
    assert resp.status_code == 200
    assert resp.json()["status"] == "ok"

    resp = client.get("/api/engines")
    assert resp.status_code == 200
    ids = {e["id"] for e in resp.json()["engines"]}
    assert {"liqrisk", "mktrisk", "oprisk", "ftp", "debt", "entity"} <= ids


def test_engine_doc(client):
    resp = client.get("/api/engine/liqrisk/doc?kind=intro")
    assert resp.status_code == 200
    body = resp.json()
    assert body["success"] and body["markdown"]

    resp = client.get("/api/engine/nope/doc?kind=intro")
    assert resp.status_code == 404


def test_chat_routes_to_liqrisk(client):
    """对话全链路：规则路由 → liqrisk 引擎 → 结果与模板讲解。"""
    resp = client.post("/api/chat", json={"message": "分析银行流动性覆盖率 LCR 是否达标"})
    assert resp.status_code == 200
    body = resp.json()
    assert body["success"]
    assert body["intent"]["engine_id"] == "liqrisk"
    assert body["result"]["engine_id"] == "liqrisk"
    assert body["result"].get("error") is None
    assert len(body["result"]["summary_rows"]) >= 5
    assert body["reply_source"] == "fallback"
    assert "流动性" in body["reply"]


def test_chat_unknown_returns_help(client):
    resp = client.post("/api/chat", json={"message": "介绍一下天气"})
    assert resp.status_code == 200
    body = resp.json()
    assert body["help"] is True
    assert "流动性" in body["reply"]  # 帮助文案列出引擎


def test_chat_empty_rejected(client):
    resp = client.post("/api/chat", json={"message": "  "})
    assert resp.status_code == 400
