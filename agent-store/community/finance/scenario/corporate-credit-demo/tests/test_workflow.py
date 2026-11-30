"""Swarm 协同与流程集成测试：低/中/高风险三条链路 + 风控/财务双岗人工决策闭环。"""

from agent import engine


def _run(company_name):
    return engine.run_credit_application(company_name, 1000, "流动资金贷款")


class TestLowRiskAutoFlow:
    @staticmethod
    def test_low_risk_auto_approve():
        state = _run("示例精密制造有限公司")
        assert state.status == "done"
        assert state.risk_level == "low"
        assert state.needs_human_review is False
        assert state.result["decision"]["decision"] == "approved"
        assert state.result["disbursement"]["disbursed"] is True
        assert "audit" in state.result
        assert len(state.events) >= 5


class TestMediumRiskReviewFlow:
    @staticmethod
    def test_medium_risk_pending_review():
        state = _run("示例纺织科技有限公司")
        assert state.status == "pending_risk_review"
        assert state.risk_level == "medium"
        assert state.needs_human_review is True
        assert state.result["decision"]["decision"] == "approved_with_condition"
        assert "disbursement" not in state.result

    @staticmethod
    def test_medium_risk_human_reject():
        state = _run("示例纺织科技有限公司")
        engine.finalize_application(state, "rejected")
        assert state.status == "done"
        assert state.human_decision == "rejected"
        assert state.result["disbursement"]["disbursed"] is False

    @staticmethod
    def test_medium_risk_human_approve():
        state = _run("示例纺织科技有限公司")
        engine.finalize_application(state, "approved")
        # 风控审批通过后流转财务放款岗，尚未放款
        assert state.status == "pending_finance_review"
        engine.finalize_finance(state, "approved")
        assert state.status == "done"
        assert state.result["disbursement"]["disbursed"] is True


class TestHighRiskFuseFlow:
    @staticmethod
    def test_high_risk_pending_review():
        state = _run("示例贸易集团有限公司")
        assert state.status == "pending_risk_review"
        assert state.risk_level == "high"
        assert state.needs_human_review is True
        assert state.result["decision"]["decision"] == "rejected"
        assert len(state.result["risk"]["compliance"]["veto"]) == 6

    @staticmethod
    def test_high_risk_human_reject_no_disburse():
        state = _run("示例贸易集团有限公司")
        engine.finalize_application(state, "rejected")
        assert state.status == "done"
        assert state.result["disbursement"]["disbursed"] is False
