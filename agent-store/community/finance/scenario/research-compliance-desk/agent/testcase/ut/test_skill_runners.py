from __future__ import annotations

import importlib.util
import json
from pathlib import Path

PACK = Path(__file__).resolve().parents[5] / "workshop" / "skills" / "research-compliance-desk"


def _run(skill_id: str, payload: dict):
    run_py = PACK / skill_id / "scripts" / "run.py"
    spec = importlib.util.spec_from_file_location(skill_id, run_py)
    mod = importlib.util.module_from_spec(spec)
    assert spec and spec.loader
    spec.loader.exec_module(mod)
    return mod.run(payload)


def test_each_skill_matches_output_schema():
    assert PACK.is_dir(), str(PACK)
    for skill_dir in sorted(p for p in PACK.iterdir() if p.is_dir() and (p / "SKILL.md").is_file()):
        sample = skill_dir / "assets" / "sample_input.json"
        schema_path = skill_dir / "references" / "output_schema.json"
        payload = json.loads(sample.read_text(encoding="utf-8")) if sample.is_file() else {}
        out = _run(skill_dir.name, payload)
        schema = json.loads(schema_path.read_text(encoding="utf-8"))
        for key in schema.get("required", []):
            assert key in out, f"{skill_dir.name} missing required {key}"
        assert isinstance(out.get("disclaimer"), str) and out["disclaimer"].strip()
