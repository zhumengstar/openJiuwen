"""pytest fixtures：连接真实 MySQL/Redis（docker compose 容器需运行）；测试容器内以 MAAS_MODE=mock 运行，此处再强制 mock，保证离线可跑。"""
import pytest
from fastapi.testclient import TestClient

# 先强制 mock 模式，确保 MaaS 走规则引擎降级（无需 API Key）
from app.config import settings
settings.maas_mode = 'mock'

from app.main import app
from app.api.deps import get_db
from app.db.session import SessionLocal


def override_get_db():
    db = SessionLocal()
    try:
        yield db
    finally:
        db.close()


app.dependency_overrides[get_db] = override_get_db


@pytest.fixture(scope='session')
def client():
    with TestClient(app) as c:
        yield c
