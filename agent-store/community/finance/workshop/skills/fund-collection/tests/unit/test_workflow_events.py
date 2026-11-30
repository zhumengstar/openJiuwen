from runtime.workflow_events import (
    build_confirm_card,
    build_interact_payload,
    merge_page_cards_delta,
)


def test_confirm_card_has_no_cards_field():
    interact = build_interact_payload(
        "PLAN",
        "从卡3转5000元",
        cards=[{"type": "guidance", "text": "请选择方案"}],
        plans=[{"planId": "plan0", "summary": "从卡3转5000元"}],
    )
    card = build_confirm_card("collection_plan", interact)
    assert "cards" not in card
    assert card["nodeId"] == "collection_plan"
    assert card["confirmType"] == "PLAN"
    assert card["guidanceText"] == "从卡3转5000元"
    assert card["promptText"] == "从卡3转5000元"
    assert card["plans"][0]["planId"] == "plan0"


def test_merge_page_cards_delta_includes_interact_cards():
    delta = [{"type": "balanceCard", "balance": 5000}]
    interact = build_interact_payload(
        "PLAN",
        "summary",
        cards=[{"type": "guidance", "text": "方案引导"}],
    )
    merged = merge_page_cards_delta(delta, interact)
    assert len(merged) == 2
    assert merged[0]["type"] == "balanceCard"
    assert merged[1]["text"] == "方案引导"
