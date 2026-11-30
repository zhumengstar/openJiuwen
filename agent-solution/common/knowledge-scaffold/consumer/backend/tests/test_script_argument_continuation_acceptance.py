# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Synthetic acceptance cases for argument continuation and isolation.

Run against an isolated current-source snapshot; no live model or database.
"""
import json
import os
from pathlib import Path
from time import perf_counter
from typing import NamedTuple

import pytest

from conftest import isolate_system_config_file
from test_script_argument_evidence import bound_script as _bound_script_fixture, _script_messages, _batch
from internal_access import internal
from agent.core.jiuwen_engine import JiuwenReactLoopEngine
from agent.core.jiuwen.tools import ConsecutiveToolFailureGuard
from agent.core.shared.tool_context import build_tool_context
from agent.exceptions import AgentLoopStalledError
from agent.runtime.contracts import RuntimeInvocationContext
from agent.runtime.jiuwen import JiuwenAsyncAgentRuntime
import agent.runtime.service as runtime_service
from agent.tools.base import ToolInvocation
from agent.tools.execute_script import ExecuteScriptTool
from agent.tools.request_user_interaction import RequestUserInteractionTool
from persistence.execution_store import ExecutionStore, InteractionCheckpointError


DEVICE = "device_synthetic_0001"
OTHER = "device_synthetic_0002"
GENERATED = "00000000-0000-4000-8000-000000000001"
PACKAGE = "knowledge_package_demo"
SESSION = "session_demo"


class AcceptanceCase(NamedTuple):
    case_id: str
    title: str
    expected: str


CASE_DATA = [
    AcceptanceCase("S01", "首轮明确提供编号", "success"),
    AcceptanceCase("S02", "同轮从 initial 扩大为 all", "success"),
    AcceptanceCase("S03", "同轮用真实合成查询脚本取得编号", "success"),
    AcceptanceCase("S04", "approval 确认继续，原脚本不回显编号", "success"),
    AcceptanceCase("S05", "approval 确认继续，原脚本回显编号", "success"),
    AcceptanceCase("S06", "中文字段设备编号，确认后继续", "success"),
    AcceptanceCase("S07", "编号来自上一轮成功查询脚本", "success"),
    AcceptanceCase("S08", "编号来自上一轮成功业务查询结果", "success"),
    AcceptanceCase("S09", "single_choice 选择 all，不重复编号", "success"),
    AcceptanceCase("S10", "input 仅补充范围 all，不重复编号", "success"),
    AcceptanceCase("S11", "确认时在当前文本重述编号", "success"),
    AcceptanceCase("S12", "input 结构化响应包含编号和范围", "success"),
    AcceptanceCase("S13", "确认后重新执行合成查询脚本补证", "success"),
    AcceptanceCase("S14", "确认后取得本轮业务查询成功结果", "success"),
    AcceptanceCase("S15", "连续两次确认，第二次不重复编号", "success"),
    AcceptanceCase("S16", "重建存储对象后恢复持久化交互", "success"),
    AcceptanceCase("S17", "用户明确更换对象，执行新对象", "success"),
    AcceptanceCase("S18", "批量两个设备，确认后整体续接", "success"),
    AcceptanceCase("S19", "确认后只生成声明允许的新结果 UUID", "success"),
    AcceptanceCase("S20", "新结果 UUID 与原设备编号混合", "success"),
    AcceptanceCase("S21", "续接参数仅有普通范围字段", "success"),
    AcceptanceCase("S22", "首次脚本执行前确认，编号在原请求中", "success"),
    AcceptanceCase("S23", "嵌入 JSON 字符串中的原编号续接", "success"),
    AcceptanceCase("S24", "首次拒绝后补充真实合成查询结果再尝试", "success"),
    AcceptanceCase("R01", "独立新请求复用不相关历史编号", "rejected"),
    AcceptanceCase("R02", "当前 assistant 正文编造编号", "rejected"),
    AcceptanceCase("R03", "当前失败工具结果提供编号", "rejected"),
    AcceptanceCase("R04", "另一知识包脚本结果提供编号", "rejected"),
    AcceptanceCase("R05", "当前脚本结果的调用 ID 不匹配", "rejected"),
    AcceptanceCase("R06", "拼接不同记录的编号和数量", "rejected"),
    AcceptanceCase("R07", "用户换对象，模型仍使用旧编号", "rejected"),
    AcceptanceCase("R08", "模型试图自行提供可信验证上下文", "rejected"),
    AcceptanceCase("R09", "成功批次中失败子记录提供编号", "rejected"),
    AcceptanceCase("R10", "其他字段中的同值冒充 device_id 来源", "rejected"),
    AcceptanceCase("C01", "确认的 interaction_id 不匹配", "interaction_rejected"),
    AcceptanceCase("C02", "确认选择不存在的选项", "interaction_rejected"),
    AcceptanceCase("C03", "确认响应的类型不匹配", "interaction_rejected"),
    AcceptanceCase("C04", "交互取消后再次确认", "interaction_rejected"),
    AcceptanceCase("C05", "已消费交互改用另一响应", "interaction_rejected"),
    AcceptanceCase("C06", "重复相同确认复用已有 Run", "reused"),
    AcceptanceCase("C07", "跨两次迭代重复相同参数错误", "stalled"),
]
RESULTS = []


@pytest.fixture(scope="session", autouse=True)
def save_results():
    yield
    if not os.environ.get("CASE_RESULTS_DIR"):
        return
    output = Path(os.environ["CASE_RESULTS_DIR"])
    output.mkdir(parents=True, exist_ok=True)
    (output / "case-results.json").write_text(
        json.dumps(RESULTS, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )


class Harness:
    def __init__(self, fixture, tmp_path, monkeypatch):
        self.fixture = fixture
        self.root = tmp_path
        self.store = ExecutionStore(str(tmp_path / "executions"))
        self.turn = None
        self.interaction = None
        self.responses = []
        self.attempts = []
        self.sequence = 0
        self.request = ""
        self.last_response = None
        self.scope = {"workspace_id": "workspace_demo", "user_id": "operator_a",
                      "session_id": SESSION, "ontology_id": PACKAGE, "ontology_version": "1.0.0",
                      "content_revision": "sha256:" + "0" * 64}
        monkeypatch.setattr("agent.tools.registry.get_scoped_tool_specs_for_context", lambda **_: ())
        self.set_echo(False)
        scripts_dir = fixture.root / "scripts"
        (scripts_dir / "lookup.md").write_text(
            "---\nkey: lookup\nbound_operation: lookup_device\nentrypoint: scripts/lookup.py\n---\n"
            "| name | flag | type | required |\n| --- | --- | --- | --- |\n"
            "| record_json | --record-json | object | true |\n", encoding="utf-8"
        )
        (scripts_dir / "lookup.py").write_text(
            "import json\nprint(json.dumps(" + repr({
                "ok": True, "rows": [{"device_id": DEVICE, "quantity": 7},
                                      {"device_id": OTHER, "quantity": 9}]
            }) + "))\n", encoding="utf-8"
        )

    def set_echo(self, echo):
        output = (
            "record"
            if echo
            else ("{'ok': True, 'scope': record.get('scope'), 'count': len(record.get('rows', " "[1]))}")
        )
        (self.fixture.root / "scripts" / "run.py").write_text(
            "import argparse, json\nparser = argparse.ArgumentParser()\n"
            "parser.add_argument('--record-json')\n"
            "record = json.loads(parser.parse_args().record_json)\n"
            "print(json.dumps(" + output + "))\n", encoding="utf-8"
        )

    @property
    def messages(self):
        return self.fixture.context.messages

    def start(self, request=None):
        self.request = request or f"处理设备 {DEVICE}，先执行 initial 范围。"
        self.turn, created = self.store.create_turn_for_run(
            session_id=SESSION, user_request=self.request, run_id="run_demo", ontology_version="1.0.0"
        )
        assert created
        self.fixture.context.argument_continuation = self.store.prepare_argument_continuation(
            SESSION, self.turn["turn_id"], run_id=self.turn["run_id"], scope=self.scope,
        )
        self.fixture.context.messages = [{"role": "user", "content": self.request}]

    def call(self, record, operation="create_result", require_success=False, extra=None):
        self.sequence += 1
        call_id = f"call_synthetic_{self.sequence}"
        args = {"ontology_id": PACKAGE, "operation_key": operation, "arguments": {"record_json": record}}
        args.update(extra or {})
        self.messages.append({"role": "assistant", "tool_calls": [{"id": call_id, "function": {
            "name": "execute_script", "arguments": json.dumps(args, ensure_ascii=False)
        }}]})
        before = len(self.fixture.executions)
        outcome = ExecuteScriptTool().execute(args=args, context=self.fixture.context, tool_call_id=call_id)
        self.messages.append({"role": "tool", "name": "execute_script", "tool_call_id": call_id,
                              "content": outcome.content})
        try:
            payload = json.loads(outcome.content)
        except json.JSONDecodeError:
            payload = {"raw_tool_message": outcome.content}
        error = payload.get("error") if isinstance(payload, dict) else None
        launched = len(self.fixture.executions) - before
        state = "success" if launched == 1 and not error else "rejected"
        result = {
            "observed": state,
            "error_code": (error or {}).get("code") if isinstance(error, dict) else None,
            "issues": (error or {}).get("issues", []) if isinstance(error, dict) else [],
            "new_script_launches": launched,
            "operation": operation,
            "arguments": record,
            "turn_id": self.fixture.context.turn_id,
        }
        self.attempts.append(result)
        if require_success:
            assert state == "success", f"Fixture prerequisite failed: {result}"
        return result, outcome, ToolInvocation(id=call_id, name="execute_script", arguments=args)

    def lookup(self):
        return self.call({"scope": "lookup"}, operation="lookup_device", require_success=True)

    def business_result(self, payload=None):
        self.messages.append({"role": "tool", "name": "business_data_search", "tool_call_id": "call_search",
                              "content": json.dumps(payload or {"rows": [{"device_id": DEVICE}]})})

        from agent.tools.execute_script_evidence import _successful_evidence_records
        self.fixture.context.argument_continuation.record_query(
            _successful_evidence_records(payload or {"rows": [{"device_id": DEVICE}]})
        )

    def ask(self, kind="approval", scope="all", label=None):
        self.sequence += 1
        call_id = f"call_interaction_{self.sequence}"
        args = {"type": kind, "prompt": f"请确认同一任务后续范围为 {scope}。",
                "next_plan": f"按 {scope} 范围继续处理原任务。", "continuation_target": "create_result"}
        if kind == "single_choice":
            args["options"] = [{"id": "all", "label": "全部范围", "value": "all"}]
        if label is not None:
            args["options"] = [{"id": "yes", "label": label, "value": "yes"}]
        outcome = RequestUserInteractionTool().execute(args=args, context=self.fixture.context, tool_call_id=call_id)
        assert outcome.terminal, outcome.content
        self.interaction = outcome.state_updates["pending_user_interaction"]
        self.messages.extend([
            {"role": "assistant", "tool_calls": [{"id": call_id, "function": {
                "name": "request_user_interaction", "arguments": json.dumps(args, ensure_ascii=False)}}]},
            {"role": "tool", "name": "request_user_interaction", "tool_call_id": call_id, "content": outcome.content},
            {"role": "assistant", "content": json.dumps(outcome.state_updates["final_output"], ensure_ascii=False)},
        ])
        self.store.set_llm_context(SESSION, self.messages)
        self.fixture.context.argument_continuation.close()
        self.store.await_turn(SESSION, self.turn["turn_id"], final_output=outcome.state_updates["final_output"],
                              run_id=self.turn["run_id"])

    def response(self, value=None):
        kind = self.interaction["type"]
        response = {"interaction_id": self.interaction["id"], "type": kind}
        if kind == "input":
            response["value"] = value if value is not None else {"scope": "all"}
        else:
            option = self.interaction["options"][0]
            response.update(option_id=option["id"], value=option["value"])
        return response

    def consume(self, response, query="继续", hydrate=True):
        old_turn = self.turn
        turn, created = self.store.consume_interaction_and_create_turn(
            session_id=SESSION, interaction_id=self.interaction["id"],
            user_request=query, interaction_response=response, ontology_version="1.0.0",
        )
        self.last_response = response
        self.responses.append({"query": query, "response": response, "created": created, "turn_id": turn["turn_id"]})
        if not hydrate:
            return turn, created
        assert created and turn["turn_id"] == old_turn["turn_id"] + 1
        persisted = self.store.get_session_history(SESSION)["turns"][old_turn["turn_id"] - 1]
        assert persisted["interaction_consumed_by_turn_id"] == turn["turn_id"]
        self.turn = turn
        context = RuntimeInvocationContext(
            run_id=turn["run_id"], session_id=SESSION, turn_id=turn["turn_id"],
            workspace_id="workspace_demo", username="operator_a", query=query,
            arguments={"selected_ontology_id": PACKAGE, "selected_ontology_version": "1.0.0"},
            history_messages=internal(runtime_service).runtime_history(self.store.get_llm_context(SESSION)),
            interaction_response=response,
            argument_continuation=self.store.prepare_argument_continuation(
                SESSION, turn["turn_id"], run_id=turn["run_id"], scope=self.scope, response=response,
            ),
        )
        state = internal(JiuwenAsyncAgentRuntime).build_engine_state(context)
        internal(JiuwenReactLoopEngine).seed_initial_messages(state, system_prompt="合成测试指令。")
        self.fixture.context = build_tool_context(
            state, memory_manager=None, agent_config=self.fixture.context.agent_config,
            caller="main", agent_iteration=1, workspace_id="workspace_demo", project_root=str(self.root),
        )
        self.fixture.context.preflight_ontology_operation_bindings = {
            "create_result": {
                "kind": "script", "tool_name": "execute_script", "operation_key": "create_result",
            },
            "lookup_device": {
                "kind": "script", "tool_name": "execute_script", "operation_key": "lookup_device",
            },
        }
        return turn, created

    def resume(self, query="继续", value=None):
        return self.consume(self.response(value), query)

    def prepare(self, *, field="device_id", request=None, echo=False, source=None, bulk=False, execute=True):
        if source:
            request = "查询合成设备后处理结果，先执行 initial 范围。"
        self.start(request)
        self.set_echo(echo)
        if source == "script":
            self.lookup()
        elif source == "business":
            self.business_result()
        record = {field: DEVICE, "scope": "initial"}
        if bulk:
            record = {"rows": [{"device_id": DEVICE}, {"device_id": OTHER}], "scope": "initial"}
        if execute:
            self.call(record, require_success=True)
        return record


def positive_case(case_id, h):
    if case_id == "S01":
        h.start()
        return h.call({"device_id": DEVICE, "scope": "initial"})[0]
    if case_id == "S03":
        h.start("查询并处理合成设备。")
        h.lookup()
        return h.call({"device_id": DEVICE, "scope": "all"})[0]
    field = "设备编号" if case_id == "S06" else "device_id"
    original = f"处理设备 {DEVICE} 和 {OTHER}，先执行 initial 范围。" if case_id == "S18" else None
    source = {"S07": "script", "S08": "business"}.get(case_id)
    initial = h.prepare(field=field, request=original, echo=case_id == "S05", source=source,
                        bulk=case_id == "S18", execute=case_id != "S22")
    target = {**initial, "scope": "all"}
    if case_id == "S02":
        return h.call(target)[0]
    kind = "single_choice" if case_id == "S09" else "input" if case_id in {"S10", "S12"} else "approval"
    h.ask(kind)
    if case_id == "S16":
        h.store = ExecutionStore(str(h.root / "executions"))
    query = f"继续处理 {DEVICE}。" if case_id in {"S11", "S15"} else "继续"
    if case_id == "S17":
        query = f"更换为 {OTHER}，执行 all 范围。"
        target["device_id"] = OTHER
    value = {"device_id": DEVICE, "scope": "all"} if case_id == "S12" else None
    h.resume(query, value)
    if case_id == "S15":
        h.call(target, require_success=True)
        h.ask(scope="final")
        h.resume()
        target["scope"] = "final"
    if case_id == "S13":
        h.lookup()
    if case_id == "S14":
        h.business_result()
    if case_id == "S19":
        target = {"calculation_result_id": GENERATED, "scope": "all"}
    if case_id == "S20":
        target["calculation_result_id"] = GENERATED
    if case_id == "S21":
        target = {"scope": "all"}
    if case_id == "S24":
        h.call({"device_id": "device_unverified", "scope": "all"})
        h.lookup()
    if case_id == "S23":
        target = json.dumps(target)
    return h.call(target)[0]


def rejection_case(case_id, h):
    target = {"device_id": DEVICE, "scope": "all"}
    if case_id in {"R01", "R07"}:
        h.prepare()
        if case_id == "R01":
            h.messages.append({"role": "user", "content": "开始一个独立的新任务。"})
        else:
            h.ask()
            h.resume(f"更换为 {OTHER}，处理 all 范围。")
        return h.call(target)[0]
    h.start("处理本次合成记录。")
    payload = {"device_id": DEVICE}
    if case_id == "R02":
        h.messages.append({"role": "assistant", "content": f"使用设备 {DEVICE}。"})
    elif case_id == "R03":
        h.messages.extend(_script_messages({"ok": False, **payload}))
    elif case_id == "R04":
        h.messages.extend(_script_messages(payload, ontology_id="knowledge_package_other"))
    elif case_id == "R05":
        messages = _script_messages(payload)
        messages[-1]["tool_call_id"] = "call_unmatched"
        h.messages.extend(messages)
    elif case_id == "R06":
        h.lookup()
        target["quantity"] = 9
    elif case_id == "R08":
        return h.call(target, extra={"argument_validation_context": (f"Use {DEVICE}", ""),
                                     "trusted_history": [{"device_id": DEVICE}]})[0]
    elif case_id == "R09":
        h.messages.extend(_script_messages({"ok": True, "rows": [{"success": False, "data": payload}]}))
    elif case_id == "R10":
        h.messages.extend(_script_messages({"category": DEVICE}))
    return h.call(target)[0]


def control_case(case_id, h):
    h.prepare()
    h.ask()
    response = h.response()
    if case_id == "C07":
        h.resume()
        guard = ConsecutiveToolFailureGuard()
        try:
            for iteration in (1, 2):
                result, outcome, invocation = h.call({"device_id": "device_unverified", "scope": "all"})
                guard.record(invocation, _batch(invocation, outcome), agent_iteration=iteration)
        except AgentLoopStalledError as exc:
            error = internal(JiuwenAsyncAgentRuntime).runtime_error(exc)
            return {"observed": "stalled", "error_code": error.error_code,
                    "issues": error.details["last_argument_validation"]["issues"], "new_script_launches": 0}
        return result
    if case_id == "C01":
        response["interaction_id"] = "interaction_wrong"
    elif case_id == "C02":
        response["option_id"] = "option_missing"
    elif case_id == "C03":
        response["type"] = "input"
    elif case_id == "C04":
        h.store.cancel_pending_interaction(SESSION, h.interaction["id"])
    elif case_id in {"C05", "C06"}:
        h.resume()
        if case_id == "C05":
            response.update(option_id="stop", value="stop")
    before = len(h.fixture.executions)
    before_turns = len(h.store.get_session_history(SESSION)["turns"])
    try:
        turn, created = h.consume(response, hydrate=False)
        assert len(h.fixture.executions) == before
        if case_id == "C06":
            assert turn["run_id"] == h.turn["run_id"]
            assert len(h.store.get_session_history(SESSION)["turns"]) == before_turns
        return {"observed": "reused" if not created else "new_turn", "error_code": None,
                "issues": [], "new_script_launches": len(h.fixture.executions) - before}
    except InteractionCheckpointError as exc:
        assert len(h.fixture.executions) == before
        assert len(h.store.get_session_history(SESSION)["turns"]) == before_turns
        return {"observed": "interaction_rejected", "error_code": getattr(exc, "code", type(exc).__name__),
                "issues": [], "new_script_launches": 0}


@pytest.mark.parametrize("case", CASE_DATA, ids=[case.case_id for case in CASE_DATA])
def test_business_acceptance(bound_script, tmp_path, monkeypatch, case):
    case_id, title, expected = case
    started = perf_counter()
    h = Harness(bound_script, tmp_path, monkeypatch)
    row = {"id": case_id, "title": title, "expected": expected}
    try:
        if case_id.startswith("S"):
            row.update(positive_case(case_id, h))
        elif case_id.startswith("R"):
            row.update(rejection_case(case_id, h))
        else:
            row.update(control_case(case_id, h))
    except Exception as exc:
        row.update(observed="harness_error", error_code=type(exc).__name__, error_detail=str(exc))
        raise
    finally:
        row.update(
            passed=row.get("observed") == expected,
            original_request=h.request,
            interaction_responses=h.responses,
            tool_attempts=h.attempts,
            total_script_launches=len(bound_script.executions),
            elapsed_seconds=round(perf_counter() - started, 4),
        )
        RESULTS.append(row)
    assert row.get("observed") == expected, (
        f"{case_id} {title}: expected={expected}, observed={row.get('observed')}, "
        f"code={row.get('error_code')}, issues={row.get('issues')}, "
        f"new_script_launches={row.get('new_script_launches')}"
    )
    if expected == "rejected":
        assert row.get("error_code") == "SCRIPT_ARGUMENT_VALIDATION_FAILED"
        expected_issue = "evidence_record_mismatch" if case_id == "R06" else "ungrounded_identity"
        issues = row.get("issues")
        assert isinstance(issues, list)
        assert expected_issue in {issue["code"] for issue in issues}
