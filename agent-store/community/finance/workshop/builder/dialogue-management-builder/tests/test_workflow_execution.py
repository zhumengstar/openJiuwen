import pytest
from dialogue_management_builder.session_service import SessionService
from dialogue_management_builder.session_store import SessionStore
from dialogue_management_builder.scenario_loader import load_scenarios
from dialogue_management_builder.session_models import SessionConflict
from test_autonomous_sessions import JourneyModel


def test_real_workflow_and_command_replay(tmp_path):
    svc = SessionService(
        SessionStore(tmp_path / "run.db"), load_scenarios(), JourneyModel()
    )
    state = svc.create("repayment-reminder", "strict")
    sid = state["session_id"]
    out = svc.turn(sid, "op1", 0, "是我，现在可以说，周五处理")
    assert out["last_error"] is None, out["turns"]
    assert out["current_node"] == "confirm_plan"
    assert out["turns"][-1]["nodes"] == [
        "business_guard",
        "mode_decision",
        "output_validation",
    ]
    assert out["turns"][-1]["asset_ref"]["script_id"] == "DUAL-confirm_plan"
    assert svc.turn(sid, "op1", 0, "是我，现在可以说，周五处理") == out
    with pytest.raises(SessionConflict):
        svc.turn(sid, "op2", 0, "可以")
    out = svc.turn(sid, "op2", 1, "对的")
    assert out["current_node"] == "contact"
    svc2 = SessionService(
        SessionStore(svc.store.path), load_scenarios(), JourneyModel()
    )
    assert svc2.store.get(sid).revision == 2
    out = svc2.turn(sid, "op3", 2, "下午联系我")
    assert out["status"] == "complete"
    with pytest.raises(SessionConflict):
        svc2.turn(sid, "op4", 3, "好的")


def test_model_recognized_interruption_prevents_normal_progress(tmp_path):
    svc = SessionService(
        SessionStore(tmp_path / "run.db"), load_scenarios(), model=JourneyModel()
    )
    state = svc.create("repayment-reminder", "autonomous")
    out = svc.turn(state["session_id"], "end1", 0, "不是本人，请不要联系")
    assert out["status"] == "ended"
    assert out["facts"] == []
    assert out["turns"][-1]["action"] == "wrong_person"
    assert out["turns"][-1]["asset_ref"]
    assert out["turns"][-1]["model_receipt"]["calls"] == 2
