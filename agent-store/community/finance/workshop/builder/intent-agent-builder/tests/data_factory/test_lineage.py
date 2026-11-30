from __future__ import annotations

import json
from pathlib import Path

from openpyxl import Workbook

from data_factory.lineage import (
    affected_asset_records,
    assess_lineage_reconciliation,
    build_lineage_manifest,
    compare_catalog_lineage,
    count_affected_asset_records,
    sha256_file,
)


def _catalog(path: Path, rows: list[tuple[str, str]]) -> Path:
    path.write_text(
        "intent_name,intent_description\n" + "".join(f"{name},{description}\n" for name, description in rows),
        encoding="utf-8",
    )
    return path


def test_same_catalog_and_asset_are_aligned(tmp_path: Path) -> None:
    catalog = _catalog(tmp_path / "catalog.csv", [("转账", "办理转账")])
    dataset = tmp_path / "dataset.json"
    dataset.write_text("[]", encoding="utf-8")
    manifest = build_lineage_manifest(
        catalog_path=catalog,
        catalog_locator="requirements/catalog.csv",
        assets={"testsets/dataset.json": dataset},
    )

    report = compare_catalog_lineage(
        catalog_path=catalog,
        catalog_locator="requirements/catalog.csv",
        manifest=manifest,
        assets={"testsets/dataset.json": dataset},
        accepted_catalog_sha256=sha256_file(catalog),
    )

    assert report["status"] == "aligned"
    assert report["issues"] == []


def test_catalog_change_reports_only_affected_intents(tmp_path: Path) -> None:
    old = _catalog(
        tmp_path / "old.csv",
        [("转账", "办理转账"), ("余额查询", "查询账户余额")],
    )
    new = _catalog(
        tmp_path / "new.csv",
        [("转账", "办理境内转账"), ("明细查询", "查询账户余额"), ("挂失", "银行卡挂失")],
    )
    dataset = tmp_path / "dataset.json"
    dataset.write_text(json.dumps([{"query": "转账"}]), encoding="utf-8")
    manifest = build_lineage_manifest(
        catalog_path=old,
        catalog_locator="requirements/catalog.csv",
        assets={"testsets/dataset.json": dataset},
    )

    report = compare_catalog_lineage(
        catalog_path=new,
        catalog_locator="requirements/catalog.csv",
        manifest=manifest,
        assets={"testsets/dataset.json": dataset},
    )

    assert report["status"] == "affected"
    assert report["changes"] == {
        "added": ["挂失"],
        "removed": [],
        "renamed": [{"from": "余额查询", "to": "明细查询"}],
        "definition_changed": ["转账"],
    }


def test_missing_manifest_is_unknown_and_does_not_invent_lineage(tmp_path: Path) -> None:
    catalog = _catalog(tmp_path / "catalog.csv", [("转账", "办理转账")])
    dataset = tmp_path / "dataset.json"
    dataset.write_text("[]", encoding="utf-8")

    report = compare_catalog_lineage(
        catalog_path=catalog,
        catalog_locator="requirements/catalog.csv",
        manifest=None,
        assets={"testsets/dataset.json": dataset},
    )

    assert report["status"] == "unknown"
    assert report["issues"] == ["lineage_manifest_missing"]


def test_changed_asset_digest_is_unknown(tmp_path: Path) -> None:
    catalog = _catalog(tmp_path / "catalog.csv", [("转账", "办理转账")])
    dataset = tmp_path / "dataset.json"
    dataset.write_text("[]", encoding="utf-8")
    manifest = build_lineage_manifest(
        catalog_path=catalog,
        catalog_locator="requirements/catalog.csv",
        assets={"testsets/dataset.json": dataset},
    )
    dataset.write_text('[{"changed": true}]', encoding="utf-8")

    report = compare_catalog_lineage(
        catalog_path=catalog,
        catalog_locator="requirements/catalog.csv",
        manifest=manifest,
        assets={"testsets/dataset.json": dataset},
    )

    assert report["status"] == "unknown"
    assert report["issues"] == ["asset_sha256_mismatch:testsets/dataset.json"]


def test_manifest_without_referenced_data_asset_is_unknown(tmp_path: Path) -> None:
    catalog = _catalog(tmp_path / "catalog.csv", [("转账", "办理转账")])
    dataset = tmp_path / "dataset.json"
    dataset.write_text("[]", encoding="utf-8")
    manifest = build_lineage_manifest(
        catalog_path=catalog,
        catalog_locator="requirements/catalog.csv",
        assets={"testsets/dataset.json": dataset},
    )

    report = compare_catalog_lineage(
        catalog_path=catalog,
        catalog_locator="requirements/catalog.csv",
        manifest=manifest,
        assets={},
    )

    assert report["status"] == "unknown"
    assert report["issues"] == ["data_asset_missing"]


def test_manifest_requires_every_recorded_asset_in_request(tmp_path: Path) -> None:
    catalog = _catalog(tmp_path / "catalog.csv", [("转账", "办理转账")])
    first = tmp_path / "first.json"
    second = tmp_path / "second.json"
    first.write_text("[]", encoding="utf-8")
    second.write_text("[]", encoding="utf-8")
    manifest = build_lineage_manifest(
        catalog_path=catalog,
        catalog_locator="requirements/catalog.csv",
        assets={
            "testsets/first.json": first,
            "testsets/second.json": second,
        },
    )

    report = compare_catalog_lineage(
        catalog_path=catalog,
        catalog_locator="requirements/catalog.csv",
        manifest=manifest,
        assets={"testsets/first.json": first},
    )

    assert report["status"] == "unknown"
    assert report["issues"] == ["manifest_asset_missing_from_request:testsets/second.json"]


def test_production_xlsx_intentlist_counts_affected_records(tmp_path: Path) -> None:
    dataset = tmp_path / "main_dataset.xlsx"
    workbook = Workbook()
    sheet = workbook.active
    sheet.append(["query", "context", "intentlist"])
    sheet.append(["财富服务怎么开通", "", '["财富"]'])
    sheet.append(["查询财富产品", "", '["财富"]'])
    sheet.append(["查询余额", "", '["余额查询"]'])
    workbook.save(dataset)

    assert count_affected_asset_records(dataset, {"财富"}) == 2

    reconciliation = assess_lineage_reconciliation(
        {
            "status": "affected",
            "changes": {
                "added": [],
                "removed": [],
                "renamed": [],
                "definition_changed": ["财富"],
            },
        },
        assets={"testsets/main_dataset.xlsx": dataset},
    )

    assert reconciliation["safe_to_rebind"] is False
    assert reconciliation["affected_record_count"] == 2
    assert reconciliation["issues"] == ["affected_samples_require_semantic_revalidation"]


def test_empty_production_xlsx_with_known_schema_has_zero_affected_records(
    tmp_path: Path,
) -> None:
    dataset = tmp_path / "empty_main_dataset.xlsx"
    workbook = Workbook()
    workbook.active.append(["query", "context", "intentlist"])
    workbook.save(dataset)

    assert count_affected_asset_records(dataset, {"财富"}) == 0


def test_unknown_label_schema_is_not_treated_as_zero_matches(tmp_path: Path) -> None:
    dataset = tmp_path / "dataset.jsonl"
    dataset.write_text(
        json.dumps({"query": "财富服务", "route_name": "财富"}, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )

    assert count_affected_asset_records(dataset, {"财富"}) is None


def test_reconciliation_rejects_empty_catalog_change_set(tmp_path: Path) -> None:
    dataset = tmp_path / "dataset.jsonl"
    dataset.write_text(
        json.dumps({"query": "查询余额", "intentlist": ["余额查询"]}, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )
    report = {
        "status": "affected",
        "changes": {
            "added": [],
            "removed": [],
            "renamed": [],
            "definition_changed": [],
        },
    }

    reconciliation = assess_lineage_reconciliation(report, assets={"testsets/dataset.jsonl": dataset})

    assert reconciliation["safe_to_rebind"] is False
    assert reconciliation["issues"] == ["catalog_change_set_empty"]


def test_reconciliation_does_not_rebind_referenced_changed_intent(
    tmp_path: Path,
) -> None:
    dataset = tmp_path / "dataset.json"
    dataset.write_text(
        json.dumps(
            {"samples": [{"query": "想看财富服务", "expected_intents": ["财富"]}]},
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    report = {
        "status": "affected",
        "changes": {
            "added": [],
            "removed": [],
            "renamed": [],
            "definition_changed": ["财富"],
        },
    }

    reconciliation = assess_lineage_reconciliation(report, assets={"testsets/dataset.json": dataset})

    assert reconciliation["safe_to_rebind"] is False
    assert reconciliation["affected_record_count"] == 1
    assert reconciliation["issues"] == ["affected_samples_require_semantic_revalidation"]


def test_production_json_extracts_only_affected_records(tmp_path: Path) -> None:
    dataset = tmp_path / "development-regression.json"
    samples = [
        {
            "sample_id": f"affected-{index}",
            "query": f"示例财富计划A样本{index}",
            "expected_intents": ["示例财富计划A"],
        }
        for index in range(3)
    ]
    samples.extend(
        {
            "sample_id": f"wish-{index}",
            "query": f"心愿定投样本{index}",
            "expected_intents": ["心愿定投"],
        }
        for index in range(3)
    )
    samples.append(
        {
            "sample_id": "unaffected",
            "query": "查询余额",
            "expected_intents": ["余额查询"],
        }
    )
    dataset.write_text(
        json.dumps({"testset_id": "bank", "samples": samples}, ensure_ascii=False),
        encoding="utf-8",
    )

    records = affected_asset_records(dataset, {"示例财富计划A", "心愿定投"})

    assert records is not None
    assert len(records) == 6
    assert {record["row_id"] for record in records} == {
        "affected-0",
        "affected-1",
        "affected-2",
        "wish-0",
        "wish-1",
        "wish-2",
    }
