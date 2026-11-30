"""Embedding 语义检索服务。

基于 embedding 模型 对全量产品预编码（内存），
用户搜索时对 query 编码 → cosine 相似度匹配 → 补充关键词搜索的召回盲区（透明于 LLM）。

同时负责 OneRec 语义 SID 的**统一生成与持久化**：加载产品向量后
用 RQ-Kmeans 分层量化为 a_xxxx-b_xxxx-c_xxxx（8192 标准形态）写回 product_sid 表，
并缓存 codes/labels/levels，保证产品库、原理页、主页面推荐使用同一套 SID。
"""
import asyncio
import logging
from typing import Optional
from openai import AsyncOpenAI
from app.config import settings

logger = logging.getLogger('genrec.embedding')


def _cosine_sim(a: list, b: list) -> float:
    dot = sum(x * y for x, y in zip(a, b))
    na = sum(x * x for x in a) ** 0.5
    nb = sum(y * y for y in b) ** 0.5
    return dot / (na * nb + 1e-10)


def _product_text(p, sid_str: str = '') -> str:
    """构建产品语义文本（用于 embedding 编码）。

    聚合产品名称、品类、资产类别、生命周期标签、特点、发行机构，
    以及期限 / 预期收益 / 风险等级，使"教育金规划"和"两全保险"等跨域语义能对齐，
    并让期限 / 收益 / 风险档参与语义向量化、拉大产品间的向量区分度。
    """
    tags = (p.life_stage_tags or '').replace(';', ' ')
    features = (p.features or '').replace(';', ' ') if hasattr(p, 'features') else ''
    parts = [p.name, p.category, p.asset_class or '', tags, features, p.issuer_name or '',
             p.maturity or '', p.expected_return or '', p.risk_level or '']
    return ' '.join(parts)


class EmbeddingService:
    def __init__(self):
        self._client: Optional[AsyncOpenAI] = None
        self._vectors: dict = {}       # sid → [float]
        self._products: dict = {}      # sid → {产品信息 dict, 含 semantic_id/codes/token_seq}
        self._labels: list = []        # 每行产品的 RQ-Kmeans 三层真实码 [[c1,c2,c3], ...]
        self._levels: list = []        # 每层信息（组数等）
        self._rq = None                # 已拟合的 RQ-Kmeans（供新增产品增量分配 SID）
        self._ready = False
        self._lock = asyncio.Lock()    # 串行化启动任务 / 首次请求 / 手动重建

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
            # 单次 HTTP 请求超时 120s：实测单条文本 13~41s、整批 60 条约 84s。
            # 30s 会把"慢但成功"的调用误判为超时并触发重试（反而更慢）；
            # 最坏 2×120s=240s，仍在 nginx 360s / 前端 300s 预算内
            timeout=120,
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

            # ---- OneRec 语义 SID：RQ-Kmeans 分层量化 → 8192 标准形态，写回 DB ----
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
                    'product_text': texts[i],   # 参与 embedding 的原始文本（供原理页展示）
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

    async def embed_text(self, text: str) -> list:
        """单条文本编码。"""
        if not self._client:
            return []
        try:
            resp = await self._client.embeddings.create(
                model=settings.embedding_model, input=text,
            )
            return resp.data[0].embedding
        except Exception as e:
            logger.warning(f'Embedding call failed: {type(e).__name__}: {str(e)[:80]}')
            return []

    async def _embed_batch(self, texts: list) -> list:
        """批量编码（一次 API 调用）。"""
        if not self._client or not texts:
            return []
        try:
            resp = await self._client.embeddings.create(
                model=settings.embedding_model, input=texts,
            )
            sorted_data = sorted(resp.data, key=lambda x: x.index)
            return [d.embedding for d in sorted_data]
        except Exception as e:
            logger.warning(f'Batch embedding failed: {type(e).__name__}: {str(e)[:80]}')
            return []

    async def add_product(self, db, product) -> dict:
        """新增产品：编码 → RQ 增量分配语义 SID → 写库 + 入内存缓存。

        不重新拟合 RQ（避免已有产品 SID 漂移）：用已保存的逐层质心
        对新向量做最近质心分配，第三层（消歧码）分配唯一编号，返回语义 SID。

        全程持有 _lock，与 _build 串行，避免重建窗口内的快照覆盖新增结果。
        """
        async with self._lock:
            if not self._ready or self._rq is None:
                # 直接调用 _build（其自身不取锁，不会重入死锁）；未就绪路径返回值与
                # ensure_initialized 等价，语义不变
                ok = await self._build(db)
                if not ok:
                    return {'error': 'embedding 未就绪'}
            import numpy as np
            from app.services.onerec_demo import standardize_code
            from app.db.models import ProductSid
            text = _product_text(product)
            vec = await self.embed_text(text)
            if not vec:
                return {'error': '产品编码失败，请重试'}
            arr = np.array(vec, dtype=float)
            real_codes = self._rq.predict_one(arr)
            codes = [standardize_code(c, lv) for lv, c in enumerate(real_codes)]
            segs = [f'{p}_{int(c):04d}' for p, c in zip(['a', 'b', 'c'], codes)]
            sem = '-'.join(segs)
            pinfo = {
                'product_id': product.product_id, 'name': product.name,
                'category': product.category, 'risk_level': product.risk_level,
                'risk_level_num': product.risk_level_num,
                'expected_return': product.expected_return or '',
                'maturity': product.maturity or '', 'sid': sem,
                'semantic_id': sem, 'codes': codes,
                'token_seq': self._rq.token_sequence(codes),
                'product_text': text,   # 参与 embedding 的原始文本（供原理页展示）
            }
            row = db.query(ProductSid).filter(ProductSid.product_id == product.product_id).first()
            if row:
                row.sid_str = sem
                row.sid_seg1, row.sid_seg2, row.sid_seg3 = segs
            else:
                db.add(ProductSid(product_id=product.product_id, sid_str=sem,
                                  sid_seg1=segs[0], sid_seg2=segs[1], sid_seg3=segs[2]))
            db.commit()
            # 入内存缓存：原理页 / 主页面生成式推荐立即可见
            self._vectors[sem] = vec
            self._products[sem] = pinfo
            self._labels.append(real_codes)
            # 同步 RQ 实例的标签矩阵：predict_one 的消歧码依赖它算「组内最大编号 + 1」，
            # 不同步会导致同一叶组内连续新增的产品拿到重复 SID，
            # 并使 _vectors（按 SID 去重）与 _labels（每产品一行）错位
            self._rq.labels = np.vstack([self._rq.labels, np.array([real_codes], dtype=int)])
            return {'product_id': product.product_id, 'sid': sem,
                    'semantic_id': sem, 'codes': codes, 'token_seq': pinfo['token_seq']}

    async def remove_product(self, sid: str):
        """删除产品：从内存缓存移除（向量 / 产品信息 / 标签行），供删除接口调用。

        全程持有 _lock，与 _build 串行，避免重建快照把已删产品重新插回。
        """
        async with self._lock:
            if sid not in self._vectors:
                return
            # 标签行与 _vectors 键序一致，先取索引再删行（_labels 与 _rq.labels 需同序同步）
            try:
                import numpy as np
                keys = list(self._vectors.keys())
                idx = keys.index(sid)
                del self._labels[idx]
                if self._rq is not None and self._rq.labels is not None:
                    self._rq.labels = np.delete(self._rq.labels, idx, axis=0)
            except ValueError:
                pass
            del self._vectors[sid]
            self._products.pop(sid, None)

    async def search(self, query: str, top_k: int = 10) -> list:
        """语义检索：query → 向量 → cosine 匹配 → 返回 top_k。

        Returns:
            [(score, sid, product_dict), ...]
        """
        if not self._ready or not self._vectors:
            return []
        qvec = await self.embed_text(query)
        if not qvec:
            return []
        scored = []
        for sid, pvec in self._vectors.items():
            scored.append((_cosine_sim(qvec, pvec), sid))
        scored.sort(key=lambda x: -x[0])
        result = []
        for score, sid in scored[:top_k]:
            p = self._products.get(sid)
            if p:
                result.append((score, sid, p))
        return result

    @property
    def ready(self) -> bool:
        return self._ready

    @property
    def vectors(self) -> dict:
        return self._vectors

    @property
    def products(self) -> dict:
        return self._products

    @property
    def labels(self) -> list:
        return self._labels

    @property
    def levels(self) -> list:
        return self._levels


# 模块级单例（同 maas_gateway 模式）
embedding_service = EmbeddingService()