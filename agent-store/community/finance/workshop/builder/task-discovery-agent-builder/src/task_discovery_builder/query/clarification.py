"""Opt-in clarification of missing facts; never an evidence sufficiency bypass."""

from .models import CapabilityType, QueryStatus, SearchCandidate, SubQuestion


def contextual_subject_query(
    subquestion: SubQuestion, *, policy: str | None,
    candidates: tuple[SearchCandidate, ...], next_round_number: int,
) -> SubQuestion | None:
    """One opt-in object lookup, not a new fact or an evidence-derived clue."""
    if policy != "ask_for_missing_fact" or candidates or next_round_number != 2:
        return None
    if not subquestion.kind.startswith("fact-") or subquestion.search_strategy != "direct":
        return None
    if subquestion.capability != CapabilityType.INFORMATION_RETRIEVAL:
        return None
    if not subquestion.required_predicates:
        return None
    subjects = tuple(dict.fromkeys(x.removeprefix("subject:") for x in subquestion.entities
                                  if x.startswith("subject:")))
    if not subjects or len(subjects) > 6 or any(
        not s.strip() or len(s) > 96 or any(c in s for c in ("\n", "\r", "\x00", "+"))
        for s in subjects
    ):
        return None
    if subjects == subquestion.query_groups:
        return None
    return subquestion.model_copy(update={"keywords": subjects, "query_groups": subjects})


def is_contextual_subject_query(subquestion: SubQuestion, policy: str | None) -> bool:
    """Recognize only the bounded explicit-object retry generated above."""
    probe = contextual_subject_query(
        subquestion.model_copy(update={"query_groups": ()}), policy=policy,
        candidates=(), next_round_number=2,
    )
    return probe is not None and probe.query_groups == subquestion.query_groups


def missing_fact_question(
    *, policy: str | None, status: QueryStatus, question: str,
    missing_goals: tuple[SubQuestion, ...], candidates: tuple[SearchCandidate, ...],
    blocked: bool,
) -> str | None:
    """Ask only about supported named objectives with related authorized evidence.

    Callers supply already authorized retained candidates. Empty, unrelated,
    unsupported and operationally blocked queries retain their original state.
    """
    if policy != "ask_for_missing_fact" or status != QueryStatus.INSUFFICIENT or blocked:
        return None
    if not missing_goals or not candidates:
        return None
    subjects = set()
    for candidate in candidates:
        for fact in candidate.attributes.get("claims", ()):
            if isinstance(fact, dict):
                subjects.add(str(fact.get("subject", "")))
    objectives = []
    for goal in missing_goals:
        if goal.capability not in {
            CapabilityType.INFORMATION_RETRIEVAL, CapabilityType.PERSONAL_WORK,
        } or not goal.required_predicates:
            return None
        named = tuple(x.removeprefix("subject:") for x in goal.entities if x.startswith("subject:"))
        if named:
            if not all(name in subjects for name in named):
                return None
            objectives.append(goal.objective)
        else:
            # A generic compiler objective is not a named entity. Require an
            # actual evidence subject in the original user text, not title hits.
            if not any(len(subject) > 2 and subject in question for subject in subjects):
                return None
            objectives.append(question)
    requested = "；".join(dict.fromkeys(objectives))
    return (
        f"关于“{requested}”，现有授权记录尚未提供所需信息。"
        "你能补充该项信息或提供相关记录线索吗？"
        "你的补充将作为待核验线索，不会直接当作已确认事实。"
    )
