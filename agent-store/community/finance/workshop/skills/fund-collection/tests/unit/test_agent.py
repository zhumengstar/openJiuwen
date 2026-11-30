"""Unit tests for Agent local behaviors (non table-driven e2e)."""
from runtime.agent import FundCollectionAgent
from runtime.state import SessionStore
from runtime.trace_log import TraceLogger


def test_amount_adjustment_prompt_after_insufficient_funds():
    agent = FundCollectionAgent(
        use_mock=True, versatile_trace=False, store=SessionStore()
    )
    resp = agent.start_conversation({
        "userId": "U10001",
        "amount": 20000,
        "productId": "PRODUCT_A",
        "conversationId": "test-amount-adjust",
    })
    resp = agent.continue_conversation(resp["conversationId"], "yes")
    assert resp["workflowStatus"] == "WAITING_CONFIRM"
    assert resp["confirmCards"][0]["confirmType"] == "AMOUNT_ADJUSTMENT"


def test_decline_collection_prompt_skips_card_fetch():
    agent = FundCollectionAgent(
        use_mock=True, versatile_trace=False, store=SessionStore()
    )
    resp = agent.start_conversation({
        "userId": "U10001",
        "amount": 10000,
        "productId": "PRODUCT_A",
        "conversationId": "test-decline-prompt",
    })
    assert resp["confirmCards"][0]["confirmType"] == "COLLECTION_PROMPT"
    resp = agent.continue_conversation(resp["conversationId"], "no")
    assert resp["resultStatus"] == "COLLECTION_CANCELLED"


def test_confirm_collection_uses_get_myallcard_info():
    trace = TraceLogger("test-allcard", echo=False)
    agent = FundCollectionAgent(use_mock=True, trace=trace, versatile_trace=True)
    resp = agent.start_conversation({
        "userId": "U10001",
        "amount": 10000,
        "productId": "PRODUCT_A",
        "conversationId": "test-allcard",
    })
    resp = agent.continue_conversation(resp["conversationId"], "yes")
    records = agent.get_call_records()
    commands = [r.command for r in records]
    assert "GET_MYALLCARD_INFO" in commands
    assert resp["confirmCards"][0]["confirmType"] == "PLAN"


def test_reject_recommended_single_transfer_fails():
    agent = FundCollectionAgent(
        use_mock=True, versatile_trace=False, store=SessionStore()
    )
    resp = agent.start_conversation({
        "userId": "U10001",
        "amount": 10000,
        "productId": "PRODUCT_A",
        "conversationId": "test-reject-single",
    })
    resp = agent.continue_conversation(resp["conversationId"], "yes")
    resp = agent.continue_conversation(resp["conversationId"], "yes")
    resp = agent.continue_conversation(resp["conversationId"], "no")
    assert resp["resultStatus"] == "COLLECTION_FAILED"
    assert resp["collectionStatus"]["collectedAmount"] == "0.00元"
