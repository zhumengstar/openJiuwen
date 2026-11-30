"""TEST-002 / VER-001: entry validation rejects."""

from __future__ import annotations

from pathlib import Path

from data_factory.boundary import submit_task
from data_factory.constants import RejectCode
from tests.data_factory.helpers import (
    env_with_keys,
    write_catalog_csv,
    write_sample_xlsx,
)


def test_invalid_mode(work_dir: Path) -> None:
    out = submit_task({"run_mode": "nope", "environment_config": env_with_keys(work_dir)})
    assert out["ok"] is False
    assert out["code"] == RejectCode.INVALID_MODE.value
    assert out["task_id"] is None


def test_missing_catalog(tmp_path: Path, work_dir: Path) -> None:
    out = submit_task(
        {
            "run_mode": "data_inspection",
            "sample_set": str(write_sample_xlsx(tmp_path / "s.xlsx")),
            "environment_config": env_with_keys(work_dir, synth=False),
        }
    )
    assert out["ok"] is False
    assert out["code"] == RejectCode.MISSING_INPUT.value
    assert out["task_id"] is None


def test_unreadable_sample(tmp_path: Path, work_dir: Path) -> None:
    catalog = write_catalog_csv(tmp_path / "c.csv")
    bad = tmp_path / "bad.xlsx"
    bad.write_bytes(b"not-an-xlsx")
    out = submit_task(
        {
            "run_mode": "data_inspection",
            "intent_catalog": str(catalog),
            "sample_set": str(bad),
            "environment_config": env_with_keys(work_dir, synth=False),
        }
    )
    assert out["ok"] is False
    assert out["code"] == RejectCode.UNREADABLE_INPUT.value
    assert out["task_id"] is None


def test_missing_sample_field(tmp_path: Path, work_dir: Path) -> None:
    catalog = write_catalog_csv(tmp_path / "c.csv")
    samples = write_sample_xlsx(tmp_path / "s.xlsx", with_fields=False)
    out = submit_task(
        {
            "run_mode": "data_inspection",
            "intent_catalog": str(catalog),
            "sample_set": str(samples),
            "environment_config": env_with_keys(work_dir, synth=False),
        }
    )
    assert out["ok"] is False
    assert out["code"] == RejectCode.MISSING_FIELD.value
    assert out["task_id"] is None


def test_missing_api_key(tmp_path: Path, work_dir: Path) -> None:
    catalog = write_catalog_csv(tmp_path / "c.csv")
    samples = write_sample_xlsx(tmp_path / "s.xlsx")
    out = submit_task(
        {
            "run_mode": "data_inspection",
            "intent_catalog": str(catalog),
            "sample_set": str(samples),
            "environment_config": {"work_dir": str(work_dir)},
        }
    )
    assert out["ok"] is False
    assert out["code"] == RejectCode.CREDENTIAL_REQUIRED.value
    assert out["task_id"] is None


def test_dataset_split_enabled_requires_embedding_api_key(tmp_path: Path, work_dir: Path) -> None:
    main = write_sample_xlsx(tmp_path / "main.xlsx")
    out = submit_task(
        {
            "run_mode": "dataset_split",
            "main_dataset": str(main),
            "split_config": {
                "enabled": True,
                "ratios": {"train": 0.6, "val": 0.2, "test": 0.2},
            },
            "environment_config": {"work_dir": str(work_dir)},
            # no similarity_config / embedding api_key
        }
    )
    assert out["ok"] is False
    assert out["code"] == RejectCode.CREDENTIAL_REQUIRED.value
    assert out["task_id"] is None
    assert "embedding" in out["message"].lower() or "similarity" in out["message"].lower()


def test_dataset_split_disabled_ok_without_embedding_key(tmp_path: Path, work_dir: Path) -> None:
    main = write_sample_xlsx(tmp_path / "main.xlsx")
    out = submit_task(
        {
            "run_mode": "dataset_split",
            "main_dataset": str(main),
            "split_config": {"enabled": False},
            "environment_config": {"work_dir": str(work_dir)},
        }
    )
    assert out["ok"] is True
    assert out["task_status"] == "running"
