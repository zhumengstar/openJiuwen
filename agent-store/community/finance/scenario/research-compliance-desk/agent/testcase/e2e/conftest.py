import importlib.util
from pathlib import Path

import pytest

FINANCE = Path(__file__).resolve().parents[5]
PACK = FINANCE / "workshop" / "skills" / "research-compliance-desk"


@pytest.fixture(scope="session")
def run_skill():
    def _run(skill_id: str, payload: dict) -> dict:
        run_py = PACK / skill_id / "scripts" / "run.py"
        if not run_py.is_file():
            pytest.skip("missing " + str(run_py))
        spec = importlib.util.spec_from_file_location(skill_id, run_py)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        return mod.run(payload)

    return _run
