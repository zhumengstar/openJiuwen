# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""End-to-end integration tests for GEPA, OpenEvolve Cascade, and DGM inside EvoTrias."""

from __future__ import annotations

import importlib
import json
import random
from pathlib import Path

import pytest

from evotrias import scheduler as sched
from evotrias.db import paths
from evotrias.db.attempts import AttemptRecord, Attempts
from evotrias.db.config import Config
from evotrias.evolve_ctrl import controller as ctrl
from evotrias.evolve_ctrl.cascade_evaluator import (
    CascadeEvaluator,
    DgmSteppingStoneSelector,
)
from evotrias.evolve_ctrl.gepa_adapter import GepaParetoSelector
from evotrias.evolve_ctrl.lineage_tree import LineageTree
from evotrias.evolve_ctrl.success_pool import SuccessPool

RUN_ID = "oss_engines_integ"


@pytest.fixture(autouse=True)
def env_setup(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    monkeypatch.setenv("EVOTRIAS_UI_ENABLED", "0")
    monkeypatch.setenv("EVOTRIAS_META_EVOLVE_ENABLED", "0")
    return tmp_path


def _write_attempt(
    tmp_path: Path,
    task_id: str,
    code: str,
    payload: dict[str, object],
    *,
    attempt_name: str = "attempt_001",
) -> tuple[str, str]:
    attempt_dir = tmp_path / "runs" / RUN_ID / "tasks" / task_id / "attempts" / attempt_name
    attempt_dir.mkdir(parents=True, exist_ok=True)
    code_path = attempt_dir / "solution.py"
    code_path.write_text(code, encoding="utf-8")
    full_payload = {
        "artifact_ref": str(code_path),
        **payload,
    }
    result_path = attempt_dir / "eval_result.json"
    result_path.write_text(json.dumps(full_payload), encoding="utf-8")
    return str(code_path), str(result_path)


def _start_allocated_task(run_id: str, agent_id: str) -> str:
    tid = sched.allocate_task(run_id)
    assert tid is not None
    sched.queue_task(run_id, tid, agent_id)
    started = sched.start_task(run_id, agent_id)
    assert started == tid
    return tid


def test_gepa_pareto_selector_prunes_dominated_and_picks_frontier(tmp_path):
    """Real gepa.gepa_utils.find_dominator_programs removes strictly dominated candidates."""
    ctrl.configure_run(
        RUN_ID,
        {"task_description": "optimize kernel"},
        {
            "max_total_tasks": 10,
            "lineage_root_number": 3,
            "max_concurrent_tasks": 3,
            "gepa": {"enabled": True, "pareto_parent_enabled": True, "seed": 7},
        },
    )
    conv = ctrl.check_convergence(RUN_ID, 3)
    assert conv["tasks_to_create"] == 3

    # root_1: dominates on speed, root_2: dominates on accuracy, root_3: strictly dominated by both
    root_payloads = [
        {"status": "success", "fitness": 0.80, "metrics": {"speed": 0.99, "accuracy": 0.60}},
        {"status": "success", "fitness": 0.82, "metrics": {"speed": 0.55, "accuracy": 0.98}},
        {"status": "success", "fitness": 0.70, "metrics": {"speed": 0.50, "accuracy": 0.50}},
    ]
    tids: list[str] = []
    for idx, payload in enumerate(root_payloads, start=1):
        tid = _start_allocated_task(RUN_ID, f"agent-{idx}")
        tids.append(tid)
        ctrl.select_parent(RUN_ID, tid)
        ctrl.select_inspirations(RUN_ID, tid)
        art, ref = _write_attempt(tmp_path, tid, f"# {tid}\nreturn {idx}\n", payload)
        resp = ctrl.record_attempt(RUN_ID, tid, ref, "attempt_001", art, 3)
        assert resp["in_success_pool"] is True
        assert resp["gepa"]["recorded"] is True
        sched.complete_task(RUN_ID, tid, payload["fitness"])

    conv_evo = ctrl.check_convergence(RUN_ID, 3)
    assert conv_evo["tasks_to_create"] >= 1
    evo_tid = _start_allocated_task(RUN_ID, "agent-4")
    selected = ctrl.select_parent(RUN_ID, evo_tid)
    assert selected["parent_selection_backend"] == "gepa_pareto"
    assert selected["parent_id"] in {tids[0], tids[1]}

    pool = SuccessPool(RUN_ID)
    _, diag = GepaParetoSelector(Config(RUN_ID).gepa).select(pool, rng=random.Random(1))
    assert tids[2] not in diag["dominator_record_ids"]
    assert set(diag["dominator_record_ids"]) == {tids[0], tids[1]}


def test_openevolve_cascade_fail_fast_and_artifact_sidechannel(tmp_path):
    """OpenEvolve EvaluationResult & stage1->stage2->stage3 fail-fast gate integrates cleanly."""
    eval_result_cls = importlib.import_module("openevolve.evaluation_result").EvaluationResult

    ctrl.configure_run(
        RUN_ID,
        {"task_description": "cascade benchmark"},
        {
            "max_total_tasks": 6,
            "lineage_root_number": 1,
            "max_concurrent_tasks": 1,
            "cascade": {
                "enabled": True,
                "fail_fast": True,
                "stage_thresholds": [0.5, 0.5, 0.5],
            },
            "gepa": {"enabled": True, "reflective_dataset_enabled": True},
            "dgm": {"enabled": True, "diagnosis_enabled": True},
        },
    )
    cfg = Config(RUN_ID)
    cascade = CascadeEvaluator(RUN_ID, cfg.cascade)
    called_stages: list[str] = []

    def stage1():
        called_stages.append("stage1")
        return eval_result_cls(metrics={"syntax": 1.0, "score": 0.9}, artifacts={"stdout": "ok"})

    def stage2():
        called_stages.append("stage2")
        return eval_result_cls(
            metrics={"correctness": 0.1, "passed": 0.0},
            artifacts={"stderr": "AssertionError at line 12"},
        )

    def stage3():
        called_stages.append("stage3")
        return {"perf": 1.0}

    verif_payload = cascade.run_cascade([stage1, stage2, stage3])
    assert called_stages == ["stage1", "stage2"]
    assert verif_payload["status"] == "failed"
    assert verif_payload["failure_stage"] == "stage2"
    assert "AssertionError at line 12" in verif_payload["artifacts"]["stage2.stderr"]

    ctrl.check_convergence(RUN_ID, 1)
    tid = _start_allocated_task(RUN_ID, "agent-1")
    ctrl.select_parent(RUN_ID, tid)
    ctrl.select_inspirations(RUN_ID, tid)
    art, ref = _write_attempt(tmp_path, tid, "broken()", verif_payload)
    rec_resp = ctrl.record_attempt(RUN_ID, tid, ref, "attempt_001", art, 1)

    assert rec_resp["in_success_pool"] is False
    assert rec_resp["cascade"]["failure_stage"] == "stage2"
    assert rec_resp["dgm_diagnosis"]["score"] == -2
    assert "stage2" in rec_resp["dgm_diagnosis"]["impact"]

    notes_prompt = ctrl.get_notes_prompt(RUN_ID, tid)
    assert notes_prompt["available"] is True
    assert notes_prompt["reflective_sections"] == 2
    assert "GEPA Reflective Execution Traces" in notes_prompt["prompt"]
    assert "DGM Causal Diagnosis" in notes_prompt["prompt"]


def test_dgm_stepping_stone_selector_penalizes_overexploited_parents(tmp_path, monkeypatch):
    """DGM score_child_prop gives higher weight to unexplored stepping stones and runs full finalize_run."""
    monkeypatch.setenv("EVOTRIAS_PARENT_BACKEND", "dgm_stepping_stone")
    ctrl.configure_run(
        RUN_ID,
        {"task_description": "dgm stepping stone evolution"},
        {
            "max_total_tasks": 10,
            "lineage_root_number": 2,
            "max_concurrent_tasks": 2,
            "dgm": {
                "enabled": True,
                "stepping_stone_enabled": True,
                "min_score_for_pool": 0.4,
            },
            "gepa": {"enabled": True, "reflective_dataset_enabled": True},
            "cascade": {"enabled": True},
        },
    )
    ctrl.check_convergence(RUN_ID, 2)
    root_tids: list[str] = []
    for idx, score in enumerate((0.85, 0.85), start=1):
        tid = _start_allocated_task(RUN_ID, f"agent-{idx}")
        root_tids.append(tid)
        ctrl.select_parent(RUN_ID, tid)
        ctrl.select_inspirations(RUN_ID, tid)
        art, ref = _write_attempt(
            tmp_path,
            tid,
            f"def f(): return {score}\n",
            {"status": "success", "fitness": score, "metrics": {"accuracy": score}},
        )
        ctrl.record_attempt(RUN_ID, tid, ref, "attempt_001", art, 3)
        sched.complete_task(RUN_ID, tid, score)

    # Spawn 4 children onto root_tids[0] in Attempts so root_tids[1] stays unexplored.
    attempts_db = Attempts(RUN_ID)
    for idx in range(1, 5):
        child_tid = f"child_{idx:03d}"
        art, ref = _write_attempt(
            tmp_path,
            child_tid,
            "def f(): return 0.5\n",
            {"status": "success", "fitness": 0.5},
        )
        attempts_db.append(
            AttemptRecord(
                id=f"{child_tid}_attempt_001",
                run_id=RUN_ID,
                task_id=child_tid,
                subagent_id="agent-child",
                artifact_ref=art,
                parent_id=root_tids[0],
                inspiration_ids=[],
                generation=1,
                verification_result={"status": "success", "fitness": 0.5},
                verification_result_ref=ref,
                in_success_pool=True,
                success_record_id=child_tid,
            )
        )

    pool = SuccessPool(RUN_ID)
    tree = LineageTree()
    tree.rebuild(pool)
    selector = DgmSteppingStoneSelector(Config(RUN_ID).dgm, tree)
    scored = {item["record_id"]: item for item in selector.score_candidates(pool)}
    assert scored[root_tids[0]]["children_count"] == 4
    assert scored[root_tids[1]]["children_count"] == 0
    assert scored[root_tids[1]]["weight"] > scored[root_tids[0]]["weight"] * 4.0

    # Check min_score_for_pool gate blocks low-scoring candidates even with status=success
    ctrl.check_convergence(RUN_ID, 2)
    evo_tid = _start_allocated_task(RUN_ID, "agent-3")
    parent_res = ctrl.select_parent(RUN_ID, evo_tid)
    assert parent_res["parent_selection_backend"] == "dgm_stepping_stone"
    ctrl.select_inspirations(RUN_ID, evo_tid)
    art, ref = _write_attempt(
        tmp_path,
        evo_tid,
        "def f(): return 0.2\n",
        {"status": "success", "fitness": 0.2, "dgm_diagnosis": {"impact": "regressed badly", "score": -2}},
    )
    low_resp = ctrl.record_attempt(RUN_ID, evo_tid, ref, "attempt_001", art, 3)
    assert low_resp["in_success_pool"] is False
    assert low_resp["dgm_diagnosis"]["score"] == -2

    # Finalize run writes gepa/cascade/dgm sections into run_summary.json & run_summary.md
    finalized = ctrl.finalize_run(RUN_ID, stop_reason="test_done")
    summary_data = json.loads(Path(finalized["summary_ref"]).read_text(encoding="utf-8"))
    report_md = Path(finalized["report_ref"]).read_text(encoding="utf-8")
    assert summary_data["gepa"]["enabled"] is True
    assert summary_data["cascade"]["enabled"] is True
    assert summary_data["dgm"]["enabled"] is True
    assert "GEPA Pareto & Reflection Integration" in report_md
    assert "OpenEvolve Cascade Evaluation" in report_md
    assert "DGM Stepping-Stone & Causal Diagnosis" in report_md
    assert (paths.run_dir(RUN_ID) / paths.GEPA_REFLECTIONS).exists()
    assert (paths.run_dir(RUN_ID) / paths.DGM_DIAGNOSTICS).exists()
    assert (paths.run_dir(RUN_ID) / paths.CASCADE_ARTIFACTS).exists()
