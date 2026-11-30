from __future__ import annotations

import asyncio
import csv
import shutil
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import pytest
from test_semantic_validation import Discovery, Reviewer

from intent_ingestion import InputIssue, IntentIngestionService
from intent_ingestion.models import UserDecision
from intent_ingestion.storage import FileTaskStore


def _write_intents(path: Path, suffix: str = "") -> Path:
    rows = [
        ("卡业务", "银行卡相关服务", "卡业务"),
        ("信用卡挂失", f"信用卡挂失服务{suffix}", "卡业务.信用卡挂失"),
        ("储蓄卡挂失", "储蓄卡挂失服务", "卡业务.储蓄卡挂失"),
        ("信用卡丢失", "信用卡丢失冻结服务", "卡业务.信用卡丢失"),
    ]
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(["intent_name", "intent_description", "layer"])
        writer.writerows(rows)
    return path


def _write_principles(path: Path, second_name: str = "用户意图") -> Path:
    path.write_text(
        "| 层级 | 名称 | 定义 |\n"
        "| --- | --- | --- |\n"
        "| L1 | 业务主题 | 组织共同对象 |\n"
        f"| L2 | {second_name} | 可识别的用户目标 |\n",
        encoding="utf-8",
    )
    return path


def _agent(storage: Path) -> IntentIngestionService:
    return IntentIngestionService(
        storage,
        candidate_discovery=Discovery(),
        conflict_reviewer=Reviewer(),
    )


def test_restart_restores_versions_baselines_rounds_and_decisions(
    tmp_path: Path,
) -> None:
    storage = tmp_path / "state"
    agent = _agent(storage)
    task = agent.create_task(
        _write_intents(tmp_path / "v1.csv"),
        layer_principles=_write_principles(tmp_path / "principles-v1.md"),
    )
    asyncio.run(agent.run_review_round(task.work_id))
    feedback = asyncio.run(agent.explain_findings(task.work_id))
    asyncio.run(
        agent.record_decision(
            task.work_id,
            decision="confirm",
            finding_id=feedback.items[0].finding_id,
            note="确认当前问题",
        )
    )

    restored = _agent(storage).resume_task(task.work_id)

    assert restored.task.current_input_version == 1
    assert restored.task.current_baseline == 1
    assert len(restored.input_versions) == 1
    assert len(restored.baselines) == 1
    assert len(restored.review_rounds) == 1
    assert restored.decisions[0].finding_id == feedback.items[0].finding_id


def test_revisions_preserve_history_and_only_confirmed_changes_make_baseline(
    tmp_path: Path,
) -> None:
    storage = tmp_path / "state"
    agent = _agent(storage)
    task = agent.create_task(
        _write_intents(tmp_path / "v1.csv"),
        layer_principles=_write_principles(tmp_path / "principles-v1.md"),
    )

    state_v2 = asyncio.run(
        agent.submit_revision(
            task.work_id,
            _write_intents(tmp_path / "v2.csv", "（修订）"),
        )
    )
    assert state_v2.task.current_input_version == 2
    assert state_v2.task.current_baseline == 1
    assert [item.version for item in state_v2.input_versions] == [1, 2]
    assert len(state_v2.review_rounds) == 1
    assert (state_v2.review_rounds[-1].input_version, state_v2.review_rounds[-1].baseline) == (2, 1)

    new_principles = _write_principles(
        tmp_path / "principles-v2.md",
        "用户目标",
    )
    with pytest.raises(InputIssue, match="requires confirmation"):
        asyncio.run(
            agent.submit_revision(
                task.work_id,
                _write_intents(tmp_path / "rejected.csv", "（未确认）"),
                layer_principles=new_principles,
            )
        )

    state_v3 = asyncio.run(
        agent.submit_revision(
            task.work_id,
            _write_intents(tmp_path / "v3.csv", "（再次修订）"),
            layer_principles=new_principles,
            confirm_baseline_change=True,
        )
    )
    assert state_v3.task.current_input_version == 3
    assert state_v3.task.current_baseline == 2
    assert [item.version for item in state_v3.baselines] == [1, 2]
    assert state_v3.baselines[-1].parent_baseline == 1
    assert (state_v3.review_rounds[-1].input_version, state_v3.review_rounds[-1].baseline) == (3, 2)


def test_invalid_principles_do_not_advance_current_version_or_baseline(
    tmp_path: Path,
) -> None:
    storage = tmp_path / "state"
    agent = _agent(storage)
    task = agent.create_task(
        _write_intents(tmp_path / "v1.csv"),
        layer_principles=_write_principles(tmp_path / "principles-v1.md"),
    )
    invalid_principles = tmp_path / "invalid-principles.md"
    invalid_principles.write_text("这不是有效的层级定义表。\n", encoding="utf-8")

    with pytest.raises(InputIssue):
        asyncio.run(
            agent.submit_revision(
                task.work_id,
                _write_intents(tmp_path / "v2.csv", "（无效基线）"),
                layer_principles=invalid_principles,
                confirm_baseline_change=True,
            )
        )

    restored = agent.resume_task(task.work_id)
    assert restored.task.current_input_version == 1
    assert restored.task.current_baseline == 1
    assert [item.version for item in restored.input_versions] == [1]
    assert [item.version for item in restored.baselines] == [1]


def test_unbound_note_does_not_resolve_a_finding(tmp_path: Path) -> None:
    storage = tmp_path / "state"
    agent = _agent(storage)
    task = agent.create_task(
        _write_intents(tmp_path / "v1.csv"),
        layer_principles=_write_principles(tmp_path / "principles.md"),
    )

    state = asyncio.run(
        agent.record_decision(
            task.work_id,
            decision="note",
            note="请重点关注卡挂失边界",
        )
    )

    assert state.decisions[0].finding_id is None
    assert state.decisions[0].decision == "note"


def test_stop_preserves_state_and_blocks_new_rounds(tmp_path: Path) -> None:
    storage = tmp_path / "state"
    agent = _agent(storage)
    task = agent.create_task(
        _write_intents(tmp_path / "v1.csv"),
        layer_principles=_write_principles(tmp_path / "principles.md"),
    )
    asyncio.run(agent.check_semantic_conflicts(task.work_id))

    stopped = agent.stop_task(task.work_id, "等待业务确认")
    restored = _agent(storage).resume_task(task.work_id)

    assert stopped.task.status == restored.task.status == "stopped"
    assert restored.task.stop_reason == "等待业务确认"
    assert len(restored.input_versions) == 1
    assert len(restored.review_rounds) == 1
    with pytest.raises(InputIssue, match="stopped task"):
        asyncio.run(_agent(storage).check_semantic_conflicts(task.work_id))


def test_legacy_task_is_lazily_read_as_version_one(tmp_path: Path) -> None:
    storage = tmp_path / "state"
    agent = _agent(storage)
    task = agent.create_task(
        _write_intents(tmp_path / "v1.csv"),
        layer_principles=_write_principles(tmp_path / "principles.md"),
    )
    task_dir = storage / "tasks" / task.work_id
    shutil.rmtree(task_dir / "versions")
    shutil.rmtree(task_dir / "baselines")
    shutil.rmtree(task_dir / "rounds")

    restored = _agent(storage).resume_task(task.work_id)

    assert [item.version for item in restored.input_versions] == [1]
    assert [item.version for item in restored.baselines] == [1]
    assert restored.task.input_version_ref.endswith("versions/v001/intents.jsonl")


def test_corrupt_state_and_unknown_task_fail_without_cross_task_data(
    tmp_path: Path,
) -> None:
    storage = tmp_path / "state"
    agent = _agent(storage)
    first = agent.create_task(
        _write_intents(tmp_path / "first.csv"),
        layer_principles=_write_principles(tmp_path / "principles.md"),
    )
    second = agent.create_task(
        _write_intents(tmp_path / "second.csv", "二"),
        layer_principles=_write_principles(tmp_path / "principles-2.md"),
    )
    version_file = storage / "tasks" / first.work_id / "versions" / "v001" / "version.json"
    version_file.write_text("{broken", encoding="utf-8")

    with pytest.raises(InputIssue, match="cannot be restored") as corrupt:
        _agent(storage).resume_task(first.work_id)
    assert second.work_id not in corrupt.value.reason

    with pytest.raises(InputIssue, match="task was not found") as unknown:
        _agent(storage).resume_task("0" * 32)
    assert first.work_id not in unknown.value.reason
    assert second.work_id not in unknown.value.reason


def test_same_task_round_writes_are_serialized(tmp_path: Path) -> None:
    storage = tmp_path / "state"
    agent = _agent(storage)
    task = agent.create_task(
        _write_intents(tmp_path / "v1.csv"),
        layer_principles=_write_principles(tmp_path / "principles.md"),
    )
    store = FileTaskStore(storage)

    def add(index: int):
        return store.add_round(
            task.work_id,
            status="completed",
            result={"index": index},
            created_at=f"2026-07-30T00:00:{index:02d}+00:00",
        )

    with ThreadPoolExecutor(max_workers=8) as executor:
        rounds = list(executor.map(add, range(20)))

    assert sorted(item.round_number for item in rounds) == list(range(1, 21))
    assert len(store.resume(task.work_id).review_rounds) == 20


def test_same_task_decision_writes_are_serialized(tmp_path: Path) -> None:
    storage = tmp_path / "state"
    agent = _agent(storage)
    task = agent.create_task(
        _write_intents(tmp_path / "v1.csv"),
        layer_principles=_write_principles(tmp_path / "principles.md"),
    )
    store = FileTaskStore(storage)

    def add(index: int):
        return store.add_decision(
            task.work_id,
            UserDecision(
                f"d{index}",
                None,
                "note",
                f"note {index}",
                1,
                1,
                f"2026-07-30T00:00:{index:02d}+00:00",
            ),
        )

    with ThreadPoolExecutor(max_workers=8) as executor:
        list(executor.map(add, range(20)))

    assert len(store.resume(task.work_id).decisions) == 20
