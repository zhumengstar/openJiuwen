from runtime.intent import (
    IntentService,
    IntentSlotStore,
    build_invalid_amount_reply,
    validate_purchase_amount,
)


def test_invalid_amount_one_yuan():
    svc = IntentService()
    result = svc.parse("买1块产品A", conversation_id="c-invalid", user_id="U1")
    assert result.intent == "invalid_amount"
    assert result.amount == 1
    assert result.product_name == "产品A"
    assert "起步购买金额为100.00元" in result.reply
    assert "请重新修改购买金额" in result.reply


def test_invalid_amount_logs_parsed_amount():
    svc = IntentService()
    result = svc.parse("买200000元产品A", conversation_id="c-high", user_id="U1")
    assert result.intent == "invalid_amount"
    assert result.amount == 200000


def test_invalid_amount_retry_keeps_product():
    store = IntentSlotStore()
    svc = IntentService(store)
    r1 = svc.parse("买1块产品A", conversation_id="conv-retry", user_id="U1")
    assert r1.intent == "invalid_amount"
    r2 = svc.parse("10000元", conversation_id="conv-retry", user_id="U1")
    assert r2.is_purchase()
    assert r2.product_id == "PRODUCT_A"
    assert r2.amount == 10000


def test_build_invalid_amount_reply_with_product():
    msg = build_invalid_amount_reply("产品B")
    assert "1000.00元" in msg
    assert "1000~100000元" in msg


def test_validate_purchase_amount_message():
    msg = validate_purchase_amount(1, product_name="产品A")
    assert msg is not None
    assert "100.00元" in msg
