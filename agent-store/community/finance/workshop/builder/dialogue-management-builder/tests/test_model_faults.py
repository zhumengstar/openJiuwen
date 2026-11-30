import pytest
from dialogue_management_builder.model_port import ModelFailure
from dialogue_management_builder.scenario_loader import load_scenarios
from dialogue_management_builder.session_service import SessionService
from dialogue_management_builder.session_store import SessionStore
from test_autonomous_sessions import FixedModel, decision


class FaultModel:
    model = "synthetic-flash"

    @staticmethod
    def complete(messages):
        raise ModelFailure(
            "model-timeout", {"calls": 1, "status": "failed", "elapsed_ms": 20}
        )


@pytest.mark.parametrize("mode", ["strict", "autonomous"])
@pytest.mark.parametrize(
    "model,error",
    [
        (None, "dialogue-model-not-configured"),
        (FaultModel(), "model-timeout"),
        (FixedModel(decision(), audit=False), "model-semantics-unverified"),
    ],
)
def test_failure_is_honest_atomic_and_replayable(tmp_path, mode, model, error):
    svc = SessionService(
        SessionStore(tmp_path / "sessions.db"), load_scenarios(), model
    )
    before = svc.create("repayment-reminder", mode)
    after = svc.turn(before["session_id"], "op1", 0, "周五的安排取消")
    assert after["last_error"] == error
    assert after["facts"] == before["facts"] and after["goals"] == before["goals"]
    if model:
        assert after["turns"][-1]["model_receipt"]["calls"] >= 1
    assert svc.turn(before["session_id"], "op1", 0, "周五的安排取消") == after


def test_audit_timeout_keeps_both_call_receipts(tmp_path):
    class AuditTimeout(FixedModel):
        def complete(self, messages):
            if "独立语义核验器" in messages[0]["content"]:
                return FaultModel().complete(messages)
            return super().complete(messages)

    svc = SessionService(
        SessionStore(tmp_path / "s.db"), load_scenarios(), AuditTimeout(decision())
    )
    s = svc.create("repayment-reminder", "autonomous")
    out = svc.turn(s["session_id"], "op1", 0, "你好")
    assert out["last_error"] == "model-timeout"
    assert out["turns"][-1]["model_receipt"]["calls"] == 2
    assert out["facts"] == []


def test_output_boundary_failure_preserves_understanding_and_audit_receipts(tmp_path):
    svc = SessionService(
        SessionStore(tmp_path / "s.db"),
        load_scenarios(),
        FixedModel(decision(reply="保证给您减免")),
    )
    s = svc.create("repayment-reminder", "autonomous")
    out = svc.turn(s["session_id"], "op1", 0, "你好")
    assert out["last_error"] == "business-boundary-denied"
    assert out["turns"][-1]["model_receipt"]["calls"] == 2
    assert not out["facts"]
