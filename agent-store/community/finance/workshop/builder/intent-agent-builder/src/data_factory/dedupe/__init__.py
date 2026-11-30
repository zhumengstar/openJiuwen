"""Sample dedupe stage (FEAT-004)."""

from __future__ import annotations

import json
import math
from itertools import combinations
from pathlib import Path
from typing import Any

from openpyxl import Workbook

from data_factory.context import TaskContext
from data_factory.inspection.io import intentlist_to_cell, load_samples_xlsx
from data_factory.inspection.rules import SampleRecord
from data_factory.mapping import required_value
from data_factory.similarity.engine import run_similarity


def _intent_key(intentlist: list[str]) -> frozenset[str]:
    return frozenset(intentlist)


def _keep_shortest(sid_to_query: dict[str, str], sids: list[str]) -> str:
    return sorted(
        sids,
        key=lambda sample_id: (
            len(required_value(sid_to_query, sample_id, context="sample query")),
            sample_id,
        ),
    )[0]


def _keep_centroid(
    sid_to_idx: dict[str, int],
    sids: list[str],
    vectors: list[list[float]],
) -> str:
    """Keep the sample closest to the cluster centroid (average of vectors)."""
    idxs = [required_value(sid_to_idx, sample_id, context="sample vector index") for sample_id in sids]
    dim = len(vectors[idxs[0]])
    centroid = [0.0] * dim
    for i in idxs:
        v = vectors[i]
        for d in range(dim):
            centroid[d] += v[d]
    for d in range(dim):
        centroid[d] /= len(idxs)
    best_sid = sids[0]
    best_dist = float("inf")
    for s in sids:
        vector_index = required_value(sid_to_idx, s, context="sample vector index")
        v = vectors[vector_index]
        dist = math.sqrt(sum((v[d] - centroid[d]) ** 2 for d in range(dim)))
        if dist < best_dist:
            best_dist = dist
            best_sid = s
    return best_sid


class DedupeStage:
    name = "dedupe"

    def run(self, ctx: TaskContext, injected_config: dict[str, Any]) -> dict[str, Any]:
        if ctx.cancel_requested:
            return {"cancelled": True}

        ctx.probe_log.append(
            {
                "stage": self.name,
                "injected_keys": sorted(injected_config.keys()),
            }
        )

        sample_path = (
            ctx.inputs.get("sample_set")
            or ctx.artifacts.get("qualified_samples")
            or ctx.artifacts.get("candidate_samples")
        )
        if not sample_path:
            raise ValueError("sample_set or qualified_samples required for dedupe")

        records = load_samples_xlsx(sample_path)
        sample_ids = [f"R{r.row_id}" for r in records]
        id_to_rec = {f"R{r.row_id}": r for r in records}
        queries = [r.query for r in records]

        similarity_cfg = injected_config.get("similarity") or ctx.config.get("similarity") or {}

        sim_result = run_similarity(
            sample_ids=sample_ids,
            queries=queries,
            similarity_cfg=similarity_cfg,
        )
        ctx.similarity_result = sim_result
        ctx.probe_log.append(
            {
                "stage": "similarity",
                "kind": "similarity_result",
                "group_count": len(sim_result.get("groups") or []),
                "status": sim_result.get("status"),
            }
        )

        # dedupe strategy: "shortest" (default) or "centroid"
        dedupe_cfg = injected_config.get("dedupe") or ctx.config.get("dedupe") or {}
        strategy = str(dedupe_cfg.get("same_intent_strategy", "shortest")).lower()
        vectors = sim_result.get("vectors") or []
        sid_to_idx = {sid: i for i, sid in enumerate(sample_ids)}
        sid_to_query = {sid: id_to_rec[sid].query for sid in id_to_rec}

        drop: set[str] = set()
        same_intent_actions: list[dict[str, Any]] = []
        cross_intent_pairs: list[dict[str, Any]] = []

        for group in sim_result.get("groups") or []:
            members = list(group["sample_ids"])
            # partition by intent key
            by_intent: dict[frozenset[str], list[str]] = {}
            for sid in members:
                key = _intent_key(id_to_rec[sid].intentlist)
                by_intent.setdefault(key, []).append(sid)

            # same-intent clusters within group
            for _ikey, sids in by_intent.items():
                if len(sids) < 2:
                    continue
                if strategy == "centroid" and vectors:
                    keep = _keep_centroid(sid_to_idx, sids, vectors)
                    reason_code = "same_intent_near_dup_keep_centroid"
                else:
                    keep = _keep_shortest(sid_to_query, sids)
                    reason_code = "same_intent_near_dup_keep_shortest"
                for sid in sids:
                    if sid == keep:
                        continue
                    drop.add(sid)
                    same_intent_actions.append(
                        {
                            "group_id": group["group_id"],
                            "kept": keep,
                            "dropped": sid,
                            "reason": reason_code,
                        }
                    )

            # cross-intent: every pair of different intent keys
            intent_groups = list(by_intent.items())
            for left_group, right_group in combinations(intent_groups, 2):
                left_key, left_samples = left_group
                right_key, right_samples = right_group
                for a in left_samples:
                    for b in right_samples:
                        cross_intent_pairs.append(
                            {
                                "group_id": group["group_id"],
                                "sample_a": a,
                                "sample_b": b,
                                "intent_a": sorted(left_key),
                                "intent_b": sorted(right_key),
                            }
                        )

        kept_records = [r for r in records if f"R{r.row_id}" not in drop]

        from data_factory.artifacts import stage_output_dir

        out_dir = stage_output_dir(ctx.work_dir)
        main_path = out_dir / "main_dataset.xlsx"
        report_path = out_dir / "dedupe_report.xlsx"
        _write_main(main_path, kept_records)
        _write_report(
            report_path,
            same_intent_actions,
            cross_intent_pairs,
            input_count=len(records),
            kept_count=len(kept_records),
            dropped_count=len(drop),
        )
        ctx.artifacts["main_dataset"] = str(main_path)
        ctx.artifacts["dedupe_report"] = str(report_path)

        result = {
            "main_path": str(main_path),
            "report_path": str(report_path),
            "kept_count": len(kept_records),
            "dropped_count": len(drop),
            "cross_intent_pair_count": len(cross_intent_pairs),
            "similarity_result": sim_result,
        }
        ctx.result_payload.setdefault("dedupe", result)
        return result


def _write_main(path: Path, records: list[SampleRecord]) -> None:
    """Write public main dataset (L1 §2.2.1 headers only)."""
    path.parent.mkdir(parents=True, exist_ok=True)
    wb = Workbook()
    ws = wb.active
    ws.title = "main"
    ws.append(["query", "context", "intentlist"])
    for r in records:
        ws.append([r.query, r.context, intentlist_to_cell(r.intentlist)])
    wb.save(path)


def _write_report(
    path: Path,
    same_intent_actions: list[dict[str, Any]],
    cross_intent_pairs: list[dict[str, Any]],
    *,
    input_count: int,
    kept_count: int,
    dropped_count: int,
) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    wb = Workbook()
    same = wb.active
    same.title = "same_intent"
    same.append(["group_id", "kept", "dropped", "reason"])
    for row in same_intent_actions:
        same.append([row["group_id"], row["kept"], row["dropped"], row["reason"]])
    cross = wb.create_sheet("cross_intent")
    cross.append(["group_id", "sample_a", "sample_b", "intent_a", "intent_b"])
    for row in cross_intent_pairs:
        cross.append(
            [
                row["group_id"],
                row["sample_a"],
                row["sample_b"],
                json.dumps(row["intent_a"], ensure_ascii=False),
                json.dumps(row["intent_b"], ensure_ascii=False),
            ]
        )
    summary = wb.create_sheet("summary")
    summary.append(["field", "value"])
    summary.append(["input_count", input_count])
    summary.append(["kept_count", kept_count])
    summary.append(["dropped_count", dropped_count])
    wb.save(path)
