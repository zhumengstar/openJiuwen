from runtime.agent import FundCollectionAgent
from runtime.trace_log import TraceLogger


def test_start_queries_wealth_before_plan():
    conv = "2026071204083000119841920551"
    trace = TraceLogger(conv, echo=False)
    agent = FundCollectionAgent(use_mock=True, trace=trace, versatile_trace=True)
    resp = agent.start_conversation({
        "userId": "U10001",
        "amount": 10000,
        "productId": "PRODUCT_A",
        "conversationId": conv,
    })
    assert resp["workflowStatus"] == "WAITING_CONFIRM"
    assert resp["confirmCards"][0]["confirmType"] == "COLLECTION_PROMPT"
    records = agent.get_call_records()
    assert records[0].command == "GET_MYCARD_NO"
    assert records[1].command == "GET_ACCOUNT_BALANCE"
    assert any(c.get("type") == "balanceCard" for c in resp.get("pageCards", []))
