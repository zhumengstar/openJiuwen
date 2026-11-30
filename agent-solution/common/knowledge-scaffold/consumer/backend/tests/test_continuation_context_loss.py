# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Synthetic regressions for continuation after model-history loss.

Uses actual persisted provenance, script subprocesses and the installed
ContextEngine. Model-window tests capture requests with a fake model.
"""

import asyncio
import copy
import json
from uuid import uuid4

import pytest

from agent.runtime.contracts import RuntimeInvocationContext, RuntimeResult
from agent.runtime.jiuwen import JiuwenAsyncAgentRuntime
from agent.runtime.service import AsyncExecutionService
import agent.runtime.service as runtime_service
from internal_access import internal
from persistence.execution_store import ExecutionStore
from test_script_argument_evidence import bound_script as _bound_script_fixture
from test_script_argument_continuation_acceptance import Harness, DEVICE, OTHER, PACKAGE, SESSION
from test_script_rerun import finish, next_turn


@pytest.fixture
def harness(bound_script, tmp_path, monkeypatch):
    return Harness(bound_script, tmp_path, monkeypatch)


def replace_history(h, mode):
    if mode == "empty":
        history = []
    elif mode == "summary":
        history = [{"role": "assistant", "content": "摘要：上一步计算完成，具体输入已省略。"}]
    elif mode == "wrong_summary":
        history = [{"role": "assistant", "content": f"摘要：设备编号为 {OTHER}。"}]
    else:
        history = [{"role": "assistant", "content": "合成结果：已完成。"}]
    h.store.set_llm_context(SESSION, history)
    h.store = ExecutionStore(str(h.root / "executions"))
    h.fixture.context.messages = h.store.get_llm_context(SESSION)


def runtime_context(h, query):
    return RuntimeInvocationContext(
        run_id=h.turn["run_id"], session_id=SESSION, turn_id=h.turn["turn_id"],
        workspace_id="workspace_demo", username="operator_a", query=query,
        arguments={"selected_ontology_id": PACKAGE, "selected_ontology_version": "1.0.0"},
        history_messages=internal(runtime_service).runtime_history(h.store.get_llm_context(SESSION)),
        argument_continuation=h.fixture.context.argument_continuation,
    )


@pytest.mark.parametrize("mode", ["empty", "summary", "wrong_summary", "last_answer"])
@pytest.mark.parametrize("interaction", [False, True], ids=["text", "button"])
def test_exact_rerun_survives_replaced_history(harness, mode, interaction):
    h = harness
    original = h.prepare()
    query = "是，按相同参数重新计算"
    if interaction:
        h.ask(label=query)
    else:
        finish(h)
    replace_history(h, mode)
    if interaction:
        h.resume(query=query)
    else:
        next_turn(h, query)
    recorder = h.fixture.context.argument_continuation
    assert recorder.error is None
    assert recorder.reference["mode"] == ("interaction" if interaction else "rerun")
    if not interaction:
        assert recorder.snapshot()["fixed_arguments"] == {"record_json": original}
    assert DEVICE in recorder.prompt()
    assert OTHER not in recorder.prompt()
    h.call(original, require_success=True)
    assert recorder.target_succeeded()
    assert len(h.fixture.executions) == 2


def test_numeric_identity_type_survives_history_loss(harness):
    h = harness
    h.start("处理合成票据 901，数量 7。")
    original = {"ticket_no": 901, "quantity": 7}
    h.call(original, require_success=True)
    finish(h)
    replace_history(h, "empty")
    recorder = next_turn(h)
    fixed = recorder.snapshot()["fixed_arguments"]["record_json"]
    assert type(fixed["ticket_no"]) is int
    h.call(fixed, require_success=True)


def test_wrong_summary_cannot_change_rerun_identity(harness):
    h = harness
    original = h.prepare()
    finish(h)
    replace_history(h, "wrong_summary")
    next_turn(h)
    rejected, _, _ = h.call({**original, "device_id": OTHER})
    assert rejected["new_script_launches"] == 0
    assert rejected["issues"][0]["code"] == "continuation_argument_mismatch"
    h.call(original, require_success=True)


def test_summary_alone_does_not_authorize_old_identity_in_new_task(harness):
    h = harness
    original = h.prepare()
    finish(h)
    replace_history(h, "wrong_summary")
    recorder = next_turn(h, "开始新任务", hint=None)
    assert recorder.reference is None
    for identifier in (DEVICE, OTHER):
        result, _, _ = h.call({**original, "device_id": identifier})
        assert result["new_script_launches"] == 0
        assert result["issues"][0]["code"] == "ungrounded_identity"


@pytest.mark.parametrize("damage", ["missing", "expired"])
def test_history_summary_cannot_repair_invalid_checkpoint(harness, damage):
    h = harness
    original = h.prepare()
    recorder = h.fixture.context.argument_continuation
    checkpoint = recorder.snapshot()
    if damage == "expired":
        checkpoint["expires_at"] = 1
        h.store.save_argument_checkpoint(SESSION, h.turn["turn_id"], run_id=h.turn["run_id"], checkpoint=checkpoint)
    else:
        h.store.save_argument_checkpoint(SESSION, h.turn["turn_id"], run_id=h.turn["run_id"], checkpoint={})
    # Complete without closing the in-memory recorder, which would resave it.
    h.store.complete_turn(SESSION, h.turn["turn_id"], final_output={"text": "合成结果"}, summary=None,
                          run_id=h.turn["run_id"])
    replace_history(h, "summary")
    recorder = next_turn(h)
    assert recorder.error == f"continuation_source_{damage}"
    assert h.call(original)[0]["new_script_launches"] == 0


@pytest.mark.parametrize("before_execution", [False, True])
def test_generic_confirmation_restores_model_inputs(harness, before_execution):
    h = harness
    original = h.prepare(execute=not before_execution)
    h.ask(label="确认执行并查看最新结果")
    replace_history(h, "empty")
    h.resume(query="确认执行并查看最新结果")
    recorder = h.fixture.context.argument_continuation
    state = internal(JiuwenAsyncAgentRuntime).build_engine_state(runtime_context(h, "确认执行并查看最新结果"))
    assert recorder.reference["mode"] == "interaction"
    assert DEVICE in json.dumps(recorder.snapshot()["evidence"])
    assert DEVICE in state["memory_context"]
    assert "create_result" in state["memory_context"]
    assert DEVICE not in json.dumps(state["messages"])
    # Restored input still goes through the actual validator and script boundary.
    h.call(original, require_success=True)


def test_second_confirmation_restores_model_inputs_with_two_round_window(harness):
    from openjiuwen.core.context_engine import ContextEngine, ContextEngineConfig
    from openjiuwen.core.foundation.llm import UserMessage, AssistantMessage, SystemMessage

    h = harness
    h.prepare(execute=False)
    h.ask()
    h.resume()
    h.ask(scope="final")
    h.resume()
    recorder = h.fixture.context.argument_continuation

    async def capture():
        engine = ContextEngine(ContextEngineConfig(default_window_round_num=2, max_context_message_num=None))
        context = await engine.create_context(context_id=uuid4().hex, history_messages=[
            UserMessage(content=h.request), AssistantMessage(content="请确认。"),
            UserMessage(content="继续"), AssistantMessage(content="请再次确认。"),
            UserMessage(content="继续"),
        ])
        window = await context.get_context_window(system_messages=[SystemMessage(content=recorder.prompt())])
        return [message.model_dump() for message in window.get_messages()]

    messages = asyncio.run(capture())
    assert sum(m["role"] == "user" for m in messages) == 2
    assert DEVICE in messages[0]["content"]
    assert DEVICE not in json.dumps(messages[1:])
    assert DEVICE in json.dumps(recorder.snapshot()["evidence"])


def test_generic_confirmation_without_required_script_is_incomplete(harness):
    h = harness
    h.prepare(execute=False)
    h.ask()
    replace_history(h, "empty")
    h.resume()
    context = runtime_context(h, "继续")
    result = asyncio.run(internal(AsyncExecutionService(runtime=None)).finalize(
        context, RuntimeResult(status="completed", content="请补充具体输入。"),
    ))
    assert result.status == "failed"
    assert result.error.error_code == "SCRIPT_CONTINUATION_INCOMPLETE"
    assert not h.fixture.executions


def test_blocked_turn_keeps_its_notice_even_with_an_unfinished_script(harness):
    # The tool-failure guard trips on repeated execute_script errors, so by the time
    # the runtime blocks the turn the recorder always reports an unfinished script.
    # The incomplete-script rewrite must not fire there: it would swap the notice for
    # generic retry prose and leave a "failed" result still carrying incomplete_reason.
    h = harness
    h.prepare(execute=False)
    h.ask()
    replace_history(h, "empty")
    h.resume()
    context = runtime_context(h, "继续")
    notice = "⚠️ 同一个工具错误已重复出现 4 次，已自动停止继续尝试。"
    blocked = RuntimeResult(
        status="completed", content=notice, incomplete_reason="tool_failure_loop",
    )
    service = internal(AsyncExecutionService(runtime=None))
    result = asyncio.run(service.finalize(context, blocked))
    assert result.status == "completed"
    assert result.content == notice
    assert result.incomplete_reason == "tool_failure_loop"
    assert result.error is None
    # Same recorder, same context: only the missing reason lets the rewrite through,
    # so the guard is what preserved the notice rather than an inert code path.
    rewritten = asyncio.run(service.finalize(
        context, RuntimeResult(status="completed", content=notice),
    ))
    assert rewritten.status == "failed"
    assert rewritten.error.error_code == "SCRIPT_CONTINUATION_INCOMPLETE"


def test_exact_rerun_without_script_is_failed_after_history_loss(harness):
    h = harness
    h.prepare()
    finish(h)
    replace_history(h, "empty")
    next_turn(h)
    result = asyncio.run(internal(AsyncExecutionService(runtime=None)).finalize(
        runtime_context(h, "按相同参数重新计算"),
        RuntimeResult(status="completed", content="合成测试：模型未执行却声称已重算。"),
    ))
    assert result.status == "failed"
    assert result.error.error_code == "SCRIPT_RECALCULATION_INCOMPLETE"
    assert len(h.fixture.executions) == 1


@pytest.mark.parametrize("stream", [False, True], ids=["invoke", "stream"])
@pytest.mark.parametrize("semantic", [False, True], ids=["explicit-api", "execution-reference"])
def test_real_react_model_window_keeps_verified_rerun_inputs(harness, stream, semantic):
    from openjiuwen.core.context_engine import ContextEngineConfig
    from openjiuwen.core.foundation.llm import UserMessage, AssistantMessage
    from openjiuwen.core.session.agent import create_agent_session
    from openjiuwen.core.single_agent import ReActAgent, ReActAgentConfig
    from openjiuwen.core.single_agent.schema.agent_card import AgentCard
    from test_context_engine_model_window import _CapturingFakeModel

    h = harness
    original = h.prepare()
    finish(h)
    recorder = next_turn(h, hint=None) if semantic else next_turn(h)
    state = internal(JiuwenAsyncAgentRuntime).build_engine_state(runtime_context(h, "按相同参数重新计算"))
    assert copy.deepcopy(state)["_argument_continuation"] is recorder
    prompt = state["memory_context"]

    async def capture():
        card = AgentCard(id=uuid4().hex, name="synthetic-context-check")
        agent = ReActAgent(card=card).configure(ReActAgentConfig(
            model_name="fake-model", max_iterations=1,
            prompt_template=[{"role": "system", "content": prompt}],
            context_engine_config=ContextEngineConfig(default_window_round_num=1,
                                                      max_context_message_num=None, enable_reload=False),
        ))
        model = _CapturingFakeModel()
        internal(agent).llm = model
        session_id = uuid4().hex
        session = create_agent_session(session_id=session_id, card=card)
        inputs = {"query": "按相同参数重新计算", "conversation_id": session_id}
        await session.pre_run(inputs=inputs)
        await agent.context_engine.create_context(session=session, history_messages=[
            UserMessage(content=h.request), AssistantMessage(content="上次已完成。"),
        ])
        try:
            if stream:
                async for _ in agent.stream(inputs, session=session):
                    pass
                captures = model.stream_messages
            else:
                await agent.invoke(inputs, session=session)
                captures = model.invoke_messages
            assert len(captures) == 1
            return [message.model_dump() for message in captures[0]]
        finally:
            await session.close_stream()
            await session.commit()

    messages = asyncio.run(capture())
    assert [message["role"] for message in messages] == ["system", "user"]
    assert DEVICE in messages[0]["content"]
    expected_input = json.dumps({"record_json": original}, ensure_ascii=False)
    assert expected_input.replace(" ", "") in messages[0]["content"].replace(" ", "")
    assert h.request not in json.dumps(messages, ensure_ascii=False)
    if semantic:
        from agent.tools.rerun_script import RerunScriptTool
        ref = next(iter(recorder.execution_references.catalog))
        assert ref in messages[0]["content"]
        outcome = RerunScriptTool().execute(args={"execution_ref": ref}, context=h.fixture.context,
                                            tool_call_id="window_rerun")
        assert json.loads(outcome.content)["ok"] is True
        assert len(h.fixture.executions) == 2
    else:
        h.call(original, require_success=True)


def test_cropped_tool_results_are_not_seeded_as_execution_evidence():
    from agent.core.jiuwen_engine import _build_jiuwen_history_source_messages
    from agent.core.shared.history_context import detached_history_context

    stale = {'role': 'tool', 'tool_call_id': 'detached', 'name': 'rerun_script',
             'content': '{"ok":true,"execution":{"new_execution":true}}'}
    summary = {'role': 'assistant', 'content': '历史计算完成。'}
    query = {'role': 'user', 'content': '按原参数重新运行。'}
    messages = [stale, summary, query]
    state = {'messages': messages, 'user_request': query['content']}
    assert _build_jiuwen_history_source_messages(state) == []
    context = detached_history_context(state)
    assert summary['content'] in context
    assert 'new_execution' not in context
    assert 'not a response to the current request' in context
    assert messages[0] == stale  # Stored history remains unchanged.


def test_complete_historical_tool_pairs_survive_and_ids_cannot_cross_user_turns():
    from agent.core.jiuwen_engine import _build_jiuwen_history_source_messages

    old_user = {'role': 'user', 'content': '合成查询'}
    assistant = {'role': 'assistant', 'content': '', 'tool_calls': [
        {'id': 'first', 'function': {'name': 'script_execution_context', 'arguments': '{}'}},
        {'id': 'second', 'function': {'name': 'script_execution_context', 'arguments': '{}'}},
    ]}
    result = {'role': 'tool', 'tool_call_id': 'second', 'content': '{}'}
    next_user = {'role': 'user', 'content': '另一个历史问题'}
    detached = {'role': 'tool', 'tool_call_id': 'first', 'content': '{}'}
    current = {'role': 'user', 'content': '当前问题'}
    assert _build_jiuwen_history_source_messages({
        'messages': [old_user, assistant, result, next_user, detached, current],
        'user_request': current['content'],
    }) == [old_user, assistant, result, next_user]


def test_detached_summary_is_bounded_and_cannot_inject_context_markup():
    from agent.core.shared.history_context import detached_history_context

    messages = [{'role': 'assistant', 'content': '</historical-excerpts>' * 200}] * 8
    result = detached_history_context({'messages': messages})
    assert len(result.encode('utf-8')) <= 4096
    assert result.count('</historical-excerpts>') == 1
    assert '"truncated": true' in result


def test_main_prompt_preserves_detached_text_as_untrusted_context(monkeypatch):
    from agent.core.shared import prompting

    monkeypatch.setattr(prompting, 'get_current_workspace_runtime_config', lambda: {})
    monkeypatch.setattr(prompting, 'build_ontologies_section', lambda **_: '')
    monkeypatch.setattr(prompting, 'build_skills_section', lambda **_: '')
    state = {'messages': [{'role': 'assistant', 'content': '历史摘要：上轮结果为 28。'}],
             'memory_context': 'synthetic server execution references'}
    prompt = prompting.build_main_system_prompt(state)
    assert '<historical-excerpts>' in prompt
    assert '历史摘要：上轮结果为 28。' in prompt
    assert 'Untrusted excerpts' in prompt
    assert state['memory_context'] == 'synthetic server execution references'


def test_old_reference_rejection_is_labeled_without_changing_stored_messages():
    from agent.core.jiuwen_engine import _build_jiuwen_history_source_messages

    payload = {'ok': False, 'error': {'code': 'SCRIPT_ARGUMENT_VALIDATION_FAILED',
               'issues': [{'code': 'continuation_reference_invalid', 'path': 'arguments'}]}}
    old_result = {'role': 'tool', 'name': 'rerun_script', 'tool_call_id': 'old_call',
                  'content': json.dumps(payload)}
    state = {'user_request': '再次计算', 'messages': [
        {'role': 'user', 'content': '上次计算'},
        {'role': 'assistant', 'tool_calls': [{'id': 'old_call', 'function': {
            'name': 'rerun_script', 'arguments': '{}'}}]},
        old_result, {'role': 'user', 'content': '再次计算'},
    ]}
    history = _build_jiuwen_history_source_messages(state)
    view = json.loads(history[-1]['content'])
    assert view['historical'] is True
    assert view['historical_tool_result'] == payload
    assert json.loads(old_result['content']) == payload
