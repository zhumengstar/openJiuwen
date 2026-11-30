"""FEAT-004 VER-001 后段（T002/TEST-002）：DecisionEngine 协议与双引擎契约。

规则引擎：脚本化序列确定性输出（同脚本同序列可复现）、耗尽显式报错、
可调用条目按只读上下文现场决策；LLM 引擎：fake 夹具验证提示词组装
（system 契约 + user 上下文摘要）与输出 JSON 解析校验（落回动作校验，
非法输出显式拒绝，不静默落到默认路径）。
"""

from __future__ import annotations

import json
from types import SimpleNamespace

import pytest

from orchestrator.decision import (
    DecisionScriptExhaustedError,
    InvalidDecisionOutputError,
    NextAction,
    NextActionKind,
    ScriptedDecisionEngine,
)
from orchestrator.decision.engine import DecisionEngine
from orchestrator.decision.llm import LLMDecisionEngine
from orchestrator.session.context import FrozenAgentResultSummary, build_working_context
from orchestrator.session.state import (
    AGENT_ID_DATA_FACTORY,
    AGENT_ID_INTENT_INGESTION,
    SessionState,
)


def _context() -> object:
    state = SessionState(session_id="bs-engine", user_goal="构建财报 Intent Agent")
    return build_working_context(state, latest_query="开始构建")


# ------------------------------------------------------------- 规则引擎


async def test_rules_engine_deterministic_replay():
    """同一脚本两次运行输出同一决策序列（确定性，无固定状态机路径）。"""
    script = [
        {"kind": "call_agent", "target_agent": AGENT_ID_DATA_FACTORY, "goal": "合成数据"},
        {"kind": "finish_turn", "reply": "完成"},
    ]
    first = ScriptedDecisionEngine(script)
    second = ScriptedDecisionEngine(script)
    context = _context()
    seq_first = [(await first.decide(context)).kind for _ in range(2)]
    seq_second = [(await second.decide(context)).kind for _ in range(2)]
    assert (
        seq_first
        == seq_second
        == [
            NextActionKind.CALL_AGENT,
            NextActionKind.FINISH_TURN,
        ]
    )


async def test_rules_engine_supports_dynamic_paths():
    """脚本即动态路径：可从任意动作开始、跳过、重试、重选（非固定流水线）。"""
    engine = ScriptedDecisionEngine(
        [
            {"kind": "call_agent", "target_agent": AGENT_ID_DATA_FACTORY, "goal": "先做数据"},
            {"kind": "call_agent", "target_agent": AGENT_ID_INTENT_INGESTION, "goal": "再补清单"},
            {"kind": "call_agent", "target_agent": AGENT_ID_DATA_FACTORY, "goal": "重做数据"},
        ]
    )
    context = _context()
    seq = [(await engine.decide(context)).target_agent for _ in range(3)]
    assert seq == [AGENT_ID_DATA_FACTORY, AGENT_ID_INTENT_INGESTION, AGENT_ID_DATA_FACTORY]


async def test_rules_engine_callable_step_sees_readonly_context():
    """可调用条目接收深度只读上下文；经视图修改被拒绝（FEAT-002 不回退）。"""
    seen = {}

    def _step(context):
        seen["goal"] = context.user_goal
        with pytest.raises((TypeError, ValueError)):
            context.user_goal = "篡改"
        return NextAction(kind=NextActionKind.FINISH_TURN, reply="结束")

    engine = ScriptedDecisionEngine([_step])
    action = await engine.decide(_context())
    assert action.kind is NextActionKind.FINISH_TURN
    assert seen["goal"] == "构建财报 Intent Agent"


async def test_rules_engine_exhaustion_is_explicit():
    """脚本耗尽：显式报错（不静默默认动作）。"""
    engine = ScriptedDecisionEngine([])
    with pytest.raises(DecisionScriptExhaustedError) as excinfo:
        await engine.decide(_context())
    assert excinfo.value.detail.code == "orchestrator.decision_script_exhausted"


async def test_rules_engine_invalid_script_step_rejected():
    """脚本条目为非法载荷时同样过动作校验（显式拒绝）。"""
    engine = ScriptedDecisionEngine([{"kind": "teleport"}])
    with pytest.raises(InvalidDecisionOutputError) as excinfo:
        await engine.decide(_context())
    assert excinfo.value.detail.code == "orchestrator.decision_unknown_action"


def test_rules_engine_satisfies_protocol():
    assert isinstance(ScriptedDecisionEngine([]), DecisionEngine)


# ------------------------------------------------------------- LLM 引擎


class FakeDecisionModel:
    """fake LLM：记录提示词，按脚本化响应依次返回（invoke 形状与 openjiuwen 一致）。"""

    def __init__(self, responses: list[str]) -> None:
        self._responses = list(responses)
        self.requests: list[list[dict[str, str]]] = []

    async def invoke(self, messages, **kwargs):
        self.requests.append(messages)
        content = self._responses.pop(0)
        return SimpleNamespace(role="assistant", content=content)


def _llm_payload(**overrides) -> str:
    payload = {
        "kind": "call_agent",
        "target_agent": AGENT_ID_INTENT_INGESTION,
        "goal": "校验 Intent 清单",
        "reason": "材料含清单草稿",
    }
    payload.update(overrides)
    return json.dumps(payload, ensure_ascii=False)


async def test_llm_engine_prompt_and_parse():
    """提示词组装（system 动作契约 + user 上下文摘要）与正常输出解析。"""
    model = FakeDecisionModel([_llm_payload()])
    engine = LLMDecisionEngine(model)
    context = _context().model_copy(
        update={
            "turn_agent_results": (
                FrozenAgentResultSummary(
                    agent_id=AGENT_ID_INTENT_INGESTION,
                    state="completed",
                    payload_json=(
                        '[{"status":"not_accepted","result":{"feedback":'
                        '{"active_count":1,"items":[{"finding_id":"f-1",'
                        '"user_action_required":"请确认边界"}]}}}]'
                    ),
                ),
            )
        }
    )
    action = await engine.decide(context)
    assert action.kind is NextActionKind.CALL_AGENT
    assert action.target_agent == AGENT_ID_INTENT_INGESTION
    system, user = model.requests[0]
    assert system["role"] == "system"
    for token in ("call_agent", "launch_for_evaluation", "ask_user", "finish_turn"):
        assert token in system["content"]
    for agent in (AGENT_ID_INTENT_INGESTION, AGENT_ID_DATA_FACTORY):
        assert agent in system["content"]
    assert "professional_agent_results" in system["content"]
    assert "user_action_required" in system["content"]
    assert "技术失败不改变任务的业务归属" in system["content"]
    assert "不得仅因调用失败改派 intent-agent-developer" in system["content"]
    assert "accept 仅表示提交一份新清单" in system["content"]
    assert "不得用于既有任务定稿" in system["content"]
    assert "存在活动 finding 时先反问用户或等待修订" in system["content"]
    assert "发起 result 操作时除外" in system["content"]
    assert "自动修订目录" in system["content"]
    assert "Orchestrator 不得自行改写目录内容" in system["content"]
    assert "包含 decision_registered 时" in system["content"]
    assert "同一条消息中明确裁决了多个 finding" in system["content"]
    assert "禁止再次登记同一 finding" in system["content"]
    assert "禁止再次登记同一 finding" in system["content"]
    assert user["role"] == "user"
    digest = json.loads(user["content"].split("：\n", 1)[1])
    assert digest["user_goal"] == "构建财报 Intent Agent"
    assert digest["latest_query"] == "开始构建"
    assert digest["correction_budget"] == {"used_rounds": 0, "effective_limit": 3}
    result = digest["professional_agent_results"][0]
    assert result["agent_id"] == AGENT_ID_INTENT_INGESTION
    assert result["data"][0]["status"] == "not_accepted"
    assert result["data"][0]["result"]["feedback"]["items"][0]["user_action_required"] == "请确认边界"


async def test_llm_engine_parses_fenced_json():
    """容忍 ```json 围栏与前导文字。"""
    model = FakeDecisionModel(["好的，决策如下：\n```json\n" + _llm_payload() + "\n```"])
    engine = LLMDecisionEngine(model)
    action = await engine.decide(_context())
    assert action.kind is NextActionKind.CALL_AGENT


@pytest.mark.parametrize(
    ("response", "code"),
    [
        ("完全不是 JSON 的输出", "orchestrator.decision_llm_output_invalid"),
        ("", "orchestrator.decision_llm_output_invalid"),
        ('{"kind": "restart"}', "orchestrator.decision_unknown_action"),
        (
            '{"kind": "call_agent", "target_agent": "ghost", "goal": "x"}',
            "orchestrator.decision_unknown_agent",
        ),
        (
            '{"kind": "call_agent", "target_agent": "data-factory"}',
            "orchestrator.decision_missing_field",
        ),
    ],
)
async def test_llm_engine_invalid_output_explicitly_rejected(response, code):
    """非法 LLM 输出：有界重试后仍非法，显式拒绝（错误码稳定），不落默认路径。"""
    model = FakeDecisionModel([response] * 3)
    engine = LLMDecisionEngine(model)
    with pytest.raises(InvalidDecisionOutputError) as excinfo:
        await engine.decide(_context())
    assert excinfo.value.detail.code == code
    assert len(model.requests) == 3, "非法输出应有界重试 3 次"
    assert "只输出一个合法 JSON" in model.requests[-1][-1]["content"], "重试须携带纠正提示"


async def test_llm_engine_retries_invalid_output_then_succeeds():
    """首次非法输出经纠正提示重试后成功（真实实验观测的抖动加固）。"""
    model = FakeDecisionModel(["我先想想……", _llm_payload()])
    engine = LLMDecisionEngine(model)
    action = await engine.decide(_context())
    assert action.kind is NextActionKind.CALL_AGENT
    assert len(model.requests) == 2
    assert "只输出一个合法 JSON" in model.requests[1][-1]["content"]


def test_build_llm_decision_engine_requires_model_and_base():
    """生产装配：缺 model/api_base 是显式配置错误（不静默降级）。"""
    from orchestrator.config import DecisionSection
    from orchestrator.decision.llm import build_llm_decision_engine

    with pytest.raises(ValueError, match="model"):
        build_llm_decision_engine(DecisionSection(engine="llm"), credentials=None)


def test_decision_engine_config_only_accepts_empty_or_llm():
    """
    决策引擎配置收敛（PR #25 复审）：空值保留旧执行体、llm 启用真实决策循环； rules 部署模式不可工作（无脚本来源字段），与其它非法值一样显式拒绝。 规则引擎只作为离线测试替身经构造参数注入（见本文件上述用例）。
    """
    from pydantic import ValidationError

    from orchestrator.config import DecisionSection

    assert DecisionSection().engine == ""
    assert DecisionSection(engine="llm").engine == "llm"
    with pytest.raises(ValidationError):
        DecisionSection(engine="rules")
    with pytest.raises(ValidationError):
        DecisionSection(engine="whatever")


async def test_llm_engine_rejects_legacy_data_factory_envelope():
    """Data Factory 已采用 Agent Message；旧 RPC 信封触发纠正重试。"""
    envelope = {"operation": "submit_task", "payload": {"run_mode": "data_synthesis"}}
    payload = {
        "kind": "call_agent",
        "target_agent": "data-factory",
        "goal": envelope,
        "reason": "数据阶段",
    }
    model = FakeDecisionModel([json.dumps(payload, ensure_ascii=False)] * 3)
    engine = LLMDecisionEngine(model)
    with pytest.raises(InvalidDecisionOutputError):
        await engine.decide(_context())
    assert len(model.requests) == 3


async def test_llm_engine_does_not_coerce_other_agents_goal():
    """非 data-factory 的结构化 goal 不规整，仍按非法输出拒绝（有界重试后）。"""
    payload = {
        "kind": "call_agent",
        "target_agent": "intent-ingestion",
        "goal": {"operation": "start"},
        "reason": "非信封 Agent",
    }
    model = FakeDecisionModel([json.dumps(payload, ensure_ascii=False)] * 3)
    engine = LLMDecisionEngine(model)
    with pytest.raises(InvalidDecisionOutputError):
        await engine.decide(_context())


def test_llm_engine_debug_dump_is_env_gated_and_capped(tmp_path, monkeypatch):
    """调试转储：默认不写；开启后写入且单次写入受容量上限截断。"""
    from orchestrator.decision.llm import _DEBUG_DUMP_MAX_CHARS

    target = tmp_path / "dump.txt"
    LLMDecisionEngine.debug_dump("x" * 100, 0)
    assert not target.exists(), "默认（未设置环境变量）不得写文件"

    monkeypatch.setenv("ORCHESTRATOR_DECISION_DEBUG_DUMP", str(target))
    LLMDecisionEngine.debug_dump("y" * (_DEBUG_DUMP_MAX_CHARS * 2), 1)
    body = target.read_text(encoding="utf-8")
    assert "truncated" in body
    assert len(body) < _DEBUG_DUMP_MAX_CHARS + 200


def test_prompt_declares_data_factory_agent_message_contract():
    """决策提示要求自然语言 + material_refs，不再教授旧 RPC 信封。"""
    prompt = LLMDecisionEngine(FakeDecisionModel([])).build_prompt(_context())
    system = prompt[0]["content"]
    assert "data-factory：goal 必须是清晰的自然语言任务说明" in system
    assert "文件必须分别放入 material_refs" in system
    assert "JSON 操作信封" not in system


def test_prompt_requires_catalog_data_alignment_before_developer():
    """新目录先校准数据；目录未变时复用，变化时只增量处理受影响 Intent。"""
    prompt = LLMDecisionEngine(FakeDecisionModel([])).build_prompt(_context())
    system = prompt[0]["content"]

    assert "目录—数据一致性门禁" in system
    assert "未返回新的正式目录引用时" in system
    assert "现有数据不因一次复核自动失效" in system
    assert "acceptance.formal_result.sha256" in system
    assert "调用 intent-agent-developer 或再次评测前必须先调用" in system
    assert "仅执行 data_inspection 目录—数据对齐检查" in system
    assert "不在同一次调用中混入条件式数据合成" in system
    assert "只重建、重标或删除受影响 Intent 的样本" in system
    assert "不得为少量目录变化默认全量重造" in system
    assert "不得把旧目录对应的数据交给 Developer" in system


def test_prompt_requires_latest_turn_bounded_operation_to_stop():
    """当前轮次明确收窄范围时，历史目标不得恢复后续流水线。"""
    prompt = LLMDecisionEngine(FakeDecisionModel([])).build_prompt(_context())
    system = prompt[0]["content"]

    assert "latest_query 是当前轮次范围的最高优先级依据" in system
    assert "不得扩大用户在 latest_query 中明确收窄的执行范围" in system
    assert "turn_actions_already_done 已记录该操作" in system
    assert "必须输出 finish_turn" in system
    assert "不得继续历史目标中的后续构建、评测或修正步骤" in system


def test_prompt_forbids_replaying_exhausted_hypothesis_from_user_goal():
    """长期目标不得覆盖当前轮已评测、低收益的修正事实。"""
    prompt = LLMDecisionEngine(FakeDecisionModel([])).build_prompt(_context())
    system = prompt[0]["content"]

    assert "user_goal 是会话最初建立的长期目标，不是当前轮动作指令" in system
    assert "禁止用 user_goal 选择目标 Agent、恢复旧假设" in system
    assert "视为本轮已耗尽" in system
    assert "best_candidate_artifact 非空时" in system
    assert "不得回退到历史 agents/ 产物" in system


async def test_prompt_keeps_decision_critical_fields_under_max_results():
    """评审 Major 回归：两个近满载荷结果不挤掉 prompt 尾部的决策关键字段。

    professional_agent_results 位于 digest 末尾，总截断优先吃结果字段；
    correction_budget / turn_actions_already_done 必须仍在提示词内。
    """
    pad = "x" * 3800
    results = tuple(
        FrozenAgentResultSummary(
            agent_id=AGENT_ID_INTENT_INGESTION,
            state="completed",
            payload_json=json.dumps(
                [{"status": "not_accepted", "padding": pad}],
                ensure_ascii=False,
            ),
        )
        for _ in range(2)
    )
    context = _context().model_copy(update={"turn_agent_results": results})
    engine = LLMDecisionEngine(FakeDecisionModel([_llm_payload()]))
    assert engine.max_context_chars == 6000

    _system, user = engine.build_prompt(context)

    assert user["content"].endswith("(truncated)")
    assert "correction_budget" in user["content"]
    assert "turn_actions_already_done" in user["content"]
    assert "professional_agent_results" in user["content"]
