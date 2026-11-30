# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""GEPA integration bridge for EvoTrias.

Integrates two core capabilities from ``gepa-ai/gepa`` into EvoTrias'
evolution control loop:

1. ``GepaParetoSelector``: per-metric / per-instance Pareto frontier dominance
   pruning (``gepa.gepa_utils.find_dominator_programs`` &
   ``select_program_candidate_from_pareto_front``) across multi-metric or
   per-testcase scores stored on ``SuccessRecord.metrics``.
2. ``GepaReflectiveBridge``: wraps EvoTrias attempt history & verifier side-
   channel artifacts into ``gepa.core.adapter.EvaluationBatch`` and reflective
   feedback records persisted in ``gepa_reflections.jsonl``.
"""

from __future__ import annotations

import json
import random
from collections.abc import Mapping, Sequence
from pathlib import Path
from typing import Any

from evotrias.db import paths
from evotrias.db.attempts import AttemptRecord
from evotrias.db.config import GepaConfig
from evotrias.evolve_ctrl._oss_common import (
    coerce_finite_float,
    import_oss_module,
    select_recent_entries,
)
from evotrias.evolve_ctrl.success_pool import SuccessPool, SuccessRecord
from evotrias.utils.io import append_jsonl, read_jsonl
from evotrias.utils.time import utc_now_iso


def _import_gepa_module(module_name: str, repo_path: str = "") -> Any:
    return import_oss_module(
        module_name,
        repo_path=repo_path,
        env_var="GEPA_REPO_PATH",
        sibling_dir="gepa",
        marker_relpath="src/gepa/__init__.py",
        install_hint="install 'evotrias[gepa]' or editable /Users/zhangguohua/workspace/git/gepa",
    )


def _extract_axis_scores(record: SuccessRecord, configured_keys: Sequence[str]) -> dict[str, float]:
    """Extract numeric objective/instance axes for Pareto comparison."""
    metrics = dict(record.metrics or {})
    axes: dict[str, float] = {}

    # Support GEPA/eval per-instance score maps when recorded under instance_scores/val_scores.
    for container_key in ("instance_scores", "val_scores", "per_instance_scores"):
        nested = metrics.get(container_key)
        if isinstance(nested, Mapping):
            for inst_key, raw_val in nested.items():
                score = coerce_finite_float(raw_val)
                if score is not None:
                    axes[f"inst:{inst_key}"] = score

    candidate_keys = list(configured_keys) if configured_keys else sorted(metrics.keys())
    for key in candidate_keys:
        if key in {"instance_scores", "val_scores", "per_instance_scores"}:
            continue
        score = coerce_finite_float(metrics.get(key))
        if score is not None:
            axes[key] = score

    if not axes or "fitness" not in axes:
        axes.setdefault("fitness", float(record.fitness))
    return axes


class GepaParetoSelector:
    """Multi-objective / per-instance Pareto selector powered by ``gepa.gepa_utils``."""

    def __init__(self, config: GepaConfig):
        self.config = config

    def select(
        self,
        pool: SuccessPool,
        *,
        rng: random.Random | None = None,
    ) -> tuple[SuccessRecord | None, dict[str, Any]]:
        """Select one non-dominated Pareto frontier parent using GEPA utilities."""
        records = pool.get_all()
        if not records:
            return None, {"backend": "gepa_pareto", "axis_count": 0, "dominator_record_ids": []}
        if len(records) == 1:
            rec = records[0]
            return rec, {
                "backend": "gepa_pareto",
                "axis_count": len(_extract_axis_scores(rec, self.config.metric_keys)),
                "pareto_frontier_size": 1,
                "dominator_record_ids": [rec.id],
                "selected_record_id": rec.id,
            }

        gepa_utils = _import_gepa_module("gepa.gepa_utils", self.config.gepa_repo_path)
        record_axes = [_extract_axis_scores(rec, self.config.metric_keys) for rec in records]
        all_axes = sorted({axis for item in record_axes for axis in item})
        agg_scores = [float(rec.fitness) for rec in records]

        pareto_front_programs: dict[str, set[int]] = {}
        for axis in all_axes:
            best_val = max(item.get(axis, float("-inf")) for item in record_axes)
            winners = {idx for idx, item in enumerate(record_axes) if item.get(axis, float("-inf")) >= best_val - 1e-12}
            if winners:
                pareto_front_programs[axis] = winners

        dominators: list[int] = gepa_utils.find_dominator_programs(pareto_front_programs, agg_scores)
        local_rng = rng or random.Random(int(self.config.seed) + len(records))
        chosen_idx: int = gepa_utils.select_program_candidate_from_pareto_front(
            pareto_front_programs,
            agg_scores,
            local_rng,
        )
        selected = records[chosen_idx]
        diagnostics = {
            "backend": "gepa_pareto",
            "axis_count": len(all_axes),
            "axes": all_axes,
            "pareto_frontier_size": len(dominators),
            "dominator_record_ids": [records[idx].id for idx in dominators],
            "selected_record_id": selected.id,
        }
        return selected, diagnostics


class GepaReflectiveBridge:
    """Persist GEPA ``EvaluationBatch`` & reflective trace datasets per run."""

    def __init__(self, run_id: str, config: GepaConfig):
        self.run_id = run_id
        self.config = config
        self.reflections_path: Path = paths.run_dir(run_id) / paths.GEPA_REFLECTIONS

    def build_evaluation_batch(
        self,
        *,
        output_text: str,
        fitness: float | None,
        metrics: Mapping[str, Any],
        trajectory: Mapping[str, Any],
    ) -> Any:
        """Construct a real ``gepa.core.adapter.EvaluationBatch`` for one attempt."""
        adapter_mod = _import_gepa_module("gepa.core.adapter", self.config.gepa_repo_path)
        evaluation_batch_cls = adapter_mod.EvaluationBatch
        numeric_objectives = {
            key: float(val)
            for key, val in metrics.items()
            if coerce_finite_float(val) is not None
        }
        return evaluation_batch_cls(
            outputs=[output_text],
            scores=[float(fitness) if fitness is not None else 0.0],
            trajectories=[dict(trajectory)],
            objective_scores=[numeric_objectives] if numeric_objectives else None,
        )

    def record_reflection(
        self,
        *,
        attempt: AttemptRecord,
        parent_record: SuccessRecord | None,
        fitness: float | None,
        status: str,
        cascade_info: Mapping[str, Any] | None = None,
        diagnosis_info: Mapping[str, Any] | None = None,
        artifact_excerpt: str = "",
    ) -> dict[str, Any]:
        """Build a GEPA-style reflective entry and append to ``gepa_reflections.jsonl``."""
        verification = dict(attempt.verification_result or {})
        metrics = dict(verification.get("metrics") or {})
        summary_text = str(verification.get("summary") or "")
        clipped_excerpt = artifact_excerpt[: max(200, int(self.config.max_trace_chars))]
        metric_deltas = {}
        if parent_record is not None:
            for key, raw in metrics.items():
                cur_val = coerce_finite_float(raw)
                prev_val = coerce_finite_float((parent_record.metrics or {}).get(key))
                if cur_val is not None and prev_val is not None:
                    metric_deltas[key] = round(cur_val - prev_val, 6)

        trajectory: dict[str, Any] = {
            "attempt_id": attempt.id,
            "task_id": attempt.task_id,
            "parent_id": attempt.parent_id,
            "status": status,
            "summary": summary_text,
            "metric_deltas_vs_parent": metric_deltas,
            "cascade": dict(cascade_info) if cascade_info else {},
            "dgm_diagnosis": dict(diagnosis_info) if diagnosis_info else {},
        }
        batch = self.build_evaluation_batch(
            output_text=clipped_excerpt or summary_text,
            fitness=fitness,
            metrics=metrics,
            trajectory=trajectory,
        )

        feedback_parts = [summary_text] if summary_text else []
        if cascade_info and cascade_info.get("failure_stage"):
            feedback_parts.append(f"Cascade stopped at stage '{cascade_info['failure_stage']}'.")
        if diagnosis_info and diagnosis_info.get("impact"):
            feedback_parts.append(f"Diagnosis: {diagnosis_info['impact']}")
        if metric_deltas:
            feedback_parts.append(f"Metric deltas vs parent: {json.dumps(metric_deltas, ensure_ascii=False)}")

        entry = {
            "run_id": self.run_id,
            "task_id": attempt.task_id,
            "attempt_id": attempt.id,
            "parent_id": attempt.parent_id,
            "generation": attempt.generation,
            "status": status,
            "fitness": fitness,
            "objective_scores": batch.objective_scores[0] if batch.objective_scores else {},
            "metric_deltas_vs_parent": metric_deltas,
            "reflective_item": {
                "Inputs": {
                    "parent_id": attempt.parent_id,
                    "parent_fitness": parent_record.fitness if parent_record else None,
                    "inspiration_ids": list(attempt.inspiration_ids),
                },
                "Generated Outputs": clipped_excerpt or attempt.artifact_ref,
                "Feedback": " | ".join(part for part in feedback_parts if part) or "No trace feedback recorded.",
            },
            "created_at": utc_now_iso(),
        }
        append_jsonl(self.reflections_path, entry)
        return {
            "recorded": True,
            "objective_count": len(entry["objective_scores"]),
            "metric_deltas": metric_deltas,
        }

    def format_prompt_context(self, *, parent_id: str | None, limit: int = 3) -> str:
        """Render concise GEPA reflective traces for generator guidance."""
        selected = select_recent_entries(self.reflections_path, parent_id=parent_id, limit=limit)
        if not selected:
            return ""
        lines = [
            "## GEPA Reflective Execution Traces (Focus on Structural Root Causes, Not Parameter Tweaks)",
        ]
        for item in selected:
            reflective = item.get("reflective_item") or {}
            lines.append(
                f"- Attempt `{item.get('attempt_id')}` (task `{item.get('task_id')}`, "
                f"status={item.get('status')}, fitness={item.get('fitness')}): {reflective.get('Feedback', '')}"
            )
        return "\n".join(lines)

    def summary(self) -> dict[str, Any]:
        entries = read_jsonl(self.reflections_path)
        return {
            "enabled": self.config.enabled,
            "pareto_parent_enabled": self.config.pareto_parent_enabled,
            "reflective_dataset_enabled": self.config.reflective_dataset_enabled,
            "reflection_count": len(entries),
            "latest_attempt_id": entries[-1].get("attempt_id") if entries else None,
        }


__all__ = [
    "GepaParetoSelector",
    "GepaReflectiveBridge",
]
