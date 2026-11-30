# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""OpenEvolve Cascade Evaluation & DGM Stepping-Stone / Diagnosis adapters.

Integrates complementary algorithms from:
- ``codelion/openevolve``: ``EvaluationResult(metrics, artifacts)`` side-channel
  and fail-fast multi-stage cascade evaluation (``stage1 -> stage2 -> stage3``).
- ``jennyzzt/dgm`` (Darwin Godel Machine): ``score_child_prop`` stepping-stone
  parent weighting ``sigmoid(score) * 1/(1 + children_count)`` and causal
  before/after patch diagnosis (``impact``, ``improvements``, ``regressions``,
  ``score`` in ``[-2, 2]``).
"""

from __future__ import annotations

import math
import random
from collections.abc import Callable, Mapping, Sequence
from pathlib import Path
from typing import Any

from evotrias.db import paths
from evotrias.db.attempts import AttemptRecord
from evotrias.db.config import CascadeConfig, DgmConfig
from evotrias.evolve_ctrl._oss_common import (
    coerce_finite_float,
    import_oss_module,
    select_recent_entries,
)
from evotrias.evolve_ctrl.lineage_tree import LineageTree
from evotrias.evolve_ctrl.success_pool import SuccessPool, SuccessRecord
from evotrias.utils.io import append_jsonl, read_jsonl
from evotrias.utils.time import utc_now_iso


def _get_openevolve_evaluation_result_cls(repo_path: str = "") -> Any:
    try:
        mod = import_oss_module(
            "openevolve.evaluation_result",
            repo_path=repo_path,
            env_var="OPENEVOLVE_REPO_PATH",
            sibling_dir="openevolve",
            marker_relpath="openevolve/evaluation_result.py",
        )
        return mod.EvaluationResult
    except RuntimeError:
        return None


def _normalize_stage_output(raw: Any, stage_name: str) -> tuple[dict[str, float], dict[str, str], bool]:
    """Normalize dict or OpenEvolve ``EvaluationResult`` to metrics + artifacts."""
    eval_cls = _get_openevolve_evaluation_result_cls()
    raw_metrics: Mapping[str, Any] = {}
    raw_artifacts: Mapping[str, Any] = {}

    if eval_cls is not None and isinstance(raw, eval_cls):
        raw_metrics = raw.metrics
        raw_artifacts = raw.artifacts
    elif hasattr(raw, "metrics") and hasattr(raw, "artifacts"):
        raw_metrics = getattr(raw, "metrics") or {}
        raw_artifacts = getattr(raw, "artifacts") or {}
    elif isinstance(raw, Mapping):
        if "metrics" in raw and isinstance(raw["metrics"], Mapping):
            raw_metrics = raw["metrics"]
        else:
            raw_metrics = raw
        artifacts_val = raw.get("artifacts")
        raw_artifacts = artifacts_val if isinstance(artifacts_val, Mapping) else {}
    else:
        raise TypeError(f"Unsupported cascade stage output type from {stage_name}: {type(raw).__name__}")

    metrics: dict[str, float] = {}
    for key, val in raw_metrics.items():
        if key == "artifacts":
            continue
        num = coerce_finite_float(val)
        if num is not None:
            metrics[str(key)] = num

    artifacts: dict[str, str] = {}
    for key, val in raw_artifacts.items():
        if isinstance(val, bytes):
            artifacts[str(key)] = val.decode("utf-8", errors="replace")
        else:
            artifacts[str(key)] = str(val)

    status_flag = str(raw.get("status", "")).lower() if isinstance(raw, Mapping) else ""
    passed_val = raw_metrics.get("passed")
    passed = status_flag != "failed" and not (passed_val is False or passed_val == 0.0)
    return metrics, artifacts, passed


def _primary_score(metrics: Mapping[str, float]) -> float:
    for key in ("fitness", "combined_score", "overall_score", "score"):
        if key in metrics:
            return float(metrics[key])
    runs_score = metrics.get("runs_successfully")
    if runs_score is not None:
        return float(runs_score)
    if metrics:
        return sum(float(val) for val in metrics.values()) / len(metrics)
    return 0.0


class CascadeEvaluator:
    """OpenEvolve-style fail-fast cascade runner and verification artifact bridge."""

    def __init__(self, run_id: str, config: CascadeConfig):
        self.run_id = run_id
        self.config = config
        self.artifacts_path: Path = paths.run_dir(run_id) / paths.CASCADE_ARTIFACTS

    def run_cascade(
        self,
        stages: Sequence[Callable[[], Any]],
        *,
        stage_names: Sequence[str] | None = None,
        stage_weights: Sequence[float] | None = None,
        stage_thresholds: Sequence[float] | None = None,
        fail_fast: bool | None = None,
    ) -> dict[str, Any]:
        """Execute stages sequentially with fail-fast gating & weighted aggregation.

        Returns an EvoTrias-compatible ``verification_result`` dictionary that also
        carries an OpenEvolve ``EvaluationResult`` artifact side-channel.
        """
        names = list(stage_names or self.config.stage_names)
        weights = list(stage_weights or self.config.stage_weights)
        thresholds = list(stage_thresholds or self.config.stage_thresholds)
        stop_early = self.config.fail_fast if fail_fast is None else fail_fast

        stage_results: list[dict[str, Any]] = []
        merged_metrics: dict[str, float] = {}
        merged_artifacts: dict[str, str] = {}
        failure_stage: str | None = None
        weighted_sum = 0.0
        total_weight = 0.0

        for idx, fn in enumerate(stages):
            stage_name = names[idx] if idx < len(names) else f"stage{idx + 1}"
            weight = float(weights[idx]) if idx < len(weights) else 1.0
            threshold = float(thresholds[idx]) if idx < len(thresholds) else 0.0
            try:
                raw = fn()
                metrics, artifacts, passed_flag = _normalize_stage_output(raw, stage_name)
                stage_score = _primary_score(metrics)
                stage_passed = passed_flag and stage_score >= threshold
            except Exception as exc:
                metrics = {"error": 0.0}
                artifacts = {"error": f"{type(exc).__name__}: {exc}"}
                stage_score = 0.0
                stage_passed = False

            for k, v in metrics.items():
                merged_metrics[f"{stage_name}.{k}"] = v
            if self.config.capture_artifacts:
                for k, v in artifacts.items():
                    merged_artifacts[f"{stage_name}.{k}"] = v[: max(256, int(self.config.max_artifact_bytes))]

            stage_results.append(
                {
                    "stage": stage_name,
                    "passed": stage_passed,
                    "score": stage_score,
                    "threshold": threshold,
                    "weight": weight,
                    "metrics": metrics,
                }
            )
            weighted_sum += weight * stage_score
            total_weight += max(weight, 0.0)

            if not stage_passed and failure_stage is None:
                failure_stage = stage_name
                merged_artifacts["failure_stage"] = stage_name
                if stop_early:
                    break

        combined_score = weighted_sum / total_weight if total_weight > 0 else 0.0
        merged_metrics["combined_score"] = round(combined_score, 6)
        status = "failed" if failure_stage is not None else "success"

        eval_cls = _get_openevolve_evaluation_result_cls(self.config.openevolve_repo_path)
        eval_result = (
            eval_cls(metrics=merged_metrics, artifacts=merged_artifacts)
            if eval_cls is not None
            else None
        )

        return {
            "status": status,
            "fitness": round(combined_score, 6),
            "metrics": eval_result.to_dict() if eval_result is not None else merged_metrics,
            "artifacts": dict(eval_result.artifacts) if eval_result is not None else merged_artifacts,
            "failure_stage": failure_stage,
            "stage_results": stage_results,
            "summary": (
                f"Cascade failed at {failure_stage} (score={combined_score:.4f})."
                if failure_stage
                else f"Cascade passed {len(stage_results)} stages (score={combined_score:.4f})."
            ),
        }

    def record_verification_artifacts(
        self,
        *,
        attempt: AttemptRecord,
        verification_result: Mapping[str, Any],
    ) -> dict[str, Any]:
        """Persist OpenEvolve ``EvaluationResult`` metrics & artifacts for an attempt."""
        metrics_map = {
            str(k): num
            for k, v in dict(verification_result.get("metrics") or {}).items()
            if (num := coerce_finite_float(v)) is not None
        }
        raw_artifacts = dict(verification_result.get("artifacts") or {})
        artifacts: dict[str, str] = {}
        limit = max(256, int(self.config.max_artifact_bytes))
        for k, v in raw_artifacts.items():
            text = v.decode("utf-8", errors="replace") if isinstance(v, bytes) else str(v)
            artifacts[str(k)] = text[:limit]

        failure_stage = verification_result.get("failure_stage") or artifacts.get("failure_stage")
        if failure_stage:
            artifacts.setdefault("failure_stage", str(failure_stage))

        eval_cls = _get_openevolve_evaluation_result_cls(self.config.openevolve_repo_path)
        if eval_cls is not None:
            eval_obj = eval_cls(metrics=metrics_map, artifacts=artifacts)
            artifact_keys = eval_obj.get_artifact_keys()
            total_bytes = eval_obj.get_total_artifact_size()
        else:
            artifact_keys = list(artifacts.keys())
            total_bytes = sum(len(v.encode("utf-8")) for v in artifacts.values())

        entry = {
            "run_id": self.run_id,
            "task_id": attempt.task_id,
            "attempt_id": attempt.id,
            "failure_stage": str(failure_stage) if failure_stage else None,
            "stage_results": list(verification_result.get("stage_results") or []),
            "artifact_keys": artifact_keys,
            "total_artifact_bytes": total_bytes,
            "artifacts": artifacts if self.config.capture_artifacts else {},
            "created_at": utc_now_iso(),
        }
        append_jsonl(self.artifacts_path, entry)
        return {
            "failure_stage": entry["failure_stage"],
            "artifact_keys": artifact_keys,
            "total_artifact_bytes": total_bytes,
            "stage_count": len(entry["stage_results"]),
        }

    def summary(self) -> dict[str, Any]:
        entries = read_jsonl(self.artifacts_path)
        failed_stages: dict[str, int] = {}
        for item in entries:
            stage = item.get("failure_stage")
            if stage:
                failed_stages[str(stage)] = failed_stages.get(str(stage), 0) + 1
        return {
            "enabled": self.config.enabled,
            "fail_fast": self.config.fail_fast,
            "recorded_count": len(entries),
            "failure_stage_counts": failed_stages,
        }


class DgmSteppingStoneSelector:
    """Darwin Godel Machine ``score_child_prop`` stepping-stone selector.

    Computes for each candidate ``i`` in ``SuccessPool``:
    ``weight_i = sigmoid(scale * (norm_score_i - midpoint)) * (1 / (1 + children_count_i ** power))``.
    """

    def __init__(self, config: DgmConfig, lineage_tree: LineageTree):
        self.config = config
        self.lineage_tree = lineage_tree

    def score_candidates(self, pool: SuccessPool) -> list[dict[str, Any]]:
        records = pool.get_all()
        if not records:
            return []

        fitness_values = [float(rec.fitness) for rec in records]
        min_fit = min(fitness_values)
        max_fit = max(fitness_values)
        already_unit = min_fit >= 0.0 and max_fit <= 1.0

        child_counts: dict[str, int] = {rec.id: 0 for rec in records}
        for rec in records:
            if rec.parent_id and rec.parent_id in child_counts:
                child_counts[rec.parent_id] += 1

        scored: list[dict[str, Any]] = []
        for rec in records:
            if already_unit:
                norm_score = float(rec.fitness)
            elif max_fit > min_fit:
                norm_score = (float(rec.fitness) - min_fit) / (max_fit - min_fit)
            else:
                norm_score = 1.0

            exponent = -float(self.config.sigmoid_scale) * (norm_score - float(self.config.sigmoid_midpoint))
            exponent = max(-60.0, min(60.0, exponent))
            sig = 1.0 / (1.0 + math.exp(exponent))
            children = child_counts.get(rec.id, 0)
            child_decay = 1.0 / (1.0 + (children ** float(self.config.child_decay_power)))
            weight = sig * child_decay
            scored.append(
                {
                    "record": rec,
                    "record_id": rec.id,
                    "fitness": float(rec.fitness),
                    "normalized_score": round(norm_score, 6),
                    "children_count": children,
                    "sigmoid_score": round(sig, 6),
                    "child_decay": round(child_decay, 6),
                    "weight": weight,
                }
            )
        return scored

    def select(
        self,
        pool: SuccessPool,
        *,
        rng: random.Random | None = None,
    ) -> tuple[SuccessRecord | None, dict[str, Any]]:
        scored = self.score_candidates(pool)
        if not scored:
            return None, {"backend": "dgm_stepping_stone", "candidate_count": 0}

        weights = [max(item["weight"], 1e-12) for item in scored]
        total = sum(weights)
        probs = [w / total for w in weights]
        local_rng = rng or random.Random(int(self.config.seed) + len(scored))
        chosen_item = local_rng.choices(scored, weights=probs, k=1)[0]
        selected: SuccessRecord = chosen_item["record"]

        top_candidates = sorted(scored, key=lambda item: item["weight"], reverse=True)[:5]
        return selected, {
            "backend": "dgm_stepping_stone",
            "candidate_count": len(scored),
            "selected_record_id": selected.id,
            "selected_weight": round(float(chosen_item["weight"]), 6),
            "selected_children_count": int(chosen_item["children_count"]),
            "top_candidates": [
                {
                    "record_id": item["record_id"],
                    "fitness": item["fitness"],
                    "children_count": item["children_count"],
                    "weight": round(float(item["weight"]), 6),
                }
                for item in top_candidates
            ],
        }


class DgmDiagnosticAdvisor:
    """DGM-style causal problem & patch improvement diagnosis (``score`` in ``[-2, 2]``)."""

    def __init__(self, run_id: str, config: DgmConfig):
        self.run_id = run_id
        self.config = config
        self.diagnostics_path: Path = paths.run_dir(run_id) / paths.DGM_DIAGNOSTICS

    def diagnose_attempt(
        self,
        *,
        attempt: AttemptRecord,
        parent_record: SuccessRecord | None,
        fitness: float | None,
        status: str,
        cascade_info: Mapping[str, Any] | None = None,
    ) -> dict[str, Any]:
        """Produce and persist DGM improvement/regression diagnosis for an attempt."""
        verification = dict(attempt.verification_result or {})
        provided = verification.get("dgm_diagnosis")

        if isinstance(provided, Mapping) and any(
            k in provided for k in ("impact", "improvements", "regressions", "score")
        ):
            raw_score = coerce_finite_float(provided.get("score"))
            score = int(max(-2, min(2, round(raw_score if raw_score is not None else 0))))
            entry = {
                "run_id": self.run_id,
                "task_id": attempt.task_id,
                "attempt_id": attempt.id,
                "parent_id": attempt.parent_id,
                "source": "external_diagnosis",
                "impact": str(provided.get("impact") or ""),
                "improvements": str(provided.get("improvements") or ""),
                "regressions": str(provided.get("regressions") or ""),
                "score": score,
                "created_at": utc_now_iso(),
            }
        else:
            entry = self._build_deterministic_diagnosis(
                attempt=attempt,
                parent_record=parent_record,
                fitness=fitness,
                status=status,
                cascade_info=cascade_info,
            )

        append_jsonl(self.diagnostics_path, entry)
        return {
            "score": entry["score"],
            "impact": entry["impact"],
            "improvements": entry["improvements"],
            "regressions": entry["regressions"],
        }

    def _build_deterministic_diagnosis(
        self,
        *,
        attempt: AttemptRecord,
        parent_record: SuccessRecord | None,
        fitness: float | None,
        status: str,
        cascade_info: Mapping[str, Any] | None,
    ) -> dict[str, Any]:
        verification = dict(attempt.verification_result or {})
        cur_metrics = dict(verification.get("metrics") or {})
        parent_metrics = dict(parent_record.metrics or {}) if parent_record else {}

        improved: list[str] = []
        regressed: list[str] = []
        for key, raw_val in sorted(cur_metrics.items()):
            cur_v = coerce_finite_float(raw_val)
            prev_v = coerce_finite_float(parent_metrics.get(key))
            if cur_v is None or prev_v is None:
                continue
            delta = cur_v - prev_v
            if delta > 1e-6:
                improved.append(f"{key} +{delta:.4f}")
            elif delta < -1e-6:
                regressed.append(f"{key} {delta:.4f}")

        if status != "success" or fitness is None:
            failure_stage = (cascade_info or {}).get("failure_stage") or verification.get("failure_stage")
            reason = str(verification.get("summary") or "Verification failed")
            score = -2 if failure_stage else -1
            impact = (
                f"Attempt failed at stage '{failure_stage}': {reason}"
                if failure_stage
                else f"Attempt failed verification: {reason}"
            )
            regressed.append(impact)
        elif parent_record is None:
            score = 1
            impact = f"Root candidate established baseline fitness={fitness:.4f}."
            improved.append(f"baseline fitness={fitness:.4f}")
        else:
            rel_delta = (fitness - parent_record.fitness) / max(abs(parent_record.fitness), 1e-6)
            if rel_delta >= 0.05:
                score = 2
            elif rel_delta > 1e-6:
                score = 1
            elif rel_delta <= -0.05:
                score = -2
            elif rel_delta < -1e-6:
                score = -1
            else:
                score = 0
            impact = (
                f"Fitness moved from {parent_record.fitness:.4f} to {fitness:.4f} "
                f"(relative delta {rel_delta:+.2%})."
            )

        return {
            "run_id": self.run_id,
            "task_id": attempt.task_id,
            "attempt_id": attempt.id,
            "parent_id": attempt.parent_id,
            "source": "deterministic_delta",
            "impact": impact,
            "improvements": "; ".join(improved) if improved else "None observed.",
            "regressions": "; ".join(regressed) if regressed else "None observed.",
            "score": score,
            "created_at": utc_now_iso(),
        }

    def format_problem_focus(self, *, parent_id: str | None, limit: int = 3) -> str:
        """Surface recent DGM causal regressions/improvements in the guidance prompt."""
        selected = select_recent_entries(self.diagnostics_path, parent_id=parent_id, limit=limit)
        if not selected:
            return ""
        lines = ["## DGM Causal Diagnosis (Recent Improvements & Regressions)"]
        for item in selected:
            lines.append(
                f"- Attempt `{item.get('attempt_id')}` [score={item.get('score')}]: "
                f"{item.get('impact')} | Regressions: {item.get('regressions')}"
            )
        return "\n".join(lines)

    def summary(self) -> dict[str, Any]:
        entries = read_jsonl(self.diagnostics_path)
        scores = [int(item["score"]) for item in entries if isinstance(item.get("score"), int)]
        return {
            "enabled": self.config.enabled,
            "stepping_stone_enabled": self.config.stepping_stone_enabled,
            "diagnosis_count": len(entries),
            "avg_diagnosis_score": (sum(scores) / len(scores)) if scores else None,
            "positive_diagnoses": sum(1 for s in scores if s > 0),
            "negative_diagnoses": sum(1 for s in scores if s < 0),
        }


__all__ = [
    "CascadeEvaluator",
    "DgmDiagnosticAdvisor",
    "DgmSteppingStoneSelector",
]
