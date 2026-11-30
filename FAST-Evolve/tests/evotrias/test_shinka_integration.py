# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""End-to-end integration tests for ShinkaEvolve inside EvoTrias."""

from __future__ import annotations

import json
import sqlite3
from pathlib import Path
from types import SimpleNamespace

import pytest

from evotrias import scheduler as sched
from evotrias.db import paths
from evotrias.db.attempts import AttemptRecord, Attempts
from evotrias.db.config import Config, ShinkaConfig
from evotrias.evolve_ctrl import controller as ctrl
from evotrias.evolve_ctrl.shinka_adapter import (
    ShinkaBanditRouter,
    ShinkaEvolutionBridge,
    check_candidate_novelty,
    compute_code_embedding,
    record_model_outcome,
    select_model_arm,
)
from evotrias.evolve_ctrl.success_pool import SuccessPool

RUN_ID = "shinka_integ"


@pytest.fixture(autouse=True)
def env_setup(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    monkeypatch.setenv("EVOTRIAS_UI_ENABLED", "0")
    monkeypatch.setenv("EVOTRIAS_NOTES_ENABLED", "0")
    monkeypatch.setenv("EVOTRIAS_META_EVOLVE_ENABLED", "0")
    return tmp_path


def _write_attempt_files(tmp_path: Path, task_id: str, code: str, *, status: str = "success", fitness: float | None = 1.0, cost: float | None = None, model_arm: str | None = None) -> tuple[str, str]:
    attempt_dir = tmp_path / "runs" / RUN_ID / "tasks" / task_id / "attempts" / "attempt_001"
    attempt_dir.mkdir(parents=True, exist_ok=True)
    code_path = attempt_dir / "solution.py"
    code_path.write_text(code, encoding="utf-8")

    payload: dict[str, object] = {
        "status": status,
        "summary": f"summary for {task_id}",
        "artifact_ref": str(code_path),
    }
    if fitness is not None:
        payload["fitness"] = fitness
    if cost is not None:
        payload["cost"] = cost
    if model_arm is not None:
        payload["model_arm"] = model_arm

    result_path = attempt_dir / "eval_result.json"
    result_path.write_text(json.dumps(payload), encoding="utf-8")
    return str(code_path), str(result_path)


def test_env_overrides_populate_shinka_config(monkeypatch):
    monkeypatch.setenv("EVOTRIAS_SHINKA_ENABLED", "1")
    monkeypatch.setenv("EVOTRIAS_SHINKA_PARENT_BACKEND", "shinka")
    monkeypatch.setenv("EVOTRIAS_SHINKA_NOVELTY_ENABLED", "1")
    monkeypatch.setenv("EVOTRIAS_SHINKA_NOVELTY_THRESHOLD", "0.88")
    monkeypatch.setenv("EVOTRIAS_SHINKA_BANDIT_ENABLED", "1")
    monkeypatch.setenv("EVOTRIAS_SHINKA_BANDIT_STRATEGY", "thompson")
    monkeypatch.setenv("EVOTRIAS_SHINKA_MODEL_ARMS", "claude-sonnet-4, gpt-5 , deepseek-r1")

    configured, cfg, _ = ctrl.configure_run(
        RUN_ID,
        {"task_description": "optimize circle packing"},
        {"max_total_tasks": 20, "lineage_root_number": 2, "max_concurrent_tasks": 2},
    )

    assert configured is True
    assert isinstance(cfg.shinka, ShinkaConfig)
    assert cfg.shinka.enabled is True
    assert cfg.shinka.parent_selection_backend == "shinka"
    assert cfg.shinka.novelty_enabled is True
    assert cfg.shinka.novelty_similarity_threshold == pytest.approx(0.88)
    assert cfg.shinka.bandit_enabled is True
    assert cfg.shinka.bandit_strategy == "thompson"
    assert cfg.shinka.model_arms == ["claude-sonnet-4", "gpt-5", "deepseek-r1"]


def test_bandit_router_prefers_improving_reliable_arm(tmp_path):
    ctrl.configure_run(
        RUN_ID,
        {"task_description": "bandit routing"},
        {
            "max_total_tasks": 20,
            "lineage_root_number": 1,
            "max_concurrent_tasks": 1,
            "shinka": {
                "enabled": True,
                "bandit_enabled": True,
                "bandit_strategy": "asymmetric_ucb",
                "bandit_epsilon": 0.05,
                "bandit_cost_aware_coef": 0.25,
                "model_arms": ["fast-cheap", "slow-failing"],
            },
        },
    )

    first = select_model_arm(RUN_ID, baseline_fitness=0.5, seed=42)
    assert first["arm"] in {"fast-cheap", "slow-failing"}
    assert (paths.run_dir(RUN_ID) / paths.SHINKA_BANDIT_STATE).is_file()

    # Feed strong gains for fast-cheap and failures for slow-failing.
    for step in range(6):
        record_model_outcome(
            RUN_ID,
            "fast-cheap",
            success=True,
            fitness=0.7 + step * 0.05,
            parent_fitness=0.6,
            baseline_fitness=0.5,
            cost=0.01,
        )
        record_model_outcome(
            RUN_ID,
            "slow-failing",
            success=False,
            fitness=None,
            parent_fitness=0.6,
            baseline_fitness=0.5,
            cost=0.20,
        )

    router = ShinkaBanditRouter(RUN_ID, Config(RUN_ID).shinka, seed=7)
    summary = router.summary()
    by_arm = {item["arm"]: item for item in summary["arms"]}

    assert by_arm["fast-cheap"]["n_completed"] == 6.0
    assert by_arm["slow-failing"]["n_failed"] == 6.0
    assert by_arm["fast-cheap"]["reliability"] > by_arm["slow-failing"]["reliability"]
    assert by_arm["fast-cheap"]["posterior_prob"] > by_arm["slow-failing"]["posterior_prob"]


def test_controller_end_to_end_with_shinka_islands_and_bandit(tmp_path):
    ctrl.configure_run(
        RUN_ID,
        {"task_description": "evolve sorting heuristic"},
        {
            "max_total_tasks": 12,
            "lineage_root_number": 2,
            "max_concurrent_tasks": 2,
            "shinka": {
                "enabled": True,
                "parent_selection_backend": "shinka",
                "num_islands": 2,
                "enable_dynamic_islands": True,
                "stagnation_threshold": 2,
                "novelty_enabled": True,
                "novelty_similarity_threshold": 0.96,
                "bandit_enabled": True,
                "bandit_strategy": "asymmetric_ucb",
                "model_arms": ["claude-sonnet-4", "gpt-5"],
            },
        },
    )

    conv1 = ctrl.check_convergence(RUN_ID, 2)
    assert conv1["action"] == "continue"
    assert conv1["tasks_to_create"] == 2

    root_codes = [
        ("def solve(xs):\n    return sorted(xs)\n", 0.50),
        ("def solve(xs):\n    arr = list(xs)\n    arr.sort()\n    return arr\n", 0.65),
    ]
    for idx, (code, fit) in enumerate(root_codes, start=1):
        tid = sched.allocate_task(RUN_ID)
        sched.queue_task(RUN_ID, tid, f"agent-{idx}")
        sched.start_task(RUN_ID, f"agent-{idx}")
        parent_ref = ctrl.select_parent(RUN_ID, tid)
        assert parent_ref["parent_id"] is None
        assert parent_ref["selected_model"] in {"claude-sonnet-4", "gpt-5"}
        # Repeated call for same task_id returns cached model arm without resampling.
        assert ctrl.select_parent(RUN_ID, tid)["selected_model"] == parent_ref["selected_model"]
        assert ctrl.select_inspirations(RUN_ID, tid) == {"inspirations": []}

        art_ref, res_ref = _write_attempt_files(tmp_path, tid, code, fitness=fit, cost=0.02)
        rec = ctrl.record_attempt(RUN_ID, tid, res_ref, attempt_id="attempt_001", artifact_ref=art_ref, max_attempts=3)
        assert rec["in_success_pool"] is True
        assert "bandit" in rec
        sched.complete_task(RUN_ID, tid, fit)

    # Evolution phase: should select parent via Shinka ProgramDatabase across initialized islands.
    conv2 = ctrl.check_convergence(RUN_ID, 2)
    assert conv2["tasks_to_create"] >= 1
    evo_tid = sched.allocate_task(RUN_ID)
    sched.queue_task(RUN_ID, evo_tid, "agent-3")
    sched.start_task(RUN_ID, "agent-3")

    evo_parent = ctrl.select_parent(RUN_ID, evo_tid)
    assert evo_parent["parent_id"] in {"task_001", "task_002"}
    assert "shinka_island_idx" in evo_parent
    assert evo_parent["selected_model"] in {"claude-sonnet-4", "gpt-5"}

    insp = ctrl.select_inspirations(RUN_ID, evo_tid)
    assert isinstance(insp["inspirations"], list)

    evo_code = (
        "def solve(xs):\n"
        "    # merge-like chunk sort optimization\n"
        "    if len(xs) <= 1:\n"
        "        return list(xs)\n"
        "    mid = len(xs) // 2\n"
        "    left = sorted(xs[:mid])\n"
        "    right = sorted(xs[mid:])\n"
        "    return sorted(left + right)\n"
    )
    art_ref, res_ref = _write_attempt_files(tmp_path, evo_tid, evo_code, fitness=0.82, cost=0.015)
    evo_rec = ctrl.record_attempt(RUN_ID, evo_tid, res_ref, attempt_id="attempt_001", artifact_ref=art_ref, max_attempts=3)
    assert evo_rec["novelty"]["checked"] is True
    assert evo_rec["novelty"]["accepted"] is True

    # SQLite DB exists and holds at least the 3 synced programs (plus any Shinka island initial copies).
    db_file = paths.run_dir(RUN_ID) / paths.SHINKA_DB
    assert db_file.is_file()
    with sqlite3.connect(db_file) as conn:
        count = conn.execute("SELECT COUNT(*) FROM programs").fetchone()[0]
    assert count >= 3

    report_refs = ctrl.finalize_run(RUN_ID, "completed_test")
    summary_json = json.loads(Path(report_refs["summary_ref"]).read_text(encoding="utf-8"))
    summary_md = Path(report_refs["report_ref"]).read_text(encoding="utf-8")
    assert "shinka" in summary_json
    assert summary_json["shinka"]["database"]["program_count"] == count
    assert "## ShinkaEvolve Integration" in summary_md


def test_novelty_gate_rejects_near_duplicate_and_respects_llm_override(tmp_path):
    ctrl.configure_run(
        RUN_ID,
        {"task_description": "novelty gate"},
        {
            "max_total_tasks": 10,
            "lineage_root_number": 1,
            "max_concurrent_tasks": 1,
            "shinka": {
                "enabled": True,
                "num_islands": 1,
                "novelty_enabled": True,
                "novelty_similarity_threshold": 0.90,
                "novelty_reject_from_pool": True,
            },
        },
    )

    base_code = (
        "def compute_score(values):\n"
        "    total = 0.0\n"
        "    for item in values:\n"
        "        total += item * item\n"
        "    return total\n"
    )
    art1, res1 = _write_attempt_files(tmp_path, "task_001", base_code, fitness=0.5)
    Attempts(RUN_ID).append(
        AttemptRecord(
            id="attempt_001",
            run_id=RUN_ID,
            task_id="task_001",
            subagent_id="a1",
            artifact_ref=art1,
            parent_id=None,
            inspiration_ids=[],
            generation=0,
            verification_result={"status": "success", "fitness": 0.5},
            in_success_pool=True,
        )
    )
    ShinkaEvolutionBridge(RUN_ID, Config(RUN_ID).shinka).sync_all_attempts()

    # Exact duplicate is rejected offline via AST+lexical embedding similarity.
    dup_check = check_candidate_novelty(RUN_ID, base_code, parent_id="task_001")
    assert dup_check["checked"] is True
    assert dup_check["accepted"] is False
    assert dup_check["max_similarity"] > 0.99

    # Structurally different algorithm passes similarity gate.
    novel_code = (
        "import math\n"
        "def weighted_harmonic(weights, xs):\n"
        "    denom = sum(w / max(abs(x), 1e-9) for w, x in zip(weights, xs))\n"
        "    return math.fsum(weights) / denom if denom else 0.0\n"
    )
    novel_check = check_candidate_novelty(RUN_ID, novel_code, parent_id="task_001")
    assert novel_check["checked"] is True
    assert novel_check["accepted"] is True
    assert novel_check["max_similarity"] < 0.90

    # End-to-end record_attempt excludes duplicate when novelty_reject_from_pool=True.
    minted = sched.top_up_tasks(RUN_ID, 2, 10)
    sched.allocate_task(RUN_ID)
    sched.queue_task(RUN_ID, "task_001", "a1")
    sched.start_task(RUN_ID, "a1")
    sched.complete_task(RUN_ID, "task_001", 0.5)

    dup_tid = minted[1]
    sched.allocate_task(RUN_ID)
    sched.queue_task(RUN_ID, dup_tid, "a2")
    sched.start_task(RUN_ID, "a2")
    ctrl.select_parent(RUN_ID, dup_tid)
    art_dup, res_dup = _write_attempt_files(tmp_path, dup_tid, base_code, fitness=0.51)
    rec_dup = ctrl.record_attempt(
        RUN_ID, dup_tid, res_dup, attempt_id="attempt_001", artifact_ref=art_dup, max_attempts=3
    )
    assert rec_dup["novelty"]["checked"] is True
    assert rec_dup["novelty"]["accepted"] is False
    assert rec_dup["in_success_pool"] is False
    assert dup_tid not in SuccessPool(RUN_ID)

    # Mock Novelty LLM client returning NOVEL overrides high embedding similarity.
    class _FakeNoveltyLLM:
        def get_kwargs(self):
            return {}

        def query(self, msg, system_msg, llm_kwargs):
            return SimpleNamespace(content="NOVEL: Uses distinct numerical formulation.", cost=0.001)

    llm_override = check_candidate_novelty(
        RUN_ID,
        base_code,
        parent_id="task_001",
        novelty_llm_client=_FakeNoveltyLLM(),
    )
    assert llm_override["checked"] is True
    assert llm_override["accepted"] is True
    assert llm_override["cost"] == pytest.approx(0.001)


def test_embedding_helper_is_deterministic_and_normalized():
    v1 = compute_code_embedding("def f(x): return x + 1\n", dim=32)
    v2 = compute_code_embedding("def f(x): return x + 1\n", dim=32)
    assert v1 == v2
    assert len(v1) == 32
    norm_sq = sum(x * x for x in v1)
    assert norm_sq == pytest.approx(1.0, abs=1e-6)
