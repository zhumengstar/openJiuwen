from __future__ import annotations

import asyncio
import csv
import json
from dataclasses import dataclass
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest

import intent_ingestion.runtime.factory as factory_module
from intent_ingestion import IntentIngestionService
from intent_ingestion.runtime import (
    IntentIngestionAgent,
    ReActCommandInterpreter,
)
from intent_ingestion.runtime.factory import (
    ModelSettings,
    create_intent_ingestion_agent,
)
from intent_ingestion.runtime.online_agent import _success
from tests.test_identifiers import INGESTION_WORK_ID, make_test_credential


def _csv(path: Path) -> Path:
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(("intent_name", "intent_description", "layer"))
        writer.writerow(("卡业务", "银行卡相关服务", "卡业务"))
        writer.writerow(("信用卡挂失", "信用卡挂失服务", "卡业务.信用卡挂失"))
    return path


def test_one_online_agent_supports_start_query_result_continue_and_stop(
    tmp_path: Path,
) -> None:
    online = IntentIngestionAgent(IntentIngestionService(tmp_path / "state"))
    source = _csv(tmp_path / "intents.csv")

    started = asyncio.run(online.handle("开始一个新任务", [source]))
    queried = asyncio.run(online.handle("查询任务状态", data={"work_id": started.work_id}))
    result = asyncio.run(
        online.handle(
            "取得验收结果",
            data={"operation": "result", "work_id": started.work_id},
        )
    )
    continued = asyncio.run(
        online.handle(
            "继续任务",
            data={"operation": "continue", "work_id": started.work_id},
        )
    )
    stopped = asyncio.run(
        online.handle(
            "停止任务",
            data={
                "operation": "stop",
                "work_id": started.work_id,
                "reason": "用户主动结束",
            },
        )
    )

    assert started.ok and started.operation == "start"
    assert queried.ok and queried.work_id == started.work_id
    assert result.ok and result.status == "needs_review"
    assert continued.ok and continued.work_id == started.work_id
    assert stopped.ok and stopped.status == "stopped"


def test_online_review_current_requires_structured_targets(tmp_path: Path) -> None:
    online = IntentIngestionAgent(IntentIngestionService(tmp_path / "state"))
    started = asyncio.run(online.handle("开始一个新任务", [_csv(tmp_path / "i.csv")]))

    response = asyncio.run(
        online.handle(
            "查询定投计划属于业务边界文本",
            data={"operation": "review_current", "work_id": started.work_id},
        )
    )

    assert response.operation == "review_current"
    assert response.status == "input_required"
    assert response.error["material"] == "review_targets"


def test_online_review_current_keeps_requested_not_conflict_result(
    tmp_path: Path,
) -> None:
    domain = IntentIngestionService(tmp_path / "state")
    online = IntentIngestionAgent(domain)
    started = asyncio.run(online.handle("开始一个新任务", [_csv(tmp_path / "i.csv")]))
    domain.run_review_round = AsyncMock(
        return_value=SimpleNamespace(
            acceptance=SimpleNamespace(
                conclusion="not_accepted",
                run_status="completed",
            ),
            to_dict=lambda: {
                "feedback": {
                    "items": [
                        {
                            "finding_id": "semantic-target",
                            "finding_kind": "description_boundary_overlap",
                            "status": "not_conflict",
                            "affected_intents": ["卡业务", "信用卡挂失"],
                            "reason": "边界已对齐",
                        },
                        {
                            "finding_id": "semantic-other",
                            "status": "conflict",
                            "affected_intents": ["其他甲", "其他乙"],
                        },
                    ]
                }
            },
        )
    )

    response = asyncio.run(
        online.handle(
            "复核当前目录",
            data={
                "operation": "review_current",
                "work_id": started.work_id,
                "review_targets": [
                    {
                        "intent_names": ["卡业务", "信用卡挂失"],
                        "boundary_rule": "挂失动作进入信用卡挂失",
                    }
                ],
            },
        )
    )

    assert response.result["target_reviews"] == [
        {
            "finding_id": "semantic-target",
            "finding_kind": "description_boundary_overlap",
            "status": "not_conflict",
            "affected_intents": ["卡业务", "信用卡挂失"],
            "reason": "边界已对齐",
        }
    ]
    assert response.result["feedback"]["items"] == [
        {
            "finding_id": "semantic-other",
            "status": "conflict",
            "affected_intents": ["其他甲", "其他乙"],
        }
    ]


def _review_payload(statuses: tuple[str, ...]) -> dict:
    findings = [{"finding_id": f"semantic-finding-{index}", "status": status} for index, status in enumerate(statuses)]
    return {
        "semantic": {
            "candidates": [{"pair": index} for index in range(len(statuses))],
            "findings": findings,
        },
        "feedback": {"items": findings},
    }


def test_online_review_response_keeps_counts_and_only_actionable_feedback() -> None:
    response = _success(
        "continue",
        "1" * 32,
        "not_accepted",
        _review_payload(("not_conflict", "conflict", "needs_review")),
    )

    result = response.result or {}
    assert result["semantic"] == {
        "candidates": [],
        "findings": [],
        "candidate_count": 3,
        "finding_count": 3,
        "active_finding_count": 2,
    }
    assert result["feedback"]["total_count"] == 3
    assert result["feedback"]["active_count"] == 2
    assert result["feedback"]["omitted_not_conflict_count"] == 1
    assert [item["status"] for item in result["feedback"]["items"]] == [
        "conflict",
        "needs_review",
    ]


def test_online_review_response_keeps_evidence_but_compacts_suggestion() -> None:
    payload = _review_payload(("conflict",))
    payload["feedback"]["items"][0].update(
        {
            "affected_intents": ["快速交易", "快速转账"],
            "locations": ["快速交易", "快速转账"],
            "evidence": ["重复证据"],
            "reason": "边界重叠",
            "suggestion": {
                "target": ["快速交易", "快速转账"],
                "action": "重写描述",
                "rationale": "重复理由",
                "expected_effect": "消除重叠",
                "confirmation_needed": "请业务确认",
            },
        }
    )

    result = _success("continue", "1" * 32, "not_accepted", payload).result
    item = result["feedback"]["items"][0]

    assert item["affected_intents"] == ["快速交易", "快速转账"]
    assert item["locations"] == ["快速交易", "快速转账"]
    assert item["evidence"] == ["重复证据"]
    assert item["reason"] == "边界重叠"
    assert item["suggestion"] == {
        "action": "重写描述",
        "confirmation_needed": "请业务确认",
    }


@pytest.mark.parametrize("operation", ("query", "continue"))
def test_online_state_response_keeps_only_latest_compact_review_round(
    operation: str,
) -> None:
    response = _success(
        operation,
        "1" * 32,
        "active",
        {
            "task": {
                "status": "active",
                "current_input_version": 2,
                "current_baseline": 1,
            },
            "review_rounds": (
                {
                    "round_number": 1,
                    "input_version": 1,
                    "baseline": 1,
                    "result": _review_payload(("conflict",)),
                },
                {
                    "round_number": 2,
                    "input_version": 2,
                    "baseline": 1,
                    "result": _review_payload(("not_conflict", "needs_review")),
                },
            ),
        },
    )

    result = response.result or {}
    assert result["review_round_count"] == 2
    assert result["current_review_round_count"] == 1
    assert result["review_rounds"] == []
    assert result["latest_review_round"]["round_number"] == 2
    assert result["semantic"]["finding_count"] == 2
    assert [item["status"] for item in result["feedback"]["items"]] == ["needs_review"]


def test_online_query_does_not_surface_stale_review_as_current() -> None:
    response = _success(
        "query",
        "1" * 32,
        "active",
        {
            "task": {
                "status": "active",
                "current_input_version": 2,
                "current_baseline": 1,
            },
            "review_rounds": (
                {
                    "round_number": 1,
                    "input_version": 1,
                    "baseline": 1,
                    "result": _review_payload(("conflict",)),
                },
            ),
        },
    )

    result = response.result or {}
    assert result["review_round_count"] == 1
    assert result["current_review_round_count"] == 0
    assert result["review_rounds"] == []
    assert "latest_review_round" not in result
    assert "feedback" not in result


def test_online_state_response_excludes_only_current_rejected_findings() -> None:
    response = _success(
        "query",
        "1" * 32,
        "active",
        {
            "task": {
                "status": "active",
                "current_input_version": 2,
                "current_baseline": 1,
            },
            "review_rounds": (
                {
                    "round_number": 2,
                    "input_version": 2,
                    "baseline": 1,
                    "result": _review_payload(("needs_review", "needs_review", "conflict")),
                },
            ),
            "decisions": (
                {
                    "finding_id": "semantic-finding-0",
                    "decision": "reject",
                    "input_version": 2,
                    "baseline": 1,
                },
                {
                    "finding_id": "semantic-finding-1",
                    "decision": "reject",
                    "input_version": 1,
                    "baseline": 1,
                },
                {
                    "finding_id": "semantic-finding-2",
                    "decision": "confirm",
                    "input_version": 2,
                    "baseline": 1,
                },
                {
                    "finding_id": "semantic-finding-0",
                    "decision": "note",
                    "input_version": 2,
                    "baseline": 1,
                },
            ),
        },
    )

    feedback = response.result["feedback"]
    assert response.result["semantic"]["active_finding_count"] == 2
    assert feedback["active_count"] == 2
    assert feedback["resolved_by_decision_count"] == 1
    assert [item["finding_id"] for item in feedback["items"]] == [
        "semantic-finding-1",
        "semantic-finding-2",
    ]


def test_natural_language_attachment_and_structured_start_share_contract(
    tmp_path: Path,
) -> None:
    online = IntentIngestionAgent(IntentIngestionService(tmp_path / "state"))
    first = asyncio.run(online.handle("请创建任务", [{"path": str(_csv(tmp_path / "a.csv"))}]))
    second = asyncio.run(
        online.handle(
            "任意描述",
            data={
                "operation": "start",
                "intent_list": str(_csv(tmp_path / "b.csv")),
            },
        )
    )

    assert first.ok and second.ok
    assert first.operation == second.operation == "start"
    assert first.status == second.status == "created"
    assert first.work_id != second.work_id


def test_natural_language_explicit_work_id_recovers_after_process_restart(
    tmp_path: Path,
) -> None:
    storage = tmp_path / "state"
    source = _csv(tmp_path / "intents.csv")
    started = asyncio.run(
        IntentIngestionAgent(IntentIngestionService(storage)).handle(
            "开始新任务",
            [source],
            conversation_id="conversation-1",
        )
    )

    restarted = IntentIngestionAgent(IntentIngestionService(storage))
    resumed = asyncio.run(
        restarted.handle(
            f"继续修订：恢复持久化工作项 {started.work_id}",
            conversation_id="conversation-1",
        )
    )

    assert started.ok
    assert resumed.ok
    assert resumed.operation == "continue"
    assert resumed.work_id == started.work_id


def test_labelled_natural_language_finding_decision_is_persisted() -> None:
    @dataclass(frozen=True)
    class Decision:
        finding_id: str
        decision: str

        def to_dict(self) -> dict:
            return {
                "finding_id": self.finding_id,
                "decision": self.decision,
            }

    @dataclass(frozen=True)
    class Task:
        status: str

    @dataclass(frozen=True)
    class DecisionState:
        task: Task
        decisions: tuple[Decision, ...]

    domain = AsyncMock()
    domain.record_decision.return_value = DecisionState(
        Task("active"),
        (Decision("semantic-ba34591a88a96e22", "confirm"),),
    )
    online = IntentIngestionAgent(domain)
    work_id = INGESTION_WORK_ID
    message = f"继续修订/处理 work_id={work_id}：登记 finding_id=semantic-ba34591a88a96e22，decision=confirm"

    response = asyncio.run(online.handle(message))

    assert response.ok
    assert response.result is not None
    assert response.result["decision_registered"]["finding_id"] == ("semantic-ba34591a88a96e22")
    domain.record_decision.assert_awaited_once_with(
        work_id,
        decision="confirm",
        note=message,
        finding_id="semantic-ba34591a88a96e22",
    )


@pytest.mark.parametrize(
    "structured",
    (
        {"finding_id": "semantic-aaaaaaaaaaaaaaaa"},
        {"decision": "confirm"},
    ),
)
def test_partial_structured_decision_cannot_mix_with_text_fallback(
    structured: dict[str, str],
) -> None:
    domain = AsyncMock()
    online = IntentIngestionAgent(domain)
    work_id = INGESTION_WORK_ID
    response = asyncio.run(
        online.handle(
            "登记 finding_id=semantic-bbbbbbbbbbbbbbbb，decision=reject",
            data={"operation": "continue", "work_id": work_id, **structured},
        )
    )

    assert not response.ok
    assert response.error["material"] == "finding_decision"
    domain.record_decision.assert_not_awaited()


def test_unbound_structured_note_remains_valid() -> None:
    class DecisionState:
        task = SimpleNamespace(status="active")
        decisions: tuple = ()

        @staticmethod
        def to_dict() -> dict:
            return {"task": {"status": "active"}, "decisions": []}

    domain = AsyncMock()
    domain.record_decision.return_value = DecisionState()
    online = IntentIngestionAgent(domain)
    work_id = INGESTION_WORK_ID

    response = asyncio.run(
        online.handle(
            "后续再确认业务口径",
            data={"operation": "continue", "work_id": work_id, "decision": "note"},
        )
    )

    assert response.ok
    domain.record_decision.assert_awaited_once_with(
        work_id,
        decision="note",
        note="后续再确认业务口径",
        finding_id=None,
    )


def test_structured_work_id_takes_precedence_over_message_value(
    tmp_path: Path,
) -> None:
    online = IntentIngestionAgent(IntentIngestionService(tmp_path / "state"))
    first = asyncio.run(online.handle("开始新任务", [_csv(tmp_path / "a.csv")]))
    second = asyncio.run(online.handle("开始新任务", [_csv(tmp_path / "b.csv")]))

    queried = asyncio.run(
        online.handle(
            f"查询工作项 {second.work_id}",
            data={"work_id": first.work_id},
        )
    )

    assert queried.ok
    assert queried.work_id == first.work_id


def test_command_interpreter_can_supply_work_id_without_explicit_label(
    tmp_path: Path,
) -> None:
    storage = tmp_path / "state"
    started = asyncio.run(
        IntentIngestionAgent(IntentIngestionService(storage)).handle(
            "开始新任务",
            [_csv(tmp_path / "intents.csv")],
        )
    )
    interpreter = AsyncMock()
    interpreter.interpret = AsyncMock(return_value={"operation": "query", "work_id": started.work_id})
    online = IntentIngestionAgent(
        IntentIngestionService(storage),
        command_interpreter=interpreter,
    )

    queried = asyncio.run(online.handle("帮我处理那个任务"))

    assert queried.ok
    assert queried.work_id == started.work_id
    interpreter.interpret.assert_awaited_once()


def test_online_agent_recognizes_schema_marked_diagnostic_attachment(
    tmp_path: Path,
) -> None:
    online = IntentIngestionAgent(
        IntentIngestionService(tmp_path / "state"),
        allowed_material_roots=[tmp_path],
    )
    source = _csv(tmp_path / "intents.csv")
    unrelated = tmp_path / "summary.json"
    unrelated.write_text(json.dumps({"conclusion": "failed"}), encoding="utf-8")
    diagnostic = tmp_path / "diagnostic.json"
    diagnostic.write_text(
        json.dumps(
            {
                "schema": "intent-ingestion-diagnostic-evidence/v1",
                "candidates": [
                    {
                        "intent_paths": [
                            "卡业务",
                            "卡业务.信用卡挂失",
                        ],
                        "conflict_type": "layer_or_dimension_mismatch",
                        "evidence": ["人工复核发现父子边界重叠"],
                    }
                ],
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )

    response = asyncio.run(
        online.handle(
            "开始新任务：依据人工复核发现的类别重叠，修订当前目录边界",
            [diagnostic, unrelated, source],
        )
    )

    assert response.ok
    materials = (response.result or {})["materials"]
    assert "diagnostic_evidence" in materials
    assert materials["diagnostic_evidence"]["stored_reference"].endswith("/diagnostic-evidence.json")


def _diagnostic_json(path: Path, paths: list[str]) -> Path:
    path.write_text(
        json.dumps(
            {
                "schema": "intent-ingestion-diagnostic-evidence/v1",
                "candidates": [
                    {
                        "intent_paths": paths,
                        "conflict_type": "description_boundary_overlap",
                        "evidence": ["人工复核发现目录边界重叠"],
                    }
                ],
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    return path


def test_multiple_diagnostic_attachments_are_rejected(tmp_path: Path) -> None:
    """每轮只接受一份诊断证据：多份显式拒绝（评审 Minor 回归）。"""
    online = IntentIngestionAgent(
        IntentIngestionService(tmp_path / "state"),
        allowed_material_roots=[tmp_path],
    )
    source = _csv(tmp_path / "intents.csv")
    first = _diagnostic_json(tmp_path / "diagnostic-1.json", ["卡业务", "卡业务.信用卡挂失"])
    second = _diagnostic_json(tmp_path / "diagnostic-2.json", ["卡业务", "卡业务.信用卡挂失"])

    response = asyncio.run(
        online.handle(
            "开始新任务：依据人工复核发现的类别重叠，修订当前目录边界",
            [source, first, second],
        )
    )

    assert not response.ok and response.status == "input_required"
    assert response.error is not None
    assert "multiple diagnostic evidence" in response.error["reason"]


def test_keyword_operation_prioritizes_explicit_start_over_revise() -> None:
    """start 关键词前移后，含修订措辞的新任务消息不再被判为 continue。"""
    from intent_ingestion.runtime.online_agent import _keyword_operation

    assert _keyword_operation("开始新任务：请修订当前目录边界") == "start"
    assert _keyword_operation("创建任务：修订目录") == "start"
    assert _keyword_operation("继续修订当前清单") == "continue"
    assert _keyword_operation("查询任务状态") == "query"


def test_online_agent_rejects_multiple_intent_list_attachments(
    tmp_path: Path,
) -> None:
    online = IntentIngestionAgent(IntentIngestionService(tmp_path / "state"))

    response = asyncio.run(
        online.handle(
            "开始新任务",
            [_csv(tmp_path / "first.csv"), _csv(tmp_path / "second.csv")],
        )
    )

    assert not response.ok
    assert response.status == "input_required"
    assert response.error is not None
    assert response.error["material"] == "intent_list"
    assert "multiple" in response.error["reason"]


def test_missing_input_and_unknown_task_return_safe_actionable_errors(
    tmp_path: Path,
) -> None:
    online = IntentIngestionAgent(IntentIngestionService(tmp_path / "state"))

    missing = asyncio.run(online.handle("开始任务"))
    unknown = asyncio.run(
        online.handle(
            "查询任务",
            data={"work_id": "0" * 32},
        )
    )

    assert not missing.ok and missing.status == "input_required"
    assert missing.error is not None and "attach" in missing.error["action"]
    assert not unknown.ok and unknown.status == "input_required"
    assert unknown.work_id == "0" * 32
    assert "not found" in (unknown.error or {})["reason"]


def test_unexpected_error_is_sanitized(tmp_path: Path) -> None:

    class BrokenDomain:
        @staticmethod
        def resume_task(work_id):
            raise RuntimeError("secret-token=do-not-leak")

    online = IntentIngestionAgent(BrokenDomain())  # type: ignore[arg-type]
    response = asyncio.run(online.handle("查询", data={"work_id": "1" * 32}))

    assert not response.ok
    assert response.status == "integration_failed"
    assert response.error is not None
    assert response.error["reason"] == "RuntimeError"
    assert "secret-token" not in str(response.to_dict())


def test_factory_builds_a_configured_least_privilege_react_agent(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    pytest.importorskip("openjiuwen")
    from openjiuwen.core.single_agent import ReActAgent

    levels: list[int] = []

    class FakeLogger:
        @staticmethod
        def set_level(level: int) -> None:
            levels.append(level)

    monkeypatch.setattr(factory_module, "llm_logger", FakeLogger())
    monkeypatch.setattr(factory_module, "prompt_logger", FakeLogger())
    settings = ModelSettings(
        provider="openai",
        model="test-model",
        api_base="https://example.invalid/v1",
        api_key=make_test_credential("ingestion-factory"),
        verify_ssl=False,
    )
    online = create_intent_ingestion_agent(
        tmp_path / "state",
        tmp_path,
        settings,
    )

    assert isinstance(online.react_agent, ReActAgent)
    assert online.react_agent.config.sys_operation_id is None
    assert not online.react_agent.ability_manager.list()
    assert levels == [50, 50]
    assert "test-credential" not in repr(settings)


def test_react_interpreter_returns_only_supported_structured_operation() -> None:
    pytest.importorskip("openjiuwen")
    from openjiuwen.core.single_agent import ReActAgent
    from openjiuwen.core.single_agent.schema.agent_card import AgentCard

    react_agent = ReActAgent(
        AgentCard(
            name="intent-ingestion-interpreter",
            description="Interpret an ambiguous task request",
        )
    )
    react_agent.invoke = AsyncMock(  # type: ignore[method-assign]
        return_value='{"operation":"query","work_id":"' + "2" * 32 + '"}'
    )

    result = asyncio.run(ReActCommandInterpreter(react_agent).interpret("帮我看看上次那个任务"))

    assert result == {"operation": "query", "work_id": "2" * 32}
    react_agent.invoke.assert_awaited_once()
