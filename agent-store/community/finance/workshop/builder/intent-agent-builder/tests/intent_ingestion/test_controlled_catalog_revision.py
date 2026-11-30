from __future__ import annotations

import asyncio
import csv
import json
from dataclasses import replace
from pathlib import Path
from typing import Any
from uuid import uuid4

import pytest
from test_review_round import CountingDiscovery, CountingReviewer

from intent_ingestion import InputIssue, IntentIngestionService, IntentRecord
from intent_ingestion.revision import (
    STRUCTURE_FINDING_KINDS as _STRUCTURE_KINDS,
)
from intent_ingestion.revision import (
    CatalogChange,
    CatalogRevisionProposal,
)
from intent_ingestion.runtime import IntentIngestionAgent


def _catalog(path: Path) -> Path:
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(("intent_name", "intent_description", "layer"))
        writer.writerows(
            [
                ("银行业务", "银行服务", "银行业务"),
                ("卡业务", "银行卡服务", "银行业务.卡业务"),
                ("信用卡挂失", "信用卡遗失后的挂失服务", "银行业务.卡业务.信用卡挂失"),
                ("储蓄卡挂失", "储蓄卡遗失后的挂失服务", "银行业务.卡业务.储蓄卡挂失"),
            ]
        )
    return path


def _catalog_with_pair(path: Path) -> Path:
    """同名 Intent「信用卡」同时位于根路径与子路径（冲突对场景）。"""
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(("intent_name", "intent_description", "layer"))
        writer.writerows(
            [
                ("银行业务", "银行服务", "银行业务"),
                ("卡业务", "银行卡服务", "银行业务.卡业务"),
                ("信用卡", "信用卡业务域入口", "信用卡"),
                ("信用卡", "信用卡管理菜单", "信用卡.信用卡"),
                ("信用卡挂失", "信用卡遗失后的挂失服务", "银行业务.卡业务.信用卡挂失"),
                ("储蓄卡挂失", "储蓄卡遗失后的挂失服务", "银行业务.卡业务.储蓄卡挂失"),
            ]
        )
    return path


class PairReviser:
    """只重命名 findings[0] 证据行；另一条同名 finding 预期被隐式消除。"""

    def __init__(self) -> None:
        self.calls = 0

    async def propose(self, intents, findings, *, source_version, source_baseline):
        self.calls += 1
        target = next(item for item in intents if item.layer == findings[0].locations[0])
        change = CatalogChange(
            finding_id=findings[0].finding_id,
            action="replace",
            reason="同名行改名消歧",
            before=target,
            after=replace(target, intent_name="信用卡服务"),
        )
        return CatalogRevisionProposal(
            proposal_id=uuid4().hex,
            source_version=source_version,
            source_baseline=source_baseline,
            changes=(change,),
            created_at="2026-08-27T00:00:00+00:00",
        )


def _catalog_with_pair_and_deep(path: Path) -> Path:
    """同名 Intent 冲突对 + 一条路径超深行：三条结构性 finding。"""
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(("intent_name", "intent_description", "layer"))
        writer.writerows(
            [
                ("银行业务", "银行服务", "银行业务"),
                ("卡业务", "银行卡服务", "银行业务.卡业务"),
                ("信用卡", "信用卡业务域入口", "信用卡"),
                ("信用卡", "信用卡管理菜单", "信用卡.信用卡"),
                ("信用卡分期", "信用卡分期业务", "信用卡.信用卡.信用卡.分期"),
                ("信用卡挂失", "信用卡遗失后的挂失服务", "银行业务.卡业务.信用卡挂失"),
                ("储蓄卡挂失", "储蓄卡遗失后的挂失服务", "银行业务.卡业务.储蓄卡挂失"),
            ]
        )
    return path


class PairOnlyReviser:
    """只重命名同名对其中一行，省略路径超深 finding 的 change。"""

    def __init__(self) -> None:
        self.calls = 0

    async def propose(self, intents, findings, *, source_version, source_baseline):
        self.calls += 1
        pair = next(item for item in findings if item.finding_kind == "same_intent_multiple_paths")
        target = next(item for item in intents if item.layer == pair.locations[0])
        change = CatalogChange(
            finding_id=pair.finding_id,
            action="replace",
            reason="同名行改名消歧；路径超深行本轮不改",
            before=target,
            after=replace(target, intent_name="信用卡服务"),
        )
        return CatalogRevisionProposal(
            proposal_id=uuid4().hex,
            source_version=source_version,
            source_baseline=source_baseline,
            changes=(change,),
            created_at="2026-08-27T00:00:00+00:00",
        )


def _diagnostic(path: Path) -> Path:
    path.write_text(
        json.dumps(
            {
                "schema": "intent-ingestion-diagnostic-evidence/v1",
                "candidates": [
                    {
                        "intent_paths": [
                            "银行业务.卡业务.信用卡挂失",
                            "银行业务.卡业务.储蓄卡挂失",
                        ],
                        "conflict_type": "description_boundary_overlap",
                        "evidence": ["两类挂失边界需要复核"],
                    }
                ],
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    return path


class Reviser:
    def __init__(
        self,
        *,
        outside_finding: bool = False,
        no_effect: bool = False,
        stale: bool = False,
        remove: bool = False,
        duplicate_target: bool = False,
        before_mismatch: bool = False,
        invalid_structure: bool = False,
        provider_failure: bool = False,
        provider_timeout: bool = False,
    ) -> None:
        self.calls = 0
        self.findings = ()
        self.outside_finding = outside_finding
        self.no_effect = no_effect
        self.stale = stale
        self.remove = remove
        self.duplicate_target = duplicate_target
        self.before_mismatch = before_mismatch
        self.invalid_structure = invalid_structure
        self.provider_failure = provider_failure
        self.provider_timeout = provider_timeout

    async def propose(
        self,
        intents,
        findings,
        *,
        source_version,
        source_baseline,
    ):
        self.calls += 1
        self.findings = tuple(findings)
        if self.provider_timeout:
            raise TimeoutError("provider request timed out with private details")
        if self.provider_failure:
            raise ValueError("revision provider did not return a structured proposal")
        target_layer = (
            max(findings[0].locations, key=lambda item: item.count(".")) if self.remove else findings[0].locations[0]
        )
        target = intents[0] if self.outside_finding else next(item for item in intents if item.layer == target_layer)
        before = replace(target, intent_description="不存在的旧描述") if self.before_mismatch else target
        after = (
            target
            if self.no_effect
            else replace(
                target,
                intent_description=target.intent_description + "；明确排除另一卡种",
            )
        )
        if self.invalid_structure:
            after = replace(
                after,
                layer="银行业务.不存在的父级.信用卡挂失",
            )
        change = CatalogChange(
            finding_id=findings[0].finding_id,
            action="remove" if self.remove else "replace",
            reason="根据已确认边界补充排除范围",
            before=before,
            after=None if self.remove else after,
        )
        return CatalogRevisionProposal(
            proposal_id=uuid4().hex,
            source_version=source_version - 1 if self.stale else source_version,
            source_baseline=source_baseline,
            changes=(change, change) if self.duplicate_target else (change,),
            created_at="2026-08-26T00:00:00+00:00",
        )


def _service(storage: Path, reviser: Reviser) -> IntentIngestionService:
    return IntentIngestionService(
        storage,
        candidate_discovery=CountingDiscovery(),
        conflict_reviewer=CountingReviewer(),
        catalog_reviser=reviser,
    )


def _revision_audits(storage: Path, work_id: str) -> list[dict[str, Any]]:
    revision_dir = storage / "tasks" / work_id / "revisions"
    return [json.loads(path.read_text(encoding="utf-8")) for path in sorted(revision_dir.glob("*.json"))]


async def _review_and_confirm(service: IntentIngestionService, work_id: str) -> str:
    review = await service.run_review_round(work_id)
    finding_id = review.feedback.items[0].finding_id
    await service.record_decision(
        work_id,
        finding_id=finding_id,
        decision="confirm",
        note="确认该目录边界问题成立",
    )
    return finding_id


def test_resolved_pair_dependent_allows_single_change_revision(
    tmp_path: Path,
) -> None:
    """同名冲突对：一条 change 消除两 finding 时，守卫放行并收敛出正式版本。"""
    reviser = PairReviser()
    service = _service(tmp_path / "state", reviser)
    task = service.create_task(_catalog_with_pair(tmp_path / "catalog.csv"))
    review = asyncio.run(service.run_review_round(task.work_id))
    structure_ids = [item.finding_id for item in review.feedback.items if item.finding_kind in _STRUCTURE_KINDS]
    assert len(structure_ids) == 2
    for finding_id in structure_ids:
        asyncio.run(
            service.record_decision(
                task.work_id,
                finding_id=finding_id,
                decision="confirm",
                note="同名行改名消歧",
            )
        )

    result = asyncio.run(service.revise_confirmed_findings(task.work_id))
    state = service.resume_task(task.work_id)

    assert reviser.calls == 1
    assert result.review.task.current_input_version == 2
    assert state.input_versions[-1].parent_version == 1
    audits = _revision_audits(tmp_path / "state", task.work_id)
    assert len(audits) == 1
    assert audits[0]["status"] == "accepted"
    names = [item.intent_name for item in service.store.get_intents(task.work_id)]
    assert names.count("信用卡服务") == 1
    assert names.count("信用卡") == 1


def test_unresolved_structural_dependent_fails_service_recheck(
    tmp_path: Path,
) -> None:
    """省略的结构族 dependent 未真消除时，service 结构复验必须拒绝： 版本不推进、审计 rejected。"""

    reviser = PairOnlyReviser()
    service = _service(tmp_path / "state", reviser)
    task = service.create_task(_catalog_with_pair_and_deep(tmp_path / "catalog.csv"))
    review = asyncio.run(service.run_review_round(task.work_id))
    structure_ids = [item.finding_id for item in review.feedback.items if item.finding_kind in _STRUCTURE_KINDS]
    # 同名对 2 条 + 4 层路径行的 path_too_deep / missing_parent 各 1 条
    assert len(structure_ids) == 4
    for finding_id in structure_ids:
        asyncio.run(
            service.record_decision(
                task.work_id,
                finding_id=finding_id,
                decision="confirm",
                note="确认结构性问题",
            )
        )

    with pytest.raises(InputIssue, match="structure rules"):
        asyncio.run(service.revise_confirmed_findings(task.work_id))

    state = service.resume_task(task.work_id)
    assert state.task.current_input_version == 1
    audits = _revision_audits(tmp_path / "state", task.work_id)
    assert len(audits) == 1
    assert audits[0]["status"] == "rejected"
    assert "Layer structure rules" in audits[0]["failure_reason"]


def test_confirmed_finding_creates_audited_version_and_rechecks(tmp_path: Path) -> None:
    reviser = Reviser()
    service = _service(tmp_path / "state", reviser)
    task = service.create_task(_catalog(tmp_path / "catalog.csv"))
    finding_id = asyncio.run(_review_and_confirm(service, task.work_id))
    original = service.store.get_intents(task.work_id)

    result = asyncio.run(service.revise_confirmed_findings(task.work_id))
    state = service.resume_task(task.work_id)

    assert reviser.calls == 1
    assert result.proposal.changes[0].finding_id == finding_id
    assert result.review.task.current_input_version == 2
    assert result.review.acceptance.input_version == 2
    assert state.input_versions[-1].parent_version == 1
    assert service.store.get_intents(task.work_id) != original
    audits = _revision_audits(tmp_path / "state", task.work_id)
    assert len(audits) == 1
    assert audits[0]["status"] == "accepted"
    assert audits[0]["failure_reason"] == ""
    proposal = audits[0]["proposal"]
    assert isinstance(proposal, dict)
    assert proposal["proposal_id"] == result.proposal.proposal_id
    first_version = tmp_path / "state" / "tasks" / task.work_id / "intents.jsonl"
    assert "明确排除另一卡种" not in first_version.read_text(encoding="utf-8")


def test_confirmed_decision_note_reaches_catalog_reviser(tmp_path: Path) -> None:
    reviser = Reviser()
    service = _service(tmp_path / "state", reviser)
    task = service.create_task(_catalog(tmp_path / "catalog.csv"))
    review = asyncio.run(service.run_review_round(task.work_id))
    finding_id = review.feedback.items[0].finding_id
    note = "两个 Intent 都保留并双边改写；信用卡与储蓄卡边界分别明确"
    asyncio.run(
        service.record_decision(
            task.work_id,
            finding_id=finding_id,
            decision="confirm",
            note=note,
        )
    )

    asyncio.run(service.revise_confirmed_findings(task.work_id))

    assert reviser.findings
    assert f"Confirmed user decision: {note}" in reviser.findings[0].evidence


def test_bound_note_does_not_override_confirmation_for_revision(tmp_path: Path) -> None:
    reviser = Reviser()
    service = _service(tmp_path / "state", reviser)
    task = service.create_task(_catalog(tmp_path / "catalog.csv"))
    finding_id = asyncio.run(_review_and_confirm(service, task.work_id))
    asyncio.run(
        service.record_decision(
            task.work_id,
            finding_id=finding_id,
            decision="note",
            note="历史数据中的绑定备注",
        )
    )

    result = asyncio.run(service.revise_confirmed_findings(task.work_id))

    assert reviser.calls == 1
    assert result.proposal.changes[0].finding_id == finding_id
    assert result.review.task.current_input_version == 2


def test_unconfirmed_finding_does_not_call_reviser_or_advance(tmp_path: Path) -> None:
    reviser = Reviser()
    service = _service(tmp_path / "state", reviser)
    task = service.create_task(_catalog(tmp_path / "catalog.csv"))
    asyncio.run(service.run_review_round(task.work_id))

    with pytest.raises(InputIssue, match="requires current confirmed findings"):
        asyncio.run(service.revise_confirmed_findings(task.work_id))

    assert reviser.calls == 0
    assert service.get_task(task.work_id).current_input_version == 1


def test_out_of_finding_change_is_rejected_before_version_advance(
    tmp_path: Path,
) -> None:
    service = _service(tmp_path / "state", Reviser(outside_finding=True))
    task = service.create_task(_catalog(tmp_path / "catalog.csv"))
    asyncio.run(_review_and_confirm(service, task.work_id))

    with pytest.raises(InputIssue, match="outside the finding evidence"):
        asyncio.run(service.revise_confirmed_findings(task.work_id))

    assert service.get_task(task.work_id).current_input_version == 1
    audits = _revision_audits(tmp_path / "state", task.work_id)
    assert len(audits) == 1
    assert audits[0]["status"] == "rejected"
    assert "outside the finding evidence" in audits[0]["failure_reason"]
    proposal = audits[0]["proposal"]
    assert isinstance(proposal, dict)
    change = proposal["changes"][0]
    assert change["before"]["layer"]
    assert change["after"]["layer"]


def test_confirmed_duplicate_can_remove_one_supported_intent(tmp_path: Path) -> None:
    service = _service(tmp_path / "state", Reviser(remove=True))
    task = service.create_task(_catalog(tmp_path / "catalog.csv"))
    asyncio.run(_review_and_confirm(service, task.work_id))

    result = asyncio.run(service.revise_confirmed_findings(task.work_id))

    assert result.proposal.changes[0].action == "remove"
    assert result.review.task.current_input_version == 2
    assert result.review.task.completeness_summary["row_count"] == 3


@pytest.mark.parametrize(
    ("reviser", "message"),
    [
        (Reviser(no_effect=True), "has no effect"),
        (Reviser(stale=True), "stale task snapshot"),
        (Reviser(duplicate_target=True), "more than once"),
        (Reviser(before_mismatch=True), "does not match current catalog"),
        (Reviser(invalid_structure=True), "fails the Layer structure rules"),
    ],
)
def test_invalid_proposal_does_not_advance_current_version(
    tmp_path: Path,
    reviser: Reviser,
    message: str,
) -> None:
    service = _service(tmp_path / "state", reviser)
    task = service.create_task(_catalog(tmp_path / "catalog.csv"))
    asyncio.run(_review_and_confirm(service, task.work_id))

    with pytest.raises(InputIssue, match=message):
        asyncio.run(service.revise_confirmed_findings(task.work_id))

    assert service.get_task(task.work_id).current_input_version == 1
    audits = _revision_audits(tmp_path / "state", task.work_id)
    assert len(audits) == 1
    assert audits[0]["status"] == "rejected"
    assert message in audits[0]["failure_reason"]
    assert audits[0]["proposal"] is not None


def test_provider_failure_is_audited_without_advancing_version(tmp_path: Path) -> None:
    service = _service(tmp_path / "state", Reviser(provider_failure=True))
    task = service.create_task(_catalog(tmp_path / "catalog.csv"))
    finding_id = asyncio.run(_review_and_confirm(service, task.work_id))

    with pytest.raises(InputIssue, match="did not return a structured proposal"):
        asyncio.run(service.revise_confirmed_findings(task.work_id))

    assert service.get_task(task.work_id).current_input_version == 1
    audits = _revision_audits(tmp_path / "state", task.work_id)
    assert len(audits) == 1
    assert audits[0]["status"] == "failed"
    assert audits[0]["proposal"] is None
    assert audits[0]["finding_ids"] == [finding_id]
    assert "did not return a structured proposal" in audits[0]["failure_reason"]


def test_provider_exception_is_safely_audited_and_preserved(tmp_path: Path) -> None:
    service = _service(tmp_path / "state", Reviser(provider_timeout=True))
    task = service.create_task(_catalog(tmp_path / "catalog.csv"))
    asyncio.run(_review_and_confirm(service, task.work_id))

    with pytest.raises(TimeoutError, match="private details"):
        asyncio.run(service.revise_confirmed_findings(task.work_id))

    assert service.get_task(task.work_id).current_input_version == 1
    audits = _revision_audits(tmp_path / "state", task.work_id)
    assert len(audits) == 1
    assert audits[0]["status"] == "failed"
    assert audits[0]["failure_reason"] == "revision provider failed with TimeoutError"
    assert "private details" not in audits[0]["failure_reason"]


def test_invalid_current_review_material_does_not_advance_revision(
    tmp_path: Path,
) -> None:
    service = _service(tmp_path / "state", Reviser())
    task = service.create_task(
        _catalog(tmp_path / "catalog.csv"),
        diagnostic_evidence=_diagnostic(tmp_path / "diagnostic.json"),
    )
    asyncio.run(_review_and_confirm(service, task.work_id))
    stored_diagnostic = tmp_path / "state" / "tasks" / task.work_id / "materials" / "diagnostic-evidence.json"
    stored_diagnostic.write_text(
        json.dumps({"schema": "evaluation-report/v1"}),
        encoding="utf-8",
    )

    with pytest.raises(
        InputIssue,
        match="schema must be intent-ingestion-diagnostic-evidence/v1",
    ):
        asyncio.run(service.revise_confirmed_findings(task.work_id))

    assert service.get_task(task.work_id).current_input_version == 1
    audits = _revision_audits(tmp_path / "state", task.work_id)
    assert len(audits) == 1
    assert audits[0]["status"] == "rejected"
    assert "schema must be intent-ingestion-diagnostic-evidence/v1" in audits[0]["failure_reason"]


def test_store_rejects_revision_when_expected_parent_has_advanced(
    tmp_path: Path,
) -> None:
    service = _service(tmp_path / "state", Reviser())
    task = service.create_task(_catalog(tmp_path / "catalog.csv"))
    original = service.store.get_intents(task.work_id)
    materials = {name: dict(details) for name, details in task.materials.items()}
    service.store.add_revision(
        task,
        original,
        materials=materials,
        optional_materials={},
        baseline_changed=False,
        updated_at="2026-08-26T00:00:00+00:00",
    )

    with pytest.raises(InputIssue, match="stale task snapshot"):
        service.store.add_revision(
            task,
            original,
            materials=materials,
            optional_materials={},
            baseline_changed=False,
            updated_at="2026-08-26T00:00:01+00:00",
            expected_input_version=1,
            expected_baseline=1,
        )

    assert service.get_task(task.work_id).current_input_version == 2


def test_revision_proposal_rejects_unsafe_file_identifier() -> None:
    intent = IntentRecord("信用卡挂失", "修改前", "银行业务.卡业务.信用卡挂失")
    before = CatalogChange(
        finding_id="finding-1",
        action="replace",
        reason="修订边界",
        before=intent,
        after=replace(intent, intent_description="修改后"),
    )

    with pytest.raises(ValueError, match="32 lowercase hex"):
        CatalogRevisionProposal(
            proposal_id="../outside",
            source_version=1,
            source_baseline=1,
            changes=(before,),
            created_at="2026-08-26T00:00:00+00:00",
        )


def test_online_revise_returns_proposal_and_compact_review(tmp_path: Path) -> None:
    service = _service(tmp_path / "state", Reviser())
    task = service.create_task(_catalog(tmp_path / "catalog.csv"))
    asyncio.run(_review_and_confirm(service, task.work_id))
    online = IntentIngestionAgent(service)

    response = asyncio.run(
        online.handle(
            "自动修订目录",
            data={"work_id": task.work_id},
        )
    )

    assert response.ok and response.operation == "revise"
    assert response.result is not None
    assert response.result["proposal"]["source_version"] == 1
    assert response.result["review"]["task"]["current_input_version"] == 2
    assert response.result["review"]["semantic"]["candidates"] == []
    assert response.result["current_input_version"] == 2
    assert response.result["acceptance_conclusion"] == "not_accepted"
    assert response.result["active_findings"]
    assert response.result["active_findings"][0]["finding_id"]
    assert str(tmp_path) not in json.dumps(response.result, ensure_ascii=False)
