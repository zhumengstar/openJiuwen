"""推荐编排服务：纯 RAG 模式。"""
import re
import time
import uuid
import json
from sqlalchemy.orm import Session
from app.config import settings
from app.services.profile import ProfileService
from app.services.candidate_pool import CandidatePool
from app.services.prompt_builder import (
    build_recommend_prompt, RECOMMEND_TOOLS,
)
from app.services.maas_gateway import maas_gateway
from app.services.result_parser import normalize_recs
from app.services.embedding_service import embedding_service
from app.services.behavior_profile import summarize_behaviors, merge_signals
from app.cache.redis_client import redis_client
from app.db.models import RecommendLog, Product, ProductSid


def _build_product_text(p, sid_str) -> str:
    """将产品字段压缩为紧凑文本（LLM tool 返回用）。"""
    return (f"产品ID={p.product_id} 名称={p.name} 细分类={p.category} 资产类别={p.asset_class} "
            f"风险等级={p.risk_level} 适配客户={p.min_risk_level}起 "
            f"期限={p.maturity} 预期收益={p.expected_return} 保本={p.capital_protection} "
            f"流动性={p.liquidity} 复杂度={p.complexity} "
            f"发行机构={p.issuer_name}({p.issuer_type}) "
            f"起购金额={p.min_amount}元 认购费={p.subscription_fee} "
            f"管理费={p.management_fee} 赎回费={p.redemption_fee} "
            f"SID={sid_str}")


def _risk_num(risk_level: str) -> int:
    """C1-C5 / R1-R5 → 1-5。"""
    if len(risk_level) >= 2 and risk_level[1:].isdigit():
        return int(risk_level[1:])
    return 3


def _parse_return_lower(text: str) -> float | None:
    """从收益率字符串如 '2.8-3.6%' 提取下限值 2.8。"""
    m = re.search(r'(\d+(?:\.\d+)?)', str(text))
    return float(m.group(1)) if m else None


_CN_DIGITS = {'零': 0, '一': 1, '二': 2, '两': 2, '三': 3, '四': 4,
               '五': 5, '六': 6, '七': 7, '八': 8, '九': 9}
_CN_UNITS = {'十': 10, '百': 100, '千': 1000}


def _cn_to_num(s: str) -> float:
    """中文数字转数值，如 '五千' → 5000，'三百' → 300。"""
    total = 0
    section = 0
    num = 0
    for ch in s:
        if ch in _CN_DIGITS:
            num = _CN_DIGITS[ch]
        elif ch in _CN_UNITS:
            section += (num if num else 1) * _CN_UNITS[ch]
            num = 0
        elif ch == '万':
            total += (section + num) * 10000
            section = 0
            num = 0
        elif ch == '亿':
            total += (section + num) * 100000000
            section = 0
            num = 0
        else:
            break
    return total + section + num


def _extract_amount(text: str) -> float | None:
    """从自然语言中提取金额（元）。

    支持阿拉伯数字（5千元/5000元/5万元/500万/1亿）与中文数字（五千元/五万/两百万/一千万）。
    用于起购金额过滤：用户诉求中明确提到的资金规模即为本次可投资金额上限。
    """
    if not text:
        return None
    # 阿拉伯数字 + 单位
    patterns = [
        (r'([\d.]+)\s*万亿', 1e12),
        (r'([\d.]+)\s*亿', 1e8),
        (r'([\d.]+)\s*千万', 1e7),
        (r'([\d.]+)\s*百万', 1e6),
        (r'([\d.]+)\s*万', 1e4),
        (r'([\d.]+)\s*千', 1e3),
        (r'([\d.]+)\s*元', 1),
        (r'([\d.]+)\s*块', 1),
    ]
    for pat, mult in patterns:
        m = re.search(pat, text)
        if m:
            try:
                return float(m.group(1)) * mult
            except (TypeError, ValueError):
                continue
    # 中文数字 + 单位
    cn_patterns = [
        (r'([零一二两三四五六七八九十百千万亿]+)\s*万亿', 1e12),
        (r'([零一二两三四五六七八九十百千万亿]+)\s*亿', 1e8),
        (r'([零一二两三四五六七八九十百千万亿]+)\s*万', 1e4),
        (r'([零一二两三四五六七八九十百千万亿]+)\s*千', 1e3),
        (r'([零一二两三四五六七八九十百千万亿]+)\s*百', 1e2),
        (r'([零一二两三四五六七八九十百千万亿]+)\s*元', 1),
    ]
    for pat, mult in cn_patterns:
        m = re.search(pat, text)
        if m:
            n = _cn_to_num(m.group(1))
            if n:
                return n * mult
    return None


# 实时计数器，供 /api/metrics 读取
cache_hits = 0
total_requests = 0


def _analyze_behaviors(behaviors: list, holdings: list) -> dict:
    """分析近期行为 + 持仓，提取客户实际偏好（风险档、品类）。

    行为按「动作权重 × 时间衰减」加权聚合；持仓视为 adopt 行为一并计入。
    置信度不足（行为稀疏/久远）时不收紧风险档（behavior_risk_num=None），
    完全回退画像 C 档（冷启动兜底）。
    """
    s = summarize_behaviors(merge_signals(behaviors, holdings))
    risk_num = s['risk_num'] if s['confident'] else None
    return {
        'behavior_risk_num': risk_num,          # 1-5 或 None（低置信时不收紧）
        'behavior_risk_label': f'R{risk_num}' if risk_num else None,
        'preferred_categories': s['preferred_categories'],
        'confidence': s['confidence'],          # 行为置信度（Σ 动作权重×时间衰减）
        'beta': s['beta'],                      # 行为修正权重（0..BETA_MAX）
        'summary_text': s['summary_text'],
        'n': s['n'],
    }


class RecommenderService:
    def __init__(self, db: Session):
        self.db = db
        self.profile_svc = ProfileService(db)
        self.candidate_svc = CandidatePool(db)
        # 本次推荐检索到的产品缓存（sid → 产品信息），用于 normalize
        self._sid_cache: dict = {}
        self._customer_risk: str = 'C3'
        self._instruction: str = ''  # 当前用户诉求，用于金额提取等
        self._behavior_profile: dict = {}  # 行为/持仓聚合偏好（风险档、品类）

    async def _search_products(self, args: dict) -> str:
        """search_products 工具实现：基于关键词/类别/风险等级搜索产品。
        内置向下兼容过滤：只返回风险等级 ≤ 客户承受能力的产品。
        """
        keywords = str(args.get('keywords', '')).strip()
        category = str(args.get('category', '')).strip()
        risk_level = str(args.get('risk_level', '')).strip()  # 精确 R1-R5
        min_return = args.get('min_return')  # 可选，预期收益率下限
        max_amount = args.get('max_amount')  # LLM 传入，可选

        # 起购金额强约束：后端从用户诉求中提取的资金规模为硬上限，
        # 即使 LLM 数值提取错误（如把 5千 解析成 500万），也以诉求原值为准
        extracted = _extract_amount(self._instruction)
        if extracted is not None:
            max_amount = extracted if max_amount is None else min(float(max_amount), extracted)

        cust_risk_num = _risk_num(self._customer_risk)

        query = self.db.query(Product, ProductSid).outerjoin(
            ProductSid, Product.product_id == ProductSid.product_id
        )
        # 内置风险过滤：产品风险 ≤ 客户承受能力
        query = query.filter(Product.risk_level_num <= cust_risk_num)

        # 行为偏好修正：客户画像 C 档是"承受能力上限"，
        # 但近期行为/持仓实际接触的风险档（中位数）往往更低，
        # 以"客户实际偏好"为更严格的过滤上限，避免推荐超出其舒适区
        beh_risk = (self._behavior_profile or {}).get('behavior_risk_num')
        if beh_risk is not None and beh_risk < cust_risk_num:
            query = query.filter(Product.risk_level_num <= beh_risk)

        # 起购金额过滤：产品起购 ≤ 客户本次可投金额
        if max_amount is not None:
            try:
                query = query.filter(Product.min_amount <= float(max_amount))
            except (TypeError, ValueError):
                pass

        if keywords:
            terms = [t for t in keywords.replace(',', ' ').split() if t]
            if terms:
                from sqlalchemy import or_
                conds = []
                for t in terms:
                    like = f'%{t}%'
                    conds.append(Product.name.like(like) | Product.category.like(like)
                                 | Product.asset_class.like(like) | Product.issuer_name.like(like))
                query = query.filter(or_(*conds))
        if category:
            query = query.filter(Product.category == category)
        if risk_level:
            query = query.filter(Product.risk_level == risk_level)

        rows = query.limit(50).all()

        # 后置过滤 min_return（Python 侧，避免字符串解析的 SQL 复杂性）
        matched = []
        for p, s in rows:
            if min_return is not None:
                lower = _parse_return_lower(p.expected_return or '')
                if lower is None or lower < float(min_return):
                    continue
            sid = s.sid_str if s else ''
            if sid:
                self._sid_cache[sid] = {
                    'product_id': p.product_id, 'name': p.name,
                    'category': p.category, 'risk_level': p.risk_level,
                    'expected_return': p.expected_return or '',
                    'maturity': p.maturity or '', 'sid': sid,
                }
            matched.append((p, s))

        lines = []
        for p, s in matched[:10]:
            sid = s.sid_str if s else ''
            lines.append(
                f"  - {p.product_id} SID={sid}"
                f" 细分类={p.category} 风险={p.risk_level}"
                f" 期限={p.maturity} 预期收益={p.expected_return}"
                f" 起购={p.min_amount}元 发行={p.issuer_name}"
            )

        # ---- 语义检索补充：当关键词搜索结果不足时，用 embedding 召回语义相近产品 ----
        semantic_count = 0
        if len(matched) < 5 and keywords and embedding_service.ready:
            semantic_results = await embedding_service.search(keywords, top_k=10)
            seen_sids = {s.sid_str for _, s in matched if s and s.sid_str}
            effective_risk = cust_risk_num
            beh_risk = (self._behavior_profile or {}).get('behavior_risk_num')
            if beh_risk is not None and beh_risk < effective_risk:
                effective_risk = beh_risk
            for score, sid, pinfo in semantic_results:
                if sid in seen_sids:
                    continue
                if pinfo['risk_level_num'] > effective_risk:
                    continue  # 行为/画像风险过滤
                seen_sids.add(sid)
                semantic_count += 1
                self._sid_cache[sid] = pinfo
                # 构建语义命中的行文本（缺几字段，标注语义匹配）
                lines.append(
                    f"  - {pinfo['product_id']} SID={sid}"
                    f" 细分类={pinfo['category']} 风险={pinfo['risk_level']}"
                    f" 期限={pinfo['maturity']} 预期收益={pinfo['expected_return']}"
                    f" 起购=—元 ★语义匹配"
                )
                if len(lines) >= 10:
                    break

        if not lines and not semantic_count:
            filters = [f'风险承受能力 {self._customer_risk}（R ≤ {_risk_num(self._customer_risk)}）']
            beh_risk = (self._behavior_profile or {}).get('behavior_risk_num')
            if beh_risk is not None and beh_risk < _risk_num(self._customer_risk):
                filters[0] = (f'客户行为偏好 R ≤ {beh_risk}'
                              f'（低于画像 {self._customer_risk}，按实际偏好收紧）')
            if max_amount is not None:
                filters.append(f'起购金额 ≤ {float(max_amount):.0f}元')
            return (f'未搜索到匹配产品（已按{"、".join(filters)}过滤）。'
                    f'请换用其他搜索词或调整金额限制。')
        header = (f"搜索到 {len(lines)} 个产品（已按客户风险承受能力 {self._customer_risk} 过滤，"
                  f"仅返回 R ≤ {_risk_num(self._customer_risk)} 的产品）")
        beh_risk = (self._behavior_profile or {}).get('behavior_risk_num')
        if beh_risk is not None and beh_risk < _risk_num(self._customer_risk):
            header = (f"搜索到 {len(lines)} 个产品（已按客户行为偏好 R ≤ {beh_risk} 过滤，"
                      f"低于画像 {self._customer_risk}，按实际偏好收紧）")
        if semantic_count:
            header += f"，含 {semantic_count} 个语义匹配结果"
        if max_amount is not None:
            header += f"，且起购金额 ≤ {float(max_amount):.0f}元"
        return header + '：\n' + '\n'.join(lines)

    async def _lookup_sids(self, sids: list) -> str:
        """get_product_by_sid 工具实现：按 SID 列表批量查产品详情，缓存到 _sid_cache。"""
        if not sids:
            return '缺少 sids 参数'
        rows = self.db.query(Product, ProductSid).join(
            ProductSid, Product.product_id == ProductSid.product_id
        ).filter(ProductSid.sid_str.in_(sids)).all()
        if not rows:
            return f'SIDs {sids} 均未找到'
        lines = []
        for p, s in rows:
            self._sid_cache[s.sid_str] = {
                'product_id': p.product_id, 'name': p.name,
                'category': p.category, 'risk_level': p.risk_level,
                'expected_return': p.expected_return or '',
                'maturity': p.maturity or '', 'sid': s.sid_str,
            }
            lines.append(_build_product_text(p, s.sid_str))
        return '\n---\n'.join(lines)

    async def _tool_executor(self, name: str, args: dict) -> str:
        """工具分发器：将 LLM 的工具调用分发给对应实现。"""
        if name == 'search_products':
            return await self._search_products(args)
        if name == 'get_product_by_sid':
            sids = args.get('sids', [])
            if isinstance(sids, str):
                sids = [s.strip() for s in sids.split(',') if s.strip()]
            elif not isinstance(sids, list):
                sids = [str(sids)]
            if not sids:
                return '缺少 sids 参数'
            return await self._lookup_sids(sids)
        return f'未知工具：{name}'

    def _normalize(self, parsed: list) -> list:
        """基于 _sid_cache 归一化推荐结果。"""
        return normalize_recs(parsed, self._sid_cache)

    async def recommend(self, customer_id: str, instruction: str = '', top_k: int = 5) -> dict:
        start = time.time()
        session_id = f'SESS-{time.strftime("%Y%m%d")}-{uuid.uuid4().hex[:8]}'

        # 1-2: 加载画像 + 行为 + 持仓
        profile = await self.profile_svc.get_current_user(customer_id)
        profile_full = await self.profile_svc.get_profile_with_holdings(customer_id)
        behaviors = await self.profile_svc.get_recent_behaviors(customer_id, 30)
        holdings = profile_full.get('holdings', [])

        # 记录客户风险等级 + 诉求 + 行为偏好（search_products 过滤与金额强约束用）
        self._customer_risk = profile.get('risk_level', 'C3')
        self._instruction = instruction or ''
        self._behavior_profile = _analyze_behaviors(behaviors, holdings)
        self._sid_cache = {}  # 每次推荐重置

        # 初始化语义检索（首次请求时预编码全量产品向量）
        if not embedding_service.ready:
            await embedding_service.ensure_initialized(self.db)

        # 3: 候选池仍计算（仅用于降级兜底 + 缓存 key）
        candidates = self.candidate_svc.get_candidates(
            self._customer_risk, limit=30)

        # 4: 检查缓存（仅在缓存开启时读缓存）
        if settings.cache_enabled:
            cached = await redis_client.get_cached_result(
                customer_id, instruction, str([c['product_id'] for c in candidates]))
            global cache_hits, total_requests
            total_requests += 1
            if cached:
                cache_hits += 1
                elapsed = int((time.time() - start) * 1000)
                data = json.loads(cached)
                if isinstance(data, list):
                    # 旧格式：只存了 recommendations 列表
                    recs, prompt_text, raw_response, trace_data = data, '', '', []
                else:
                    recs = data.get('recommendations', [])
                    prompt_text = data.get('prompt_text', '')
                    raw_response = data.get('raw_response', '')
                    trace_data = data.get('trace', [])
                return {'session_id': session_id, 'customer_id': customer_id,
                        'recommendations': recs, 'latency_ms': elapsed, 'source': 'cache',
                        'prompt_text': prompt_text, 'raw_response': raw_response, 'trace': trace_data}

        # 5: 生成式解码（与 OneRec 原理页一致）：诉求+画像向量 → 逐层采样生成 SID 候选
        from app.services.onerec_demo import OneRecDemoService
        beh_risk = self._behavior_profile.get('behavior_risk_num')
        cust_risk = _risk_num(self._customer_risk)
        # 行为偏好收紧：客户实际接触风险档低于画像档时，按实际偏好约束
        eff_target = min(beh_risk, cust_risk) if beh_risk is not None else cust_risk
        demo_svc = OneRecDemoService(self.db)
        gen = await demo_svc.recommend(instruction, customer_id, top_k,
                                       target_risk=eff_target)
        recs = []
        for c in gen.get('candidates', []):
            recs.append({
                'product_id': c['product_id'], 'name': c['name'],
                'category': c['category'], 'risk_level': c['risk_level'],
                'expected_return': c.get('expected_return', ''),
                'maturity': c.get('maturity', ''),
                'sid': c.get('semantic_id', ''),
                'semantic_id': c.get('semantic_id', ''),
                'token_seq': c.get('token_seq', ''),
                'codes': c.get('codes', []),
                'score': c.get('score', 0),
                'match_score': round(float(c.get('score', 0)) * 100),   # 0-100 匹配度
                'reason': c.get('reason', ''),
            })
        # 金额过滤：产品起购 ≤ 诉求中明确的可投金额（主页面约束保留）
        amt = _extract_amount(self._instruction)
        if amt is not None and recs:
            pids = [r['product_id'] for r in recs]
            rows = self.db.query(Product.product_id, Product.min_amount).filter(
                Product.product_id.in_(pids)).all()
            min_map = {pid: ma for pid, ma in rows}
            recs = [r for r in recs if min_map.get(r['product_id'], 0) <= amt]

        source = 'generative'
        latency = int((time.time() - start) * 1000)
        trace = [{'step': '生成式解码',
                  'detail': f'诉求+画像向量 → 分层采样生成 {len(recs)} 个候选 SID（风险档 R ≤ {eff_target}）'}]
        prompt_text = ''
        raw_response = ''

        # 6: 写入缓存（含 trace，供缓存命中时还原）+ 日志
        if settings.cache_enabled:
            cache_payload = json.dumps({
                'recommendations': recs,
                'prompt_text': prompt_text,
                'raw_response': raw_response,
                'trace': trace,
            }, ensure_ascii=False)
            await redis_client.set_cached_result(customer_id, instruction,
                                                  str([c['product_id'] for c in candidates]),
                                                  cache_payload)

        self.db.add(RecommendLog(
            req_id=session_id, customer_id=customer_id,
            status='ok' if 'fallback' not in source else 'fallback',
            latency_ms=latency,
        ))
        self.db.commit()

        return {'session_id': session_id, 'customer_id': customer_id,
                'recommendations': recs, 'latency_ms': latency, 'source': source,
                'prompt_text': prompt_text, 'raw_response': raw_response, 'trace': trace}