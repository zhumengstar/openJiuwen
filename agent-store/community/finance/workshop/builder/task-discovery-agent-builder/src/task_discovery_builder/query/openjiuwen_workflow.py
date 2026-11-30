"""Native openJiuwen workflow graphs for guarded Task Discovery stages.

This is the execution primitive for FEAT-032. The calling Runtime must supply
guarded business-stage handlers; it must not substitute an opaque QueryService
call for any stage. The top-level graph schedules subquestions; nested graphs
schedule bounded retrieval rounds within each subquestion.
"""

from __future__ import annotations

import asyncio
import time
from collections.abc import Callable, Mapping
from dataclasses import dataclass
from typing import Any
from uuid import uuid4

from task_discovery_builder.routing_policy import CompiledPolicy, RoundRoutingContext
from task_discovery_builder.source import AccessContext
from task_discovery_builder.source.models import SourceCapability

from .evidence_gap import EvidenceGapPlanner
from .clarification import contextual_subject_query, is_contextual_subject_query
from .models import AnswerEnvelope, QueryRequest, SearchCandidate, SubQuestion
from .retrieval import RetrievalEngine
from .routing import DeterministicCapabilityRouter
from .workflow_stages import (
    candidate_stage,
    evidence_gap_stage,
    retrieval_stage,
    route_stage,
)

RoundState = dict[str, Any]
StageHandler = Callable[[RoundState], RoundState]


@dataclass(frozen=True)
class RoundHandlers:
    """Policy-preserving handlers for the native graph's distinct nodes."""

    route: StageHandler
    retrieve: StageHandler
    candidates: StageHandler
    evidence_gap: StageHandler


@dataclass(frozen=True)
class GuardedRoundDependencies:
    """Trusted dependencies kept out of client-provided workflow state."""

    request: QueryRequest
    run_id: str
    context: AccessContext
    capabilities: tuple[SourceCapability, ...]
    router: DeterministicCapabilityRouter
    retrieval: RetrievalEngine
    gap_planner: EvidenceGapPlanner
    policy: CompiledPolicy | None
    routing_context: Callable[
        [SubQuestion, int, set[str], bool, int, tuple[str, ...], str | None],
        RoundRoutingContext,
    ]
    is_sufficient: Callable[
        [SubQuestion, tuple[SearchCandidate, ...]], tuple[bool, str | None]
    ]
    is_cancelled: Callable[[], bool]
    missing_information_policy: str | None = None


def guarded_round_handlers(deps: GuardedRoundDependencies) -> RoundHandlers:
    """Bind actual guarded routing/retrieval/evidence functions to graph nodes.

    JSON state carries only the current round's inputs and outputs; authority,
    source registry, policy, and cancellation are supplied by the trusted host.
    """

    def checked() -> None:
        if deps.is_cancelled():
            raise RuntimeError("query cancelled before the next workflow node")

    def route(state: RoundState) -> RoundState:
        checked()
        subquestion = SubQuestion.model_validate(state["subquestion"])
        attempted = set(state.get("attempted_sources", ()))
        round_number = int(state["round_number"])
        max_sources = int(state["max_sources"])
        if max_sources < 0:
            raise ValueError("max_sources must be non-negative")
        allow_revisit = (
            round_number > 1
            and (subquestion.search_strategy == "evidence-linked"
                 or (round_number == 2 and is_contextual_subject_query(
                     subquestion, deps.missing_information_policy)))
            and bool(subquestion.query_groups)
        )
        input_evidence_ids = tuple(state.get("input_evidence_ids", ()))
        result = route_stage(
            router=deps.router,
            policy=deps.policy,
            routing_context=deps.routing_context(
                subquestion,
                round_number,
                attempted,
                allow_revisit,
                max_sources,
                input_evidence_ids,
                state.get("previous_gap"),
            ),
            subquestion=subquestion,
            capabilities=deps.capabilities,
            original_question=deps.request.question,
            round_number=round_number,
            attempted_sources=frozenset(attempted),
            allow_revisit=allow_revisit,
            input_evidence_ids=input_evidence_ids,
            max_sources=max_sources,
        )
        return {
            **state,
            "route_receipt": result.receipt.model_dump(mode="json"),
            "selected_sources": list(result.selected_sources),
        }

    def retrieve(state: RoundState) -> RoundState:
        checked()
        selected = tuple(state["selected_sources"])
        if not selected:
            return {
                **state,
                "attempts": [],
                "newly_retrieved": [],
                "unavailable_sources": [],
                "retrieval_elapsed_ms": 0,
            }
        result = retrieval_stage(
            engine=deps.retrieval,
            subquestion=SubQuestion.model_validate(state["subquestion"]),
            context=deps.context,
            selected_sources=selected,
            round_number=int(state["round_number"]),
            deadline_ms=int(state["deadline_ms"]),
            candidate_budget=int(state["candidate_budget"]),
            is_cancelled=deps.is_cancelled,
        )
        checked()
        return {
            **state,
            "attempts": [item.model_dump(mode="json") for item in result.attempts],
            "newly_retrieved": [
                item.model_dump(mode="json") for item in result.candidates
            ],
            "unavailable_sources": list(result.unavailable_sources),
            "retrieval_elapsed_ms": result.elapsed_ms,
        }

    def candidates(state: RoundState) -> RoundState:
        checked()
        started = time.perf_counter()
        subquestion = SubQuestion.model_validate(state["subquestion"])
        new = tuple(
            SearchCandidate.model_validate(item) for item in state["newly_retrieved"]
        )
        accumulated = [
            SearchCandidate.model_validate(item)
            for item in state.get("accumulated", ())
        ]
        accumulated.extend(new)
        result = candidate_stage(
            accumulated=accumulated,
            newly_retrieved=new,
            subquestion=subquestion,
            search_strategy=str(state["search_strategy"]),
            latest_news=bool(state.get("latest_news", False)),
            include_subject_context=deps.missing_information_policy == "ask_for_missing_fact",
        )
        sufficient, gap = deps.is_sufficient(subquestion, result.retained)
        return {
            **state,
            "retained": [item.model_dump(mode="json") for item in result.retained],
            "new_evidence_ids": list(result.new_evidence_ids),
            "sufficient": sufficient,
            "evidence_gap": gap,
            "candidate_processing_ms": max(
                0, int((time.perf_counter() - started) * 1_000)
            ),
        }

    def evidence_gap(state: RoundState) -> RoundState:
        checked()
        if not state.get("selected_sources"):
            return {**state, "follow_up": None, "planning_receipts": []}
        remaining_calls = int(state.get("provider_budget_remaining", 1)) - (
            len(state.get("selected_sources", ()))
            * int(state.get("groups_per_source", 1))
        )
        deadline_at = state.get("deadline_at")
        remaining_ms = (
            int((float(deadline_at) - time.perf_counter()) * 1_000)
            if deadline_at is not None
            else int(state["planning_deadline_ms"])
        )
        should_stop = state["sufficient"] or not state.get("can_continue", False)
        lacks_budget = remaining_calls <= 0 or remaining_ms < 500
        if should_stop or not state.get("evidence_gap") or lacks_budget:
            return {**state, "follow_up": None, "planning_receipts": []}
        result = evidence_gap_stage(
            planner=deps.gap_planner,
            subquestion=SubQuestion.model_validate(state["subquestion"]),
            retained=tuple(
                SearchCandidate.model_validate(item) for item in state["retained"]
            ),
            evidence_gap=str(state["evidence_gap"]),
            available_sources=tuple(cap.source_kind for cap in deps.capabilities),
            attempted_sources=frozenset(
                (*state.get("attempted_sources", ()), *state["selected_sources"])
            ),
            next_round_number=int(state["round_number"]) + 1,
            run_id=deps.run_id,
            locale=deps.request.locale,
            deadline_ms=min(120_000, remaining_ms),
            cancel_requested=deps.is_cancelled,
        )
        checked()
        contextual = contextual_subject_query(
            SubQuestion.model_validate(state["subquestion"]),
            policy=deps.missing_information_policy,
            candidates=tuple(SearchCandidate.model_validate(item) for item in state["retained"]),
            next_round_number=int(state["round_number"]) + 1,
        )
        return {
            **state,
            "context_lookup": contextual.model_dump(mode="json") if contextual else None,
            "follow_up": (
                {
                    "subquestion": result.follow_up.subquestion.model_dump(mode="json"),
                    "clues": list(result.follow_up.clues),
                    "evidence_ids": list(result.follow_up.evidence_ids),
                    "target_sources": list(result.follow_up.target_sources),
                    "query_groups": list(result.follow_up.query_groups),
                    "summary": result.follow_up.summary,
                    "engine": result.follow_up.engine,
                }
                if result.follow_up is not None
                else None
            ),
            "planning_receipts": [
                item.model_dump(mode="json") for item in result.model_receipts
            ],
            "proposal_status": result.proposal_status,
            "planning_elapsed_ms": result.elapsed_ms,
        }

    return RoundHandlers(
        route=route,
        retrieve=retrieve,
        candidates=candidates,
        evidence_gap=evidence_gap,
    )


def _build_agent(stages: tuple[tuple[str, StageHandler], ...], *, name: str):
    """Build an Agent graph from guarded, observable business stages."""

    try:
        from openjiuwen.core.application.workflow_agent import WorkflowAgent
        from openjiuwen.core.single_agent.legacy import WorkflowAgentConfig
        from openjiuwen.core.workflow import End, Start, Workflow, WorkflowCard
        from openjiuwen.core.workflow.components.component import WorkflowComponent
    except ImportError as exc:
        raise RuntimeError(
            "The pinned runtime-prototype extra is required for native execution"
        ) from exc

    class _GuardedStage(WorkflowComponent):
        def __init__(self, name: str, handler: StageHandler):
            self.name = name
            self.handler = handler

        async def invoke(self, inputs, session, context):
            state = inputs["state"]
            if not isinstance(state, dict):
                raise TypeError(f"{self.name} requires a JSON object state")
            if state.get("stop") and self.name != "answer_synthesis":
                return {"state": state}
            if state.get("cancelled"):
                raise RuntimeError(f"{self.name} refused a cancelled round")
            started = time.perf_counter()
            next_state = await asyncio.to_thread(self.handler, dict(state))
            elapsed_ms = max(0, int((time.perf_counter() - started) * 1_000))
            if not isinstance(next_state, dict):
                raise TypeError(f"{self.name} must return a JSON object state")
            executed = (*state.get("executed_nodes", ()), self.name)
            if tuple(next_state.get("executed_nodes", ())) != tuple(
                state.get("executed_nodes", ())
            ):
                raise ValueError(f"{self.name} cannot forge executed node receipts")
            prior_timings = tuple(state.get("executed_node_timings", ()))
            if tuple(next_state.get("executed_node_timings", ())) != prior_timings:
                raise ValueError(f"{self.name} cannot forge node timing receipts")
            return {
                "state": {
                    **next_state,
                    "executed_nodes": list(executed),
                    "executed_node_timings": [
                        *prior_timings,
                        {"node": self.name, "elapsed_ms": elapsed_ms},
                    ],
                }
            }

    execution_id = uuid4().hex
    card = WorkflowCard(
        id=f"task_discovery_{name}_v1_{execution_id}",
        name=f"task_discovery_{name}",
        version="1.0.0",
        description="Guarded Task Discovery workflow stages",
        input_params={
            "type": "object",
            "properties": {"state": {"type": "object"}},
            "required": ["state"],
        },
    )
    workflow = Workflow(card=card)
    workflow.set_start_comp("start", Start(), inputs_schema={"state": "${state}"})
    previous = "start"
    for stage_name, handler in stages:
        workflow.add_workflow_comp(
            stage_name,
            _GuardedStage(stage_name, handler),
            inputs_schema={"state": f"${{{previous}.state}}"},
        )
        workflow.add_connection(previous, stage_name)
        previous = stage_name
    workflow.set_end_comp(
        "end", End(), inputs_schema={"state": f"${{{previous}.state}}"}
    )
    workflow.add_connection(previous, "end")
    agent = WorkflowAgent(
        WorkflowAgentConfig(
            id=f"task_discovery_{name}_agent_v1_{execution_id}",
            version="1.0.0",
        )
    )
    agent.add_workflows([workflow])
    agent.task_discovery_workflow_identity = (card.id, card.version)
    return agent


def build_round_agent(handlers: RoundHandlers):
    """Build a real WorkflowAgent, with observable round-stage boundaries."""

    return _build_agent(
        (
            ("route", handlers.route),
            ("retrieve", handlers.retrieve),
            ("candidates", handlers.candidates),
            ("evidence_gap", handlers.evidence_gap),
        ),
        name="guarded_round",
    )


async def invoke_guarded_stage(
    name: str,
    handler: StageHandler,
    state: Mapping[str, Any],
) -> RoundState:
    """Execute compilation or synthesis as a genuine Agent graph node."""

    from openjiuwen.core.runner.runner import Runner

    if name not in {"problem_compiler", "answer_synthesis"}:
        raise ValueError("unsupported guarded stage")
    agent = _build_agent(((name, handler),), name=name)
    try:
        result = await Runner.run_agent(agent, {"state": dict(state)})
    finally:
        agent.remove_workflows([agent.task_discovery_workflow_identity])
    output = result.get("output")
    if output is None or getattr(output.state, "value", None) != "COMPLETED":
        raise RuntimeError(f"openJiuwen {name} did not complete")
    final_state = output.result["output"]["state"]
    if final_state.get("executed_nodes") != [name]:
        raise RuntimeError(f"openJiuwen {name} did not execute")
    return final_state


async def invoke_round(handlers: RoundHandlers, state: Mapping[str, Any]) -> RoundState:
    """Run the graph via agent-core Runner rather than direct Python chaining."""

    from openjiuwen.core.runner.runner import Runner

    agent = build_round_agent(handlers)
    try:
        result = await Runner.run_agent(agent, {"state": dict(state)})
    finally:
        agent.remove_workflows([agent.task_discovery_workflow_identity])
    workflow_output = result.get("output")
    if (
        workflow_output is None
        or getattr(workflow_output.state, "value", None) != "COMPLETED"
    ):
        raise RuntimeError("openJiuwen round did not complete")
    final_state = workflow_output.result["output"]["state"]
    if final_state.get("executed_nodes") != [
        "route",
        "retrieve",
        "candidates",
        "evidence_gap",
    ]:
        raise RuntimeError("openJiuwen round did not execute every guarded node")
    if [item.get("node") for item in final_state.get("executed_node_timings", ())] != [
        "route",
        "retrieve",
        "candidates",
        "evidence_gap",
    ]:
        raise RuntimeError("openJiuwen round lacks complete node timings")
    return final_state


async def invoke_query_main_chain(
    subquestions: tuple[SubQuestion, ...],
    execute_subquestion: Callable[[SubQuestion], bool],
    synthesize: Callable[[RoundState], AnswerEnvelope],
    *,
    run_id: str,
) -> AnswerEnvelope:
    """Let one WorkflowAgent schedule the complete ordered query plan.

    Each subquestion node calls the guarded business execution for that one
    objective. Its nested bounded-round graph owns route/retrieve/gap/advance.
    A stop skips later objectives but still enters the answer-synthesis node so
    partial evidence and the exact stop reason are reported.
    """

    from openjiuwen.core.runner.runner import Runner

    if not subquestions:
        raise ValueError("native main chain requires at least one objective")

    stages: list[tuple[str, StageHandler]] = []
    for position, subquestion in enumerate(subquestions, start=1):
        name = f"subquestion_{position}"

        def execute(
            state: RoundState,
            *,
            objective: SubQuestion = subquestion,
        ) -> RoundState:
            if state.get("run_id") != run_id:
                raise RuntimeError("native main-chain run identity differs")
            stop = execute_subquestion(objective)
            return {
                **state,
                "stop": stop,
                "completed_subquestions": [
                    *state.get("completed_subquestions", ()),
                    objective.subquestion_id,
                ],
            }

        stages.append((name, execute))

    def answer(state: RoundState) -> RoundState:
        if state.get("run_id") != run_id:
            raise RuntimeError("native main-chain run identity differs")
        result = synthesize(state)
        return {**state, "answer": result.model_dump(mode="json")}

    stages.append(("answer_synthesis", answer))
    agent = _build_agent(tuple(stages), name="main_chain")
    try:
        result = await Runner.run_agent(
            agent,
            {"state": {"run_id": run_id, "stop": False, "completed_subquestions": []}},
        )
    finally:
        agent.remove_workflows([agent.task_discovery_workflow_identity])
    output = result.get("output")
    if output is None or getattr(output.state, "value", None) != "COMPLETED":
        raise RuntimeError("openJiuwen main chain did not complete")
    final_state = output.result["output"]["state"]
    completed = tuple(final_state.get("completed_subquestions", ()))
    expected = tuple(item.subquestion_id for item in subquestions[: len(completed)])
    nodes = final_state.get("executed_nodes")
    if completed != expected or not nodes:
        raise RuntimeError("openJiuwen main-chain trace is incomplete")
    if nodes[-1] != "answer_synthesis" or "answer" not in final_state:
        raise RuntimeError("openJiuwen main-chain trace is incomplete")
    return AnswerEnvelope.model_validate(final_state["answer"])


async def invoke_bounded_rounds(
    handlers: RoundHandlers,
    initial_state: Mapping[str, Any],
    *,
    max_rounds: int,
    on_round_complete: Callable[[RoundState], None] | None = None,
) -> RoundState:
    """Execute a bounded follow-up schedule inside one Agent workflow graph.

    The graph contains distinct guarded nodes for every possible round. An
    advance node carries verified clues and remaining budgets into the next
    round; once stopped, later nodes are skipped without touching a source.
    The caller still owns durable business projections. A failed checkpoint
    callback stops the graph before any next-round source call.
    """

    from openjiuwen.core.runner.runner import Runner

    if not 1 <= max_rounds <= 8:
        raise ValueError("max_rounds must be between 1 and 8")

    def advance(state: RoundState) -> RoundState:
        number = int(state["round_number"])
        selected = tuple(state.get("selected_sources", ()))
        group_count = max(1, int(state.get("groups_per_source", 1)))
        remaining_calls = max(
            0,
            int(state.get("provider_budget_remaining", 0))
            - len(selected) * group_count,
        )
        recalled = sum(
            int(item.get("accounting", {}).get("authorized_recalled", 0))
            for item in state.get("attempts", ())
        )
        remaining_candidates = max(0, int(state.get("candidate_budget", 0)) - recalled)
        history = list(state.get("round_history", ()))
        receipt = {
            key: value
            for key, value in state.items()
            if key not in {"round_history", "executed_nodes", "executed_node_timings"}
        }
        receipt["round_node_timings"] = [
            item
            for item in state.get("executed_node_timings", ())
            if item["node"].endswith(f"_{number}")
        ]
        history.append(receipt)
        follow_up = state.get("follow_up")
        contextual = state.get("context_lookup")
        deadline_at = state.get("deadline_at")
        remaining_ms = (
            int((float(deadline_at) - time.perf_counter()) * 1_000)
            if deadline_at is not None
            else int(state.get("planning_deadline_ms", 120_000))
        )
        next_groups = (
            max(1, len(follow_up.get("query_groups", ())))
            if follow_up is not None
            else max(1, len(contextual.get("query_groups", ())))
            if contextual is not None
            else group_count
        )
        max_sources = min(
            remaining_calls // next_groups,
            remaining_candidates // next_groups,
        )
        reason = (
            "sufficient"
            if state.get("sufficient")
            else "context-lookup-complete"
            if state.get("context_lookup_used")
            else "no-source"
            if not selected
            else "round-limit"
            if number >= max_rounds
            else "deadline"
            if remaining_ms < 500
            else "provider-budget"
            if remaining_calls < next_groups
            else "candidate-budget"
            if remaining_candidates < next_groups
            else "no-verifiable-follow-up"
            if (follow_up is None and state.get("search_strategy") == "evidence-linked")
            else None
        )
        updated = {
            **state,
            "round_history": history,
            "provider_budget_remaining": remaining_calls,
            "candidate_budget": remaining_candidates,
            "stop": reason is not None,
            "stop_reason": reason,
        }
        if reason is not None:
            if on_round_complete is not None:
                on_round_complete(updated)
            return updated
        attempted = tuple(
            dict.fromkeys((*state.get("attempted_sources", ()), *selected))
        )
        accumulated = (*state.get("accumulated", ()), *state.get("newly_retrieved", ()))
        advanced = {
            **updated,
            "round_number": number + 1,
            "subquestion": (
                follow_up["subquestion"]
                if follow_up is not None
                else contextual
                if contextual is not None
                else state["subquestion"]
            ),
            "context_lookup": None,
            "context_lookup_used": contextual is not None,
            "attempted_sources": list(attempted),
            "accumulated": list(accumulated),
            "input_evidence_ids": (
                list(follow_up["evidence_ids"]) if follow_up is not None else []
            ),
            "previous_gap": state.get("evidence_gap"),
            "groups_per_source": next_groups,
            "max_sources": max_sources,
            "can_continue": number + 1 < max_rounds,
            "deadline_ms": min(
                int(state.get("deadline_ms", remaining_ms)), remaining_ms
            ),
            "planning_deadline_ms": min(120_000, remaining_ms),
        }
        if on_round_complete is not None:
            on_round_complete(advanced)
        return advanced

    start_round = int(initial_state.get("round_number", 1))
    if not 1 <= start_round <= max_rounds:
        raise ValueError("starting round is outside the bounded schedule")
    if len(initial_state.get("round_history", ())) != start_round - 1:
        raise ValueError("round history does not match starting round")
    stages: list[tuple[str, StageHandler]] = []
    for number in range(start_round, max_rounds + 1):
        stages.extend(
            (
                (f"route_{number}", handlers.route),
                (f"retrieve_{number}", handlers.retrieve),
                (f"candidates_{number}", handlers.candidates),
                (f"evidence_gap_{number}", handlers.evidence_gap),
                (f"advance_{number}", advance),
            )
        )
    agent = _build_agent(tuple(stages), name="bounded_search")
    try:
        result = await Runner.run_agent(agent, {"state": dict(initial_state)})
    finally:
        agent.remove_workflows([agent.task_discovery_workflow_identity])
    output = result.get("output")
    if output is None or getattr(output.state, "value", None) != "COMPLETED":
        raise RuntimeError("openJiuwen bounded search did not complete")
    final_state = output.result["output"]["state"]
    if not 1 <= len(final_state.get("round_history", ())) <= max_rounds:
        raise RuntimeError("openJiuwen bounded search lacks round receipts")
    return final_state
