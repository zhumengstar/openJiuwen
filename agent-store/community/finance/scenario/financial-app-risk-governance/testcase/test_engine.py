# -*- coding: utf-8 -*-
"""engine.py 单元测试：风险分级规则引擎。

测试四级判定规则（高/中高/中/低）的边界条件与已知案例一致性。
"""

import pytest


class TestClassifyRisk:
    """classify_risk 短路判定测试。"""

    @staticmethod
    def test_high_risk_all_l3(app_ctx):
        """全 L3 → 高风险。"""
        from app.engine import classify_risk
        dims = {k: 'L3' for k in ['scenario', 'scale', 'impact', 'dependency', 'complexity']}
        result = classify_risk(dims)
        assert result['level'] == '高风险'
        assert len(result['trace']) == 1  # 命中高风险即止

    @staticmethod
    def test_high_risk_case1(app_ctx):
        """大额资金转账交易 L3,L2,L3,L3,L3 → 高风险。"""
        from app.engine import classify_risk
        dims = {'scenario': 'L3', 'scale': 'L2', 'impact': 'L3',
                'dependency': 'L3', 'complexity': 'L3'}
        result = classify_risk(dims)
        assert result['level'] == '高风险'

    @staticmethod
    def test_medium_high_risk_case1(app_ctx):
        """反洗钱 L2,L3,L2,L3,L2 → 中高风险。"""
        from app.engine import classify_risk
        dims = {'scenario': 'L2', 'scale': 'L3', 'impact': 'L2',
                'dependency': 'L3', 'complexity': 'L2'}
        result = classify_risk(dims)
        assert result['level'] == '中高风险'

    @staticmethod
    def test_medium_high_risk_case2(app_ctx):
        """反欺诈 L2,L3,L2,L2,L3 → 中高风险。"""
        from app.engine import classify_risk
        dims = {'scenario': 'L2', 'scale': 'L3', 'impact': 'L2',
                'dependency': 'L2', 'complexity': 'L3'}
        result = classify_risk(dims)
        assert result['level'] == '中高风险'

    @staticmethod
    def test_medium_risk_case1(app_ctx):
        """银行远程座席智能助手 L2,L2,L2,L1,L3 → 中风险。"""
        from app.engine import classify_risk
        dims = {'scenario': 'L2', 'scale': 'L2', 'impact': 'L2',
                'dependency': 'L1', 'complexity': 'L3'}
        result = classify_risk(dims)
        assert result['level'] == '中风险'

    @staticmethod
    def test_medium_risk_case2(app_ctx):
        """OCR证件识别 L2,L3,L2,L2,L2 → 中风险。"""
        from app.engine import classify_risk
        dims = {'scenario': 'L2', 'scale': 'L3', 'impact': 'L2',
                'dependency': 'L2', 'complexity': 'L2'}
        result = classify_risk(dims)
        assert result['level'] == '中风险'

    @staticmethod
    def test_low_risk_case1(app_ctx):
        """会议助手 L1,L1,L1,L1,L3 → 低风险。"""
        from app.engine import classify_risk
        dims = {'scenario': 'L1', 'scale': 'L1', 'impact': 'L1',
                'dependency': 'L1', 'complexity': 'L3'}
        result = classify_risk(dims)
        assert result['level'] == '低风险'

    @staticmethod
    def test_low_risk_all_l1(app_ctx):
        """全 L1 → 低风险。"""
        from app.engine import classify_risk
        dims = {k: 'L1' for k in ['scenario', 'scale', 'impact', 'dependency', 'complexity']}
        result = classify_risk(dims)
        assert result['level'] == '低风险'

    @staticmethod
    def test_low_risk_no_condition1_met(app_ctx):
        """前三类仅一类 L2，不满足中风险条件1 → 低风险。"""
        from app.engine import classify_risk
        dims = {'scenario': 'L2', 'scale': 'L1', 'impact': 'L1',
                'dependency': 'L1', 'complexity': 'L1'}
        result = classify_risk(dims)
        assert result['level'] == '低风险'

    @staticmethod
    def test_trace_contains_evaluated_rules(app_ctx):
        """trace 包含已评估的规则记录，命中等级在最后。"""
        from app.engine import classify_risk
        dims = {'scenario': 'L2', 'scale': 'L2', 'impact': 'L2',
                'dependency': 'L1', 'complexity': 'L3'}
        result = classify_risk(dims)
        assert result['level'] == '中风险'
        # 中风险是第3条规则，trace 应包含高、中高、中 3 条
        assert len(result['trace']) == 3
        assert result['trace'][0]['rule'] == '高风险'
        assert result['trace'][1]['rule'] == '中高风险'
        assert result['trace'][2]['rule'] == '中风险'

    @staticmethod
    def test_trace_full_when_low_risk(app_ctx):
        """低风险时 trace 包含全部 4 条规则记录。"""
        from app.engine import classify_risk
        dims = {k: 'L1' for k in ['scenario', 'scale', 'impact', 'dependency', 'complexity']}
        result = classify_risk(dims)
        assert result['level'] == '低风险'
        assert len(result['trace']) == 4


class TestEvalAllLevels:
    """eval_all_levels 全量判定测试。"""

    @staticmethod
    def test_returns_four_records(app_ctx):
        """始终返回 4 条判定记录。"""
        from app.engine import eval_all_levels
        dims = {k: 'L3' for k in ['scenario', 'scale', 'impact', 'dependency', 'complexity']}
        records = eval_all_levels(dims)
        assert len(records) == 4
        rules = [r['rule'] for r in records]
        assert rules == ['高风险', '中高风险', '中风险', '低风险']

    @staticmethod
    def test_each_record_has_required_fields(app_ctx):
        """每条记录含 rule/cond1/cond2/d1/d2 字段。"""
        from app.engine import eval_all_levels
        dims = {'scenario': 'L2', 'scale': 'L2', 'impact': 'L2',
                'dependency': 'L2', 'complexity': 'L2'}
        records = eval_all_levels(dims)
        for r in records:
            assert 'rule' in r
            assert 'cond1' in r
            assert 'cond2' in r
            assert 'd1' in r
            assert 'd2' in r
            assert isinstance(r['cond1'], bool)
            assert isinstance(r['cond2'], bool)

    @staticmethod
    def test_low_risk_always_true(app_ctx):
        """低风险条件始终为 True（兜底）。"""
        from app.engine import eval_all_levels
        dims = {k: 'L1' for k in ['scenario', 'scale', 'impact', 'dependency', 'complexity']}
        records = eval_all_levels(dims)
        low = records[3]
        assert low['rule'] == '低风险'
        assert low['cond1'] is True
        assert low['cond2'] is True

    @staticmethod
    def test_high_risk_conditions_met(app_ctx):
        """高风险条件1和条件2同时满足。"""
        from app.engine import eval_all_levels
        # 前三类: L3,L2,L3 → l3_cnt=2, l2p_cnt=3 → cond1=True
        # 模型: L3,L3 → cond2=True
        dims = {'scenario': 'L3', 'scale': 'L2', 'impact': 'L3',
                'dependency': 'L3', 'complexity': 'L3'}
        records = eval_all_levels(dims)
        assert records[0]['cond1'] is True
        assert records[0]['cond2'] is True

    @staticmethod
    def test_high_risk_cond1_not_met(app_ctx):
        """高风险条件1不满足（l3_cnt < 2）。"""
        from app.engine import eval_all_levels
        # 前三类: L3,L2,L2 → l3_cnt=1 → cond1=False
        dims = {'scenario': 'L3', 'scale': 'L2', 'impact': 'L2',
                'dependency': 'L3', 'complexity': 'L3'}
        records = eval_all_levels(dims)
        assert records[0]['cond1'] is False

    @staticmethod
    def test_high_risk_cond2_not_met(app_ctx):
        """高风险条件2不满足（模型两类未全达L3）。"""
        from app.engine import eval_all_levels
        # 前三类: L3,L2,L3 → cond1=True
        # 模型: L3,L2 → cond2=False
        dims = {'scenario': 'L3', 'scale': 'L2', 'impact': 'L3',
                'dependency': 'L3', 'complexity': 'L2'}
        records = eval_all_levels(dims)
        assert records[0]['cond1'] is True
        assert records[0]['cond2'] is False


class TestKnownCasesConsistency:
    """已知案例计算值验证。"""

    @pytest.mark.parametrize('dims,expected', [
        # 高风险
        ({'scenario': 'L3', 'scale': 'L2', 'impact': 'L3', 'dependency': 'L3', 'complexity': 'L3'}, '高风险'),
        # 中高风险
        ({'scenario': 'L2', 'scale': 'L3', 'impact': 'L2', 'dependency': 'L3', 'complexity': 'L2'}, '中高风险'),
        ({'scenario': 'L2', 'scale': 'L3', 'impact': 'L2', 'dependency': 'L2', 'complexity': 'L3'}, '中高风险'),
        ({'scenario': 'L3', 'scale': 'L2', 'impact': 'L2', 'dependency': 'L3', 'complexity': 'L2'}, '中高风险'),
        # 中风险
        ({'scenario': 'L2', 'scale': 'L2', 'impact': 'L2', 'dependency': 'L1', 'complexity': 'L3'}, '中风险'),
        ({'scenario': 'L2', 'scale': 'L3', 'impact': 'L2', 'dependency': 'L2', 'complexity': 'L2'}, '中风险'),
        # 低风险
        ({'scenario': 'L1', 'scale': 'L1', 'impact': 'L1', 'dependency': 'L1', 'complexity': 'L3'}, '低风险'),
    ])
    @staticmethod
    def test_known_case_computed(app_ctx, dims, expected):
        """已知案例的规则引擎计算值。"""
        from app.engine import classify_risk
        result = classify_risk(dims)
        assert result['level'] == expected
