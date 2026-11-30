"""核心状态层单元测试：CreditState 全生命周期状态与事件溯源。"""


class TestCreditState:
    @staticmethod
    def test_init(make_state):
        state = make_state("示例精密制造有限公司", 1000, "流动资金贷款")
        assert state.company_name == "示例精密制造有限公司"
        assert state.loan_amount == 1000
        assert state.loan_purpose == "流动资金贷款"
        assert state.status == "init"
        assert state.percent == 0
        assert state.stage == "初始化"
        assert state.risk_level is None
        assert state.needs_human_review is False
        assert state.events == []
        assert state.result == {}

    @staticmethod
    def test_emit_accumulates_seq(make_state):
        state = make_state()
        e1 = state.emit("A", "act", "d1")
        e2 = state.emit("B", "act", "d2")
        assert e1["seq"] == 1
        assert e2["seq"] == 2
        assert len(state.events) == 2
        assert state.events[0]["actor"] == "A"

    @staticmethod
    def test_update_partial(make_state):
        state = make_state()
        state.update(status="done", percent=100)
        assert state.status == "done"
        assert state.percent == 100
        assert state.stage == "初始化"  # 未更新的字段保持不变

    @staticmethod
    def test_set_result(make_state):
        state = make_state()
        state.set_result("risk", {"score": 96})
        assert state.result["risk"]["score"] == 96

    @staticmethod
    def test_to_dict(make_state):
        state = make_state()
        d = state.to_dict()
        assert d["company_name"] == state.company_name
        assert "events" in d
        assert "result" in d
