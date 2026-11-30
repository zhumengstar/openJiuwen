import json
from pathlib import Path

CASE = Path(__file__).parent
SKILL_ID = "announcement-element-check"


def test_case(run_skill):
    payload = json.loads((CASE / "input.json").read_text(encoding="utf-8"))
    expected = json.loads((CASE / "expected.json").read_text(encoding="utf-8"))
    out = run_skill(SKILL_ID, payload)
    assert out.get("disclaimer")
    for key in expected.get("required_keys", ["disclaimer"]):
        assert key in out, key
    for k, v in expected.items():
        if k in ("disclaimer_required", "required_keys", "skill_id"):
            continue
        if isinstance(v, bool):
            assert bool(out.get(k)) == v
        elif isinstance(v, int):
            fallback_keys = (
                "finding_count",
                "conflict_count",
                "item_count",
                "qa_count",
                "discrepancy_count",
            )
            raw = out.get(k)
            if raw is None:
                for fk in fallback_keys:
                    if out.get(fk) is not None:
                        raw = out.get(fk)
                        break
            value = int(raw or 0)
            if k.endswith("_min"):
                assert value >= v
            else:
                assert out.get(k) == v
        elif isinstance(v, list):
            for item in v:
                blob = str(out.get(k) or out)
                assert item in blob or item in (out.get(k) or [])
        else:
            assert out.get(k) == v or (isinstance(out.get(k), str) and v in out.get(k))
