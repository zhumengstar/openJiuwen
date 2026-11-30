"""OpenOneRec 原理演示服务。

将 OneRec 生成式推荐的核心链路落到私银产品推荐场景：
  产品 → Qwen3-Embedding-8B 向量 → RQ-Kmeans 分层量化 → 三层语义离散 ID（Itemic Tokens）
  → 用户上下文 + 指令 → 生成式推荐（自回归输出产品 SID 序列 + 推荐理由）

本服务复用 embedding_service 已缓存的全量产品向量（真实 Qwen3-Embedding-8B 编码），
用纯 numpy 实现轻量 RQ-Kmeans 与 PCA 降维，供前端交互式演示。
"""
import hashlib
import json
import logging
import math
import re
from dataclasses import dataclass
import numpy as np
from sqlalchemy.orm import Session
from app.services.embedding_service import embedding_service, _cosine_sim
from app.services.maas_gateway import maas_gateway
from app.config import settings

logger = logging.getLogger('genrec.onerec')

# 展示用向量片段长度（embedding 全维太大，前端条形图只展示前 N 维）
VEC_SHOW_DIM = 24


# ---------- RQ-Kmeans：分层残差量化 ----------

def _kmeans(vectors: np.ndarray, k: int, iters: int = 60, seed: int = 0):
    """标准 K-means（随机初始化），返回 (centers, labels)。"""
    n = len(vectors)
    rng = np.random.default_rng(seed)
    idx0 = rng.choice(n, k, replace=False)
    centers = vectors[idx0].copy()
    labels = np.zeros(n, dtype=int)
    for _ in range(iters):
        dists = ((vectors[:, None, :] - centers[None, :, :]) ** 2).sum(-1)
        labels = dists.argmin(1)
        new_centers = []
        for i in range(k):
            grp = vectors[labels == i]
            new_centers.append(grp.mean(0) if len(grp) else centers[i])
        new_centers = np.array(new_centers)
        if np.allclose(new_centers, centers, atol=1e-9):
            centers = new_centers
            break
        centers = new_centers
    return centers, labels


def _parse_json_array(raw: str) -> list:
    try:
        raw = raw.strip()
        if raw.startswith('['):
            return json.loads(raw)
        m = re.search(r'```(?:json)?\s*(\[[\s\S]*?\])\s*```', raw)
        if m:
            return json.loads(m.group(1))
    except (json.JSONDecodeError, TypeError):
        pass
    return []


class RQKMeans:
    """分层残差量化：对向量做 L 层聚类，每层在上一层子组内再聚 K 类。

    输出每个样本的 L 层离散码 (c1, c2, ..., cL)，共享前缀代表语义相近。
    """

    def __init__(self, codebook_sizes: list):
        self.codebook_sizes = codebook_sizes  # 每层的聚类数，如 [4, 3, 2]
        self.centroids_per_level = None       # 每层: list[ dict[group_key, centers] ]
        self.labels = None                    # (N, L) 整数离散码

    def fit(self, vectors: np.ndarray):
        n = len(vectors)
        self.labels = np.zeros((n, len(self.codebook_sizes)), dtype=int)
        self.centroids_per_level = []

        # 当前所有子组的 (原始索引数组, 向量)
        groups = [(np.arange(n), vectors)]
        for level, k in enumerate(self.codebook_sizes):
            if level == len(self.codebook_sizes) - 1:
                # 最后一层：规则消歧码——组内分配唯一编号（不再聚类），
                # 保证每个产品在整棵语义树上映射到唯一叶子（等同哈希/ID 消歧，
                # 该层不承载"语义"，仅做唯一化）
                for gi, (orig_idx, vecs) in enumerate(groups):
                    self.labels[orig_idx, level] = np.arange(len(orig_idx))
                break
            centroids_map = {}
            new_groups = []
            for gi, (orig_idx, vecs) in enumerate(groups):
                if len(vecs) <= 1:
                    # 组太小无法聚类：整组为 1 个码
                    labels = np.zeros(len(vecs), dtype=int)
                    centers = vecs.copy()
                else:
                    kk = min(k, len(vecs))
                    centers, labels = _kmeans(vecs, kk, seed=level * 100 + gi)
                self.labels[orig_idx, level] = labels
                centroids_map[gi] = centers
                for c in range(len(centers)):
                    sub = orig_idx[labels == c]
                    new_groups.append((sub, vecs[labels == c]))
            self.centroids_per_level.append(centroids_map)
            groups = new_groups
        return self

    @staticmethod
    def code_str(codes) -> str:
        """离散码 → 标准 token 形式，每段带层级前缀 + 4 位码值，如 a_0512-b_3328-c_1025。"""
        parts = []
        for i, c in enumerate(codes):
            prefix = ['a', 'b', 'c'][i] if i < 3 else f'l{i}'
            parts.append(f'{prefix}_{int(c):04d}')
        return '-'.join(parts)

    def predict_one(self, vec: np.ndarray) -> list:
        """增量预测：用已拟合的逐层质心为单个新向量分配 L 层离散码。

        前 L-1 层取最近质心（共享前缀约束：上一层码值决定下一层子组），
        最后一层（规则消歧码）在该叶组内分配唯一编号，保证 (a,b,c) 组合不与
        任何已有产品重复——新增产品不重新拟合，已有产品 SID 保持不变。
        """
        if self.centroids_per_level is None:
            raise RuntimeError('RQKMeans must be fit before predict_one')
        vec = np.asarray(vec, dtype=float)
        n_levels = len(self.codebook_sizes)
        codes = [0] * n_levels
        # L0：根组质心
        centers0 = self.centroids_per_level[0][0]
        codes[0] = int(((centers0 - vec) ** 2).sum(-1).argmin())
        # 中间层：在上一层码值对应的子组内找最近质心
        for level in range(1, n_levels - 1):
            centers_map = self.centroids_per_level[level]
            centers = centers_map.get(codes[level - 1])
            if centers is None:
                centers = centers_map.get(0)
            codes[level] = int(((centers - vec) ** 2).sum(-1).argmin())
        # 最后一层：规则消歧码唯一编号 = 该叶组现有最大编号 + 1
        if self.labels is not None and len(self.labels):
            prefix = tuple(codes[:-1])
            leafs = [int(row[-1]) for row in self.labels if tuple(row[:-1]) == prefix]
            codes[-1] = max(leafs, default=-1) + 1
        return codes

    @staticmethod
    def token_sequence(codes) -> str:
        """完整 token 序列（OneRec 标准格式）：
        <|item_begin|><item_a_0512><item_b_3328><item_c_1025><|item_end|>
        """
        inner = ''
        for i, c in enumerate(codes):
            prefix = ['a', 'b', 'c'][i] if i < 3 else f'l{i}'
            inner += f'<item_{prefix}_{int(c):04d}>'
        return f'<|item_begin|>{inner}<|item_end|>'


# ---------- 8192 标准码本形态（纯演示模拟） ----------
# 真实量化码本 [16, 12, 8]：前两层为 RQ-Kmeans 学习语义码（残差递进，不绑定业务含义），
# 第三层为规则消歧码；展示时把每层码值映射到 OneRec-V1 标准 8192 码本空间（0-8191），视觉与论文一致。
CODEBOOK_SIZES = [16, 12, 8]
STANDARD_SEEDS = [317, 149, 61]


def standardize_code(real: int, layer: int) -> int:
    """真实量化码值 → 8192 标准码本形态（0-8191）。

    同一层真实码值映射到固定代表值，保留共享前缀的语义相似性。
    最后一层（消歧码）是「组内递增编号」、取值无上界，步长必须与 8192 互质，
    否则编号 ≥8 时取模回绕会与更小编号碰撞，使同一叶组出现重复的 (a,b,c)。
    """
    size = CODEBOOK_SIZES[layer]
    span = 8192 // size - 1 if layer == len(CODEBOOK_SIZES) - 1 else 8192 // size
    return (int(real) * span + STANDARD_SEEDS[layer]) % 8192


def _softmax(x: np.ndarray) -> np.ndarray:
    """数值稳定的 softmax（温度缩放后的概率分布）。"""
    e = np.exp(x - x.max())
    return e / e.sum()


@dataclass
class DecodeContext:
    """单次自回归解码所需的量化数据与采样状态。"""
    vecs: np.ndarray
    labels: np.ndarray
    grp_risk: dict
    target_risk: int | None
    product_risk: dict
    rng: np.random.Generator
    temperature: float


@dataclass
class DecodePlan:
    """候选解码的整体计划参数（演示数据、候选数、温度、风险约束、随机种子）。"""
    demo: dict
    top_k: int
    temperature: float
    target_risk: int | None
    seed: int | None


class OneRecDemoService:
    def __init__(self, db: Session):
        self.db = db
        self._pca_mean: np.ndarray = None
        self._pca_pcs: np.ndarray = None

    # ---------- PCA 拟合 / 投影（保证 demo 与 recommend 用同一坐标系） ----------

    def _fit_pca(self, vectors: np.ndarray) -> np.ndarray:
        """对产品向量做主成分投影，返回前 3 主成分坐标（供 3D 散点图）。

        样本数（60）远小于向量维度（4096）：若先算 4096×4096 协方差再特征分解，
        是 O(d³) 量级、单次约 10s（每次打开原理页都要算一遍）；
        改为对中心化矩阵做 economy SVD（O(n²d)），数学等价、耗时降到毫秒级。
        """
        mean = vectors.mean(0)
        x = vectors - mean
        u, s, vt = np.linalg.svd(x, full_matrices=False)
        self._pca_mean = mean
        self._pca_pcs = vt[:3].T                      # 前 3 个主方向（dim×3）
        return (u[:, :3] * s[:3]).astype(float)       # 样本投影坐标（n×3）

    def _project_pca(self, vec: np.ndarray) -> list:
        if self._pca_mean is None or self._pca_pcs is None:
            return [0.0, 0.0, 0.0]
        pt = (np.asarray(vec, dtype=float) - self._pca_mean) @ self._pca_pcs
        return [round(float(v), 3) for v in pt]

    # ---------- 演示数据 ----------

    async def build_demo(self) -> dict:
        """构建 SID 编码演示数据：向量 → RQ-Kmeans → 三层语义 ID → PCA 3D。

        语义 SID 由 embedding_service 统一量化并持久化（与产品库/主页面一致），
        此处直接复用其 codes/semantic_id/token_seq，不再重复拟合。
        """
        if not embedding_service.ready:
            await embedding_service.ensure_initialized(self.db)
        if not embedding_service.vectors:
            return {'error': 'embedding 未就绪'}

        sids = list(embedding_service.vectors.keys())
        vecs = np.array([embedding_service.vectors[s] for s in sids], dtype=float)

        pca = self._fit_pca(vecs)

        # 组装产品列表：真实产品 + 语义 ID + 可视化数据
        products = []
        for i, sid in enumerate(sids):
            pinfo = embedding_service.products[sid]
            products.append({
                **pinfo,
                'semantic_id': pinfo['semantic_id'],
                'token_seq': pinfo['token_seq'],
                'codes': pinfo['codes'],
                'pca3d': [round(float(pca[i, 0]), 3), round(float(pca[i, 1]), 3), round(float(pca[i, 2]), 3)],
                'vec_top': [round(float(v), 5) for v in vecs[i][:VEC_SHOW_DIM]],
            })
        products.sort(key=lambda x: (x['codes'][0], x['codes'][1], x['codes'][2]))

        levels = embedding_service.levels or []
        return {
            'embedding': {
                'model': settings.embedding_model, 'dim': int(vecs.shape[1]),
                'count': len(sids), 'vec_show_dim': VEC_SHOW_DIM,
            },
            'quantizer': {'name': 'RQ-Kmeans', 'levels': levels},
            'products': products,
        }

    # ---------- 生成式推荐演示 ----------

    @staticmethod
    def _layer_centers(vecs: np.ndarray, labels: np.ndarray, members: list, layer: int):
        """返回某一层内指定成员按该层码值分组的 (码值列表, 码值→组中心)。"""
        groups = {}
        for i in members:
            code = int(labels[i, layer])
            groups.setdefault(code, []).append(i)
        codes = sorted(groups)
        centers = {}
        for c in codes:
            members_grp = groups.get(c)
            if members_grp:
                centers[c] = vecs[members_grp].mean(0)
        return codes, centers

    def _decode_one(self, qvec: np.ndarray, gen_vec: np.ndarray, ctx: DecodeContext):
        """自回归解码一个候选：逐层预测 语义码 L1(a) → 语义码 L2(b) → 消歧码 L3(c)。

        RQ-Kmeans 的层是残差递进关系、不绑定业务语义；此处仅在**解码阶段**
        注入业务规则：L1 由「诉求」向量主导（想买什么），L2 由「画像」融合向量
        主导（采样时按客户风险档施加惩罚与硬约束，属于规则注入而非风险语义层），
        L3 为规则消歧码（叶组内按语义相似度打分采样唯一产品）。
        """
        vecs = ctx.vecs
        labels = ctx.labels
        rng = ctx.rng
        temperature = ctx.temperature
        grp_risk = ctx.grp_risk
        target_risk = ctx.target_risk
        product_risk = ctx.product_risk
        n = len(vecs)
        if qvec is None:
            return None
        # 风险可承受集：画像约束下允许的产品（风险档 ≤ target）
        eligible = None
        if target_risk is not None and product_risk:
            eligible = {i for i in range(n) if product_risk.get(i, target_risk) <= target_risk}
            if not eligible:
                return None
        logp = 0.0
        # L1 语义码：诉求向量对第一层组中心打分 → 采样（规则注入：排除无可承受产品的组）
        g0, c0 = self._layer_centers(vecs, labels, list(range(n)), 0)
        sims0 = np.array([_cosine_sim(qvec, c0[c]) for c in g0])
        if eligible is not None:
            for j, c in enumerate(g0):
                if not any(labels[i, 0] == c and i in eligible for i in range(n)):
                    sims0[j] = -1e9
        p0 = _softmax(sims0 / temperature)
        c0code = int(rng.choice(g0, p=p0))
        logp += math.log(max(p0[g0.index(c0code)], 1e-12))
        # L2 语义码：画像（融合）向量对第二层子组中心打分 → 采样
        # （规则注入：风险档惩罚 + 排除无可承受产品的子组）
        members0 = [i for i in range(n) if labels[i, 0] == c0code]
        g1, c1 = self._layer_centers(vecs, labels, members0, 1)
        sims1 = np.array([_cosine_sim(gen_vec, c1[c]) for c in g1])
        if target_risk is not None and grp_risk:
            for j, c in enumerate(g1):
                r = grp_risk.get((c0code, c))
                if r is not None:
                    sims1[j] -= 0.18 * abs(r - target_risk)   # 每档风险差惩罚 0.18
        if eligible is not None:
            for j, c in enumerate(g1):
                if not any(labels[i, 1] == c and i in eligible for i in members0):
                    sims1[j] = -1e9
        p1 = _softmax(sims1 / temperature)
        c1code = int(rng.choice(g1, p=p1))
        logp += math.log(max(p1[g1.index(c1code)], 1e-12))
        # L3 消歧码：在 (a,b) 叶组内对可承受产品打分 → 采样唯一产品
        members1 = [i for i in members0 if labels[i, 1] == c1code]
        if eligible is not None:
            members1 = [i for i in members1 if i in eligible]
        if not members1:
            return None
        sims2 = np.array([_cosine_sim(gen_vec, vecs[i]) for i in members1])
        p2 = _softmax(sims2 / temperature)
        idx = int(rng.choice(members1, p=p2))
        logp += math.log(max(p2[members1.index(idx)], 1e-12))
        return logp, [c0code, c1code, int(labels[idx, 2])], idx

    def _decode_candidates(self, qvec_arr: np.ndarray, gen_vec: np.ndarray, plan: DecodePlan) -> list:
        """生成式模拟：重复自回归解码 top_k 个不重复候选（同 prefix 去重）。

        返回 [(cosine_score, logp, std_codes, product_dict), ...] 按最终语义相似度降序。
        seed 默认 None → 每次请求随机采样路径（生成式多样性，贴近 LLM 温度解码）。
        """
        demo = plan.demo
        top_k = plan.top_k
        temperature = plan.temperature
        target_risk = plan.target_risk
        seed = plan.seed
        sids = list(embedding_service.vectors.keys())
        vecs = np.array([embedding_service.vectors[s] for s in sids], dtype=float)
        # 使用 embedding_service 统一量化的层级码（与产品库/原理页/主页面完全一致）
        labels = np.array(embedding_service.labels)
        by_sid = {p.get('sid'): p for p in demo['products']}
        # 风险档映射：客户 C1-C5 与产品 R1-R5 同尺度（1-5）
        risk_map = {'C1': 1, 'C2': 2, 'C3': 3, 'C4': 4, 'C5': 5,
                    'R1': 1, 'R2': 2, 'R3': 3, 'R4': 4, 'R5': 5}
        # 预计算第二层子组 (a码, b码) 的平均风险档 + 单个产品的风险档，供画像约束打分
        grp_risk = {}
        product_risk = {}
        for i, sid in enumerate(sids):
            rl = (by_sid.get(sid) or {}).get('risk_level', '')
            v = risk_map.get(rl)
            if v is None:
                continue
            product_risk[i] = v
            key = (int(labels[i, 0]), int(labels[i, 1]))
            grp_risk.setdefault(key, []).append(v)
        grp_risk = {k: sum(v) / len(v) for k, v in grp_risk.items()}
        rng = np.random.default_rng(seed)
        ctx = DecodeContext(vecs=vecs, labels=labels, grp_risk=grp_risk,
                            target_risk=target_risk, product_risk=product_risk,
                            rng=rng, temperature=temperature)
        picked, seen = [], set()
        attempts, max_attempts = 0, top_k * 24
        while len(picked) < top_k and attempts < max_attempts:
            attempts += 1
            result = self._decode_one(qvec_arr, gen_vec, ctx)
            if result is None:
                break
            _, real_codes, idx = result
            if idx in seen:
                continue
            seen.add(idx)
            p = by_sid.get(sids[idx])
            if not p:
                continue
            std_codes = [standardize_code(c, lv) for lv, c in enumerate(real_codes)]
            score = _cosine_sim(qvec_arr, vecs[idx]) if qvec_arr is not None else 0.0
            picked.append((float(score), float(result[0]), std_codes, p))
        picked.sort(key=lambda x: -x[0])
        return picked

    async def recommend(self, instruction: str = '', customer_id: str = '', top_k: int = 4,
                        target_risk: int = None) -> dict:
        """生成式推荐演示：诉求 → 逐层解码生成 SID 序列（语义码 L1→L2 → 消歧码 L3）+ LLM 推荐理由。

        演示 OneRec 的「用户上下文 + 指令 → 自回归生成 SID 序列 + 解释」。
        target_risk 可选：外部（如主页面行为偏好）传入更严格的风险档约束（规则注入）。
        """
        if not embedding_service.ready:
            await embedding_service.ensure_initialized(self.db)

        demo = await self.build_demo()
        if demo.get('error'):
            return demo

        # 1) 指令 → 向量
        qvec = await embedding_service.embed_text(instruction or '稳健均衡的资产配置')
        qvec_arr = np.array(qvec, dtype=float) if qvec else None

        # 2) 用户画像：作为「用户上下文」展示，并编码成向量参与生成解码
        profile_ctx, profile_vec, behavior = {}, None, None
        if customer_id:
            try:
                from app.services.profile import ProfileService
                from app.services.behavior_profile import summarize_behaviors, merge_signals
                profile_svc = ProfileService(self.db)
                user = await profile_svc.get_current_user(customer_id)
                full = await profile_svc.get_profile_with_holdings(customer_id)
                holdings = full.get('holdings', []) if full else []
                raw_behaviors = await profile_svc.get_recent_behaviors(customer_id, 60)
                if user:
                    profile_ctx = {
                        'name': user.get('name', ''), 'risk_level': user.get('risk_level', ''),
                        'lifecycle': user.get('lifecycle_stage', ''), 'asset_tier': user.get('asset_tier', ''),
                        'holdings_count': len(holdings),
                        'holdings': [{'name': h.get('name', ''), 'category': h.get('category', ''),
                                      'amount': h.get('amount', 0)} for h in holdings[:5]],
                    }
                    # 画像 → 语义向量（风险档/生命周期/资产层级/持仓，作为生成条件之一）
                    ptext = (
                        f"客户{profile_ctx.get('name', '')}，风险等级{profile_ctx.get('risk_level', '')}，"
                        f"生命周期{profile_ctx.get('lifecycle', '')}，资产层级{profile_ctx.get('asset_tier', '')}，"
                        f"当前持仓{profile_ctx.get('holdings_count', 0)}笔"
                    )
                    ph = [f"{h['name']}({h['category']})" for h in profile_ctx.get('holdings', [])]
                    if ph:
                        ptext += '：' + '、'.join(ph)
                    pv = await embedding_service.embed_text(ptext)
                    static_vec = np.array(pv, dtype=float) if pv else None
                    # 行为摘要 → 按 β 融合进画像向量（β=0 即冷启动/稀疏，完全回退画像）
                    behavior = summarize_behaviors(merge_signals(raw_behaviors, holdings))
                    profile_vec = static_vec
                    if static_vec is not None and behavior['beta'] > 0 and behavior['summary_text']:
                        bv = await embedding_service.embed_text(behavior['summary_text'])
                        bvec = np.array(bv, dtype=float) if bv else None
                        if bvec is not None:
                            beta = behavior['beta']
                            profile_vec = (1 - beta) * static_vec + beta * bvec
            except Exception as e:
                logger.warning(f'profile ctx failed: {type(e).__name__}: {str(e)[:80]}')

        # 3) 融合「诉求 + 画像」作为生成输入向量（诉求与画像等权）
        alpha = 0.5
        if qvec_arr is not None and profile_vec is not None:
            gen_vec = alpha * qvec_arr + (1 - alpha) * profile_vec
        else:
            gen_vec = qvec_arr if qvec_arr is not None else profile_vec

        # 4) 自回归逐层解码（解码阶段注入业务规则：客户风险档约束 L2 层采样；
        #    采样种子由「客户 + 诉求」确定，保证同输入跨页面/重复请求结果可复现一致）
        risk_map = {'C1': 1, 'C2': 2, 'C3': 3, 'C4': 4, 'C5': 5}
        if target_risk is None:
            target_risk = risk_map.get(profile_ctx.get('risk_level', '')) if profile_ctx else None
            # 行为偏好收紧：实际风险档低于画像且置信度足够时按更严格档约束
            if behavior and behavior.get('confident') and behavior.get('risk_num'):
                target_risk = (min(target_risk, behavior['risk_num'])
                               if target_risk else behavior['risk_num'])
        seed = int(hashlib.md5(f'{customer_id}|{instruction}'.encode()).hexdigest()[:8], 16)
        plan = DecodePlan(demo=demo, top_k=top_k, temperature=1.2,
                          target_risk=target_risk, seed=seed)
        picked = self._decode_candidates(qvec_arr, gen_vec, plan)
        candidates = []
        token_streams = []
        for score, logp, std_codes, p in picked:
            candidates.append({
                'product_id': p['product_id'], 'name': p['name'], 'category': p['category'],
                'risk_level': p['risk_level'], 'expected_return': p['expected_return'],
                'sid': p.get('sid', ''), 'semantic_id': p['semantic_id'], 'token_seq': p['token_seq'],
                'codes': std_codes,
                'score': round(float(score), 4),
                'logp': round(float(logp), 4),
                'pca3d': p['pca3d'],
                'reason': '',
            })
            parts = [f'<item_{["a", "b", "c"][lv]}_{int(c):04d}>' for lv, c in enumerate(std_codes)]
            token_streams.append(['<|item_begin|>'] + parts + ['<|item_end|>'])
        await self._fill_reasons(candidates, instruction, profile_ctx)

        return {
            'instruction': instruction,
            'customer': profile_ctx,
            'behavior': behavior,
            'query_vec_top': [round(float(v), 5) for v in qvec[:VEC_SHOW_DIM]] if qvec else [],
            'query_pca2d': self._project_pca(qvec) if qvec_arr is not None else [0.0, 0.0],
            'token_streams': token_streams,
            'candidates': candidates,
        }

    async def vs_llm(self, instruction: str = '', customer_id: str = '', top_k: int = 4) -> dict:
        """生成式推荐 vs LLM 文本提示词推荐：提示词长度对比 + 双方产品列表。

        LLM 路径采用「产品直推」：把客户画像/诉求 + 候选产品完整信息直接写进提示词，
        由 LLM 基于产品信息直接挑选并给出理由（真实的大模型推荐调用方式，而非 RAG 检索工具）。
        """
        # 1) 生成式路径（与页面已生成的候选一致）
        gen = await self.recommend(instruction, customer_id, top_k)

        # 2) LLM 文本提示词路径（产品直推）
        from app.services.profile import ProfileService
        from app.services.candidate_pool import CandidatePool
        from app.db.models import Product
        profile_svc = ProfileService(self.db)
        profile = await profile_svc.get_current_user(customer_id) or {}
        full = await profile_svc.get_profile_with_holdings(customer_id)
        holdings = full.get('holdings', []) if full else []
        profile_ctx = (f"风险承受等级{profile.get('risk_level', '')}，"
                       f"生命周期{profile.get('lifecycle_stage', '')}，"
                       f"资产层级{profile.get('asset_tier', '')}，当前持仓{len(holdings)}笔")
        if holdings:
            profile_ctx += '：' + '、'.join(
                f"{h.get('name', '')}({h.get('risk_level', '')})" for h in holdings[:5])

        cands = CandidatePool(self.db).get_candidates(profile.get('risk_level', 'C3'), limit=200)
        by_sid = {c['sid']: c for c in cands}
        pids = [c['product_id'] for c in cands]
        prod_rows = {}
        for p in self.db.query(Product).filter(Product.product_id.in_(pids)).all():
            prod_rows[p.product_id] = p
        pool_text = '\n'.join(
            self._fmt_llm_product(c, prod_rows.get(c['product_id']))
            for c in cands)

        # 生成式输入文本：客户诉求 + 画像（与 recommend 中 Qwen3-Embedding-8B 编码的输入一致）
        gen_input_text = instruction or ''
        if customer_id:
            ptext = (f"客户{profile.get('name', '')}，风险等级{profile.get('risk_level', '')}，"
                     f"生命周期{profile.get('lifecycle_stage', '')}，资产层级{profile.get('asset_tier', '')}，"
                     f"当前持仓{len(holdings)}笔")
            ph = [f"{h['name']}({h['category']})" for h in holdings[:5]]
            if ph:
                ptext += '：' + '、'.join(ph)
            gen_input_text += ptext
        gen_chars = len(gen_input_text)
        final_prompt = (
            '你是私人银行投资顾问。请根据客户画像与诉求，从下方候选产品中直接选择最适合的产品完成推荐。\n\n'
            f'【客户画像】{profile_ctx}\n'
            f'【客户诉求】{instruction or "稳健均衡的资产配置"}\n\n'
            f'【候选产品信息】\n{pool_text}\n\n'
            '要求：\n'
            '1. 只从候选产品中选择，不得虚构产品；\n'
            '2. 产品风险等级不得超过客户风险承受能力；\n'
            '3. 推荐理由须绑定客户诉求/风险档/生命周期/现有持仓；\n'
            f'4. 只输出 JSON 数组：[{{"product_id":"PROD-xxxxx","reason":"中文推荐理由(20-50字)"}}]，不要输出其他文字。\n'
            f'请推荐 {top_k} 个产品。'
        )
        llm_chars = len(final_prompt)
        raw = await maas_gateway.chat_raw([{'role': 'user', 'content': final_prompt}], max_tokens=2048)
        arr = _parse_json_array(raw)

        llm_recs = []
        for r in (arr if isinstance(arr, list) else []):
            if not isinstance(r, dict):
                continue
            pid, sid = r.get('product_id', '') or '', r.get('sid', '') or ''
            c = next((x for x in cands if x['product_id'] == pid), by_sid.get(sid))
            if not c:
                continue
            llm_recs.append({
                'product_id': c['product_id'], 'name': c['name'], 'category': c['category'],
                'risk_level': c['risk_level'], 'expected_return': c['expected_return'],
                'maturity': c['maturity'], 'sid': c['sid'], 'semantic_id': c['sid'],
                'codes': c.get('codes', []),
                'reason': r.get('reason', ''),
            })

        return {
            'generative': {'candidates': gen.get('candidates', [])},
            'llm': {'candidates': llm_recs},
            'compare': {
                'generative': {
                    'label': '生成式推荐',
                    'input_desc': '客户诉求 + 画像文本（经 Qwen3-Embedding-8B 编码为向量）',
                    'chars': gen_chars,
                    'prompt': gen_input_text,
                },
                'llm': {
                    'label': 'LLM 文本推荐',
                    'input_desc': f'客户画像/诉求 + 候选产品完整信息（产品直推，候选池 {len(cands)} 个）',
                    'chars': llm_chars,
                    'prompt': final_prompt,
                },
            },
        }

    @staticmethod
    def _fmt_llm_product(c: dict, p) -> str:
        """候选产品 → 提示词文本（含语义 SID、风险、收益、期限、起购、发行、保本、流动性、复杂度）。"""
        min_amt = p.min_amount if p else 0
        issuer = getattr(p, 'issuer_name', '') or ''
        prot = getattr(p, 'capital_protection', '') or ''
        liq = getattr(p, 'liquidity', '') or ''
        cpx = getattr(p, 'complexity', '') or ''
        return (
            f"- {c['product_id']} SID={c['sid']} {c['name']} | 类别={c['category']} 风险={c['risk_level']} "
            f"预期收益={c['expected_return']} 期限={c['maturity']} "
            f"起购={min_amt:.0f}元 发行={issuer} 保本={prot} 流动性={liq} 复杂度={cpx}"
        )

    async def _fill_reasons(self, candidates: list, instruction: str, profile_ctx: dict):
        """用 LLM 生成每条候选的推荐理由（OneRec L3 推荐解释能力演示）。"""
        if not candidates:
            return
        try:
            cand_text = '\n'.join(
                f"- {c['product_id']} {c['name']}（{c['category']} / {c['risk_level']} / "
                f"预期{c['expected_return']}）语义ID={c['semantic_id']}"
                for c in candidates
            )
            prompt = (
                '你是 OneRec 生成式推荐模型，正在为私银客户生成推荐理由。\n'
                f'客户诉求：{instruction or "稳健均衡的资产配置"}\n'
                f'客户上下文：{profile_ctx}\n'
                f'候选产品：\n{cand_text}\n\n'
                '请为每个产品生成一句推荐理由（必须绑定客户诉求/风险档/生命周期，禁止模板话术）。\n'
                '输出 JSON 数组：[{"product_id": "PROD-xxxxx", "reason": "..."}]'
            )
            raw = await maas_gateway.chat_raw(
                [{'role': 'system', 'content': '你是严谨的 JSON 输出助手，只输出 JSON。'},
                 {'role': 'user', 'content': prompt}],
                max_tokens=1024,
            )
            arr = _parse_json_array(raw)
            reason_map = {r.get('product_id'): r.get('reason', '') for r in arr if isinstance(r, dict)}
            for c in candidates:
                c['reason'] = reason_map.get(c['product_id'], '')
        except Exception as e:
            logger.warning(f'oneRec reasons failed: {type(e).__name__}: {str(e)[:80]}')

        # 模板兜底
        for c in candidates:
            if not c['reason']:
                c['reason'] = (f'基于「{instruction or "稳健配置"}」诉求，匹配{c["category"]}品类'
                               f'{c["risk_level"]}风险档产品，与客户风险承受能力适配。')
