from __future__ import annotations

import csv
import json
from pathlib import Path

import pytest

from intent_ingestion import InputIssue, IntentIngestionService
from intent_ingestion.service import DEFAULT_AGENT_CONFIG, DEFAULT_LAYER_PRINCIPLES


def _write_intents(path: Path, name: str = "信用卡挂失") -> Path:
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(["intent_name", "intent_description", "layer"])
        writer.writerow([name, f"办理{name}", f"金融服务.银行卡业务.{name}"])
    return path


def test_create_and_get_task_with_default_materials(tmp_path: Path) -> None:
    storage = tmp_path / "state"
    agent = IntentIngestionService(storage)

    created = agent.create_task(_write_intents(tmp_path / "intents.csv"))
    queried = agent.get_task(created.work_id)

    assert queried == created
    assert created.status == "created"
    assert created.materials["layer_principles"] == {
        "source": "default",
        "reference": DEFAULT_LAYER_PRINCIPLES,
    }
    assert created.materials["agent_config"] == {
        "source": "default",
        "reference": DEFAULT_AGENT_CONFIG,
    }
    assert created.completeness_summary["row_count"] == 1

    task_dir = storage / "tasks" / created.work_id
    assert json.loads((task_dir / "task.json").read_text(encoding="utf-8"))["work_id"] == created.work_id
    intent_lines = (task_dir / "intents.jsonl").read_text(encoding="utf-8").splitlines()
    assert [json.loads(line)["intent_name"] for line in intent_lines] == ["信用卡挂失"]


def test_user_materials_and_description_are_preserved(tmp_path: Path) -> None:
    storage = tmp_path / "state"
    principles = tmp_path / "principles.md"
    principles.write_text("# Four-level classification\n", encoding="utf-8")
    config = tmp_path / "agent.yml"
    config.write_text("output_format: same_as_input\n", encoding="utf-8")
    agent = IntentIngestionService(storage)

    task = agent.create_task(
        _write_intents(tmp_path / "intents.csv"),
        layer_principles=principles,
        agent_config=config,
        task_description="  请先检查银行卡领域  ",
    )

    assert task.task_description == "请先检查银行卡领域"
    assert task.materials["layer_principles"]["source"] == "user_provided"
    assert task.materials["agent_config"]["source"] == "user_provided"
    materials_dir = storage / "tasks" / task.work_id / "materials"
    assert (materials_dir / "layer-principles.md").read_text(encoding="utf-8") == principles.read_text(encoding="utf-8")
    assert (materials_dir / "agent-config.yml").read_text(encoding="utf-8") == config.read_text(encoding="utf-8")


def test_invalid_input_does_not_create_a_task(tmp_path: Path) -> None:
    storage = tmp_path / "state"
    invalid = tmp_path / "invalid.csv"
    invalid.write_text("intent_name\n信用卡挂失\n", encoding="utf-8")
    agent = IntentIngestionService(storage)

    with pytest.raises(InputIssue, match="missing required fields"):
        agent.create_task(invalid)

    tasks_root = storage / "tasks"
    assert not tasks_root.exists() or list(tasks_root.iterdir()) == []


def test_unknown_or_invalid_work_id_does_not_leak_other_tasks(
    tmp_path: Path,
) -> None:
    agent = IntentIngestionService(tmp_path / "state")
    first = agent.create_task(_write_intents(tmp_path / "first.csv", "信用卡挂失"))
    second = agent.create_task(_write_intents(tmp_path / "second.csv", "储蓄卡挂失"))

    assert first.work_id != second.work_id
    assert agent.get_task(first.work_id).work_id == first.work_id
    assert agent.get_task(second.work_id).work_id == second.work_id

    with pytest.raises(InputIssue, match="task was not found") as unknown:
        agent.get_task("0" * 32)
    assert first.work_id not in unknown.value.reason
    assert second.work_id not in unknown.value.reason

    with pytest.raises(InputIssue, match="invalid format"):
        agent.get_task("../" + first.work_id)


def test_malformed_task_record_returns_an_input_issue(tmp_path: Path) -> None:
    storage = tmp_path / "state"
    agent = IntentIngestionService(storage)
    task = agent.create_task(_write_intents(tmp_path / "intents.csv"))
    task_file = storage / "tasks" / task.work_id / "task.json"
    payload = json.loads(task_file.read_text(encoding="utf-8"))
    payload["materials"]["intent_list"] = None
    task_file.write_text(
        json.dumps(payload, ensure_ascii=False),
        encoding="utf-8",
    )

    with pytest.raises(InputIssue, match="task record cannot be read") as caught:
        agent.get_task(task.work_id)

    assert caught.value.material == "work_id"
    assert caught.value.location == task.work_id
    assert "do not create a replacement task" in caught.value.action
