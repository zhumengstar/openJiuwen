"""Dataset split stage (FEAT-005)."""

from __future__ import annotations

import json
import math
import shutil
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from openpyxl import Workbook, load_workbook

from data_factory.context import TaskContext
from data_factory.inspection.io import intentlist_to_cell
from data_factory.mapping import required_value
from data_factory.similarity.engine import compute_fingerprints, run_similarity

SPLITS = ("train", "val", "test")
DEFAULT_RATIOS = {"train": 0.6, "val": 0.2, "test": 0.2}


@dataclass
class MainSample:
    sample_id: str
    query: str
    context: str
    intentlist: list[str]


@dataclass
class Unit:
    sample_ids: list[str]
    stratum: frozenset[str]
    size: int


def _parse_intentlist(value: Any) -> list[str]:
    if value is None:
        return []
    if isinstance(value, list):
        return [str(x) for x in value]
    text = str(value).strip()
    if not text:
        return []
    try:
        data = json.loads(text)
    except json.JSONDecodeError:
        return []
    if not isinstance(data, list):
        return []
    return [str(x) for x in data]


def load_main_dataset(path: str | Path) -> list[MainSample]:
    """Load main dataset; prefer sample_id column when present."""
    path = Path(path)
    wb = load_workbook(path, read_only=True, data_only=True)
    ws = wb.active
    rows = list(ws.iter_rows(values_only=True))
    if not rows:
        return []
    headers = [str(h).strip() if h is not None else "" for h in rows[0]]
    out: list[MainSample] = []
    for idx, raw in enumerate(rows[1:], start=1):
        if raw is None or all(c is None or str(c).strip() == "" for c in raw):
            continue
        row = {header: ("" if raw[index] is None else raw[index]) for index, header in enumerate(headers)}
        sid = str(row.get("sample_id") or "").strip() or f"R{idx}"
        out.append(
            MainSample(
                sample_id=sid,
                query=str(row.get("query", "")),
                context="" if row.get("context") is None else str(row.get("context")),
                intentlist=_parse_intentlist(row.get("intentlist")),
            )
        )
    return out


def parse_split_config(raw: dict[str, Any] | None) -> dict[str, Any]:
    cfg = dict(raw or {})
    enabled = bool(cfg.get("enabled", False))
    ratios_in = cfg.get("ratios") or {}
    ratios = {
        "train": float(ratios_in.get("train", DEFAULT_RATIOS["train"])),
        "val": float(ratios_in.get("val", ratios_in.get("validation", DEFAULT_RATIOS["val"]))),
        "test": float(ratios_in.get("test", DEFAULT_RATIOS["test"])),
    }
    total = ratios["train"] + ratios["val"] + ratios["test"]
    invalid_ratios = any(v < 0 for v in ratios.values()) or abs(total - 1.0) > 1e-6
    return {"enabled": enabled, "ratios": ratios, "invalid_ratios": invalid_ratios}


def check_feasibility(
    n: int,
    ratios: dict[str, float],
    *,
    max_unit_size: int = 1,
) -> tuple[bool, dict[str, int], str]:
    targets = {split: math.floor(n * required_value(ratios, split, context="dataset split ratio")) for split in SPLITS}
    for k in SPLITS:
        ratio = required_value(ratios, k, context="dataset split ratio")
        if ratio > 0 and targets[k] == 0:
            return (
                False,
                targets,
                f"ratio {k}={ratio} > 0 but floor target is 0 for N={n}; increase main set or adjust ratios",
            )
    if sum(targets.values()) == 0:
        return (
            False,
            targets,
            f"sum of floor targets is 0 for N={n}; increase main set or adjust ratios",
        )
    # distribute remainder
    rem = n - sum(targets.values())
    for k in SPLITS:
        if rem <= 0:
            break
        targets[k] += 1
        rem -= 1
    max_target = max(targets.values()) if targets else 0
    if max_unit_size > max_target:
        return (
            False,
            targets,
            f"largest near-dup unit size {max_unit_size} exceeds max split "
            f"target {max_target}; increase main set, adjust ratios, or reduce "
            "near-dup cluster size",
        )
    return True, targets, "ok"


def build_units(samples: list[MainSample], groups: list[dict[str, Any]]) -> list[Unit]:
    by_id = {s.sample_id: s for s in samples}
    assigned: set[str] = set()
    units: list[Unit] = []
    for g in groups:
        members = [sid for sid in g.get("sample_ids") or [] if sid in by_id]
        if len(members) < 2:
            continue
        intents: set[str] = set()
        for sid in members:
            intents.update(by_id[sid].intentlist)
        units.append(
            Unit(
                sample_ids=sorted(members),
                stratum=frozenset(intents),
                size=len(members),
            )
        )
        assigned.update(members)
    for s in samples:
        if s.sample_id in assigned:
            continue
        units.append(
            Unit(
                sample_ids=[s.sample_id],
                stratum=frozenset(s.intentlist),
                size=1,
            )
        )
    return units


def assign_units(units: list[Unit], targets: dict[str, int]) -> dict[str, list[str]]:
    remaining = dict(targets)
    assignment: dict[str, list[str]] = {k: [] for k in SPLITS}
    by_stratum: dict[frozenset[str], list[Unit]] = {}
    for u in units:
        by_stratum.setdefault(u.stratum, []).append(u)

    def stratum_key(fs: frozenset[str]) -> tuple:
        return (len(fs), tuple(sorted(fs)))

    for stratum in sorted(by_stratum.keys(), key=stratum_key):
        ordered = sorted(
            by_stratum[stratum],
            key=lambda u: (-u.size, min(u.sample_ids)),
        )
        for unit in ordered:
            fitting = [s for s in SPLITS if remaining[s] >= unit.size]
            if fitting:
                choice = max(
                    fitting,
                    key=lambda s: (remaining[s], -SPLITS.index(s)),
                )
            else:
                # Feasibility should prevent this; defensive fallback.
                choice = max(
                    SPLITS,
                    key=lambda s: (remaining[s], -SPLITS.index(s)),
                )
            assignment[choice].extend(unit.sample_ids)
            remaining[choice] -= unit.size
    return assignment


def _write_set(path: Path, samples: list[MainSample]) -> None:
    """Write public sample set (L1 §2.2.1 headers only)."""
    path.parent.mkdir(parents=True, exist_ok=True)
    wb = Workbook()
    ws = wb.active
    ws.title = "samples"
    ws.append(["query", "context", "intentlist"])
    for s in samples:
        ws.append([s.query, s.context, intentlist_to_cell(s.intentlist)])
    wb.save(path)


def _write_report(
    path: Path,
    *,
    enabled: bool,
    feasible: bool,
    reason: str,
    n: int,
    ratios: dict[str, float],
    targets: dict[str, int],
    counts: dict[str, int],
) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    wb = Workbook()
    ws = wb.active
    ws.title = "summary"
    ws.append(["field", "value"])
    ws.append(["enabled", enabled])
    ws.append(["feasible", feasible])
    ws.append(["reason", reason])
    ws.append(["main_count", n])
    for k in SPLITS:
        ws.append([f"ratio_{k}", ratios.get(k)])
        ws.append([f"target_{k}", targets.get(k, 0)])
        ws.append([f"actual_{k}", counts.get(k, 0)])
    if not feasible:
        ws.append(
            [
                "suggestion",
                "modify ratios or increase main dataset size",
            ]
        )
    wb.save(path)


class SplitStage:
    name = "split"

    def run(self, ctx: TaskContext, injected_config: dict[str, Any]) -> dict[str, Any]:
        if ctx.cancel_requested:
            return {"cancelled": True}

        ctx.probe_log.append(
            {
                "stage": self.name,
                "injected_keys": sorted(injected_config.keys()),
            }
        )

        main_path = ctx.artifacts.get("main_dataset") or ctx.inputs.get("main_dataset")
        if not main_path:
            raise ValueError("main_dataset required for split")

        from data_factory.artifacts import stage_output_dir

        art_dir = stage_output_dir(ctx.work_dir)
        dest_main = art_dir / "main_dataset.xlsx"
        if Path(main_path).resolve() != dest_main.resolve():
            shutil.copy2(main_path, dest_main)
        ctx.artifacts["main_dataset"] = str(dest_main)

        samples = load_main_dataset(dest_main)
        split_cfg = parse_split_config(injected_config.get("split") or ctx.config.get("split"))
        report_path = art_dir / "split_report.xlsx"

        if not split_cfg["enabled"]:
            # Normalize delivered main to L1 public headers (drop internal sample_id).
            _write_set(dest_main, samples)
            _write_report(
                report_path,
                enabled=False,
                feasible=True,
                reason="split disabled; main dataset only",
                n=len(samples),
                ratios=split_cfg["ratios"],
                targets={k: 0 for k in SPLITS},
                counts={k: 0 for k in SPLITS},
            )
            ctx.artifacts["split_report"] = str(report_path)
            result = {
                "enabled": False,
                "feasible": True,
                "main_path": str(dest_main),
                "report_path": str(report_path),
            }
            ctx.result_payload.setdefault("split", result)
            return result

        if split_cfg.get("invalid_ratios"):
            reason = "split ratios must be >= 0 and sum to 1.0"
            _write_set(dest_main, samples)
            _write_report(
                report_path,
                enabled=True,
                feasible=False,
                reason=reason,
                n=len(samples),
                ratios=split_cfg["ratios"],
                targets={k: 0 for k in SPLITS},
                counts={k: 0 for k in SPLITS},
            )
            ctx.artifacts["split_report"] = str(report_path)
            result = {
                "enabled": True,
                "feasible": False,
                "infeasible": True,
                "reason": reason,
                "main_path": str(dest_main),
                "report_path": str(report_path),
                "targets": {k: 0 for k in SPLITS},
            }
            ctx.result_payload.setdefault("split", result)
            return result

        similarity_cfg = injected_config.get("similarity") or ctx.config.get("similarity") or {}

        sample_ids = [s.sample_id for s in samples]
        queries = [s.query for s in samples]
        input_fp, config_fp = compute_fingerprints(
            sample_ids=sample_ids,
            queries=queries,
            similarity_cfg=similarity_cfg,
        )
        existing = ctx.similarity_result
        reusable = (
            isinstance(existing, dict)
            and existing.get("status") == "computed"
            and existing.get("input_fingerprint") == input_fp
            and existing.get("config_fingerprint") == config_fp
        )
        if reusable:
            sim_result = existing
            ctx.probe_log.append(
                {
                    "stage": "similarity",
                    "kind": "similarity_reuse",
                    "status": "computed",
                    "group_count": len(sim_result.get("groups") or []),
                }
            )
        else:
            sim_result = run_similarity(
                sample_ids=sample_ids,
                queries=queries,
                similarity_cfg=similarity_cfg,
                produced_by="split",
            )
            ctx.similarity_result = sim_result
            ctx.probe_log.append(
                {
                    "stage": "similarity",
                    "kind": "similarity_result",
                    "status": sim_result.get("status"),
                    "group_count": len(sim_result.get("groups") or []),
                    "produced_by": "split",
                }
            )

        n = len(samples)
        units = build_units(samples, list(sim_result.get("groups") or []))
        max_unit = max((u.size for u in units), default=1)
        feasible, targets, reason = check_feasibility(n, split_cfg["ratios"], max_unit_size=max_unit)
        if not feasible:
            _write_set(dest_main, samples)
            _write_report(
                report_path,
                enabled=True,
                feasible=False,
                reason=reason,
                n=n,
                ratios=split_cfg["ratios"],
                targets=targets,
                counts={k: 0 for k in SPLITS},
            )
            ctx.artifacts["split_report"] = str(report_path)
            result = {
                "enabled": True,
                "feasible": False,
                "infeasible": True,
                "reason": reason,
                "main_path": str(dest_main),
                "report_path": str(report_path),
                "targets": targets,
            }
            ctx.result_payload.setdefault("split", result)
            return result

        assignment = assign_units(units, targets)
        by_id = {s.sample_id: s for s in samples}
        counts: dict[str, int] = {}
        for split_name in SPLITS:
            chosen = [by_id[sid] for sid in assignment[split_name] if sid in by_id]
            counts[split_name] = len(chosen)
            out_path = art_dir / f"{split_name}_dataset.xlsx"
            _write_set(out_path, chosen)
            ctx.artifacts[f"{split_name}_dataset"] = str(out_path)

        _write_set(dest_main, samples)
        _write_report(
            report_path,
            enabled=True,
            feasible=True,
            reason=reason,
            n=n,
            ratios=split_cfg["ratios"],
            targets=targets,
            counts=counts,
        )
        ctx.artifacts["split_report"] = str(report_path)
        result = {
            "enabled": True,
            "feasible": True,
            "main_path": str(dest_main),
            "report_path": str(report_path),
            "counts": counts,
            "targets": targets,
            "similarity_reused": reusable,
        }
        ctx.result_payload.setdefault("split", result)
        return result
