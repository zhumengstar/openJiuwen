# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Consumer-owned concurrency scheduling for the openJiuwen adapter."""

from __future__ import annotations

import asyncio
import importlib
import json
from contextlib import contextmanager
from contextvars import ContextVar
from dataclasses import dataclass
from typing import Any, Callable, Dict, Iterator, List, Optional

from ...tools.scheduling import (
    normalize_parallelism_limit,
    plan_barriered_tool_batches,
)


@dataclass(frozen=True)
class JiuwenToolConcurrencyPolicy:
    concurrency_safe: bool
    max_parallelism: Optional[int] = None


#: Arguments ``ontology_context`` accepts on its text branch. A call carrying
#: anything else is never folded, so a future argument cannot silently change
#: the projection behind this layer's back.
_ROOT_PROJECTION_FOLDABLE_ARGUMENTS = frozenset(
    {"ontology_id", "resource", "key", "response_format"}
)


@dataclass(frozen=True)
class JiuwenToolCallIdentity:
    """Keep model correlation separate from Consumer's internal call ID."""

    model_tool_call_id: str
    correlation_token: object


@dataclass(frozen=True)
class _ScheduledJiuwenToolCall:
    tool_call: Any
    policy: JiuwenToolConcurrencyPolicy
    #: ``None`` when the call runs normally. Otherwise the model tool-call ID
    #: of the earlier call in this batch that already produces the result,
    #: empty when the model emitted that call without an ID.
    folded_onto: Optional[str] = None


_UNBOUND_TOOL_CALL_IDENTITY = object()
_CURRENT_TOOL_CALL_IDENTITY: ContextVar[Any] = ContextVar(
    "jiuwen_current_tool_call_identity",
    default=_UNBOUND_TOOL_CALL_IDENTITY,
)


@contextmanager
def bind_jiuwen_tool_call_identity(tool_call: Any) -> Iterator[JiuwenToolCallIdentity]:
    """Expose one model call's identity to its adapter and callbacks."""

    identity = JiuwenToolCallIdentity(
        model_tool_call_id=_tool_call_id(tool_call),
        correlation_token=object(),
    )
    token = _CURRENT_TOOL_CALL_IDENTITY.set(identity)
    try:
        yield identity
    finally:
        _CURRENT_TOOL_CALL_IDENTITY.reset(token)


def current_jiuwen_tool_call_identity() -> Optional[JiuwenToolCallIdentity]:
    """Return the bound identity, preserving an explicitly empty model ID."""

    value = _CURRENT_TOOL_CALL_IDENTITY.get()
    if value is _UNBOUND_TOOL_CALL_IDENTITY:
        return None
    return value


def current_jiuwen_tool_call_id() -> Optional[str]:
    """Return the bound model ID, or ``None`` outside a scheduled call."""

    identity = current_jiuwen_tool_call_identity()
    return identity.model_tool_call_id if identity is not None else None


class JiuwenConcurrencyAbilityManager:
    """Wrap Jiuwen's manager with Consumer tool-concurrency semantics."""

    def __init__(
        self,
        delegate: Any,
        *,
        max_parallel_workers: int = 10,
        policy_resolver: Optional[Callable[[str], JiuwenToolConcurrencyPolicy]] = None,
    ) -> None:
        self._delegate = delegate
        self._max_parallel_workers = normalize_parallelism_limit(max_parallel_workers)
        self._policy_resolver = policy_resolver or resolve_jiuwen_tool_concurrency_policy

    def __getattr__(self, name: str) -> Any:
        return getattr(self._delegate, name)

    def configure_parallelism(self, max_parallel_workers: int) -> None:
        self._max_parallel_workers = normalize_parallelism_limit(max_parallel_workers)

    async def execute(
        self,
        ctx: Any,
        tool_call: Any,
        session: Any,
        parallel_tool_calls: Any = True,
        tag: Any = None,
    ) -> List[Any]:
        """Execute one Jiuwen tool-call list with ordered barrier semantics.

        OpenJiuwen 0.1.14 uses the fourth positional argument as ``tag`` while
        later versions expose ``parallel_tool_calls`` before ``tag``. Accept
        both forms and keep delegating each concrete call to Jiuwen's original
        manager so its callbacks, rails, and ToolMessages remain authoritative.
        """

        if tag is None and not isinstance(parallel_tool_calls, bool):
            tag = parallel_tool_calls
            parallel_tool_calls = True

        scheduled_calls = _fold_duplicate_root_projection_calls(
            [
                _ScheduledJiuwenToolCall(
                    tool_call=item,
                    policy=self._policy_resolver(_tool_call_name(item)),
                )
                for item in _normalize_tool_calls(tool_call)
            ]
        )
        batches = plan_barriered_tool_batches(
            scheduled_calls,
            is_concurrency_safe=lambda item: item.policy.concurrency_safe,
            parallel_enabled=bool(parallel_tool_calls),
        )

        results: List[Any] = []
        for batch_index, batch in enumerate(batches):
            if _has_force_finish_request(ctx):
                results.extend(
                    _build_skipped_results(
                        batches[batch_index:],
                        reason="a previous tool terminated the workflow",
                    )
                )
                break
            if batch.parallel:
                batch_results = await self._execute_parallel_batch(
                    list(batch.items),
                    ctx=ctx,
                    session=session,
                    tag=tag,
                )
            else:
                batch_results = await self._execute_one(
                    batch.items[0],
                    ctx=ctx,
                    session=session,
                    tag=tag,
                )
            results.extend(batch_results)
            if _has_force_finish_request(ctx):
                results.extend(
                    _build_skipped_results(
                        batches[batch_index + 1 :],
                        reason="a previous tool terminated the workflow",
                    )
                )
                break
        return results

    async def _execute_parallel_batch(
        self,
        scheduled_calls: List[_ScheduledJiuwenToolCall],
        *,
        ctx: Any,
        session: Any,
        tag: Any,
    ) -> List[Any]:
        global_semaphore = asyncio.Semaphore(self._max_parallel_workers)
        tool_semaphores: Dict[str, asyncio.Semaphore] = {}
        for scheduled_call in scheduled_calls:
            tool_name = _tool_call_name(scheduled_call.tool_call)
            if tool_name in tool_semaphores:
                continue
            tool_semaphores[tool_name] = asyncio.Semaphore(
                normalize_parallelism_limit(
                    scheduled_call.policy.max_parallelism,
                    fallback=self._max_parallel_workers,
                )
            )

        async def execute_safely(
            scheduled_call: _ScheduledJiuwenToolCall,
        ) -> List[Any]:
            tool_semaphore = tool_semaphores[_tool_call_name(scheduled_call.tool_call)]
            # Do not let calls waiting on one tool occupy every global slot.
            async with tool_semaphore:
                async with global_semaphore:
                    return await self._execute_one(
                        scheduled_call,
                        ctx=ctx,
                        session=session,
                        tag=tag,
                    )

        nested_results = await asyncio.gather(*(execute_safely(item) for item in scheduled_calls))
        return [result for call_results in nested_results for result in call_results]

    async def _execute_one(
        self,
        scheduled_call: _ScheduledJiuwenToolCall,
        *,
        ctx: Any,
        session: Any,
        tag: Any,
    ) -> List[Any]:
        if scheduled_call.folded_onto is not None:
            return _build_folded_root_projection_result(scheduled_call)
        with bind_jiuwen_tool_call_identity(scheduled_call.tool_call):
            result = await self._delegate.execute(
                ctx=ctx,
                tool_call=scheduled_call.tool_call,
                session=session,
                tag=tag,
            )
        return list(result or [])


def install_jiuwen_concurrency_ability_manager(
    agent: Any,
    *,
    max_parallel_workers: int = 10,
) -> bool:
    """Install the Consumer scheduler through Jiuwen's public manager field."""

    manager = getattr(agent, "ability_manager", None)
    if manager is None:
        return False
    if isinstance(manager, JiuwenConcurrencyAbilityManager):
        manager.configure_parallelism(max_parallel_workers)
        return True
    agent.ability_manager = JiuwenConcurrencyAbilityManager(
        manager,
        max_parallel_workers=max_parallel_workers,
    )
    return True


def resolve_jiuwen_tool_concurrency_policy(
    tool_name: str,
) -> JiuwenToolConcurrencyPolicy:
    """Resolve Consumer metadata while preserving native Jiuwen behavior."""

    try:
        from ...tools.registry import get_scoped_tool_policy, get_tool_spec

        spec = get_tool_spec(str(tool_name or ""))
        scoped = get_scoped_tool_policy(str(tool_name or "")) if spec is None else None
    except Exception:
        spec = None
        scoped = None
    if spec is None and scoped is not None:
        return JiuwenToolConcurrencyPolicy(
            concurrency_safe=scoped[0],
            max_parallelism=scoped[1],
        )
    if spec is None:
        return JiuwenToolConcurrencyPolicy(concurrency_safe=True)
    return JiuwenToolConcurrencyPolicy(
        concurrency_safe=bool(getattr(spec, "concurrency_safe", False)),
        max_parallelism=getattr(spec, "max_parallelism", None),
    )


def _normalize_tool_calls(tool_call: Any) -> List[Any]:
    if tool_call is None:
        return []
    if isinstance(tool_call, (list, tuple)):
        return list(tool_call)
    return [tool_call]


def _fold_duplicate_root_projection_calls(
    scheduled_calls: List[_ScheduledJiuwenToolCall],
) -> List[_ScheduledJiuwenToolCall]:
    """Collapse identical root-projection calls emitted in one model turn.

    A model that asks for ``ontology_context(resource='root')`` twice in the
    same batch would otherwise receive the catalog twice, and the in-turn read
    ledger cannot prevent it because both calls consult the ledger before
    either writes to it.

    Folding belongs here rather than inside the tool: this layer sits above
    both ``apply_tool_batch_result_to_state`` and
    ``append_assistant_tool_call_to_state``, so a folded call applies no state
    updates twice while its assistant ``tool_calls`` entry still receives the
    ToolMessage the protocol requires.
    """

    primary_ids: Dict[str, str] = {}
    folded: List[_ScheduledJiuwenToolCall] = []
    for scheduled_call in scheduled_calls:
        fold_key = _root_projection_fold_key(scheduled_call.tool_call)
        if fold_key is None or fold_key not in primary_ids:
            if fold_key is not None:
                primary_ids[fold_key] = _tool_call_id(scheduled_call.tool_call)
            folded.append(scheduled_call)
            continue
        folded.append(
            _ScheduledJiuwenToolCall(
                tool_call=scheduled_call.tool_call,
                policy=scheduled_call.policy,
                folded_onto=primary_ids[fold_key],
            )
        )
    return folded


def _root_projection_fold_key(tool_call: Any) -> Optional[str]:
    """Identify calls that provably render the same root projection.

    ``resource='root'`` ignores ``key`` on the text branch, so the ontology
    alone decides the bytes.  Anything outside that verified subset -- another
    resource, the structured format, an argument this layer does not know, or
    arguments it cannot parse -- returns ``None`` and runs normally, leaving
    validation and errors to the tool itself.
    """

    if _tool_call_name(tool_call) != "ontology_context":
        return None
    arguments = _tool_call_arguments(tool_call)
    if arguments is None:
        return None
    if set(arguments) - _ROOT_PROJECTION_FOLDABLE_ARGUMENTS:
        return None
    if str(arguments.get("resource") or "").strip() != "root":
        return None
    if str(arguments.get("response_format") or "text").strip() not in {"", "text"}:
        return None
    ontology_id = arguments.get("ontology_id")
    if not isinstance(ontology_id, str) or not ontology_id.strip():
        return None
    return ontology_id


def _tool_call_arguments(tool_call: Any) -> Optional[Dict[str, Any]]:
    raw = tool_call.get("arguments") if isinstance(tool_call, dict) else getattr(tool_call, "arguments", None)
    if isinstance(raw, dict):
        return raw
    if not isinstance(raw, str):
        return None
    try:
        parsed = json.loads(raw)
    except (TypeError, ValueError):
        return None
    return parsed if isinstance(parsed, dict) else None


def _build_folded_root_projection_result(
    scheduled_call: _ScheduledJiuwenToolCall,
) -> List[Any]:
    message_module = importlib.import_module("openjiuwen.core.foundation.llm.schema.message")
    payload: Dict[str, Any] = {
        "status": "deduplicated",
        "reason": (
            "An identical ontology_context(resource='root') call in this same batch"
            " already returned the full root catalog; reuse that result."
        ),
    }
    if scheduled_call.folded_onto:
        payload["deduplicated_onto_tool_call_id"] = scheduled_call.folded_onto
    return [
        (
            None,
            message_module.ToolMessage(
                content=json.dumps(payload, ensure_ascii=False),
                tool_call_id=_tool_call_id(scheduled_call.tool_call),
            ),
        )
    ]


def _tool_call_name(tool_call: Any) -> str:
    if isinstance(tool_call, dict):
        return str(tool_call.get("name") or "")
    return str(getattr(tool_call, "name", "") or "")


def _tool_call_id(tool_call: Any) -> str:
    if isinstance(tool_call, dict):
        return str(tool_call.get("id") or "")
    return str(getattr(tool_call, "id", "") or "")


def _has_force_finish_request(ctx: Any) -> bool:
    value = getattr(ctx, "has_force_finish_request", False)
    return bool(value() if callable(value) else value)


def _build_skipped_results(
    batches: List[Any],
    *,
    reason: str,
) -> List[Any]:
    message_module = importlib.import_module("openjiuwen.core.foundation.llm.schema.message")
    content = json.dumps(
        {
            "status": "skipped",
            "reason": reason,
        },
        ensure_ascii=False,
    )
    results: List[Any] = []
    for batch in batches:
        for scheduled_call in batch.items:
            results.append(
                (
                    None,
                    message_module.ToolMessage(
                        content=content,
                        tool_call_id=_tool_call_id(scheduled_call.tool_call),
                    ),
                )
            )
    return results
