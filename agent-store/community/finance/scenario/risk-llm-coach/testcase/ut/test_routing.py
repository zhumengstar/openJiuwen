"""路由解析测试：关键词命中 / 优先级 / 数值抽取 / 未识别。"""

import pytest
from coach.registry import route_by_rules


def test_registry_has_six_engines(registry):
    assert set(registry.keys()) == {"liqrisk", "mktrisk", "oprisk", "ftp", "debt", "entity"}
    for eid, spec in registry.items():
        assert spec.agent_dir
        assert spec.defaults


def test_route_liquidity(registry):
    r = route_by_rules("帮我分析银行流动性覆盖率 LCR 是否达标", registry)
    assert r.engine_id == "liqrisk"
    assert "LCR" in r.matched_keywords


def test_route_market_var(registry):
    r = route_by_rules("算一下交易组合的 10 天 VaR 和压力情景", registry)
    assert r.engine_id == "mktrisk"


def test_route_oprisk(registry):
    r = route_by_rules("统计操作风险欺诈损失事件并计量新标准法资本", registry)
    assert r.engine_id == "oprisk"


def test_route_ftp(registry):
    r = route_by_rules("帮我做 FTP 内部资金定价与客户盈利分析", registry)
    assert r.engine_id == "ftp"


def test_route_debt_vs_entity(registry):
    r = route_by_rules("对 5000 笔债券债务做违约概率和评分", registry)
    assert r.engine_id == "debt"
    r2 = route_by_rules("评估企业主体信用评级", registry)
    assert r2.engine_id == "entity"
    r3 = route_by_rules("对 3000 家企业评级", registry)
    assert r3.engine_id == "entity"
    # 数值优先落到该引擎首个规模字段
    assert r3.params.get("n_samples") == 3000


def test_unknown_raises(registry):
    with pytest.raises(ValueError):
        route_by_rules("今天天气怎么样", registry)


def test_route_message_without_llm(registry, llm_off):
    from coach.coordinator import handle_message

    # llm 未配置时应直接走规则，且 routed_by=rule
    out = handle_message(
        "分析银行流动性覆盖率 LCR", registry=registry, llm_config=llm_off, artifacts_root="output/test_artifacts"
    )
    assert out["help"] is False
    assert out["intent"]["engine_id"] == "liqrisk"
    assert out["result"].get("error") is None
    assert out["result"].get("engine_id") == "liqrisk"
    assert len(out["result"].get("summary_rows", [])) >= 5
    assert out["reply_source"] == "fallback"
