# -*- coding: utf-8 -*-
"""
单元测试 - 不依赖外部服务（IAM、智能体平台、RAGFlow 全部 mock 或跳过）

覆盖范围：
- 配置加载（AGENT_BASE_URL / AGENT_TOKEN / SERVICE_PORT 从环境变量读取）
- 数据处理（process_query 区分 JSON 与自然语言）
- 健康检查路由（/health）
- 代理转发逻辑（send_to_agent 模拟 Agent 响应）
- 认证/凭证逻辑（Authorization header 拼装）

执行方式（Windows）：
    cd /path/to/testcase
    python -m pytest ut\\test_all.py -v
"""
import importlib
import json
import re
import os
import sys
from unittest import mock

import pytest

# backend 导入由同目录 pytest.ini 的 pythonpath 提供
BACKEND_DIR = os.path.abspath(os.path.join(
    os.path.dirname(__file__), '..', '..', '..',
    'dryrun', 'backend'))


@pytest.fixture
def fresh_main():
    """每个用例独立加载 main 模块，避免环境变量串扰"""
    import main
    importlib.reload(main)
    return main


# ============= 配置加载 =============

def test_agent_base_url_from_env(fresh_main, monkeypatch):
    monkeypatch.setenv('AGENT_BASE_URL', 'https://example.test/v1/agents/agent-x/conversations/')
    monkeypatch.setenv('AGENT_TOKEN', 'token-xyz')
    import main
    importlib.reload(main)
    assert main.AGENT_BASE_URL == 'https://example.test/v1/agents/agent-x/conversations/'
    assert main.AGENT_TOKEN == 'token-xyz'


def test_config_defaults_empty_when_env_missing(fresh_main, monkeypatch):
    monkeypatch.delenv('AGENT_BASE_URL', raising=False)
    monkeypatch.delenv('AGENT_TOKEN', raising=False)
    import main
    importlib.reload(main)
    assert main.AGENT_BASE_URL == ''
    assert main.AGENT_TOKEN == ''


def test_service_port_default(fresh_main, monkeypatch):
    monkeypatch.delenv('SERVICE_PORT', raising=False)
    import main
    importlib.reload(main)
    assert main.SERVICE_PORT == 8000


def test_service_port_from_env(fresh_main, monkeypatch):
    monkeypatch.setenv('SERVICE_PORT', '8009')
    import main
    importlib.reload(main)
    assert main.SERVICE_PORT == 8009


def test_service_port_invalid_falls_back(fresh_main, monkeypatch):
    monkeypatch.setenv('SERVICE_PORT', 'not-a-port')
    import main
    with pytest.raises(ValueError):
        importlib.reload(main)


# ============= 数据处理 =============

def test_natural_language_passthrough(fresh_main):
    result = fresh_main.process_query('帮我查一下余额')
    assert result == '帮我查一下余额'


def test_json_string_normalized(fresh_main):
    raw = '{"name": "客户A", "amount": 100}'
    result = fresh_main.process_query(raw)
    parsed = json.loads(result)
    assert parsed['name'] == '客户A'
    assert parsed['amount'] == 100


def test_json_with_chinese_kept(fresh_main):
    raw = '{"query": "转账"}'
    result = fresh_main.process_query(raw)
    assert '\\u' not in result  # ensure_ascii=False 生效
    assert '转账' in result


def test_invalid_json_returns_raw(fresh_main):
    raw = '{not valid json'
    result = fresh_main.process_query(raw)
    assert result == raw


def test_empty_string(fresh_main):
    assert fresh_main.process_query('') == ''


def test_json_array(fresh_main):
    raw = '[1, 2, 3]'
    result = fresh_main.process_query(raw)
    assert json.loads(result) == [1, 2, 3]


# ============= 健康检查路由 =============

def test_health_returns_200(fresh_main):
    from fastapi.testclient import TestClient
    client = TestClient(fresh_main.app)
    resp = client.get('/health')
    assert resp.status_code == 200


def test_health_payload_fields(fresh_main, monkeypatch):
    monkeypatch.setenv('AGENT_BASE_URL', 'https://test.test/v1/x/')
    monkeypatch.setenv('SERVICE_PORT', '8009')
    import main
    importlib.reload(main)
    from fastapi.testclient import TestClient
    client = TestClient(main.app)
    body = client.get('/health').json()
    assert body['status'] == 'healthy'
    assert body['service'] == 'Agent Query Service'
    assert body['agent_base_url'] == 'https://test.test/v1/x/'
    assert body['service_port'] == 8009


def test_health_no_token_leak(fresh_main, monkeypatch):
    """健康检查不能泄漏 AGENT_TOKEN"""
    monkeypatch.setenv('AGENT_TOKEN', '__YOUR_API_KEY__')
    import main
    importlib.reload(main)
    from fastapi.testclient import TestClient
    client = TestClient(main.app)
    body = client.get('/health').json()
    body_str = json.dumps(body, ensure_ascii=False)
    assert '__YOUR_API_KEY__' not in body_str


# ============= 代理转发逻辑 =============

def test_authorization_header_uses_token(fresh_main, monkeypatch):
    monkeypatch.setenv('AGENT_TOKEN', 'token-abc')
    import main
    importlib.reload(main)

    captured = {}

    class FakeResp:
        @staticmethod
        def raise_for_status():
            pass

        @staticmethod
        def json():
            return {'messages': [{'content': 'hello from agent'}]}

    def fake_post(url, headers=None, json_data=None, **kwargs):
        captured['url'] = url
        captured['headers'] = headers
        captured['json_data'] = json_data
        return FakeResp()

    monkeypatch.setattr(main.requests, 'post', fake_post)
    main.send_to_agent('你好', 'conv-123')
    assert captured['headers']['Authorization'] == 'Bearer token-abc'


def test_url_assembles_with_conversation_id(fresh_main, monkeypatch):
    monkeypatch.setenv('AGENT_BASE_URL', 'https://agent.test/v1/agents/a/conversations/')
    import main
    importlib.reload(main)

    captured = {}

    class FakeResp:
        @staticmethod
        def raise_for_status():
            pass

        @staticmethod
        def json():
            return {'messages': [{'content': 'ok'}]}

    def fake_post(url, headers=None, json_data=None, **kwargs):
        captured['url'] = url
        return FakeResp()

    monkeypatch.setattr(main.requests, 'post', fake_post)
    main.send_to_agent('q', 'conv-xyz')
    assert captured['url'] == 'https://agent.test/v1/agents/a/conversations/conv-xyz?version=latest&type=controller'


def test_returns_first_message_content(fresh_main, monkeypatch):
    import main
    importlib.reload(main)

    class FakeResp:
        @staticmethod
        def raise_for_status():
            pass

        @staticmethod
        def json():
            return {'messages': [{'content': 'first'}, {'content': 'second'}]}

    monkeypatch.setattr(main.requests, 'post', lambda *a, **kw: FakeResp())
    assert main.send_to_agent('q', 'c') == 'first'


def test_returns_full_json_when_no_messages(fresh_main, monkeypatch):
    import main
    importlib.reload(main)

    class FakeResp:
        @staticmethod
        def raise_for_status():
            pass

        @staticmethod
        def json():
            return {'error': 'something'}

    monkeypatch.setattr(main.requests, 'post', lambda *a, **kw: FakeResp())
    result = main.send_to_agent('q', 'c')
    assert json.loads(result)['error'] == 'something'


def test_request_exception_raises_http_502(fresh_main, monkeypatch):
    import main
    importlib.reload(main)
    from fastapi import HTTPException
    import requests as req

    def fake_post(*a, **kw):
        raise req.exceptions.RequestException('network down')

    monkeypatch.setattr(main.requests, 'post', fake_post)
    with pytest.raises(HTTPException) as exc_info:
        main.send_to_agent('q', 'c')
    assert exc_info.value.status_code == 502


# ============= /query 路由 =============

def test_query_missing_field_returns_422(fresh_main):
    from fastapi.testclient import TestClient
    client = TestClient(fresh_main.app)
    resp = client.post('/query', json={'query': 'hi'})  # 缺 conversation_id
    assert resp.status_code == 422


def test_query_empty_body_returns_422(fresh_main):
    from fastapi.testclient import TestClient
    client = TestClient(fresh_main.app)
    resp = client.post('/query', json={})
    assert resp.status_code == 422


def test_query_happy_path(fresh_main, monkeypatch):
    from fastapi.testclient import TestClient
    monkeypatch.setattr(fresh_main, 'send_to_agent', lambda q, c: f'echo:{q}:{c}')
    client = TestClient(fresh_main.app)
    resp = client.post('/query', json={'query': '你好', 'conversation_id': 'conv-1'})
    assert resp.status_code == 200
    assert resp.json() == 'echo:你好:conv-1'


def test_query_propagates_500(fresh_main, monkeypatch):
    from fastapi.testclient import TestClient
    from fastapi import HTTPException

    def fake_send(query, conv_id):
        raise HTTPException(status_code=500, detail='agent error')

    monkeypatch.setattr(fresh_main, 'send_to_agent', fake_send)
    client = TestClient(fresh_main.app)
    resp = client.post('/query', json={'query': 'q', 'conversation_id': 'c'})
    assert resp.status_code == 500


# ============= 凭证不硬编码校验 =============

def test_main_py_no_hardcoded_sk_token():
    """main.py 不应硬编码 __YOUR_API_KEY__（应从环境变量读取）"""
    with open(os.path.join(BACKEND_DIR, 'main.py'), 'r', encoding='utf-8') as f:
        content = f.read()
    # 不应出现 sk- 开头的长 token（占位符 '__YOUR_API_KEY__' 等测试值不在此文件中）
    matches = re.findall(r'sk-[A-Za-z0-9]{20,}', content)
    assert not matches, f'main.py 不应硬编码 __YOUR_API_KEY__，发现: {matches}'


def test_main_py_no_hardcoded_internal_ip():
    """main.py 不应硬编码任何具体 IP 地址（应从环境变量读取）"""
    with open(os.path.join(BACKEND_DIR, 'main.py'), 'r', encoding='utf-8') as f:
        content = f.read()
    ip_pattern = re.compile(
        r'\b(?:\d{1,3}\.){3}\d{1,3}\b'
    )
    # 允许 0.0.0.0（uvicorn 监听地址）和 127.0.0.1（localhost 示例）
    matches = [m for m in ip_pattern.findall(content) if m not in ('0.0.0.0', '127.0.0.1')]
    assert not matches, f'main.py 不应硬编码 IP 地址，发现: {matches}'


def test_env_file_no_real_credentials():
    """env 文件不应含真实凭证（__YOUR_API_KEY__ / 具体 IP / UUID）"""
    env_path = os.path.join(BACKEND_DIR, '.env')
    if not os.path.exists(env_path):
        pytest.skip('.env 不存在')
    with open(env_path, 'r', encoding='utf-8') as f:
        content = f.read()
    # 不含 __YOUR_API_KEY__
    assert not re.search(r'sk-[A-Za-z0-9]{20,}', content), 'env 含真实 __YOUR_API_KEY__'
    # 不含具体 IP（占位符 __YOUR_*__ 不匹配数字 IP）
    assert not re.search(r'\b(?:\d{1,3}\.){3}\d{1,3}\b', content), 'env 含具体 IP 地址'
    # 不含完整 UUID
    assert not re.search(
        r'[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}',
        content,
    ), 'env 含 UUID'


if __name__ == '__main__':
    pytest.main([__file__, '-v'])
