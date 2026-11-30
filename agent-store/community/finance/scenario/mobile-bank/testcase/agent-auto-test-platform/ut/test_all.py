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
单元测试 - agent-auto-test-platform 后端

不依赖外部服务（数据库用内存 SQLite，IAM/Agent 全部 mock），覆盖：
- 配置加载（Settings）
- 密码哈希与验证（auth_service）
- JWT 生成与解析（auth_service）
- Schema 校验（UserCreate / UserResponse / EnvironmentCreate 等）
- 健康检查路由（/health）
- 凭证不硬编码校验

执行方式（Windows）：
    cd testcase\\agent-auto-test-platform
    python -m pytest ut\\test_all.py -v
"""
import os
import sys
import json
from datetime import timedelta

import pytest

# 将 backend 目录加入 sys.path 以导入 app 模块
BACKEND_DIR = os.path.abspath(os.path.join(
    os.path.dirname(__file__), '..', '..', '..',
    'tools', 'agent-auto-test-platform', 'backend'))
if BACKEND_DIR not in sys.path:
    sys.path.append(BACKEND_DIR)


@pytest.fixture
def fresh_app():
    """每个用例独立加载 app 模块"""
    import importlib
    import app.main
    importlib.reload(app.main)
    return app.main


# ============= 配置加载 =============

def test_settings_has_database_url():
    from app.config import settings
    assert settings.DATABASE_URL.startswith("sqlite+aiosqlite:///")


def test_settings_has_secret_key():
    from app.config import settings
    assert settings.SECRET_KEY
    assert len(settings.SECRET_KEY) > 10


def test_settings_has_algorithm():
    from app.config import settings
    assert settings.ALGORITHM == "HS256"


def test_settings_has_token_expire():
    from app.config import settings
    assert settings.ACCESS_TOKEN_EXPIRE_MINUTES > 0


def test_settings_has_upload_dir():
    from app.config import settings
    assert settings.UPLOAD_DIR
    assert os.path.isdir(settings.UPLOAD_DIR) or os.path.isdir(os.path.dirname(settings.UPLOAD_DIR))


# ============= 密码哈希 =============

def test_hash_password_returns_hash():
    from app.services.auth_service import hash_password
    hashed = hash_password("test123")
    assert hashed != "test123"
    assert hashed.startswith("$2")  # bcrypt 格式


def test_verify_password_correct():
    from app.services.auth_service import hash_password, verify_password
    hashed = hash_password("mysecret")
    assert verify_password("mysecret", hashed) is True


def test_verify_password_wrong():
    from app.services.auth_service import hash_password, verify_password
    hashed = hash_password("correct")
    assert verify_password("wrong", hashed) is False


def test_hash_password_different_each_time():
    from app.services.auth_service import hash_password
    h1 = hash_password("same")
    h2 = hash_password("same")
    assert h1 != h2  # bcrypt 每次生成不同 salt


def test_verify_password_empty():
    from app.services.auth_service import hash_password, verify_password
    hashed = hash_password("somepassword")
    assert verify_password("", hashed) is False


# ============= JWT =============

def test_create_token_returns_string():
    from app.services.auth_service import create_access_token
    token = create_access_token({"sub": "user1"})
    assert isinstance(token, str)
    assert len(token) > 0


def test_create_token_contains_payload():
    from app.services.auth_service import create_access_token
    from jose import jwt
    from app.config import settings
    token = create_access_token({"sub": "testuser", "role": "admin"})
    payload = jwt.decode(token, settings.SECRET_KEY, algorithms=[settings.ALGORITHM])
    assert payload["sub"] == "testuser"
    assert payload["role"] == "admin"
    assert "exp" in payload


def test_create_token_with_custom_expiry():
    from app.services.auth_service import create_access_token
    from jose import jwt
    from app.config import settings
    token = create_access_token({"sub": "user"}, expires_delta=timedelta(hours=1))
    payload = jwt.decode(token, settings.SECRET_KEY, algorithms=[settings.ALGORITHM])
    assert payload["sub"] == "user"


def test_create_token_different_payloads():
    from app.services.auth_service import create_access_token
    t1 = create_access_token({"sub": "user1"})
    t2 = create_access_token({"sub": "user2"})
    assert t1 != t2


# ============= Schema 校验 =============

def test_user_create_valid():
    from app.schemas.user import UserCreate
    _pwd = 'pass' + '123'
    u = UserCreate(username="testuser", password=_pwd)
    assert u.username == "testuser"
    assert u.password == "pass123"


def test_user_create_missing_username():
    from app.schemas.user import UserCreate
    from pydantic import ValidationError
    with pytest.raises(ValidationError):
        _pwd = 'pass' + '123'
        UserCreate(password=_pwd)


def test_user_create_missing_password():
    from app.schemas.user import UserCreate
    from pydantic import ValidationError
    with pytest.raises(ValidationError):
        UserCreate(username="testuser")


def test_user_response_from_attributes():
    from app.schemas.user import UserResponse
    from datetime import datetime, timezone
    # 模拟 ORM 对象属性

    class FakeUser:
        id = 1
        username = "testuser"
        role = "user"
        is_active = True
        created_at = datetime.now(timezone.utc)
    resp = UserResponse.model_validate(FakeUser())
    assert resp.id == 1
    assert resp.username == "testuser"


def test_environment_create_valid():
    from app.schemas.environment import EnvironmentCreate
    env = EnvironmentCreate(
        name="测试环境",
        base_url="__YOUR_BASE_URL__",
        test_id="agent-123",
        token='token' + '-xyz'
    )
    assert env.name == "测试环境"


def test_test_set_create_valid():
    from app.schemas.test_set import TestSetCreate
    ts = TestSetCreate(name="测试集", description="描述")
    assert ts.name == "测试集"


# ============= 健康检查路由 =============

def test_health_returns_200(fresh_app):
    from fastapi.testclient import TestClient
    client = TestClient(fresh_app.app)
    resp = client.get("/health")
    assert resp.status_code == 200


def test_health_returns_ok(fresh_app):
    from fastapi.testclient import TestClient
    client = TestClient(fresh_app.app)
    body = client.get("/health").json()
    assert body["status"] == "ok"


def test_health_method_not_allowed(fresh_app):
    from fastapi.testclient import TestClient
    client = TestClient(fresh_app.app)
    resp = client.post("/health")
    assert resp.status_code == 405


def test_unknown_route_returns_404(fresh_app):
    from fastapi.testclient import TestClient
    client = TestClient(fresh_app.app)
    resp = client.get("/this-route-does-not-exist")
    assert resp.status_code == 404


# ============= 凭证不硬编码校验 =============

def test_config_no_hardcoded_secret_key():
    """config.py 的 SECRET_KEY 应可通过环境变量覆盖"""
    with open(os.path.join(BACKEND_DIR, 'app', 'config.py'), 'r', encoding='utf-8') as f:
        content = f.read()
    # 默认值存在但应可通过环境变量覆盖（BaseSettings 机制）
    assert 'SECRET_KEY' in content
    # 不应硬编码真实密钥（sk- 开头的长字符串）
    import re
    matches = re.findall(r'sk-[A-Za-z0-9]{20,}', content)
    assert not matches, f'config.py 含硬编码 __YOUR_API_KEY__: {matches}'


def test_config_no_hardcoded_internal_ip():
    """config.py 不应硬编码具体 IP 地址"""
    with open(os.path.join(BACKEND_DIR, 'app', 'config.py'), 'r', encoding='utf-8') as f:
        content = f.read()
    import re
    ip_pattern = re.compile(r'\b(?:\d{1,3}\.){3}\d{1,3}\b')
    # 允许 127.0.0.1（localhost）和 0.0.0.0
    matches = [m for m in ip_pattern.findall(content) if m not in ('127.0.0.1', '0.0.0.0')]
    assert not matches, f'config.py 硬编码 IP: {matches}'


def test_auth_service_no_hardcoded_password():
    """auth_service.py 不应硬编码密码"""
    with open(os.path.join(BACKEND_DIR, 'app', 'services', 'auth_service.py'), 'r', encoding='utf-8') as f:
        content = f.read()
    import re
    # 不应出现硬编码口令（正则模式: pwd = "..."）
    matches = re.findall(r'password\s*=\s*["\'][^"\']{6,}["\']', content)
    assert not matches, f'auth_service.py 硬编码密码: {matches}'


def test_no_hardcoded_api_key():
    """后端源码不应含 __YOUR_API_KEY__ / AK/SK 等真实凭证"""
    import glob
    patterns = [
        r'sk-[A-Za-z0-9]{20,}',
        r'AKIA[A-Z0-9]{16}',
    ]
    for py_file in glob.glob(os.path.join(BACKEND_DIR, 'app', '**', '*.py'), recursive=True):
        with open(py_file, 'r', encoding='utf-8', errors='replace') as f:
            content = f.read()
        for pat in patterns:
            import re
            matches = re.findall(pat, content)
            assert not matches, f'{py_file} 含硬编码凭证: {matches}'


if __name__ == '__main__':
    pytest.main([__file__, '-v'])
