"""Inspection stage (FEAT-003)."""

from __future__ import annotations

from typing import Any

from data_factory.context import TaskContext
from data_factory.inspection.checker import build_model_checker
from data_factory.inspection.config import resolve_inspection_config
from data_factory.inspection.io import (
    load_samples_xlsx,
    write_inspection_report_xlsx,
    write_qualified_xlsx,
)
from data_factory.inspection.rules import STAGE_MODEL, STAGE_RULE, rule_check
from data_factory.synthesis.catalog import load_intent_catalog


class InspectionStage:
    name = "inspection"

    def __init__(self, llm_client: Any | None = None) -> None:
        self.llm_client = llm_client

    def run(self, ctx: TaskContext, injected_config: dict[str, Any]) -> dict[str, Any]:
        if ctx.cancel_requested:
            return {"cancelled": True}

        cfg = resolve_inspection_config(injected_config.get("inspection"))
        env = injected_config.get("environment") or {}
        inspection_llm = env.get("inspection_llm") or {}

        ctx.probe_log.append(
            {
                "stage": self.name,
                "injected_keys": sorted(injected_config.keys()),
            }
        )

        if not ctx.intent_catalog_ref:
            raise ValueError("intent_catalog_ref is required for inspection")

        sample_path = ctx.inputs.get("sample_set") or ctx.artifacts.get("candidate_samples")
        if not sample_path:
            raise ValueError("sample_set or candidate_samples is required for inspection")

        catalog = load_intent_catalog(ctx.intent_catalog_ref)
        catalog_names = {i["intent_name"] for i in catalog}
        samples = load_samples_xlsx(sample_path)
        checker = build_model_checker(
            cfg,
            inspection_llm=inspection_llm,
            llm_client=self.llm_client,
        )

        qualified = []
        failures: list[dict[str, Any]] = []
        summary: dict[str, int] = {}
        model_check_calls = 0

        for sample in samples:
            ok, reason = rule_check(sample, catalog_names)
            if not ok:
                failures.append(
                    {
                        "row_id": sample.row_id,
                        "query": sample.query,
                        "intentlist": list(sample.intentlist),
                        "stage": STAGE_RULE,
                        "reason_code": reason,
                    }
                )
                summary[reason or ""] = summary.get(reason or "", 0) + 1
                continue

            model_check_calls += 1
            passed, mreason = checker.check(
                sample,
                catalog=catalog,
                completeness_description=cfg.completeness_description,
                prompt=cfg.prompt,
            )
            if not passed:
                failures.append(
                    {
                        "row_id": sample.row_id,
                        "query": sample.query,
                        "intentlist": list(sample.intentlist),
                        "stage": STAGE_MODEL,
                        "reason_code": mreason,
                    }
                )
                summary[mreason or ""] = summary.get(mreason or "", 0) + 1
                continue

            # do not rewrite intentlist
            qualified.append(sample)

        ctx.probe_log.append(
            {
                "stage": self.name,
                "kind": "inspection_probe",
                "model_check_calls": model_check_calls,
                "qualified_count": len(qualified),
                "failed_count": len(failures),
            }
        )

        from data_factory.artifacts import stage_output_dir

        out_dir = stage_output_dir(ctx.work_dir)
        q_path = out_dir / "qualified_samples.xlsx"
        r_path = out_dir / "inspection_report.xlsx"
        write_qualified_xlsx(q_path, qualified)
        write_inspection_report_xlsx(
            r_path,
            failures,
            summary,
            qualified_count=len(qualified),
            failed_count=len(failures),
        )
        ctx.artifacts["qualified_samples"] = str(q_path)
        ctx.artifacts["inspection_report"] = str(r_path)

        result = {
            "qualified_path": str(q_path),
            "report_path": str(r_path),
            "model_check_calls": model_check_calls,
            "summary": summary,
            "failed_count": len(failures),
            "qualified_count": len(qualified),
            "empty_qualified": len(qualified) == 0,
            "checker_kind": cfg.checker_kind,
            "inspection_llm_keys": sorted(inspection_llm.keys()),
        }
        ctx.result_payload.setdefault("inspection", result)
        return result
