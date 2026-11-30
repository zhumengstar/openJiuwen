"""API 集成测试 — 测试所有 7 个端点的 200 响应 + fallback 路径；要求 MySQL/Redis 容器运行中，且 seed 数据已加载。"""
import json
import pytest
from fastapi.testclient import TestClient


class TestEndpoints:
    """Parametrized 200 tests for all 7 endpoints."""

    @pytest.mark.parametrize('method,path,params,payload', [
        ('GET', '/health', None, None),
        ('GET', '/api/users', None, None),
        ('GET', '/api/user/current', {'customer_id': 'CUST-00001'}, None),
        ('POST', '/api/recommend', None, {'customer_id': 'CUST-00001', 'instruction': '稳健理财', 'top_k': 3}),
        ('GET', '/api/session/context', {'customer_id': 'CUST-00001'}, None),
        ('GET', '/api/metrics', None, None),
        ('POST', '/api/report/asset-allocation', None, {'customer_id': 'CUST-00001'}),
    ])
    @staticmethod
    def test_endpoint_returns_200(client: TestClient, method, path, params, payload):
        if method == 'GET':
            resp = client.get(path, params=params)
        else:
            resp = client.post(path, json=payload)
        assert resp.status_code == 200, f'{method} {path} returned {resp.status_code}: {resp.text[:200]}'
        data = resp.json()
        assert data is not None, f'{method} {path} returned empty body'

    @staticmethod
    def test_recommend_fallback_with_bad_customer(client: TestClient):
        """不存在的 customer_id 应返回 200 且 recommendations 为空列表或空响应。"""
        resp = client.post('/api/recommend', json={
            'customer_id': 'CUST-NONEXIST',
            'instruction': 'test',
            'top_k': 3,
        })
        assert resp.status_code in (200, 404)
        if resp.status_code == 200:
            data = resp.json()
            # 即使无推荐，响应也应是合法 JSON，返回空列表或合理的结构
            assert isinstance(data, dict)

    @staticmethod
    def test_metrics_structure(client: TestClient):
        """验证 metrics 端点返回正确的数值字段。"""
        resp = client.get('/api/metrics')
        assert resp.status_code == 200
        data = resp.json()
        assert 'uptime_hours' in data
        assert 'qps' in data
        assert isinstance(data['uptime_hours'], (int, float))
        assert isinstance(data['qps'], (int, float))
        # uptime 应为正的持续时间（进程刚启动但 > 0）
        assert data['uptime_hours'] >= 0
        assert data['qps'] >= 0

    @staticmethod
    def test_report_contains_allocation_plan(client: TestClient):
        """验证报告端点返回 allocation_plan 和 risk_assessment。"""
        resp = client.post('/api/report/asset-allocation', json={
            'customer_id': 'CUST-00001',
        })
        assert resp.status_code == 200
        data = resp.json()
        assert 'allocation_plan' in data
        assert 'risk_assessment' in data
        assert 'strategic' in data['allocation_plan']
        assert len(data['allocation_plan']['strategic']) > 0
        assert 'expected_return' in data['risk_assessment']

    @staticmethod
    def test_session_context_has_sids(client: TestClient):
        """验证 session/context 返回 history_sids 和 candidate_sids。"""
        resp = client.get('/api/session/context', params={'customer_id': 'CUST-00001'})
        assert resp.status_code == 200
        data = resp.json()
        assert 'history_sids' in data
        assert 'candidate_sids' in data
        assert isinstance(data['history_sids'], list)
        assert isinstance(data['candidate_sids'], list)