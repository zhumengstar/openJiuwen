"""单智能体单元测试：决策分流、进件核验、放款核准、财务审核、旁路审计。"""

import pytest

from agent import agents, config, llm_env, tools


def _metrics(company):
    return tools.calculate_financial_metrics(company)


class TestDecideFlow:
    @pytest.mark.parametrize(
        "score,red_lines,decision,needs_human",
        [
            (96.0, [], "approved", False),
            (80.0, [], "approved", False),
            (79.9, [], "approved_with_condition", True),
            (50.0, [], "approved_with_condition", True),
            (49.9, [], "rejected", True),
            (96.0, ["命中红线"], "rejected", True),
        ],
    )
    def test_decide_flow(self, score, red_lines, decision, needs_human):
        assert agents.decide_flow(score, red_lines) == (decision, needs_human)


class TestIntake:
    @staticmethod
    def test_complete_materials(low_company, make_state):
        result = agents.run_intake(make_state(), low_company)
        assert result["complete"] is True
        assert result["missing"] == []

    @staticmethod
    def test_missing_materials(make_state):
        company = {
            "materials": {
                "营业执照": True,
                "近三年财务报表": False,
                "征信查询授权书": True,
                "贷款用途证明": False,
            },
            "financials": {"income": []},
        }
        result = agents.run_intake(make_state(), company)
        assert result["complete"] is False
        assert set(result["missing"]) == {"近三年财务报表", "贷款用途证明"}


class TestLLMOrFallback:
    @staticmethod
    def test_llm_success_returns_text(make_state):
        state = make_state()
        text = agents.llm_or_fallback(state, "actor", "p", "s", "FALLBACK")
        assert text == "MOCK_LLM_TEXT"
        assert state.events[-1]["action"] == "llm_generate"

    @staticmethod
    def test_llm_failure_returns_fallback(make_state, monkeypatch):
        def _raise(*args, **kwargs):
            raise RuntimeError("no api key")

        monkeypatch.setattr(llm_env, "call_llm", _raise)
        state = make_state()
        text = agents.llm_or_fallback(state, "actor", "p", "s", "FALLBACK")
        assert text == "FALLBACK"
        assert state.events[-1]["action"] == "llm_fallback"


class TestDisbursement:
    @staticmethod
    def test_approved_disburse(low_company, make_state):
        result = agents.run_disbursement(make_state(), low_company, "approved", 1000)
        assert result["disbursed"] is True
        assert result["voucher"]["loan_amount"] == 1000

    @staticmethod
    def test_rejected_no_disburse(low_company, make_state):
        result = agents.run_disbursement(make_state(), low_company, "rejected", 1000)
        assert result["disbursed"] is False

    @staticmethod
    def test_no_collateral_no_disburse(high_company, make_state):
        result = agents.run_disbursement(make_state(), high_company, "approved", 1000)
        assert result["disbursed"] is False


class TestFinanceReview:
    @staticmethod
    def test_flags_for_high_risk(high_company, make_state):
        result = agents.run_finance_review(make_state(), high_company, _metrics(high_company))
        assert len(result["flags"]) == 3

    @staticmethod
    def test_no_flags_for_low_risk(low_company, make_state):
        result = agents.run_finance_review(make_state(), low_company, _metrics(low_company))
        assert result["flags"] == []


class TestAudit:
    @staticmethod
    def test_audit_opinion(make_state):
        state = make_state()
        state.emit("A", "x", "y")
        result = agents.run_audit(state)
        assert result["event_count"] >= 1
        assert "opinion" in result
