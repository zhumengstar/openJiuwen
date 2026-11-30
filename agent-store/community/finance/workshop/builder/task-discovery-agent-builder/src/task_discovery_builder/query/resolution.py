"""Person-name entity recognition and conservative directory resolution."""

from __future__ import annotations

import re
from dataclasses import dataclass
from typing import Callable

from task_discovery_builder.source import AccessContext
from task_discovery_builder.source.person_authority import (
    PersonAuthority,
    PersonAuthorityUnavailable,
)

from .compiler import CONTROLLED_ACTION_TERMS
from .models import (
    AnswerEnvelope,
    EntityDecision,
    PersonalTermCandidate,
    PersonalTermInterpretation,
    QueryRequest,
    QueryStatus,
    SearchCandidate,
)
from .personal_memory import MemoryUnavailable, PersonalMemoryStore, normalize_scope


_NAME_PATTERN = re.compile(r"[\u4e00-\u9fff]{2,4}")
_PERSONAL_ALIAS = re.compile(r"[老小][\u4e00-\u9fff]")
# A saved alias must not waive confirmation for action wording in any word order.
_HIGH_RISK_ACTION = re.compile(r"(?:发送|发邮件|发给|转发|删除|审批|创建|提交|修改|撤回)")


@dataclass(frozen=True)
class MemoryResolution:
    interpretation: PersonalTermInterpretation
    effective_question: str | None


class PersonalTermResolver:
    """Interpret owner-confirmed aliases; authorization is always fresh."""

    def __init__(self, store: PersonalMemoryStore, authority: PersonAuthority) -> None:
        self.store = store
        self.authority = authority

    def interpret(
        self,
        request: QueryRequest,
        context: AccessContext,
        *,
        prior_answer: Callable[[str, AccessContext], AnswerEnvelope | None],
    ) -> MemoryResolution | None:
        scope = normalize_scope(request.personal_scope)
        choice = request.personal_choice
        if choice is not None:
            origin = prior_answer(choice.clarification_run_id, context)
            offered = origin.personal_interpretation if origin is not None else None
            error = "personal term choice is not bound to an offered query"
            if origin is None or origin.status != QueryStatus.NEEDS_INPUT:
                raise ValueError(error)
            if origin.question != request.question or offered is None:
                raise ValueError(error)
            if offered.term != choice.term or offered.scope != scope:
                raise ValueError(error)
            if choice.person_id not in {item.person_id for item in offered.candidates}:
                raise ValueError(error)
            try:
                current = self.authority.resolve(context, choice.person_id)
                authorized_ids = {
                    item.person_id for item in self.authority.candidates(context, choice.term)
                }
            except PersonAuthorityUnavailable:
                return self._blocked(choice.term, scope, "person-authority-unavailable")
            if current is None or choice.person_id not in authorized_ids:
                return self._blocked(choice.term, scope, "person-no-longer-authorized")
            return MemoryResolution(
                PersonalTermInterpretation(
                    status="current-only", term=choice.term, scope=scope,
                    label=current.label, person_id=current.person_id,
                ),
                request.question.replace(choice.term, current.name),
            )

        try:
            saved = self.store.list_active(context)
        except MemoryUnavailable:
            saved = None
        if saved is None:
            match = _PERSONAL_ALIAS.search(request.question)
            return self._blocked(match.group(0) if match else "当前问题", scope, "memory-store-unavailable")
        term = next((item.term for item in saved or () if item.term in request.question), None)
        if term is None:
            match = _PERSONAL_ALIAS.search(request.question)
            term = match.group(0) if match else None
        if term is None:
            return None
        record = next((item for item in saved if item.term == term and item.scope == scope), None)
        action_intent = bool(
            _HIGH_RISK_ACTION.search(request.question)
            or any(action_term in request.question for action_term in CONTROLLED_ACTION_TERMS)
        )
        if record is not None and not action_intent:
            try:
                current = self.authority.resolve(context, record.person_id)
            except PersonAuthorityUnavailable:
                return self._blocked(term, scope, "person-authority-unavailable")
            if current is not None:
                return MemoryResolution(
                    PersonalTermInterpretation(
                        status="remembered", term=term, scope=scope,
                        label=current.label, person_id=current.person_id,
                    ),
                    request.question.replace(term, current.name),
                )
            return self._blocked(term, scope, "person-no-longer-authorized")
        try:
            candidates = self.authority.candidates(context, term)
        except PersonAuthorityUnavailable:
            return self._blocked(term, scope, "person-authority-unavailable")
        reason = (
            "high-risk-action-requires-confirmation"
            if action_intent
            else "context-mismatch" if any(item.term == term for item in saved)
            else "personal-term-unconfirmed"
        )
        return MemoryResolution(
            PersonalTermInterpretation(
                status="needs-choice", term=term, scope=scope,
                candidates=tuple(
                    PersonalTermCandidate(person_id=item.person_id, label=item.label)
                    for item in candidates
                ),
                reason=reason,
            ),
            None,
        )

    @staticmethod
    def _blocked(term: str, scope: str, reason: str) -> MemoryResolution:
        return MemoryResolution(
            PersonalTermInterpretation(
                status="degraded", term=term, scope=scope, reason=reason,
            ),
            None,
        )


def recognized_names(candidate: SearchCandidate) -> tuple[str, ...]:
    declared = tuple(str(item) for item in candidate.attributes.get("person_names", ()))
    if declared:
        return declared
    return tuple(dict.fromkeys(_NAME_PATTERN.findall(candidate.title)))


def resolve_person(
    mention: str,
    candidates: tuple[SearchCandidate, ...],
    directory: dict[str, dict[str, str]],
) -> tuple[EntityDecision, tuple[SearchCandidate, ...]]:
    exact_docs: list[SearchCandidate] = []
    seen_names: set[str] = set()
    evidence: list[str] = []
    for candidate in candidates:
        names = recognized_names(candidate)
        seen_names.update(names)
        if mention in names:
            exact_docs.append(candidate)
            evidence.append(candidate.doc_id)
    person = directory.get(mention)
    if person and exact_docs:
        return (
            EntityDecision(
                mention=mention,
                candidates=tuple(sorted(seen_names)),
                selected_entity=person["person_id"],
                status="resolved",
                confidence=0.98,
                features={"exact_ner": True, "org": person.get("org", ""), "directory_match": True},
                evidence_ids=tuple(dict.fromkeys(evidence)),
                reason="姓名实体精确命中，并由人员目录中的机构与员工号确认；相似姓名未合并。",
            ),
            tuple(exact_docs),
        )
    return (
        EntityDecision(
            mention=mention,
            candidates=tuple(sorted(seen_names)),
            selected_entity=None,
            status="unresolved",
            confidence=0.0,
            features={"exact_ner": bool(exact_docs), "directory_match": bool(person)},
            evidence_ids=tuple(dict.fromkeys(evidence)),
            reason="缺少同时满足姓名实体精确命中与人员目录确认的唯一候选。",
        ),
        (),
    )


def select_person_mention(
    candidates: tuple[SearchCandidate, ...],
    directory: dict[str, dict[str, str]],
) -> str | None:
    """Select a directory-backed name supported by the most source kinds."""

    support: dict[str, set[str]] = {}
    for candidate in candidates:
        for name in recognized_names(candidate):
            if name in directory:
                support.setdefault(name, set()).add(candidate.source_kind)
    if not support:
        return None
    ranked = sorted(support, key=lambda name: (-len(support[name]), name))
    if len(support.get(ranked[0], set())) < 2:
        return None
    if len(ranked) > 1 and len(support.get(ranked[0], set())) == len(support.get(ranked[1], set())):
        return None
    return ranked[0]
