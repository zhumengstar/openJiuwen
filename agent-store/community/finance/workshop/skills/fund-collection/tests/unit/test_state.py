from runtime.models import HandoffState
from runtime.state import WorkflowSession


def test_handoff_only_on_success():
    session = WorkflowSession("U10001", "PRODUCT_A", 10000, "conv-1")
    session.wealth_balance = 10000
    session.result_status = "COLLECTION_SUCCESS"
    handoff = session.build_handoff()
    assert handoff is not None
    d = handoff.to_dict()
    assert d["collectionSuccess"] is True
    assert d["finalWealthBalance"] == "10000.00元"


def test_no_handoff_on_cancelled():
    session = WorkflowSession("U10001", "PRODUCT_A", 10000, "conv-1")
    session.result_status = "COLLECTION_CANCELLED"
    assert session.build_handoff() is None


def test_collection_status_fields():
    session = WorkflowSession("U10001", "PRODUCT_A", 10000, "conv-1")
    session.needed_collection = True
    session.aggregated_amount = 5000
    session.transfer_count = 1
    session.wealth_balance = 10000
    status = session.collection_status()
    assert status["collectedAmount"] == "5000.00元"
    assert status["transferCount"] == 1
