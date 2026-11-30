import pytest
from dialogue_management_builder.session_models import (
    DialogueSession,
    SessionConflict,
    remember,
)
from dialogue_management_builder.session_store import SessionStore, request_digest


def test_commit_replay_and_stale(tmp_path):
    s = SessionStore(tmp_path / "session.db")
    state = DialogueSession(session_id="s1", mode="strict", scenario_snapshot={})
    s.create(state)
    state.revision = 1
    digest = request_digest(0, "hello")
    result = s.commit(state, 0, "op1", digest)
    assert SessionStore(s.path).get("s1").revision == 1
    assert s.replay("s1", "op1", digest) == result
    with pytest.raises(SessionConflict):
        s.replay("s1", "op1", request_digest(0, "changed"))
    state.revision = 1
    with pytest.raises(SessionConflict):
        s.commit(state, 0, "op2", digest)
    s.path.unlink()  # Windows: all connections must be deterministically closed.


def test_correction_invalidates_confirmation():
    s = DialogueSession(session_id="s", mode="strict", scenario_snapshot={})
    remember(s, "plan_time", "周五", "customer-1", "周五")
    remember(s, "plan_confirmed", "已确认", "customer-2", "对的")
    remember(s, "plan_time", "周一", "customer-3", "周一")
    assert "plan_confirmed" not in s.active_facts()
    assert s.active_facts()["plan_time"].replaces == "fact-1"
    assert not s.facts[0].valid


def test_packaged_scenario_matches_public_sample():
    from pathlib import Path
    from dialogue_management_builder.scenario_loader import DEFAULT_SCENARIOS

    sample = Path(__file__).resolve().parents[1] / "data/sample/dual-mode-scenarios.json"
    assert DEFAULT_SCENARIOS.read_bytes() == sample.read_bytes()
