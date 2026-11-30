"""product_sid 自动生成 / 一键重建的单元测试。

不依赖 MySQL / Redis / 外部 embedding API：
- 用 SQLite 内存库建所需两张表，注入给被测方法
- 用 monkeypatch 替换 EmbeddingService._embed_batch，返回确定性向量
"""
import asyncio

import pytest
from sqlalchemy import create_engine
from sqlalchemy.orm import sessionmaker

from app.config import settings
from app.db.session import Base
from app.db.models import Product, ProductSid
from app.services.embedding_service import EmbeddingService

PRODUCT_COUNT = 20


async def _fake_embed_batch(self, texts):
    """确定性桩：第 i 条文本 → [i, 1.0, 0.5]。"""
    return [[float(i), 1.0, 0.5] for i, _ in enumerate(texts)]


async def _fake_embed_empty(self, texts):
    """模拟 embedding API 失败：返回空列表。"""
    return []


@pytest.fixture
def db():
    engine = create_engine('sqlite://')
    Base.metadata.create_all(engine, tables=[Product.__table__, ProductSid.__table__])
    session = sessionmaker(bind=engine)()
    yield session
    session.close()


@pytest.fixture
def products(db):
    for i in range(1, PRODUCT_COUNT + 1):
        db.add(Product(
            product_id=f'PROD-{i:05d}', name=f'示例产品{i}', category='固收理财',
            risk_level='R2', risk_level_num=2, maturity='1年', features='稳健增值',
            life_stage_tags='财富积累期', asset_class='固定收益',
            issuer_name='示例基金管理有限公司',
        ))
    db.commit()


def _enable_embedding(monkeypatch, batch=_fake_embed_batch):
    monkeypatch.setattr(settings, 'embedding_api_key', 'test-key')
    monkeypatch.setattr(settings, 'embedding_api_base', 'http://localhost/v1')
    monkeypatch.setattr(EmbeddingService, '_embed_batch', batch)


def test_build_inserts_rows_when_table_empty(db, products, monkeypatch):
    _enable_embedding(monkeypatch)
    svc = EmbeddingService()

    ok = asyncio.run(svc.ensure_initialized(db))

    assert ok is True
    assert db.query(ProductSid).count() == PRODUCT_COUNT
    assert len(svc.vectors) == PRODUCT_COUNT
    assert all(sid.startswith('a_') for sid in svc.vectors)


def test_build_returns_false_without_api_key(db, products, monkeypatch):
    monkeypatch.setattr(settings, 'embedding_api_key', '')
    monkeypatch.setattr(settings, 'dashscope_api_key', '')
    svc = EmbeddingService()

    ok = asyncio.run(svc.ensure_initialized(db))

    assert ok is False
    assert svc.ready is False
    assert db.query(ProductSid).count() == 0


def test_build_stays_not_ready_when_embedding_fails(db, products, monkeypatch):
    _enable_embedding(monkeypatch, batch=_fake_embed_empty)
    svc = EmbeddingService()

    ok = asyncio.run(svc.ensure_initialized(db))

    assert ok is False
    assert svc.ready is False
    assert db.query(ProductSid).count() == 0


def test_rebuild_is_idempotent(db, products, monkeypatch):
    _enable_embedding(monkeypatch)
    svc = EmbeddingService()

    asyncio.run(svc.ensure_initialized(db))
    first = {r.product_id: r.sid_str for r in db.query(ProductSid).all()}

    ok = asyncio.run(svc.rebuild_sids(db))
    second = {r.product_id: r.sid_str for r in db.query(ProductSid).all()}

    assert ok is True
    assert len(second) == PRODUCT_COUNT
    assert second == first


def test_rebuild_endpoint_reports_error_without_key(db, products, monkeypatch):
    from app.api import onerec
    monkeypatch.setattr(settings, 'embedding_api_key', '')
    monkeypatch.setattr(settings, 'dashscope_api_key', '')
    monkeypatch.setattr(onerec, 'embedding_service', EmbeddingService())

    result = asyncio.run(onerec.rebuild_sids(db=db))

    assert result['ok'] is False
    assert result['error']


def test_rebuild_endpoint_returns_count(db, products, monkeypatch):
    from app.api import onerec
    _enable_embedding(monkeypatch)
    monkeypatch.setattr(onerec, 'embedding_service', EmbeddingService())

    result = asyncio.run(onerec.rebuild_sids(db=db))

    assert result['ok'] is True
    assert result['count'] == PRODUCT_COUNT
    assert len(result['sample']) == 3
    assert result['duration_ms'] >= 0


class _SpyEmbedding:
    """记录 ensure_initialized 是否被调用。"""

    def __init__(self):
        self.calls = 0

    async def ensure_initialized(self, db):
        self.calls += 1
        return True


def _patch_startup(monkeypatch, db, mode):
    import app.main as main_mod
    monkeypatch.setattr(settings, 'sid_init_mode', mode)
    monkeypatch.setattr(main_mod, 'SessionLocal', lambda: db)
    spy = _SpyEmbedding()
    monkeypatch.setattr(main_mod, 'embedding_service', spy)
    return main_mod, spy


def test_startup_skips_when_mode_off(db, products, monkeypatch):
    main_mod, spy = _patch_startup(monkeypatch, db, 'off')

    asyncio.run(main_mod.ensure_product_sid())

    assert spy.calls == 0


def test_startup_generates_when_table_empty(db, products, monkeypatch):
    main_mod, spy = _patch_startup(monkeypatch, db, 'auto')

    asyncio.run(main_mod.ensure_product_sid())

    assert spy.calls == 1


def test_startup_skips_when_table_not_empty(db, products, monkeypatch):
    db.add(ProductSid(product_id='PROD-00001', sid_str='a_0001-b_0002-c_0000',
                      sid_seg1='a_0001', sid_seg2='b_0002', sid_seg3='c_0000'))
    db.commit()
    main_mod, spy = _patch_startup(monkeypatch, db, 'auto')

    asyncio.run(main_mod.ensure_product_sid())

    assert spy.calls == 0
