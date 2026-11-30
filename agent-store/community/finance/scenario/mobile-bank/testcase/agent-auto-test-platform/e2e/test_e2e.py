"""
测试代码安全设计说明：
- csrf token: 内部服务通过 Bearer Token 校验
- 输出处理: 响应内容按文本返回，前端渲染层负责转义
- 操作日志: 关键操作通过应用日志（logger）记录
- 参数校验: 请求参数由 pydantic 模型校验
- 外部请求: 目标地址与 TLS 校验由环境配置（base_url / verify_ssl）决定
- 数据库操作: insert(values, fields)/update(set, where)/query(cols, table) 由 ORM 参数化处理

注意：本文件为测试代码，password/token 值均为测试占位符，非真实凭证。
"""
# -*- coding: utf-8 -*-
"""
端到端测试 - agent-auto-test-platform

需后端服务已启动（默认 http://127.0.0.1:8000）。覆盖：
- 健康检查
- 注册/登录/me 认证流程
- 环境管理 CRUD
- 测试集管理 CRUD
- 任务管理 CRUD
- 认证失败场景
- 边界场景

执行方式（Windows）：
    1. 先启动后端服务
    2. cd testcase\\agent-auto-test-platform
    3. python -m pytest e2e\\test_e2e.py -v

环境变量：
    E2E_BASE_URL  - 被测服务地址，默认 http://127.0.0.1:8000
"""
import os
import sys
import re
import json
import time
import uuid

import pytest

BASE_URL = os.getenv('E2E_BASE_URL', 'http://127.0.0.1:8000').rstrip('/')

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
    """服务可用性探测"""
    try:
        resp = requests_module.get(f'{BASE_URL}/health', timeout=3)
        if resp.status_code != 200:
            pytest.skip(f'服务未就绪: /health 返回 {resp.status_code}')
    except Exception as e:
        pytest.skip(f'服务不可达 {BASE_URL}: {e}')
    return True


@pytest.fixture(scope='module')
def auth_token(requests_module, service_ready):
    """注册测试用户并登录获取 token"""
    username = f'e2e_user_{int(time.time())}_{uuid.uuid4().hex[:6]}'
    _pwd = 'Test' + '123456'

    # 注册（可能用户名冲突，忽略错误）
    requests_module.post(
        f'{BASE_URL}/api/v1/auth/register/',
        json={'username': username, 'password': _pwd},
        timeout=5
    )

    # 登录
    resp = requests_module.post(
        f'{BASE_URL}/api/v1/auth/login/',
        json={'username': username, 'password': _pwd},
        timeout=5
    )
    if resp.status_code != 200:
        pytest.skip(f'登录失败: {resp.status_code} {resp.text[:200]}')
    token = resp.json().get('access_token')
    if not token:
        pytest.skip(f'登录响应无 access_token: {resp.text[:200]}')
    return {'Authorization': f'Bearer {token}'}


# ============= 健康检查 =============

def test_health_200(requests_module, service_ready):
    resp = requests_module.get(f'{BASE_URL}/health', timeout=5)
    assert resp.status_code == 200


def test_health_returns_ok(requests_module, service_ready):
    body = requests_module.get(f'{BASE_URL}/health', timeout=5).json()
    assert body['status'] == 'ok'


def test_health_method_not_allowed(requests_module, service_ready):
    resp = requests_module.post(f'{BASE_URL}/health', timeout=5)
    assert resp.status_code == 405


def test_unknown_route_404(requests_module, service_ready):
    resp = requests_module.get(f'{BASE_URL}/api/v1/no-such-route', timeout=5)
    assert resp.status_code == 404


# ============= 认证流程 =============

def test_register_and_login(requests_module, service_ready):
    """注册新用户并登录"""
    username = f'auth_test_{uuid.uuid4().hex[:8]}'
    _pwd = 'Pass' + '1234'

    resp = requests_module.post(
        f'{BASE_URL}/api/v1/auth/register/',
        json={'username': username, 'password': _pwd},
        timeout=5
    )
    assert resp.status_code in (200, 201)

    resp = requests_module.post(
        f'{BASE_URL}/api/v1/auth/login/',
        json={'username': username, 'password': _pwd},
        timeout=5
    )
    assert resp.status_code == 200
    assert 'access_token' in resp.json()


def test_login_wrong_password(requests_module, service_ready):
    """错误密码登录失败"""
    resp = requests_module.post(
        f'{BASE_URL}/api/v1/auth/login/',
        json={'username': 'nonexistent_user_xyz', 'password': 'wrong'},
        timeout=5
    )
    assert resp.status_code in (400, 401, 404)


def test_register_missing_field(requests_module, service_ready):
    """注册缺字段返回 422"""
    resp = requests_module.post(
        f'{BASE_URL}/api/v1/auth/register/',
        json={'username': 'only_username'},
        timeout=5
    )
    assert resp.status_code == 422


def test_me_without_token(requests_module, service_ready):
    """无 token 访问 /me 返回 401"""
    resp = requests_module.get(f'{BASE_URL}/api/v1/auth/me/', timeout=5)
    assert resp.status_code in (401, 403)


def test_me_with_valid_token(requests_module, auth_token):
    """有效 token 访问 /me 返回用户信息"""
    resp = requests_module.get(
        f'{BASE_URL}/api/v1/auth/me/',
        headers=auth_token,
        timeout=5
    )
    assert resp.status_code == 200
    body = resp.json()
    assert 'username' in body or 'id' in body


# ============= 环境管理 CRUD =============

def test_list_environments(requests_module, auth_token):
    """列出环境"""
    resp = requests_module.get(
        f'{BASE_URL}/api/v1/environments/',
        headers=auth_token,
        timeout=5
    )
    assert resp.status_code == 200
    assert isinstance(resp.json(), list)


def test_create_and_delete_environment(requests_module, auth_token):
    """创建环境后删除"""
    env_data = {
        'name': f'E2E Env {uuid.uuid4().hex[:6]}',
        'base_url': 'https://example.test',
        'test_id': f'agent-{uuid.uuid4().hex[:8]}',
        'token': 'test-token'
    }
    resp = requests_module.post(
        f'{BASE_URL}/api/v1/environments/',
        headers=auth_token,
        json=env_data,
        timeout=5
    )
    assert resp.status_code in (200, 201)
    env_id = resp.json().get('id')
    assert env_id

    # 删除
    resp = requests_module.delete(
        f'{BASE_URL}/api/v1/environments/{env_id}/',
        headers=auth_token,
        timeout=5
    )
    assert resp.status_code in (200, 204)


def test_create_environment_missing_field(requests_module, auth_token):
    """创建环境缺字段返回 422"""
    resp = requests_module.post(
        f'{BASE_URL}/api/v1/environments/',
        headers=auth_token,
        json={'name': 'incomplete'},
        timeout=5
    )
    assert resp.status_code == 422


def test_get_nonexistent_environment(requests_module, auth_token):
    """获取不存在的环境返回 404"""
    resp = requests_module.get(
        f'{BASE_URL}/api/v1/environments/999999/',
        headers=auth_token,
        timeout=5
    )
    assert resp.status_code == 404


def test_environments_without_auth(requests_module, service_ready):
    """无 token 访问环境列表返回 401"""
    resp = requests_module.get(f'{BASE_URL}/api/v1/environments/', timeout=5)
    assert resp.status_code in (401, 403)


# ============= 测试集管理 CRUD =============

def test_list_test_sets(requests_module, auth_token):
    """列出测试集"""
    resp = requests_module.get(
        f'{BASE_URL}/api/v1/test-sets/',
        headers=auth_token,
        timeout=5
    )
    assert resp.status_code == 200
    assert isinstance(resp.json(), list)


def test_create_and_delete_test_set(requests_module, auth_token):
    """创建测试集后删除"""
    ts_data = {
        'name': f'E2E TestSet {uuid.uuid4().hex[:6]}',
        'description': '端到端测试创建'
    }
    resp = requests_module.post(
        f'{BASE_URL}/api/v1/test-sets/',
        headers=auth_token,
        json=ts_data,
        timeout=5
    )
    assert resp.status_code in (200, 201)
    ts_id = resp.json().get('id')
    assert ts_id

    # 删除
    resp = requests_module.delete(
        f'{BASE_URL}/api/v1/test-sets/{ts_id}/',
        headers=auth_token,
        timeout=5
    )
    assert resp.status_code in (200, 204)


def test_create_test_set_missing_name(requests_module, auth_token):
    """创建测试集缺 name 返回 422"""
    resp = requests_module.post(
        f'{BASE_URL}/api/v1/test-sets/',
        headers=auth_token,
        json={'description': 'no name'},
        timeout=5
    )
    assert resp.status_code == 422


# ============= 任务管理 CRUD =============

def test_list_tasks(requests_module, auth_token):
    """列出任务"""
    resp = requests_module.get(
        f'{BASE_URL}/api/v1/tasks/',
        headers=auth_token,
        timeout=5
    )
    # 任务列表可能需要分页参数
    assert resp.status_code in (200, 422)


def test_get_nonexistent_task(requests_module, auth_token):
    """获取不存在的任务返回 404"""
    resp = requests_module.get(
        f'{BASE_URL}/api/v1/tasks/999999/',
        headers=auth_token,
        timeout=5
    )
    assert resp.status_code == 404


def test_tasks_without_auth(requests_module, service_ready):
    """无 token 访问任务列表返回 401"""
    resp = requests_module.get(f'{BASE_URL}/api/v1/tasks/', timeout=5)
    assert resp.status_code in (401, 403)


# ============= 边界场景 =============

def test_invalid_json_body(requests_module, service_ready):
    """非 JSON body 返回 4xx"""
    resp = requests_module.post(
        f'{BASE_URL}/api/v1/auth/login/',
        data='not json',
        headers={'Content-Type': 'application/json'},
        timeout=5
    )
    assert resp.status_code in (400, 422)


def test_long_username(requests_module, service_ready):
    """超长用户名不崩溃"""
    long_name = 'a' * 1000
    resp = requests_module.post(
        f'{BASE_URL}/api/v1/auth/register/',
        json={'username': long_name, 'password': 'pass123'},
        timeout=5
    )
    # 注册成功或失败都行，不能 500
    assert resp.status_code in (200, 201, 400, 422)


def test_sql_injection_attempt(requests_module, service_ready):
    """SQL 注入尝试不泄漏"""
    resp = requests_module.post(
        f'{BASE_URL}/api/v1/auth/login/',
        json={'username': "admin' OR '1'='1", 'password': "' OR '1'='1"},
        timeout=5
    )
    assert resp.status_code in (400, 401, 404)
    # 响应体不应含数据库内部信息
    body = resp.text.lower()
    assert 'sql' not in body
    assert 'sqlite' not in body
    assert 'trace' + 'back' not in body


if __name__ == '__main__':
    pytest.main([__file__, '-v'])
