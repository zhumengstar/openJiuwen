# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Executor-owned result policy for tools that declare ``result_policy``."""

from __future__ import annotations

import asyncio
import json
import threading
from types import SimpleNamespace
from unittest.mock import patch

from agent.core.jiuwen.concurrency import resolve_jiuwen_tool_concurrency_policy
from agent.runtime.async_utils import (
    clear_bounded_offload_pools,
    configure_bounded_offload_pools,
)
from agent.runtime.offload import BoundedOffloadPool
from agent.tools.base import ToolContext, ToolInvocation, ToolOutcome
from agent.tools.execution_policy import acquire_tool_permit, resolve_tool_execution_policy
from agent.tools.executor import aexecute_tool_batch
from agent.tools.registry import TOOL_SPECS, remember_scoped_tool_policies


def _context(tool_timeout_seconds: float = 600, observer=None, continue_turn=False, **overrides) -> ToolContext:
    return ToolContext(
        memory_manager=None,
        messages=[],
        run_id="run-policy",
        session_id="session-policy",
        turn_id=1,
        agent_config=SimpleNamespace(
            parallel_default_max_workers=4,
            tool_timeout_seconds=tool_timeout_seconds,
            authoritative_result_continue_turn=continue_turn,
        ),
        caller=overrides.pop("caller", "main"),
        protocol_event_observer=observer,
        **overrides,
    )


class _PolicyTool:
    schema = {
        "type": "function",
        "function": {
            "name": "policy_tool",
            "description": "synthetic policy tool",
            "parameters": {"type": "object", "properties": {}},
        },
    }
    allowed_callers = {"main"}
    concurrency_safe = False
    max_parallelism = 1
    category = "synthetic"
    result_policy = "authoritative"
    offload_kind = "dedicated"
    timeout_seconds = None
    global_concurrency_limit = None

    def __init__(self, name, behaviour, **overrides):
        self.name = name
        self._behaviour = behaviour
        for key, value in overrides.items():
            setattr(self, key, value)

    def execute(self, **kwargs):
        return self._behaviour(**kwargs)


def _run(spec, *, timeout=600, observer=None, **context_overrides):
    async def scenario():
        pools = [
            BoundedOffloadPool(
                name=name,
                max_workers=2,
                max_pending=4,
                capacity_wait_seconds=0.5,
                operation_timeout_seconds=5,
            )
            for name in ("short", "external", "tool", "dedicated")
        ]
        configure_bounded_offload_pools(
            short_io=pools[0],
            external_io=pools[1],
            tool_io=pools[2],
            dedicated_tool_io=pools[3],
        )
        try:
            with patch.dict(TOOL_SPECS, {spec.name: spec}):
                return await aexecute_tool_batch(
                    [ToolInvocation(id="call-policy", name=spec.name, arguments={})],
                    _context(tool_timeout_seconds=timeout, observer=observer, **context_overrides),
                )
        finally:
            clear_bounded_offload_pools()
            deadline = asyncio.get_running_loop().time() + 5
            for pool in pools:
                await pool.close(deadline=deadline)

    return asyncio.run(scenario())


def test_authoritative_timeout_fails_the_run_and_signals_the_worker():
    observed = {}
    release = threading.Event()

    def slow(*, context, **_kwargs):
        observed["thread"] = threading.current_thread().name
        observed["token"] = context.cancel_token
        release.wait(timeout=2)
        return ToolOutcome(content="late")

    spec = _PolicyTool("policy_slow", slow, timeout_seconds=0.05)
    try:
        result = _run(spec)
    finally:
        release.set()

    assert result.terminal is True
    terminal_error = result.state_updates["terminal_error"]
    assert terminal_error["error_code"] == "synthetic_timed_out"
    assert terminal_error["tool_name"] == "policy_slow"
    assert json.loads(result.messages[0]["content"])["retryable"] is True
    assert observed["token"].is_set()
    assert "dedicated" in observed["thread"]


def test_authoritative_exception_fails_the_run_with_a_stable_code():
    def broken(**_kwargs):
        raise RuntimeError("synthetic failure")

    result = _run(_PolicyTool("policy_broken", broken))

    assert result.terminal is True
    assert result.state_updates["terminal_error"]["error_code"] == "synthetic_execution_failed"
    assert "synthetic failure" not in result.messages[0]["content"]


def test_cross_run_permit_exhaustion_fails_immediately():
    spec = _PolicyTool("policy_capacity", lambda **_kwargs: ToolOutcome(content="ok"), global_concurrency_limit=1)
    held = acquire_tool_permit(resolve_tool_execution_policy(spec))
    try:
        result = _run(spec)
    finally:
        held.release()

    assert result.terminal is True
    assert result.state_updates["terminal_error"]["error_code"] == "synthetic_capacity_exhausted"


def test_permit_is_released_after_the_tool_finishes():
    spec = _PolicyTool("policy_permit", lambda **_kwargs: ToolOutcome(content="ok"), global_concurrency_limit=1)

    first = _run(spec)
    second = _run(spec)

    assert first.messages[0]["content"] == "ok"
    assert second.messages[0]["content"] == "ok"
    assert second.terminal is False


def test_plain_tool_timeout_keeps_the_model_visible_error():
    release = threading.Event()

    def slow(**_kwargs):
        release.wait(timeout=2)
        return ToolOutcome(content="late")

    spec = _PolicyTool("plain_slow", slow, result_policy="plain", offload_kind="tool")
    try:
        result = _run(spec, timeout=0.05)
    finally:
        release.set()

    assert result.terminal is False
    assert "工具执行超时" in result.messages[0]["content"]
    assert "terminal_error" not in result.state_updates


def test_request_scoped_cards_keep_their_declared_concurrency_policy():
    card = SimpleNamespace(name="scoped_card_synthetic_aaaaaaaa", concurrency_safe=False, max_parallelism=1)

    remember_scoped_tool_policies([card])
    policy = resolve_jiuwen_tool_concurrency_policy(card.name)

    assert policy.concurrency_safe is False
    assert policy.max_parallelism == 1


def _authoritative_events(spec):
    events = []

    def observe(event_type, payload):
        if event_type == "tool.result.authoritative":
            events.append(dict(payload))

    result = _run(spec, observer=observe)
    return result, events


def test_verified_result_is_published_once_as_a_generic_event():
    def verified(**_kwargs):
        return ToolOutcome(
            content="{}",
            terminal=True,
            outcome_class="authoritative_terminal",
            public_result={"authoritative": True, "summary": {"text": "synthetic"}},
        )

    result, events = _authoritative_events(_PolicyTool("policy_verified", verified))

    assert result.terminal is True
    assert len(events) == 1
    assert events[0]["tool_call_id"] == "call-policy"
    assert events[0]["tool_name"] == "policy_verified"
    assert events[0]["result"] == {"authoritative": True, "summary": {"text": "synthetic"}}


def test_failures_and_recoverable_outcomes_publish_no_authoritative_result():
    outcomes = (
        ToolOutcome(content="{}", terminal=True, outcome_class="failure_terminal", public_result={"x": 1}),
        ToolOutcome(content="{}", outcome_class="model_recoverable", public_result={"x": 1}),
        ToolOutcome(content="{}", terminal=True, outcome_class="authoritative_terminal"),
    )
    for index, outcome in enumerate(outcomes):

        def behaviour(_outcome=outcome, **_kwargs):
            return _outcome

        _result, events = _authoritative_events(_PolicyTool("policy_outcome_{}".format(index), behaviour))

        assert events == []


def test_plain_tools_never_publish_an_authoritative_result():
    def plain(**_kwargs):
        return ToolOutcome(content="{}", outcome_class="authoritative_terminal", public_result={"x": 1})

    _result, events = _authoritative_events(_PolicyTool("policy_plain", plain, result_policy="plain"))

    assert events == []


class _MarkerRecorder:
    def __init__(self):
        self.marks = []

    def record_authoritative_result(self, **kwargs):
        self.marks.append(kwargs)


def _verified_outcome(**_kwargs):
    return ToolOutcome(
        content="{}",
        terminal=True,
        outcome_class="authoritative_terminal",
        public_result={"authoritative": True},
    )


def test_main_agent_verified_result_marks_the_run_for_session_grounding():
    recorder = _MarkerRecorder()

    _run(_PolicyTool("policy_marked", _verified_outcome), argument_continuation=recorder)

    assert recorder.marks == [{"tool_name": "policy_marked", "tool_call_id": "call-policy"}]


def test_subagent_and_unverified_results_do_not_mark_the_run():
    recorder = _MarkerRecorder()
    shared = _PolicyTool("policy_subagent", _verified_outcome, allowed_callers={"main", "subagent"})

    _run(shared, argument_continuation=recorder, caller="subagent")

    def recoverable(**_kwargs):
        return ToolOutcome(content="{}", outcome_class="model_recoverable", public_result={"x": 1})

    _run(_PolicyTool("policy_recoverable", recoverable), argument_continuation=recorder)

    assert recorder.marks == []


def test_verified_result_is_published_before_the_tool_finishes():
    order = []

    def observe(event_type, _payload):
        order.append(event_type)

    def verified(**_kwargs):
        return ToolOutcome(
            content="{}",
            terminal=True,
            outcome_class="authoritative_terminal",
            public_result={"authoritative": True},
        )

    _run(_PolicyTool("policy_ordered", verified), observer=observe)

    assert order.index("tool.result.authoritative") < order.index("tool.finished")


def test_plugins_cannot_publish_the_authoritative_result_event():
    from plugin_api.tools import emit_protocol_event

    try:
        emit_protocol_event(
            context=_context(),
            event_type="tool.result.authoritative",
            source={"node": "agent_loop", "component": "tool"},
            payload={"result": {"authoritative": True}},
        )
    except ValueError as exc:
        assert "published by the runtime" in str(exc)
    else:
        raise AssertionError("plugins must not publish tool.result.authoritative")


def _rendered_verified_outcome(**_kwargs):
    return ToolOutcome(
        content='{"authoritative":true}',
        state_updates={
            "final_output": "Synthetic plan line",
            "results": {"output": "Synthetic plan line", "solver": {"authoritative": True}},
        },
        terminal=True,
        outcome_class="authoritative_terminal",
        public_result={"authoritative": True},
    )


def test_verified_result_pins_its_answer_and_lets_the_main_turn_continue():
    from agent.core.shared.authoritative_answers import CONTINUE_AFTER_AUTHORITATIVE_NOTE

    recorder = _MarkerRecorder()
    finished = []

    def observe(event_type, payload):
        if event_type == "tool.finished":
            finished.append(dict(payload))

    result = _run(
        _PolicyTool("policy_continued", _rendered_verified_outcome),
        observer=observe,
        continue_turn=True,
        argument_continuation=recorder,
    )

    assert result.terminal is False
    assert result.state_updates["authoritative_answers"] == ["Synthetic plan line"]
    assert "final_output" not in result.state_updates
    assert result.state_updates["results"] == {"solver": {"authoritative": True}}
    assert result.messages[0]["content"] == '{"authoritative":true}\n\n' + CONTINUE_AFTER_AUTHORITATIVE_NOTE
    assert recorder.marks == [{"tool_name": "policy_continued", "tool_call_id": "call-policy"}]
    assert CONTINUE_AFTER_AUTHORITATIVE_NOTE not in json.dumps(finished, ensure_ascii=False)


def test_verified_result_still_ends_the_turn_when_continuing_is_switched_off():
    result = _run(_PolicyTool("policy_switched_off", _rendered_verified_outcome))

    assert result.terminal is True
    assert result.state_updates["final_output"] == "Synthetic plan line"
    assert "authoritative_answers" not in result.state_updates


def test_only_a_main_agent_verified_answer_is_pinned():
    shared = _PolicyTool("policy_subagent_answer", _rendered_verified_outcome, allowed_callers={"main", "subagent"})

    subagent = _run(shared, continue_turn=True, caller="subagent")

    def failed(**_kwargs):
        return ToolOutcome(content="{}", terminal=True, outcome_class="failure_terminal")

    failure = _run(_PolicyTool("policy_failed_answer", failed), continue_turn=True)

    def unrendered(**_kwargs):
        return ToolOutcome(content="{}", terminal=True, outcome_class="authoritative_terminal")

    without_answer = _run(_PolicyTool("policy_unrendered_answer", unrendered), continue_turn=True)

    assert subagent.terminal is True and "authoritative_answers" not in subagent.state_updates
    assert failure.terminal is True
    assert without_answer.terminal is True


def test_answers_pinned_by_two_tools_in_one_batch_are_both_kept():
    from agent.tools.executor import _aggregate_outputs

    def output(index, answer):
        return {
            "index": index,
            "tool_call_id": "call-{}".format(index),
            "name": "policy_tool",
            "outcome": ToolOutcome(content="{}", state_updates={"authoritative_answers": [answer]}),
        }

    result = _aggregate_outputs([output(0, "first"), output(1, "second")])

    assert result.state_updates["authoritative_answers"] == ["first", "second"]
