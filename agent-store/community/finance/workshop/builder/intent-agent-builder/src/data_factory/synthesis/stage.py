"""Synthesis stage replacing the FEAT-001 stub."""

from __future__ import annotations

from pathlib import Path
from typing import Any

from openpyxl import Workbook

from data_factory.context import TaskContext
from data_factory.lineage import LINEAGE_MANIFEST_NAME, write_lineage_manifest
from data_factory.synthesis.catalog import (
    count_by_intent,
    load_intent_catalog,
    write_candidate_xlsx,
)
from data_factory.synthesis.config import resolve_synthesis_config
from data_factory.synthesis.generator import LlmClient, Sample, build_generator


class SynthesisStage:
    name = "synthesis"

    def __init__(self, llm_client: LlmClient | None = None) -> None:
        self.llm_client = llm_client

    def run(self, ctx: TaskContext, injected_config: dict[str, Any]) -> dict[str, Any]:
        if ctx.cancel_requested:
            return {"cancelled": True}

        synthesis_cfg = resolve_synthesis_config(injected_config.get("synthesis"))
        env = injected_config.get("environment") or {}
        synthesis_llm = env.get("synthesis_llm") or {}

        ctx.probe_log.append(
            {
                "stage": self.name,
                "injected_keys": sorted(injected_config.keys()),
            }
        )

        if not ctx.intent_catalog_ref:
            raise ValueError("intent_catalog_ref is required for synthesis")

        intents = load_intent_catalog(ctx.intent_catalog_ref)
        generator = build_generator(
            synthesis_cfg,
            synthesis_llm=synthesis_llm,
            llm_client=self.llm_client,
        )

        all_samples: list[Sample] = []
        target_probe: list[dict[str, Any]] = []
        per_intent_stats: list[dict[str, Any]] = []
        shortfall = False

        for intent in intents:
            name = intent["intent_name"]
            desc = intent["intent_description"]
            target = synthesis_cfg.target_for(name)
            target_probe.append({"intent_name": name, "target_count": target})
            generated = generator.generate(
                intent_name=name,
                intent_description=desc,
                target_count=target,
                style_name=synthesis_cfg.style_name,
                style_description=synthesis_cfg.style_description,
                prompt=synthesis_cfg.prompt,
                max_query_chars=synthesis_cfg.max_query_chars,
            )
            gen_count = len(generated)
            all_samples.extend(generated)
            reason = None
            if gen_count < target:
                shortfall = True
                reason = "generator_returned_fewer_than_target"
            per_intent_stats.append(
                {
                    "intent_name": name,
                    "target_count": target,
                    "generated_count": gen_count,
                    "delivered_count": gen_count,
                    "reason": reason,
                }
            )

        ctx.probe_log.append(
            {
                "stage": self.name,
                "kind": "synthesis_targets",
                "targets": target_probe,
            }
        )

        from data_factory.artifacts import stage_output_dir

        out_dir = stage_output_dir(ctx.work_dir)
        out_path = out_dir / "candidate_samples.xlsx"
        write_candidate_xlsx(out_path, all_samples)
        ctx.artifacts["candidate_samples"] = str(out_path)

        report_path = out_dir / "synthesis_report.xlsx"
        _write_synthesis_report(report_path, per_intent_stats)
        ctx.artifacts["synthesis_report"] = str(report_path)

        lineage_path = out_dir / LINEAGE_MANIFEST_NAME
        write_lineage_manifest(
            lineage_path,
            catalog_path=ctx.intent_catalog_ref,
            catalog_locator=Path(ctx.intent_catalog_ref).name,
            assets={f"testsets/{out_path.name}": out_path},
        )
        ctx.artifacts["data_lineage_manifest"] = str(lineage_path)

        result = {
            "artifact": "candidate_samples",
            "path": str(out_path),
            "report_path": str(report_path),
            "lineage_manifest_path": str(lineage_path),
            "shortfall": shortfall,
            "per_intent_stats": per_intent_stats,
            "delivered_by_intent": count_by_intent(all_samples),
            "style": {
                "name": synthesis_cfg.style_name,
                "description": synthesis_cfg.style_description,
            },
            "generator_kind": synthesis_cfg.generator_kind,
            "synthesis_llm_keys": sorted(synthesis_llm.keys()),
        }
        ctx.result_payload.setdefault("synthesis", result)
        return result


def _write_synthesis_report(path: Path, per_intent_stats: list[dict[str, Any]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    wb = Workbook()
    ws = wb.active
    ws.title = "per_intent"
    ws.append(
        [
            "intent_name",
            "target_count",
            "generated_count",
            "delivered_count",
            "reason",
        ]
    )
    for row in per_intent_stats:
        ws.append(
            [
                row.get("intent_name"),
                row.get("target_count"),
                row.get("generated_count"),
                row.get("delivered_count"),
                row.get("reason") or "",
            ]
        )
    wb.save(path)
