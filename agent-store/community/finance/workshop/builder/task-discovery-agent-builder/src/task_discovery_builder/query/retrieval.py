"""Auditable, bounded parallel multi-provider retrieval funnel."""

from __future__ import annotations

import time
from collections.abc import Callable
from concurrent.futures import FIRST_COMPLETED, Future, ThreadPoolExecutor, wait
from dataclasses import dataclass
from datetime import datetime

from task_discovery_builder.source import AccessContext
from task_discovery_builder.source.models import RetrievalStageReceipt

from .models import CandidateAccounting, SearchAttempt, SearchCandidate, SubQuestion
from .providers import ProviderRegistry, ProviderUnavailable, QueryProvider
from .ranking import deduplicate, filter_and_rank
from .routing import query_terms


QUERY_GROUPS = {
    "person-identity": ("大模型 + 首席专家", "大模型 + 专家任命", "首席专家 + 聘任"),
}


def _published_epoch(candidate: SearchCandidate) -> float | None:
    value = candidate.attributes.get("published_at")
    if not isinstance(value, str):
        return None
    try:
        published = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return None
    return published.timestamp() if published.tzinfo is not None else None


def _rank_latest_news(
    candidates: tuple[SearchCandidate, ...] | list[SearchCandidate],
    keywords: tuple[str, ...],
    *,
    limit: int,
) -> tuple[list[SearchCandidate], int, int]:
    """Keep the newest duplicate, then filter relevance before the final top-K."""
    dated = []
    for candidate in candidates:
        epoch = _published_epoch(candidate)
        if epoch is not None:
            dated.append((epoch, candidate))
    dated.sort(key=lambda pair: (-pair[0], pair[1].doc_id, pair[1].provider))
    originals = {candidate.doc_id: candidate for _, candidate in reversed(dated)}
    epochs = {candidate.doc_id: epoch for epoch, candidate in reversed(dated)}
    # Equal temporary scores make deduplicate retain the first (newest) record.
    unique, doc_count, near_count = deduplicate(
        [candidate.model_copy(update={"score": 0.0}) for _, candidate in dated]
    )
    ranked = filter_and_rank(
        [originals[candidate.doc_id] for candidate in unique],
        keywords,
        limit=len(unique),
    )
    ranked.sort(
        key=lambda candidate: (
            -epochs[candidate.doc_id], candidate.doc_id, candidate.provider
        )
    )
    return ranked[:limit], doc_count, near_count


def _latest_news_requested(subquestion: SubQuestion) -> bool:
    return (
        subquestion.kind == "news"
        and "news.sort_mode=published_at_desc" in subquestion.time_constraints
    )


def _explicit_linked_groups(subquestion: SubQuestion) -> bool:
    return subquestion.search_strategy == "evidence-linked" and bool(subquestion.query_groups)


def _rank_linked_groups(
    candidates: list[SearchCandidate], groups: tuple[str, ...], *, limit: int,
) -> list[SearchCandidate]:
    """Score OR alternatives independently, preserving each group's conjunction."""
    best: dict[str, SearchCandidate] = {}
    for group in groups:
        terms = tuple(dict.fromkeys(term.strip() for term in group.split("+") if term.strip()))
        if not terms:
            continue
        matched = []
        for candidate in candidates:
            text = " ".join((candidate.title, candidate.summary, *(
                str(term) for term in candidate.attributes.get("search_terms", ())
            )))
            if all(term in text for term in terms):
                matched.append(candidate)
        for candidate in filter_and_rank(matched, terms, limit=len(matched)):
            previous = best.get(candidate.doc_id)
            if previous is None or candidate.score > previous.score:
                best[candidate.doc_id] = candidate
    return sorted(
        best.values(), key=lambda item: (-item.score, item.observed_at or "", item.doc_id),
    )[:limit]


def query_groups(subquestion: SubQuestion) -> tuple[str, ...]:
    if subquestion.query_groups:
        return subquestion.query_groups
    if subquestion.kind == "public-activity":
        person, *actions = subquestion.keywords
        return tuple(f"{person} + {action}" for action in actions)
    if subquestion.kind == "person-identity" and not any(
        term in "".join(subquestion.keywords)
        for term in ("首席", "专家", "大模型", "任命", "聘任")
    ):
        return tuple(subquestion.keywords[:6]) or (subquestion.objective,)
    if subquestion.kind == "tenure" and subquestion.keywords[0] != "首席大模型专家":
        person = subquestion.keywords[0]
        return (f"{person} + 聘任", f"{person} + 任期")
    if subquestion.kind == "tenure":
        return ("首席大模型专家 + 任期", "首席专家 + 聘任期限")
    if subquestion.kind == "work-search":
        terms = query_terms(subquestion)
        return tuple(terms[:6]) or (" + ".join(subquestion.keywords),)
    if subquestion.kind in {
        "logistics",
        "engineering",
        "personal-plan",
        "joint-review",
        "general",
    }:
        return tuple(subquestion.keywords[:6]) or (subquestion.objective,)
    return QUERY_GROUPS.get(subquestion.kind, (" + ".join(subquestion.keywords),))


@dataclass(frozen=True)
class _SourceOutcome:
    source: str
    attempt: SearchAttempt
    candidates: tuple[SearchCandidate, ...]
    unavailable: bool


class RetrievalEngine:
    def __init__(
        self,
        registry: ProviderRegistry,
        *,
        per_group_limit: int = 10,
        max_workers: int = 8,
    ) -> None:
        self.registry = registry
        self.per_group_limit = per_group_limit
        self.max_workers = max(1, max_workers)

    def retrieve(
        self,
        subquestion: SubQuestion,
        context: AccessContext,
        *,
        selected_sources: tuple[str, ...] | None = None,
        round_number: int = 1,
        deadline_ms: int = 3000,
        candidate_budget: int | None = None,
        is_cancelled: Callable[[], bool] | None = None,
    ) -> tuple[tuple[SearchAttempt, ...], tuple[SearchCandidate, ...], tuple[str, ...]]:
        sources = (
            subquestion.allowed_sources
            if selected_sources is None
            else selected_sources
        )
        groups = query_groups(subquestion)
        total_group_calls = len(sources) * len(groups)
        available_candidates = (
            self.per_group_limit * total_group_calls
            if candidate_budget is None
            else max(0, candidate_budget)
        )
        base_limit, extra_limits = (
            divmod(available_candidates, total_group_calls)
            if total_group_calls
            else (0, 0)
        )
        group_limits: dict[str, tuple[int, ...]] = {}
        slot = 0
        for source in sources:
            limits = []
            for _ in groups:
                limit = min(
                    self.per_group_limit,
                    base_limit + (1 if slot < extra_limits else 0),
                )
                limits.append(limit)
                slot += 1
            group_limits[source] = tuple(limits)
        outcomes: dict[str, _SourceOutcome] = {}
        unavailable: set[str] = set()
        executor = ThreadPoolExecutor(
            max_workers=min(self.max_workers, max(1, len(sources))),
            thread_name_prefix="task-discovery-source",
        )
        futures: dict[Future[_SourceOutcome], str] = {}
        try:
            for source in sources:
                if is_cancelled and is_cancelled():
                    break
                provider = self.registry.for_source(source)
                if provider is None:
                    unavailable.add(source)
                    continue
                futures[
                    executor.submit(
                        self._retrieve_source,
                        provider,
                        source,
                        subquestion,
                        groups,
                        group_limits[source],
                        context,
                        round_number,
                        deadline_ms,
                        is_cancelled,
                    )
                ] = source
            pending = set(futures)
            deadline_at = time.perf_counter() + (deadline_ms / 1000)
            while pending and not (is_cancelled and is_cancelled()):
                remaining = deadline_at - time.perf_counter()
                if remaining <= 0:
                    break
                done, pending = wait(
                    pending,
                    timeout=min(0.05, remaining),
                    return_when=FIRST_COMPLETED,
                )
                for future in done:
                    source = futures[future]
                    try:
                        outcome = future.result()
                    except Exception:
                        unavailable.add(source)
                        outcome = self._failed_outcome(
                            source,
                            subquestion,
                            round_number,
                            "provider-error",
                        )
                    outcomes[source] = outcome
                    if outcome.unavailable:
                        unavailable.add(source)
            for future in pending:
                source = futures[future]
                future.cancel()
                cancelled = bool(is_cancelled and is_cancelled())
                if not cancelled:
                    unavailable.add(source)
                outcomes[source] = self._failed_outcome(
                    source,
                    subquestion,
                    round_number,
                    "cancellation-requested" if cancelled else "deadline-exceeded",
                    status="cancelled" if cancelled else "timeout",
                    unavailable=not cancelled,
                )
        finally:
            executor.shutdown(wait=False, cancel_futures=True)

        ordered = tuple(outcomes[source] for source in sources if source in outcomes)
        combined = tuple(candidate for item in ordered for candidate in item.candidates)
        if _latest_news_requested(subquestion):
            retained, _, _ = _rank_latest_news(
                combined, query_terms(subquestion), limit=20
            )
        else:
            fused, _, _ = deduplicate(combined)
            if _explicit_linked_groups(subquestion):
                # Source outcomes were validated against the actual OR groups.
                # Do not dilute or inflate those scores by scoring a second time.
                retained = sorted(
                    fused, key=lambda item: (-item.score, item.observed_at or "", item.doc_id),
                )[:20]
            else:
                retained = filter_and_rank(fused, query_terms(subquestion), limit=20)
        return (
            tuple(item.attempt for item in ordered),
            tuple(retained),
            tuple(sorted(unavailable)),
        )

    def _retrieve_source(
        self,
        provider: QueryProvider,
        source: str,
        subquestion: SubQuestion,
        groups: tuple[str, ...],
        group_limits: tuple[int, ...],
        context: AccessContext,
        round_number: int,
        deadline_ms: int,
        is_cancelled: Callable[[], bool] | None,
    ) -> _SourceOutcome:
        started = time.perf_counter()
        raw: list[SearchCandidate] = []
        receipt_ids: list[str] = []
        retrieval_stages: list[RetrievalStageReceipt] = []
        status = "complete"
        reason_code = "ok"
        unavailable = False
        deadline_at = started + (deadline_ms / 1000)
        try:
            for index, (group, group_limit) in enumerate(
                zip(groups, group_limits, strict=True),
                start=1,
            ):
                if is_cancelled and is_cancelled():
                    status = "cancelled"
                    reason_code = "cancellation-requested"
                    break
                if group_limit <= 0:
                    continue
                remaining_ms = int((deadline_at - time.perf_counter()) * 1000)
                if remaining_ms < 500:
                    status = "timeout"
                    reason_code = "deadline-exceeded"
                    unavailable = True
                    break
                attempt_key = (
                    f"{context.tenant_id}:{context.principal_id}:{context.request_id}:"
                    f"{subquestion.subquestion_id}:{round_number}:{source}:{index}"
                )
                candidates, receipt = provider.query_authorized(
                    subquestion,
                    group,
                    context,
                    group_limit,
                    round_id=f"{subquestion.subquestion_id}:round-{round_number}",
                    attempt_key=attempt_key,
                    deadline_ms=remaining_ms,
                )
                receipt_ids.append(receipt.receipt_id)
                retrieval_stages.extend(receipt.retrieval_stages)
                if receipt.status in {"degraded", "timeout", "cancelled", "blocked", "denied"}:
                    status = receipt.status
                    reason_code = receipt.reason_code
                    unavailable = receipt.status in {"degraded", "timeout", "blocked"}
                    break
                raw.extend(candidates[:group_limit])
        except ProviderUnavailable:
            status = "degraded"
            reason_code = "source-unavailable"
            unavailable = True
        if _latest_news_requested(subquestion):
            ranked, doc_count, near_count = _rank_latest_news(
                raw, query_terms(subquestion), limit=self.per_group_limit
            )
        else:
            unique, doc_count, near_count = deduplicate(raw)
            if _explicit_linked_groups(subquestion):
                executed_groups = tuple(
                    group for group, group_limit in zip(groups, group_limits, strict=True)
                    if group_limit > 0
                )
                ranked = _rank_linked_groups(unique, executed_groups, limit=self.per_group_limit)
            else:
                ranked = filter_and_rank(
                    unique, query_terms(subquestion), limit=self.per_group_limit,
                )
        accounting = CandidateAccounting(
            authorized_recalled=len(raw),
            docid_unique=doc_count,
            near_duplicate_unique=near_count,
            relevance_retained=len(ranked),
            fused=len(ranked),
            adopted=0,
        )
        attempt = SearchAttempt(
            attempt_id=f"{subquestion.subquestion_id}:round-{round_number}:{source}",
            subquestion_id=subquestion.subquestion_id,
            provider=provider.name,
            source_kind=source,
            connector_id=provider.capability.connector_id,
            query_groups=tuple(
                group
                for group, group_limit in zip(groups, group_limits, strict=True)
                if group_limit > 0
            ),
            status=status,
            accounting=accounting,
            elapsed_ms=max(0, int((time.perf_counter() - started) * 1000)),
            capability_note=(
                "来源不可用或未完成；系统不会把它解释为零结果"
                if unavailable
                else None
            ),
            round_id=f"{subquestion.subquestion_id}:round-{round_number}",
            receipt_id="+".join(receipt_ids) or None,
            connection_level=provider.capability.connection_level.value,
            reason_code=reason_code,
            retrieval_stages=tuple(retrieval_stages),
        )
        return _SourceOutcome(source, attempt, tuple(ranked), unavailable)

    def _failed_outcome(
        self,
        source: str,
        subquestion: SubQuestion,
        round_number: int,
        reason_code: str,
        *,
        status: str = "degraded",
        unavailable: bool = True,
    ) -> _SourceOutcome:
        provider = self.registry.for_source(source)
        return _SourceOutcome(
            source,
            SearchAttempt(
                attempt_id=f"{subquestion.subquestion_id}:round-{round_number}:{source}",
                subquestion_id=subquestion.subquestion_id,
                provider=provider.name if provider else source,
                source_kind=source,
                connector_id=(provider.capability.connector_id if provider else source),
                query_groups=query_groups(subquestion),
                status=status,
                accounting=CandidateAccounting(),
                capability_note="来源未完成；系统不会把它解释为零结果",
                round_id=f"{subquestion.subquestion_id}:round-{round_number}",
                connection_level=(
                    provider.capability.connection_level.value
                    if provider
                    else "reference"
                ),
                reason_code=reason_code,
            ),
            (),
            unavailable,
        )
