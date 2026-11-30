# product\_sid 启动自动生成与一键重建 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让 `product_sid` 在容器启动时自动生成（空表才触发），并在 `/onerec` 演示页提供「重新生成 SID」按钮支持清空重建。

**Architecture:** 把 `embedding_service.ensure_initialized` 的主体抽为 `_build(db, rebuild)`，去掉「必须已有 SID 行」的前置过滤、写库改为 upsert；启动钩子与新增的 `POST /api/onerec/rebuild_sids` 复用同一方法。生成失败只记日志、不阻断启动，且采用「先算后写」保证不会留下空表。

**Tech Stack:** Python 3.11 / FastAPI / SQLAlchemy 2.0 / pytest；Vue 3 + Vite / Element Plus。

设计依据：`doc/2026-09-24-product-sid-init-design.md`

Global Constraints

生成的 SID 必须是**语义 SID**（`a_xxxx-b_xxxx-c_xxxx`，RQ-Kmeans 三层量化），不是规则码本 SID

重建范围**仅** **`product_sid`** **表**，不得触碰 `customer / product / holding / behavior_log / risk_profile`

启动生成**失败不阻断服务启动**，且不得把 `product_sid` 留成空表

- 加载产品一律 `order_by(Product.product_id)`，保证量化结果确定、重建幂等
- 配置默认值走占位符规范：不得出现真实密钥 / 真实域名；`.env.example` 中新增项用占位符或安全默认值
- Python 代码须通过 `fcc scan`（规则 1.0.14）：模块 docstring 单行、顶层 def/class 前 2 空行、行宽 ≤120、导入顺序 stdlib → 第三方 → `app.*`
- 所有命令在 `community/finance/scenario/privatebank-genrec/dryrun` 目录下执行

***

## File Structure

| 文件                                          | 职责              | 改动                                                          |
| ------------------------------------------- | --------------- | ----------------------------------------------------------- |
| `backend/app/services/embedding_service.py` | 语义 SID 生成与持久化   | 抽 `_build`、去 sid 过滤、改 upsert、加 `rebuild_sids`、加锁、修 `_ready` |
| `backend/app/api/onerec.py`                 | 原理演示接口          | 新增 `POST /onerec/rebuild_sids`                              |
| `backend/app/main.py`                       | 应用入口 / lifespan | 新增启动检查 `_ensure_product_sid`                                |
| `backend/app/config.py`                     | 配置              | 新增 `sid_init_mode`                                          |
| `.env.example`                              | 环境变量样例          | 新增 `SID_INIT_MODE`                                          |
| `frontend-vue/src/api/client.js`            | 前端 API 封装       | 新增 `postRebuildSids`                                        |
| `frontend-vue/src/views/OneRecDemo.vue`     | 原理演示页           | 新增按钮与交互                                                     |
| `dryrun/README.md`                          | 使用文档            | 更新快速开始与 API 表                                               |
| `backend/tests/test_product_sid_init.py`    | 本特性单元测试         | 新建                                                          |

***

### Task 1: 生成逻辑重构（`_build`）

**Files:**

- Modify: `backend/app/services/embedding_service.py`
- Test: `backend/tests/test_product_sid_init.py`（新建）

**Interfaces:**

- Consumes: `app.db.models.Product`、`app.db.models.ProductSid`、`app.services.onerec_demo.RQKMeans / CODEBOOK_SIZES / standardize_code`
- Produces:
  - `EmbeddingService._build(db, rebuild: bool = False) -> bool`
  - `EmbeddingService.ensure_initialized(db) -> bool`（`_ready` 短路 + 加锁）
  - `EmbeddingService.rebuild_sids(db) -> bool`（无视 `_ready`，强制 `rebuild=True`）
  - 属性 `vectors / products / labels / levels / ready` 语义不变；`vectors` 与 `products` 的键**统一为语义 SID**
- [ ] **Step 1: 写失败测试**

新建 `backend/tests/test_product_sid_init.py`：

```python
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
```

- [ ] **Step 2: 运行测试确认失败**

Run: `docker compose exec -T backend python -m pytest tests/test_product_sid_init.py -v`
（若容器未起：`docker compose up -d backend mysql redis` 后再执行）

Expected: 4 个用例 FAIL —— `AttributeError: 'EmbeddingService' object has no attribute 'rebuild_sids'`，且 `test_build_inserts_rows_when_table_empty` 因 `assert 0 == 20` 失败（当前只 UPDATE 不 INSERT）

- [ ] **Step 3: 实现** **`_build`** **/** **`ensure_initialized`** **/** **`rebuild_sids`**

修改 `backend/app/services/embedding_service.py`。

3a. 文件头部补 `asyncio` 导入（保持 stdlib → 第三方顺序）：

```python
import asyncio
import logging
from typing import Optional
from openai import AsyncOpenAI
from app.config import settings
```

3b. `__init__` 末尾加锁：

```python
        self._rq = None                # 已拟合的 RQ-Kmeans（供新增产品增量分配 SID）
        self._ready = False
        self._lock = asyncio.Lock()    # 串行化启动任务 / 首次请求 / 手动重建
```

3c. 用下面三个方法替换原 `ensure_initialized`（原方法体搬进 `_build`，并按注释处改动）：

```python
    async def ensure_initialized(self, db) -> bool:
        """首次调用时构建语义 SID 与向量缓存；已就绪则直接返回。"""
        if self._ready:
            return True
        async with self._lock:
            if self._ready:
                return True
            return await self._build(db)

    async def rebuild_sids(self, db) -> bool:
        """清空 product_sid 并重新生成全部语义 SID（无视已就绪状态）。"""
        async with self._lock:
            return await self._build(db, rebuild=True)

    async def _build(self, db, rebuild: bool = False) -> bool:
        """加载全量产品 → 批量编码 → RQ-Kmeans 量化 → 写回 product_sid。

        先算后写：量化完成且向量数与产品数一致时才写库，中途失败不留空表。
        rebuild=True 时先清空 product_sid 再写入。
        """
        api_key = settings.embedding_api_key or settings.dashscope_api_key
        if not api_key:
            logger.warning('No API key, embedding disabled')
            return False

        self._client = AsyncOpenAI(
            api_key=api_key,
            base_url=settings.embedding_api_base,
            max_retries=1,
        )

        try:
            from app.db.models import Product, ProductSid
            # 固定按产品 ID 排序加载，保证量化结果确定、跨重启稳定
            rows = db.query(Product).order_by(Product.product_id).all()
            if not rows:
                logger.warning('No products for embedding')
                return False

            product_ids = [p.product_id for p in rows]
            texts = [_product_text(p) for p in rows]
            vectors = await self._embed_batch(texts)
            if not vectors or len(vectors) != len(product_ids):
                logger.error('Embedding batch mismatch, abort')
                return False

            # ---- OneRec 语义 SID：RQ-Kmeans 分层量化 → 8192 标准形态 ----
            import numpy as np
            from app.services.onerec_demo import RQKMeans, CODEBOOK_SIZES, standardize_code
            arr = np.array(vectors, dtype=float)
            rq = RQKMeans(CODEBOOK_SIZES).fit(arr)
            self._rq = rq

            levels = []
            for lv, codebook_size in enumerate(CODEBOOK_SIZES):
                # L3 消歧码为「组内唯一编号」：c 段码值跨组会重复，不全局唯一；
                # 每产品唯一的是完整三层组合 SID（a,b,c）。此处如实返回 c 段唯一码值数。
                n_groups = int(np.unique(rq.labels[:, lv]).size)
                levels.append({
                    'level': lv, 'codebook_size': 8192, 'actual_groups': n_groups,
                    'capacity': codebook_size,   # 真实 RQ 码本容量（超参），实际非空组 ≤ 容量
                    # 前两层为 RQ-Kmeans 学习得到的语义码（不预设业务含义，残差递进）；
                    # 第三层为消歧码（组内唯一编号，等同哈希/ID 消歧，非聚类层）
                    'name': ['L1 语义码', 'L2 语义码', 'L3 消歧码'][lv] if lv < 3 else f'层级{lv}',
                })

            # ---- 写入阶段：rebuild 先清空，随后逐行 upsert ----
            if rebuild:
                db.query(ProductSid).delete(synchronize_session=False)
                db.flush()

            new_vectors, new_products = {}, {}
            for i, (pid, vec) in enumerate(zip(product_ids, vectors)):
                real = rq.labels[i].tolist()
                codes = [standardize_code(c, lv) for lv, c in enumerate(real)]
                segs = [f'{p}_{int(c):04d}' for p, c in zip(['a', 'b', 'c'], codes)]
                sem = '-'.join(segs)
                row = db.query(ProductSid).filter(ProductSid.product_id == pid).first()
                if row:
                    row.sid_str = sem
                    row.sid_seg1, row.sid_seg2, row.sid_seg3 = segs
                else:
                    db.add(ProductSid(product_id=pid, sid_str=sem,
                                      sid_seg1=segs[0], sid_seg2=segs[1], sid_seg3=segs[2]))
                p = rows[i]
                new_vectors[sem] = vec
                new_products[sem] = {
                    'product_id': pid, 'name': p.name,
                    'category': p.category, 'risk_level': p.risk_level,
                    'risk_level_num': p.risk_level_num,
                    'expected_return': p.expected_return or '',
                    'maturity': p.maturity or '', 'sid': sem,
                    'semantic_id': sem, 'codes': codes,
                    'token_seq': rq.token_sequence(codes),
                }
            db.commit()

            self._vectors = new_vectors
            self._products = new_products
            self._labels = rq.labels.tolist()
            self._levels = levels
            self._ready = True
            logger.info(f'Embedding ready: {len(self._vectors)} products indexed (semantic SID)')
            return True
        except Exception as e:
            logger.error(f'Embedding init failed: {type(e).__name__}: {str(e)[:120]}')
            return False
```

**注意三处关键差异（相对原实现）：**

1. 查询由 `db.query(Product, ProductSid).outerjoin(...)` 改为 `db.query(Product)`，并删除 `if not sid: continue` —— 这是「空表无法自愈」的根因
2. 写库由「只 UPDATE 已有行」改为「有则 UPDATE、无则 INSERT」
3. `_ready = True` 只在向量数校验通过后执行（原实现会在 0 向量时也置 True）

**保持不变：** `_product_text` 的签名与实现不动（其 `sid_str` 参数虽未被使用，但 `add_product` 也以默认值调用，本次不清理）。

- [ ] **Step 4: 运行测试确认通过**

Run: `docker compose exec -T backend python -m pytest tests/test_product_sid_init.py -v`
Expected: 4 passed

- [ ] **Step 5: 提交**

```bash
git add community/finance/scenario/privatebank-genrec/dryrun/backend/app/services/embedding_service.py community/finance/scenario/privatebank-genrec/dryrun/backend/tests/test_product_sid_init.py
git commit -m "feat(finance): let product_sid self-heal by inserting missing rows"
```

***

### Task 2: 一键重建接口

**Files:**

- Modify: `backend/app/api/onerec.py`
- Test: `backend/tests/test_product_sid_init.py`（追加）

**Interfaces:**

- Consumes: `EmbeddingService.rebuild_sids(db) -> bool`、`EmbeddingService.vectors`（Task 1）
- Produces: `POST /api/onerec/rebuild_sids` → `{"ok": bool, "count": int, "duration_ms": int, "sample": [str], "error": str|None}`
- [ ] **Step 1: 写失败测试**

在 `backend/tests/test_product_sid_init.py` 末尾追加：

```python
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
```

- [ ] **Step 2: 运行测试确认失败**

Run: `docker compose exec -T backend python -m pytest tests/test_product_sid_init.py -k rebuild_endpoint -v`
Expected: FAIL —— `ImportError: cannot import name 'rebuild_sids' from 'app.api.onerec'`

- [ ] **Step 3: 实现接口**

修改 `backend/app/api/onerec.py`：头部改为（stdlib → 第三方 → app）：

```python
"""OpenOneRec 原理演示 API。"""
import time

from fastapi import APIRouter, Depends
from pydantic import BaseModel
from sqlalchemy.orm import Session
from app.api.deps import get_db
from app.config import settings
from app.services.embedding_service import embedding_service
from app.services.onerec_demo import OneRecDemoService
```

文件末尾追加：

```python
@router.post('/onerec/rebuild_sids')
async def rebuild_sids(db: Session = Depends(get_db)):
    """清空 product_sid 表并重新生成全部产品的语义 SID。"""
    if not (settings.embedding_api_key or settings.dashscope_api_key):
        return {'ok': False, 'error': 'embedding 不可用：未配置 EMBEDDING_API_KEY'}
    start = time.perf_counter()
    ok = await embedding_service.rebuild_sids(db)
    duration_ms = int((time.perf_counter() - start) * 1000)
    if not ok:
        return {'ok': False, 'error': 'embedding 生成失败，请查看后端日志'}
    sids = list(embedding_service.vectors.keys())
    return {'ok': True, 'count': len(sids), 'duration_ms': duration_ms, 'sample': sids[:3]}
```

- [ ] **Step 4: 运行测试确认通过**

Run: `docker compose exec -T backend python -m pytest tests/test_product_sid_init.py -v`
Expected: 6 passed

- [ ] **Step 5: 提交**

```bash
git add community/finance/scenario/privatebank-genrec/dryrun/backend/app/api/onerec.py community/finance/scenario/privatebank-genrec/dryrun/backend/tests/test_product_sid_init.py
git commit -m "feat(finance): add POST /api/onerec/rebuild_sids endpoint"
```

***

### Task 3: 启动钩子与配置项

**Files:**

- Modify: `backend/app/main.py`、`backend/app/config.py`、`.env.example`
- Test: `backend/tests/test_product_sid_init.py`（追加）

**Interfaces:**

- Consumes: `EmbeddingService.ensure_initialized(db) -> bool`（Task 1）
- Produces: `app.main._ensure_product_sid() -> None`；`settings.sid_init_mode`（`'auto'` / `'off'`）
- [ ] **Step 1: 写失败测试**

在 `backend/tests/test_product_sid_init.py` 末尾追加：

```python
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

    asyncio.run(main_mod._ensure_product_sid())

    assert spy.calls == 0


def test_startup_generates_when_table_empty(db, products, monkeypatch):
    main_mod, spy = _patch_startup(monkeypatch, db, 'auto')

    asyncio.run(main_mod._ensure_product_sid())

    assert spy.calls == 1


def test_startup_skips_when_table_not_empty(db, products, monkeypatch):
    db.add(ProductSid(product_id='PROD-00001', sid_str='a_0001-b_0002-c_0000',
                      sid_seg1='a_0001', sid_seg2='b_0002', sid_seg3='c_0000'))
    db.commit()
    main_mod, spy = _patch_startup(monkeypatch, db, 'auto')

    asyncio.run(main_mod._ensure_product_sid())

    assert spy.calls == 0
```

- [ ] **Step 2: 运行测试确认失败**

Run: `docker compose exec -T backend python -m pytest tests/test_product_sid_init.py -k startup -v`
Expected: FAIL —— `AttributeError: module 'app.main' has no attribute '_ensure_product_sid'`

- [ ] **Step 3: 实现配置项与启动钩子**

3a. `backend/app/config.py`：在 `cache_enabled` 之后加一行（不要写进 `Config` 类）：

```python
    cache_enabled: bool = True  # 推荐结果缓存开关（调试时关闭可绕过缓存）
    sid_init_mode: str = 'auto'  # product_sid 启动初始化：auto=空表才生成 / off=不生成
```

3b. `.env.example` 末尾加：

```
# product_sid 启动初始化：auto=表为空时自动生成语义 SID / off=不自动生成
SID_INIT_MODE=auto
```

3c. `backend/app/main.py` 改为：

```python
# backend/app/main.py
"""FastAPI 应用入口。"""
import asyncio
import logging
from contextlib import asynccontextmanager
from fastapi import FastAPI
from fastapi.middleware.cors import CORSMiddleware
from app.config import settings
from app.db.session import engine, Base, SessionLocal
from app.cache.redis_client import redis_client
from app.services.embedding_service import embedding_service
from app.api import recommend, user, session, chat, health, metrics, report, product, onerec

logging.basicConfig(level=logging.INFO, format='%(asctime)s [%(name)s] %(levelname)s: %(message)s')

logger = logging.getLogger('genrec.main')


async def _ensure_product_sid():
    """启动时若 product_sid 为空则生成语义 SID；失败只记日志，不阻断启动。"""
    if settings.sid_init_mode != 'auto':
        return
    db = SessionLocal()
    try:
        from app.db.models import ProductSid
        if db.query(ProductSid).count() > 0:
            return
        await asyncio.wait_for(embedding_service.ensure_initialized(db), timeout=60)
    except Exception as e:
        logger.warning(f'product_sid 启动初始化跳过：{type(e).__name__}: {e}')
    finally:
        db.close()


@asynccontextmanager
async def lifespan(_app: FastAPI):
    await redis_client.init()
    Base.metadata.create_all(bind=engine)
    await _ensure_product_sid()
    yield
    await redis_client.close()

app = FastAPI(title='GenRec Demo', version='1.0.0', lifespan=lifespan)
app.add_middleware(CORSMiddleware, allow_origins=['*'], allow_methods=['*'], allow_headers=['*'])

app.include_router(health.router)
app.include_router(user.router, prefix='/api')
app.include_router(recommend.router, prefix='/api')
app.include_router(session.router, prefix='/api')
app.include_router(chat.router, prefix='/api')
app.include_router(metrics.router, prefix='/api')
app.include_router(report.router, prefix='/api')
app.include_router(product.router, prefix='/api')
app.include_router(onerec.router, prefix='/api')
```

- [ ] **Step 4: 运行测试确认通过**

Run: `docker compose exec -T backend python -m pytest tests/test_product_sid_init.py -v`
Expected: 9 passed

- [ ] **Step 5: 提交**

```bash
git add community/finance/scenario/privatebank-genrec/dryrun/backend/app/main.py community/finance/scenario/privatebank-genrec/dryrun/backend/app/config.py community/finance/scenario/privatebank-genrec/dryrun/.env.example community/finance/scenario/privatebank-genrec/dryrun/backend/tests/test_product_sid_init.py
git commit -m "feat(finance): auto-generate product_sid on startup when empty"
```

***

### Task 4: 前端「重新生成 SID」按钮

**Files:**

- Modify: `frontend-vue/src/api/client.js`、`frontend-vue/src/views/OneRecDemo.vue`

**Interfaces:**

- Consumes: `POST /api/onerec/rebuild_sids`（Task 2）
- Produces: `postRebuildSids()`（返回 `{ok, count, duration_ms, sample, error}`）

本仓库前端无测试框架（无 vitest/jest），因此本任务以**构建 + 浏览器手工验证**为准，不写自动化测试。

- [ ] **Step 1: 加 API 封装**

`frontend-vue/src/api/client.js` 末尾追加：

```javascript
export function postRebuildSids() {
  return api.post('/onerec/rebuild_sids', {}, { timeout: 180000 }).then(r => r.data)
}
```

- [ ] **Step 2: 加按钮与交互**

2a. `frontend-vue/src/views/OneRecDemo.vue` 的 import 区改为：

```javascript
import { ref, computed, onMounted, onBeforeUnmount } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { fetchOneRecDemo, postOneRecRecommend, postOneRecVsLlm, fetchUsers,
         postCreateUser, postCreateProduct, postRebuildSids } from '../api/client'
```

2b. 在 `const loading = ref(true)` 附近加状态：

```javascript
const loading = ref(true)
const sidRebuilding = ref(false)
```

2c. 在 `onMounted` 之前加方法：

```javascript
async function rebuildSids() {
  try {
    await ElMessageBox.confirm('将清空 product_sid 表并重新生成全部产品的语义 SID，是否继续？',
                              '重新生成 SID', { type: 'warning' })
  } catch {
    return
  }
  sidRebuilding.value = true
  try {
    const r = await postRebuildSids()
    if (!r.ok) {
      ElMessage.error(r.error || '重新生成失败')
      return
    }
    ElMessage.success(`已重新生成 ${r.count} 个语义 SID（耗时 ${r.duration_ms} ms）`)
    const d = await fetchOneRecDemo()
    demo.value = d
    products.value = d.products || []
    if (d?.error) error.value = d.error
  } catch (e) {
    ElMessage.error('重新生成失败：' + (e?.message || e))
  } finally {
    sidRebuilding.value = false
  }
}
```

2d. 模板中 `01 编码` 那节的 `.stage-head`（约 L385-391）改为：

```html
      <div class="stage-head">
        <span class="stage-num">01</span>
        <div>
          <h2>物品 → 语义离散 ID</h2>
          <p class="stage-sub">Qwen3-Embedding-8B 生成向量 → RQ-Kmeans 学习语义码 + 消歧码</p>
        </div>
        <button class="gen-btn sid-rebuild-btn" :disabled="sidRebuilding" @click="rebuildSids">
          {{ sidRebuilding ? '重新生成中…' : '重新生成 SID' }}
        </button>
      </div>
```

2e. `<style>` 中 `.gen-btn:disabled` 之后加：

```css
.sid-rebuild-btn { margin-left: auto; padding: 10px 18px; font-size: 13px; white-space: nowrap; }
```

- [ ] **Step 3: 构建验证**

Run: `docker compose build frontend`
Expected: 构建成功，`vite build` 无报错

- [ ] **Step 4: 浏览器手工验证**

Run: `docker compose up -d`

1. 打开 `http://localhost:8080/onerec`，滚到「01 物品 → 语义离散 ID」
2. 右上角出现「重新生成 SID」按钮；点击 → 弹确认框
3. 确认后出现「已重新生成 60 个语义 SID（耗时 xxx ms）」提示，产品列表的 SID 与点击前**一致**（幂等）
4. 断开 embedding Key（`.env` 里把 `EMBEDDING_API_KEY` 清空）→ 重启 backend → 按钮点击后提示「embedding 不可用：未配置 EMBEDDING\_API\_KEY」，页面不崩

- [ ] **Step 5: 提交**

```bash
git add community/finance/scenario/privatebank-genrec/dryrun/frontend-vue/src/api/client.js community/finance/scenario/privatebank-genrec/dryrun/frontend-vue/src/views/OneRecDemo.vue
git commit -m "feat(finance): add rebuild-SID button on OneRec demo page"
```

***

### Task 5: 文档更新

**Files:**

- Modify: `dryrun/README.md`
- [ ] **Step 1: 更新快速开始**

把「初始化模拟数据」小节中「必须先跑 `sid-encoder/scripts/generate_sids.py`」的隐含步骤去掉，改为：

````markdown
### 初始化模拟数据

```bash
docker compose exec backend python scripts/seed_data.py
````

生成并入库：客户 20 条（前 5 条为固定演示画像）、产品 60 只（八大类）、
持仓 / 行为日志 / 风险测评若干。

产品语义 SID（`product_sid` 表）由 backend **启动时自动生成**：若表为空，启动会按
「产品向量 → RQ-Kmeans 三层量化」生成 `a_xxxx-b_xxxx-c_xxxx` 并写库（需配置
`EMBEDDING_API_KEY`；未配置时跳过并记 warning，服务照常启动）。
如需清空重建，在「OneRec 原理」页点右上角「重新生成 SID」按钮。

> `SID_INIT_MODE=off` 可关闭启动自动生成。

````

- [ ] **Step 2: 更新 API 表**

在 `## API 接口` 表中 `/api/onerec/vs_llm` 之后加一行：

```markdown
| POST | `/api/onerec/rebuild_sids` | 清空 product_sid 并重新生成全部语义 SID |
````

- [ ] **Step 3: 更新配置表**

在 `## 配置与安全` 的变量表中加一行：

```markdown
| `SID_INIT_MODE` | product_sid 启动初始化：`auto`（默认，空表才生成）\| `off` |
```

- [ ] **Step 4: 校验文档与代码一致**

Run: `grep -n "rebuild_sids\|SID_INIT_MODE" community/finance/scenario/privatebank-genrec/dryrun/README.md`
Expected: 命中 2 处（API 表 1 处、配置表 1 处），且快速开始小节已无 `generate_sids.py` 手动步骤

- [ ] **Step 5: 提交**

```bash
git add community/finance/scenario/privatebank-genrec/dryrun/README.md
git commit -m "docs(finance): document product_sid auto-init and rebuild button"
```

***

### Task 6: 全量回归与合规检查

**Files:** 无改动（仅验证）

- [ ] **Step 1: 全量后端测试**

Run: `docker compose exec -T backend python -m pytest tests/ -v`
Expected: 全部通过（含原有的 `test_api.py`；其要求 seed 数据已加载）

- [ ] **Step 2: 语法与合规**

Run（仓库根目录）:

```bash
fcc scan --path community/finance/scenario/privatebank-genrec/dryrun --mode full
```

Expected: `问题=0`，exit 0

- [ ] **Step 3: 端到端验收（模拟全新环境）**

```bash
docker compose exec -T mysql sh -c 'mysql -u$MYSQL_USER -p$MYSQL_PASSWORD $MYSQL_DATABASE -e "DELETE FROM product_sid"'
docker compose restart backend
docker compose logs backend | grep -i "Embedding ready"
docker compose exec -T mysql sh -c 'mysql -u$MYSQL_USER -p$MYSQL_PASSWORD $MYSQL_DATABASE -e "SELECT COUNT(*) FROM product_sid"'
```

Expected: 日志出现 `Embedding ready: 60 products indexed (semantic SID)`；`product_sid` 行数为 60

***

## Self-Review

**1. Spec 覆盖**

| 设计文档章节                                        | 对应任务                                                            |
| --------------------------------------------- | --------------------------------------------------------------- |
| 4.1 生成逻辑（去过滤 / upsert / 先算后写 / `_ready` / 加锁） | Task 1                                                          |
| 4.2 接口                                        | Task 2                                                          |
| 4.3 启动钩子（空表触发 + `wait_for` + 不阻断）             | Task 3                                                          |
| 4.4 前端按钮                                      | Task 4                                                          |
| 4.5 配置与文档                                     | Task 3（配置）、Task 5（文档）                                           |
| 5 错误处理与并发                                     | Task 1（锁 / `_ready`）、Task 2（无 Key 提示）、Task 3（不阻断）、Task 6 Step 3 |
| 6 数据一致性（幂等）                                   | Task 1 `test_rebuild_is_idempotent`                             |
| 7 验证                                          | Task 6                                                          |

无遗漏。

**2. 占位符扫描**

已逐条检查：无 TBD / TODO / "类似 Task N" / "添加适当错误处理" 之类的空泛步骤；每个代码步骤都给出完整代码。

**3. 类型一致性**

- `_build(db, rebuild: bool = False) -> bool`、`ensure_initialized(db) -> bool`、`rebuild_sids(db) -> bool` 在 Task 1 定义，Task 2/3 引用一致
- 接口返回键 `ok / count / duration_ms / sample / error` 在 Task 2 定义，Task 4 前端读取一致
- 配置名 `sid_init_mode` / 环境变量 `SID_INIT_MODE` 在 Task 3 定义，Task 5 文档一致
- `_SpyEmbedding.ensure_initialized` 与真实签名一致（`async def ensure_initialized(self, db)`）

