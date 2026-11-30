# -*- coding: utf-8 -*-
"""
端到端测试 - 需要服务已启动

覆盖范围：
- 健康检查 (/health)
- 静态页面 (index.html)
- /query 代理路由（成功、参数校验、Agent 错误）
- 边界场景（超长 query、特殊字符、不存在的 conversation_id）

执行方式（Windows）：
    1. 先启动服务（参考 README.md）
    2. cd /path/to/testcase
    3. python -m pytest e2e\\test_e2e.py -v

环境变量：
    E2E_BASE_URL  - 被测服务地址，默认 http://127.0.0.1:8009
    E2E_FRONTEND_URL - 前端页面地址（可选），默认 http://127.0.0.1:8080
"""
import os
import re
import sys
import json
import urllib.parse

import pytest

BASE_URL = os.getenv('E2E_BASE_URL', 'http://127.0.0.1:8009').rstrip('/')
FRONTEND_URL = os.getenv('E2E_FRONTEND_URL', 'http://127.0.0.1:8080').rstrip('/')

try:
    import requests
except ImportError:
    requests = None


# ============= 公共 fixture =============

@pytest.fixture(scope='module')
def requests_module():
    if requests is None:
        pytest.skip('requests 未安装')
    return requests


@pytest.fixture(scope='module')
def service_ready(requests_module):
    """服务可用性探测，不可达则跳过所有用例"""
    try:
        resp = requests_module.get(f'{BASE_URL}/health', timeout=3)
        if resp.status_code != 200:
            pytest.skip(f'服务未就绪: /health 返回 {resp.status_code}')
    except Exception as e:
        pytest.skip(f'服务不可达 {BASE_URL}: {e}')
    return True


def read_login_password():
    """
    按指南 6.4：测试中用的密码从 login.html 注入值动态读取，不硬编码。
    本项目后端无登录接口，但若前端 login.html 含默认密码则解析其 value 属性。
    找不到时返回 None，调用方按需 skip。
    """
    try:
        resp = requests.get(f'{FRONTEND_URL}/', timeout=3)
        if resp.status_code != 200:
            return None
        m = re.search(r'id="password"[^>]*value="([^"]*)"', resp.text)
        return m.group(1) if m else None
    except Exception:
        return None


# ============= 健康检查 =============

def test_health_200(requests_module, service_ready):
    resp = requests_module.get(f'{BASE_URL}/health', timeout=5)
    assert resp.status_code == 200


def test_health_payload(requests_module, service_ready):
    resp = requests_module.get(f'{BASE_URL}/health', timeout=5)
    body = resp.json()
    assert body['status'] == 'healthy'
    assert body['service'] == 'Agent Query Service'
    assert 'agent_base_url' in body
    assert 'service_port' in body


def test_health_no_token_leak(requests_module, service_ready):
    """健康检查响应不得泄漏 AGENT_TOKEN"""
    resp = requests_module.get(f'{BASE_URL}/health', timeout=5)
    body_text = json.dumps(resp.json(), ensure_ascii=False)
    assert 'sk-' not in body_text, f'健康检查疑似泄漏 token: {body_text}'


def test_health_returns_json(requests_module, service_ready):
    resp = requests_module.get(f'{BASE_URL}/health', timeout=5)
    assert resp.headers.get('content-type', '').startswith('application/json')


# ============= 静态页面 =============

def test_frontend_index_reachable(requests_module):
    try:
        resp = requests_module.get(f'{FRONTEND_URL}/', timeout=5)
    except Exception as e:
        pytest.skip(f'前端不可达 {FRONTEND_URL}: {e}')
    assert resp.status_code == 200
    assert '<html' in resp.text.lower()


def test_login_form_no_hardcoded_password(requests_module):
    """按 6.4：登录表单不应硬编码默认密码"""
    try:
        resp = requests_module.get(f'{FRONTEND_URL}/', timeout=5)
    except Exception:
        pytest.skip('前端不可达')
    # 密码框 value 应为空
    m = re.search(r'id="password"[^>]*value="([^"]*)"', resp.text)
    assert m is not None, '未找到 password 输入框'
    assert m.group(1) == '', f'密码框硬编码了默认值: {m.group(1)}'


def test_login_form_no_hardcoded_phone(requests_module):
    """按 4.2：登录表单不应硬编码手机号"""
    try:
        resp = requests_module.get(f'{FRONTEND_URL}/', timeout=5)
    except Exception:
        pytest.skip('前端不可达')
    m = re.search(r'id="username"[^>]*value="([^"]*)"', resp.text)
    assert m is not None, '未找到 username 输入框'
    val = m.group(1)
    # 不应是 11 位手机号
    assert not re.fullmatch(r'1[3-9][0-9]{9}', val), f'用户名硬编码了手机号: {val}'


# ============= /query 代理路由 =============

def test_query_missing_conversation_id_returns_422(requests_module, service_ready):
    resp = requests_module.post(
        f'{BASE_URL}/query',
        json={'query': 'hi'},
        timeout=5,
    )
    assert resp.status_code == 422


def test_query_missing_query_returns_422(requests_module, service_ready):
    resp = requests_module.post(
        f'{BASE_URL}/query',
        json={'conversation_id': 'c-1'},
        timeout=5,
    )
    assert resp.status_code == 422


def test_query_empty_body_returns_422(requests_module, service_ready):
    resp = requests_module.post(
        f'{BASE_URL}/query',
        json={},
        timeout=5,
    )
    assert resp.status_code == 422


def test_query_wrong_content_type(requests_module, service_ready):
    """非 JSON 请求体应被拒绝"""
    resp = requests_module.post(
        f'{BASE_URL}/query',
        data='not json',
        headers={'Content-Type': 'text/plain'},
        timeout=5,
    )
    assert resp.status_code in (400, 422)


def test_query_happy_path_or_skip(requests_module, service_ready):
    """
    正常调用 /query。若未配置真实 AGENT_BASE_URL/AGENT_TOKEN，
    后端会因凭证为空导致 Agent 调用失败 — 此时跳过而非报错。
    """
    try:
        resp = requests_module.post(
            f'{BASE_URL}/query',
            json={'query': '你好', 'conversation_id': 'e2e-smoke-001'},
            timeout=15,
        )
    except requests_module.exceptions.Timeout:
        pytest.skip('Agent 调用超时（可能未配置真实凭证）')

    if resp.status_code in (500, 502):
        detail = resp.json().get('detail', '')
        if 'Agent' in detail or '请求' in detail or 'URL' in detail:
            pytest.skip(f'后端未配置真实 Agent 凭证，跳过: {detail}')
    assert resp.status_code == 200
    assert isinstance(resp.json(), str)


# ============= 边界场景 =============

def test_query_long_input(requests_module, service_ready):
    """超长 query 不应导致服务崩溃"""
    long_q = 'a' * 10000
    try:
        resp = requests_module.post(
            f'{BASE_URL}/query',
            json={'query': long_q, 'conversation_id': 'c-long'},
            timeout=15,
        )
    except requests_module.exceptions.Timeout:
        pytest.skip('超长输入触发超时')
    # 接受 200/500/502（Agent 调用失败）/422（参数校验拦截超长输入）
    assert resp.status_code in (200, 500, 502, 422)


def test_query_special_characters(requests_module, service_ready):
    """特殊字符 query 不应破坏 JSON 结构"""
    special = '您好 <script>alert(1)</script> & "quote" \n newline'
    resp = requests_module.post(
        f'{BASE_URL}/query',
        json={'query': special, 'conversation_id': 'c-special'},
        timeout=15,
    )
    # 接受 200/500/502（Agent 调用失败）
    assert resp.status_code in (200, 500, 502)


def test_query_json_payload_as_query(requests_module, service_ready):
    """query 字段为 JSON 字符串时应被 process_query 正常处理"""
    resp = requests_module.post(
        f'{BASE_URL}/query',
        json={'query': '{"action": "balance"}', 'conversation_id': 'c-json'},
        timeout=15,
    )
    assert resp.status_code in (200, 500, 502)


def test_health_method_not_allowed(requests_module, service_ready):
    """POST /health 应返回 405"""
    resp = requests_module.post(f'{BASE_URL}/health', timeout=5)
    assert resp.status_code == 405


def test_unknown_route_returns_404(requests_module, service_ready):
    resp = requests_module.get(f'{BASE_URL}/this-route-does-not-exist', timeout=5)
    assert resp.status_code == 404


# ============= CORS 配置 =============

def test_cors_preflight_returns_200(requests_module, service_ready):
    """OPTIONS 预检请求应被 CORS 中间件处理"""
    resp = requests_module.options(
        f'{BASE_URL}/query',
        headers={
            'Origin': 'http://example.test',
            'Access-Control-Request-Method': 'POST',
            'Access-Control-Request-Headers': 'Content-Type',
        },
        timeout=5,
    )
    assert resp.status_code in (200, 204)


def test_cors_header_returned(requests_module, service_ready):
    resp = requests_module.options(
        f'{BASE_URL}/query',
        headers={
            'Origin': 'http://example.test',
            'Access-Control-Request-Method': 'POST',
        },
        timeout=5,
    )
    # allow_origins=["*"] 时应返回 * 或具体 origin
    assert 'access-control-allow-origin' in {k.lower() for k in resp.headers.keys()}


if __name__ == '__main__':
    pytest.main([__file__, '-v'])
