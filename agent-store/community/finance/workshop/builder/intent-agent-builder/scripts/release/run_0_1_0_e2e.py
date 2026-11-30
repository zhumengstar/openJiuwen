"""Run the 0.1.0 cross-module release journey with real source workbooks.

The script keeps source data and generated artifacts outside Git.  It exercises:

1. Intent Ingestion rejects the uncorrected hierarchy;
2. Intent Ingestion accepts a normalized tree with explicit parent nodes;
3. Data Factory creates and checks a dataset from the accepted catalog;
4. Intent Agent Developer configures, assembles, builds, installs, and invokes
   a deployable Intent Agent artifact.

Remote semantic-model verification is intentionally separate.  This release
journey injects deterministic, complete semantic adapters so that it remains
repeatable without credentials.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import logging
import shutil
import sys
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

import yaml
from developer import (
    ArtifactAssemblySkill,
    AssemblyRequest,
    ConfigurationRequest,
    RouterConfigurationSkill,
    SkillStatus,
)
from intent_agent.descriptor import RouterDescriptorRegistry
from openpyxl import Workbook, load_workbook

from data_factory import DataFactoryAgent
from data_factory.mapping import required_value
from data_factory.orchestration import Orchestrator
from intent_ingestion import IntentIngestionService
from intent_ingestion.validation.semantic import CoverageSummary

logger = logging.getLogger(__name__)


def _configure_console_logging() -> None:
    handler = logging.StreamHandler(sys.stdout)
    handler.setFormatter(logging.Formatter("%(message)s"))
    logger.handlers.clear()
    logger.addHandler(handler)
    logger.setLevel(logging.INFO)
    logger.propagate = False


class CompleteEmptyDiscovery:
    """Deterministic release adapter that evaluates every pair."""

    @staticmethod
    async def discover(intents, structure):
        del structure
        scope = len(intents) * (len(intents) - 1) // 2
        return (), CoverageSummary("candidate_discovery", scope, scope)


class CompleteEmptyReviewer:
    """Deterministic release adapter for the empty candidate set."""

    @staticmethod
    async def review(candidates, intents, structure):
        del intents, structure
        count = len(candidates)
        return (), CoverageSummary("conflict_review", count, count)


def _clean_text(value: Any) -> str:
    return "" if value is None else str(value).strip()


def _read_source_rows(
    menu_path: Path,
    description_path: Path,
    root_label: str | None = None,
) -> tuple[list[dict], dict]:
    menu_book = load_workbook(menu_path, read_only=True, data_only=True)
    description_book = load_workbook(description_path, read_only=True, data_only=True)
    try:
        menu_rows = list(menu_book.active.iter_rows(values_only=True))
        description_rows = list(description_book.active.iter_rows(values_only=True))
    finally:
        menu_book.close()
        description_book.close()

    if not menu_rows or len(menu_rows[0]) < 7:
        raise ValueError("menu workbook must contain the expected seven columns")

    descriptions = {
        _clean_text(row[0]): _clean_text(row[1])
        for row in description_rows
        if len(row) >= 2 and _clean_text(row[0]) and _clean_text(row[1])
    }
    selected: list[dict[str, Any]] = []
    for row_number, row in enumerate(menu_rows[1:], start=2):
        if len(row) < 7:
            continue
        if root_label is not None and _clean_text(row[0]) != root_label:
            continue
        path = tuple(_clean_text(value) for value in row[:5] if _clean_text(value))
        leaf_name = _clean_text(row[6])
        if not path or not leaf_name:
            continue
        selected.append(
            {
                "row_number": row_number,
                "path": path,
                "intent_name": leaf_name,
                "intent_description": descriptions.get(leaf_name, f"{leaf_name}：来自原始菜单的业务意图。"),
                "description_joined": leaf_name in descriptions,
            }
        )
    if not selected:
        raise ValueError("no usable rows found in the menu workbook")
    return selected, descriptions


def _save_intents(path: Path, records: list[dict[str, str]]) -> None:
    workbook = Workbook()
    sheet = workbook.active
    sheet.title = "意图清单"
    sheet.append(("intent_name", "intent_description", "layer"))
    for record in records:
        sheet.append(
            (
                record["intent_name"],
                record["intent_description"],
                record["layer"],
            )
        )
    workbook.save(path)
    workbook.close()


def _prepare_ingestion_inputs(
    menu_path: Path,
    description_path: Path,
    output_dir: Path,
    root_label: str | None = None,
) -> dict[str, Any]:
    source_rows, descriptions = _read_source_rows(
        menu_path,
        description_path,
        root_label,
    )
    raw_records = [
        {
            "intent_name": row["intent_name"],
            "intent_description": row["intent_description"],
            "layer": ".".join(row["path"]),
        }
        for row in source_rows
    ]

    corrected_by_path: dict[tuple[str, ...], dict[str, str]] = {}
    for row in source_rows:
        full_path = row["path"]
        for depth in range(1, len(full_path) + 1):
            prefix = full_path[:depth]
            name = prefix[-1]
            corrected_by_path.setdefault(
                prefix,
                {
                    "intent_name": name,
                    "intent_description": descriptions.get(
                        name,
                        f"{name}：为保持意图树完整而补充的第 {depth} 层节点。",
                    ),
                    "layer": ".".join(prefix),
                },
            )

    raw_path = output_dir / "source-intents-raw.xlsx"
    corrected_path = output_dir / "source-intents-normalized.xlsx"
    principles_path = output_dir / "source-layer-principles.md"
    _save_intents(raw_path, raw_records)
    corrected_items = sorted(
        corrected_by_path.items(),
        key=lambda item: (len(item[0]), item[0]),
    )
    corrected_records = [record for _, record in corrected_items]
    _save_intents(corrected_path, corrected_records)
    principles_path.write_text(
        """# 业务菜单 Layer 分层原则

| 层级 | 名称 | 定义 |
| --- | --- | --- |
| L1 | 业务领域 | 原始菜单中的业务领域 |
| L2 | 一级菜单 | 业务领域下的一级业务分类 |
| L3 | 二级菜单 | 一级分类下的二级业务分类 |
| L4 | 三级菜单 | 二级分类下的三级业务分类 |
| L5 | 四级菜单 | 三级分类下的四级业务分类 |
""",
        encoding="utf-8",
    )
    return {
        "raw_path": raw_path,
        "corrected_path": corrected_path,
        "principles_path": principles_path,
        "source_row_count": len(source_rows),
        "joined_description_count": sum(1 for row in source_rows if row["description_joined"]),
        "normalized_intent_count": len(corrected_records),
    }


def _absolute_state_ref(state_root: Path, reference: str) -> Path:
    return state_root / reference


def _run_ingestion(prepared: dict[str, Any], output_dir: Path) -> dict[str, Any]:
    state_root = output_dir / "intent-ingestion-state"
    service = IntentIngestionService(
        state_root,
        candidate_discovery=CompleteEmptyDiscovery(),
        conflict_reviewer=CompleteEmptyReviewer(),
    )

    raw_task = service.create_task(
        required_value(prepared, "raw_path", context="prepared raw path"),
        layer_principles=required_value(
            prepared,
            "principles_path",
            context="prepared principles path",
        ),
        task_description="0.1.0 release E2E: original hierarchy acceptance",
    )
    raw_structure = service.check_structure(raw_task.work_id)
    if raw_structure.passed:
        raise AssertionError("uncorrected source hierarchy must fail structure validation")

    corrected_task = service.create_task(
        required_value(prepared, "corrected_path", context="prepared corrected path"),
        layer_principles=required_value(
            prepared,
            "principles_path",
            context="prepared principles path",
        ),
        task_description="0.1.0 release E2E: normalized hierarchy acceptance",
    )
    corrected_round = asyncio.run(service.run_review_round(corrected_task.work_id))
    accepted = service.get_acceptance_result(
        corrected_task.work_id,
        include_report=True,
    )
    if corrected_round.structure.passed is not True or accepted.conclusion != "passed":
        raise AssertionError(
            "normalized hierarchy was not accepted: "
            f"structure={corrected_round.structure.passed}, "
            f"conclusion={accepted.conclusion}"
        )
    if accepted.formal_result is None:
        raise AssertionError("accepted ingestion task did not produce a formal result")

    formal_catalog = _absolute_state_ref(
        state_root,
        accepted.formal_result.intent_list,
    )
    report = _absolute_state_ref(
        state_root,
        accepted.formal_result.report or "",
    )
    return {
        "status": "PASS",
        "raw": {
            "work_id": raw_task.work_id,
            "conclusion": "structure_rejected",
            "semantic_check": "NOT_RUN",
            "structure_finding_count": len(raw_structure.findings),
            "structure_finding_codes": sorted({finding.code for finding in raw_structure.findings}),
        },
        "normalized": {
            "work_id": corrected_task.work_id,
            "conclusion": accepted.conclusion,
            "structure_finding_count": len(corrected_round.structure.findings),
            "formal_catalog": str(formal_catalog),
            "formal_catalog_sha256": accepted.formal_result.sha256,
            "acceptance_report": str(report),
        },
    }


def _run_data_factory(catalog: Path, output_dir: Path) -> dict[str, Any]:
    work_dir = output_dir / "data-factory"
    request = {
        "run_mode": "full_pipeline",
        "intent_catalog": str(catalog),
        "synthesis_config": {"generator": "mock", "default_target_count": 1},
        "inspection_config": {"checker": "mock"},
        "dedupe_config": {},
        "split_config": {
            "enabled": True,
            "ratios": {"train": 0.6, "val": 0.2, "test": 0.2},
        },
        "similarity_config": {
            "threshold": 0.85,
            "embedding": {"provider": "mock", "api_key": "release-e2e-placeholder"},
        },
        "environment_config": {
            "work_dir": str(work_dir),
            "synthesis_llm": {"api_key": "release-e2e-placeholder"},
            "inspection_llm": {"api_key": "release-e2e-placeholder"},
        },
    }
    agent = DataFactoryAgent(orch=Orchestrator(), require_core=True)
    result = agent.sync_execute(request, timeout_sec=180)
    if not result.get("ok") or result.get("task_result") != "success":
        raise AssertionError(f"Data Factory full_pipeline failed: {result}")
    delivery = result.get("delivery", {})
    if delivery.get("missing_required") or delivery.get("reports_ok") is not True:
        raise AssertionError(f"Data Factory delivery is incomplete: {delivery}")
    paths = {name: str(path) for name, path in delivery.get("paths", {}).items()}
    required = {
        "main_dataset",
        "train_dataset",
        "val_dataset",
        "test_dataset",
        "synthesis_report",
        "inspection_report",
        "dedupe_report",
        "split_report",
    }
    missing_files = sorted(name for name in required if name not in paths or not Path(paths[name]).is_file())
    if missing_files:
        raise AssertionError(f"Data Factory artifacts missing: {missing_files}")
    return {
        "status": "PASS",
        "task_id": result["task_id"],
        "task_result": result["task_result"],
        "artifacts": paths,
        "remote_models_used": False,
    }


def _catalog_to_jsonl(catalog: Path, target: Path) -> int:
    workbook = load_workbook(catalog, read_only=True, data_only=True)
    try:
        rows = workbook.active.iter_rows(values_only=True)
        headers = [str(value) for value in next(rows)]
        indexes = {name: headers.index(name) for name in headers}
        records = [
            {
                "intent_name": _clean_text(row[indexes["layer"]]),
                "intent_description": _clean_text(row[indexes["intent_description"]]),
            }
            for row in rows
        ]
    finally:
        workbook.close()
    target.write_text(
        "".join(json.dumps(record, ensure_ascii=False) + "\n" for record in records),
        encoding="utf-8",
    )
    return len(records)


def _run_developer(
    catalog: Path,
    output_dir: Path,
    template_root: Path,
) -> dict[str, Any]:
    jsonl_path = output_dir / "standard-intents.jsonl"
    intent_count = _catalog_to_jsonl(catalog, jsonl_path)
    supplied_config = yaml.safe_load(
        (template_root / "examples" / "intent-agent-developer" / "vector-similarity.yaml").read_text(encoding="utf-8")
    )
    router_root = template_root / "src" / "intent-agent-developer" / "intent_agent" / "routers"
    configured = RouterConfigurationSkill(RouterDescriptorRegistry.discover(router_root)).generate(
        ConfigurationRequest(
            router_type="vector_similarity",
            mode="gate",
            standard_intents_jsonl=jsonl_path.read_text(encoding="utf-8"),
            supplied_config=supplied_config,
        )
    )
    if configured.status is not SkillStatus.SUCCESS:
        raise AssertionError(f"Intent Agent configuration failed: {configured.error}")

    assembled = ArtifactAssemblySkill().assemble(
        AssemblyRequest(
            template_root=template_root,
            artifact_root=output_dir / "intent-agent-artifacts",
            configuration=configured.output,
        )
    )
    if assembled.status is not SkillStatus.SUCCESS:
        raise AssertionError(f"Intent Agent assembly failed: {assembled.error}")
    validation = json.loads(assembled.output.validation_report_path.read_text(encoding="utf-8"))
    if validation.get("passed") is not True or validation.get("runtime_invoked") is not True:
        raise AssertionError(f"Intent Agent artifact validation failed: {validation}")
    return {
        "status": "PASS",
        "intent_count": intent_count,
        "artifact_id": assembled.output.artifact_id,
        "artifact_path": str(assembled.output.artifact_path),
        "manifest_path": str(assembled.output.manifest_path),
        "validation_report_path": str(assembled.output.validation_report_path),
        "validation": validation,
    }


def run(args: argparse.Namespace) -> Path:
    template_root = Path(__file__).resolve().parents[2]
    output_dir = args.output.resolve()
    allowed_root = (template_root / "e2e_work").resolve()
    if output_dir == allowed_root or not output_dir.is_relative_to(allowed_root):
        raise ValueError(f"output must be a child directory of the local E2E root: {allowed_root}")
    if output_dir.exists():
        shutil.rmtree(output_dir)
    output_dir.mkdir(parents=True)

    started = datetime.now(UTC)
    result: dict[str, Any] = {
        "release": "0.1.0",
        "started_at": started.isoformat(),
        # Deliberately exclude source paths, file names, hashes, and content.
        "source_inputs": {
            "menu_workbook": "external_local_input",
            "description_workbook": "external_local_input",
        },
        "semantic_model_validation": {
            "status": "NOT_RUN",
            "reason": "No remote model credentials supplied; deterministic complete adapters used.",
        },
        "cross_module_boundary": (
            "Data Factory and Intent Agent Developer consume the accepted Intent catalog "
            "independently; automatic dataset-to-knowledge-base conversion belongs to the "
            "planned Orchestrator and is not claimed by release 0.1.0."
        ),
    }
    prepared = _prepare_ingestion_inputs(
        args.menu,
        args.descriptions,
        output_dir,
        args.root_label,
    )
    result["prepared_input"] = {
        key: str(value) if isinstance(value, Path) else value for key, value in prepared.items()
    }
    result["intent_ingestion"] = _run_ingestion(prepared, output_dir)
    accepted_catalog = Path(result["intent_ingestion"]["normalized"]["formal_catalog"])
    result["data_factory"] = _run_data_factory(accepted_catalog, output_dir)
    result["intent_agent_developer"] = _run_developer(
        accepted_catalog,
        output_dir,
        template_root,
    )
    result["finished_at"] = datetime.now(UTC).isoformat()
    result["duration_seconds"] = round((datetime.now(UTC) - started).total_seconds(), 3)
    result["conclusion"] = "PASS"

    report_path = output_dir / "release-e2e-result.json"
    report_path.write_text(
        json.dumps(result, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    return report_path


def _arguments() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--menu", type=Path, required=True)
    parser.add_argument("--descriptions", type=Path, required=True)
    parser.add_argument(
        "--root-label",
        help="Optionally select rows whose first column equals this label.",
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=Path("e2e_work") / "release-0.1.0",
    )
    values = parser.parse_args()
    for name in ("menu", "descriptions"):
        path = getattr(values, name)
        if not path.is_file():
            parser.error(f"{name} workbook does not exist: {path}")
    return values


if __name__ == "__main__":
    _configure_console_logging()
    logger.info("%s", run(_arguments()))
