from runtime.intent import IntentService, IntentSlotStore, extract_slots_from_text


def test_extract_slots_from_purchase_text():
    slots = extract_slots_from_text("我要买10000元产品A产品")
    assert slots.amount == 10000
    assert slots.product_name == "产品A"


def test_intent_purchase_complete():
    result = IntentService().parse(
        "我要买10000元产品A产品", conversation_id="c1", user_id="U10001"
    )
    assert result.is_purchase()
    assert result.product_id == "PRODUCT_A"
    assert result.amount == 10000


def test_slot_accumulation_amount_then_product():
    store = IntentSlotStore()
    svc = IntentService(store)
    r1 = svc.parse("我要买6000元理财产品", conversation_id="conv-1", user_id="U1")
    assert r1.intent == "missing_info"
    r2 = svc.parse("产品B", conversation_id="conv-1", user_id="U1")
    assert r2.is_purchase()
    assert r2.product_id == "PRODUCT_B"
    assert r2.amount == 6000
