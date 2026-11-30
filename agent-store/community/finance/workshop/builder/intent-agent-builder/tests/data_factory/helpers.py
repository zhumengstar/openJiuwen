"""Test helpers for Data Factory fixtures."""

from __future__ import annotations

import json
from pathlib import Path

from openpyxl import Workbook


def stub_pipeline_writes_testsets(agent) -> None:
    """Replace ``run_stage`` with fake xlsx writers.

    Must not be used for FEAT-012 VER-001/002. Those live in
    ``test_fake_llm.py`` / ``test_a2a_jsonrpc.py`` / ``test_live_llm.py``.
    """

    async def run_stage(stage_name, ctx, run_mode, message, *, orch):
        from data_factory.artifacts import stage_output_dir

        out_dir = stage_output_dir(agent.workspace.session_root(ctx.session_id))
        names = {
            "synthesis": ("candidate_samples.xlsx", "synthesis_report.xlsx"),
            "inspection": ("qualified_samples.xlsx", "inspection_report.xlsx"),
            "dedupe": ("main_dataset.xlsx", "dedupe_report.xlsx"),
            "split": ("train_dataset.xlsx", "split_report.xlsx"),
        }
        for name in names.get(stage_name, (f"{stage_name}.xlsx",)):
            path = out_dir / name
            wb = Workbook()
            ws = wb.active
            ws.append(["query", "context", "intentlist"])
            ws.append(["stub", "", '["pay_bill"]'])
            wb.save(path)
        return {"status": "success"}

    agent.run_stage = run_stage  # type: ignore[method-assign]


def write_catalog_csv(path: Path) -> Path:
    path.write_text(
        "intent_name,intent_description\npay_bill,Pay a bill\n",
        encoding="utf-8",
    )
    return path


def write_sample_xlsx(path: Path, *, with_fields: bool = True) -> Path:
    wb = Workbook()
    ws = wb.active
    if with_fields:
        ws.append(["query", "context", "intentlist"])
        ws.append(["how to pay", "", '["pay_bill"]'])
    else:
        ws.append(["query", "foo"])
        ws.append(["hi", "bar"])
    wb.save(path)
    return path


def env_with_keys(work_dir: Path, *, synth: bool = True, insp: bool = True) -> dict:
    env: dict = {"work_dir": str(work_dir)}
    _llm_cfg = {
        "api_key": "sk-test",
        "base_url": "http://localhost:9999/v1",
        "verify_ssl": False,
    }
    if synth:
        env["synthesis_llm"] = {**_llm_cfg, "api_key": "sk-synth"}
    if insp:
        env["inspection_llm"] = {**_llm_cfg, "api_key": "sk-insp"}
    return env


def similarity_with_key(*, provider: str = "mock") -> dict:
    """Default provider=mock so unit/journey tests stay offline-deterministic."""
    return {
        "embedding": {
            "api_key": "sk-emb",
            "model": "text-embedding-test",
            "provider": provider,
        }
    }


def submit_and_wait(request: dict, orch=None, *, timeout_sec: float = 60.0) -> dict:
    """Submit async task then wait for completion (test helper)."""
    from data_factory.boundary import submit_task, wait_for_completion

    out = submit_task(request, orch=orch)
    if not out.get("ok"):
        return out
    return wait_for_completion(out["task_id"], orch=orch, timeout_sec=timeout_sec)


def build_inspection_request(tmp_path: Path, work_dir: Path) -> dict:
    catalog = write_catalog_csv(tmp_path / "catalog.csv")
    samples = write_sample_xlsx(tmp_path / "samples.xlsx")
    insp_cfg = tmp_path / "insp.json"
    insp_cfg.write_text(json.dumps({"prompt": "check", "checker": "mock"}), encoding="utf-8")
    return {
        "run_mode": "data_inspection",
        "intent_catalog_ref": str(catalog),
        "sample_set": str(samples),
        "inspection_config": str(insp_cfg),
        "environment_config": env_with_keys(work_dir, synth=False, insp=True),
    }
