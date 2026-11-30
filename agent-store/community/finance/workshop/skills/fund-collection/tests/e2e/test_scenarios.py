"""E2E pytest: table-driven testcase-01…10 (aliases T1…T10)."""
from __future__ import annotations

import sys
from pathlib import Path

import pytest

from runtime.agent import FundCollectionAgent
from runtime.state import SessionStore

E2E = Path(__file__).resolve().parent
if str(E2E) not in sys.path:
    sys.path.append(str(E2E))

from scenario_loader import load_scenarios  # noqa: E402


def _run_scenario(agent: FundCollectionAgent, scenario_id: str) -> dict:
    sc = load_scenarios()[scenario_id]
    all_page_cards: list[dict] = []
    resp = agent.start_conversation({
        "userId": sc["userId"],
        "amount": sc["amount"],
        "productId": sc["productId"],
        "conversationId": f"e2e-{scenario_id}",
    })
    all_page_cards.extend(resp.get("pageCards", []))
    for answer in sc.get("confirmations", []):
        if resp.get("workflowStatus") == "COMPLETED":
            break
        assert resp["workflowStatus"] == "WAITING_CONFIRM", scenario_id
        resp = agent.continue_conversation(resp["conversationId"], answer)
        all_page_cards.extend(resp.get("pageCards", []))
    assert resp["workflowStatus"] == "COMPLETED", scenario_id
    resp = dict(resp)
    resp["pageCards"] = all_page_cards
    return resp


def _agent() -> FundCollectionAgent:
    return FundCollectionAgent(
        use_mock=True, versatile_trace=False, store=SessionStore()
    )


def test_t1_recommended_single_transfer():
    resp = _run_scenario(_agent(), "testcase-01")
    assert resp["resultStatus"] == "COLLECTION_SUCCESS"
    assert resp["handoffState"]["collectionSuccess"] is True
    assert resp["collectionStatus"]["transferCount"] == 1
    assert resp["collectionStatus"]["collectedAmount"] == "5000.00元"
    bank_lists = [
        c for c in resp.get("pageCards", [])
        if c.get("type") == "bankCardList" and "归集后" in (c.get("narration") or "")
    ]
    assert len(bank_lists) == 1
    card3 = next(
        row for row in bank_lists[0]["cards"] if row.get("label") == "卡3"
    )
    assert card3["balance"] == 3000


def test_t2_sufficient_balance_skips_collection():
    resp = _run_scenario(_agent(), "T2")
    assert resp["resultStatus"] == "COLLECTION_SUCCESS"
    assert resp["collectionStatus"]["needed"] is False
    assert resp["collectionStatus"]["transferCount"] == 0


def test_t3_reject_then_change_plan():
    resp = _run_scenario(_agent(), "T3")
    assert resp["resultStatus"] == "COLLECTION_SUCCESS"
    assert resp["collectionStatus"]["transferCount"] == 1
    reject_msgs = [
        c["text"] for c in resp.get("pageCards", [])
        if c.get("text", "").startswith("您已拒绝从卡2")
    ]
    assert len(reject_msgs) == 1


def test_t4_cancel_at_plan():
    resp = _run_scenario(_agent(), "T4")
    assert resp["resultStatus"] == "COLLECTION_CANCELLED"
    assert "handoffState" not in resp


def test_t5_two_transfers():
    resp = _run_scenario(_agent(), "T5")
    assert resp["resultStatus"] == "COLLECTION_SUCCESS"
    assert resp["collectionStatus"]["transferCount"] == 2


def test_t6_reject_second_leg_then_cancel():
    resp = _run_scenario(_agent(), "T6")
    assert resp["resultStatus"] == "COLLECTION_CANCELLED"
    assert resp["collectionStatus"]["collectedAmount"] == "2000.00元"


def test_t7_replan_still_insufficient():
    resp = _run_scenario(_agent(), "T7")
    assert resp["resultStatus"] == "COLLECTION_FAILED"


def test_t8_alternative_two_transfers():
    resp = _run_scenario(_agent(), "T8")
    assert resp["resultStatus"] == "COLLECTION_SUCCESS"
    assert resp["collectionStatus"]["transferCount"] == 2


def test_t9_total_funds_insufficient_then_adjust_success():
    resp = _run_scenario(_agent(), "T9")
    assert resp["resultStatus"] == "COLLECTION_SUCCESS"
    assert resp["handoffState"]["targetAmount"] == "10000.00元"
    assert resp["collectionStatus"]["amountModifyCount"] == 1
    assert resp["collectionStatus"]["collectedAmount"] == "5000.00元"


def test_t10_amount_adjustment_exhausted():
    resp = _run_scenario(_agent(), "T10")
    assert resp["resultStatus"] == "COLLECTION_FAILED"
    assert resp["collectionStatus"]["failureReason"] == "INSUFFICIENT_FUNDS"
    assert resp["collectionStatus"]["amountModifyCount"] == 2
    assert resp["collectionStatus"]["collectedAmount"] == "0.00元"
    guidance = [
        c.get("text", "") for c in resp.get("pageCards", []) if c.get("type") == "guidance"
    ]
    assert any("已修改购买金额 2 次" in t for t in guidance)


@pytest.mark.parametrize("case_id", [f"testcase-{i:02d}" for i in range(1, 11)])
def test_all_testcases_match_expect_status(case_id: str):
    """Smoke: every e2e case reaches its declared resultStatus."""
    sc = load_scenarios()[case_id]
    resp = _run_scenario(_agent(), case_id)
    assert resp["resultStatus"] == sc["expect"]["resultStatus"]
