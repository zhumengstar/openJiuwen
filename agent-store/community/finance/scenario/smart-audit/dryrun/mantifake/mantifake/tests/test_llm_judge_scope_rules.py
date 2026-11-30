"""LLMJudge 的 vlm_scope_rules 注入逻辑测试。"""
import os
import sys

sys.path.append(os.path.join(os.path.dirname(__file__), "..", "server"))
sys.path.append(os.path.join(os.path.dirname(__file__), "..", "server", "judgement"))

from judgement.llm_judge import LLMJudge, DEFAULT_PROMPT_TEMPLATE


def test_prompt_renders_with_scope_rules():
    """模板含 {vlm_scope_rules} 占位符，evaluate 能正确格式化。"""
    assert "{vlm_scope_rules}" in DEFAULT_PROMPT_TEMPLATE

    # 构造 LLMJudge 实例（不调用大模型，只验证提示词渲染）
    settings = {
        "llm_provider": "openai",
        "llm_base_url": "__YOUR_BASE_URL__",
        "llm_api_key": "__YOUR_API_KEY__",
        "llm_model": "gpt-4o-mini",
        "llm_temperature": 0.2,
        "llm_timeout": 600,
        "llm_max_retries": 2,
        "llm_prompt": DEFAULT_PROMPT_TEMPLATE,
    }
    judge = LLMJudge(settings)
    # 直接测 render_scope_rules → format 链路不抛 KeyError 即可
    rules = LLMJudge.render_scope_rules("足球票：姓名，座位号", "足球票")
    formatted = DEFAULT_PROMPT_TEMPLATE.format(
        scenario="足球票",
        ai_score_pct=10.0,
        tamper_score_pct=20.0,
        tamper_verdict_json='{"verdict":"real"}',
        ocr_layout_json="{}",
        detector_results_json="[]",
        vlm_scope_rules=rules or "（未配置）",
    )
    assert "足球票：姓名，座位号" in formatted
    assert "{vlm_scope_rules}" not in formatted


def test_render_scope_rules_filters_by_scenario():
    raw = (
        "足球票：姓名，座位号，比赛时间\n"
        "发票：发票代码，发票号码，金额\n"
        "火车票：乘车人，车次，座位"
    )
    # 只匹配足球票行
    foot = LLMJudge.render_scope_rules(raw, "足球票")
    assert "姓名" in foot
    assert "发票代码" not in foot
    assert "车次" not in foot

    # 模糊匹配：scenario='发票' 只返回发票行
    inv = LLMJudge.render_scope_rules(raw, "发票")
    assert "发票代码" in inv
    assert "姓名" not in inv


def test_render_scope_rules_empty_cases():
    # 空 raw
    assert LLMJudge.render_scope_rules("", "足球票") == ""
    # 空 scenario
    assert LLMJudge.render_scope_rules("足球票：姓名", "") == ""
    # 无匹配行
    assert LLMJudge.render_scope_rules("足球票：姓名", "发票") == ""


def test_render_scope_rules_scenario_name_longer_than_head():
    """场景名比票根类型长时也应匹配（双向子串）。

    复现 bug: scenario='足球票_最佳实践' 与 head='足球票' 之前因 `scen_lower in head`
    逻辑反了导致漏匹配，scope_rules_len=0。
    """
    raw = "足球票：姓名 座位号 比赛时间 比赛场地 参赛双方 赛区 球票编码"
    # 场景名 '足球票_最佳实践' 包含 '足球票' → 应命中
    result = LLMJudge.render_scope_rules(raw, "足球票_最佳实践")
    assert "足球票" in result
    assert "球票编码" in result
    # 反向：head 比场景名长也应命中
    result2 = LLMJudge.render_scope_rules("足球票_最佳实践：字段A", "足球票")
    assert "字段A" in result2
