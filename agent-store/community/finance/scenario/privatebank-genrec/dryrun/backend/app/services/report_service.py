"""资产配置报告生成编排。"""
import time
import uuid
import json
import re
import logging
import asyncio
from typing import Optional
from sqlalchemy.orm import Session
from app.config import settings
from app.services.profile import ProfileService
from app.services.candidate_pool import CandidatePool
from app.services.maas_gateway import maas_gateway
from app.services.recommender import RecommenderService

logger = logging.getLogger('genrec.report')

# ---------- 两步生成：战略配置 → 产品映射 ----------

STRATEGY_PROMPT = """你是资深私人银行资产配置顾问，为高净值客户撰写专业、个性化的资产配置建议报告。
请基于客户画像、当前持仓、近期行为与候选产品池，制定战略层面的资产配置方案。
输出必须为合法 JSON（不要输出 markdown 代码块），结构如下：

{
  "customer_summary": {
    "overview": "客户概况总结（含财富来源/生命周期/投资经验，必须引用客户真实画像数据）",
    "objectives": ["基于客户诉求与生命周期提炼的 2-4 条配置目标"],
    "constraints": ["基于风险测评/KYC/行为数据提炼的 1-3 条约束"]
  },
  "portfolio_overview": {
    "total_assets_wan": 数字,
    "distribution": [{"category": "持仓品类", "amount_wan": 数字, "ratio": 数字(0-100)}],
    "concentration_risk": "对当前持仓集中度、期限结构、风险结构的专业点评"
  },
  "allocation_plan": {
    "risk_profile": "R档-类型，如 R3-稳健型",
    "rationale": "本次配置策略的整体逻辑（结合客户生命周期/风险偏好/市场环境，300字内）",
    "strategic": [
      {"asset_class": "资产类别", "target": 数字(占比%), "range": "区间如 20-30",
       "tool": "建议工具/产品类型", "reason": "配置理由"}
    ]
  },
  "risk_assessment": {
    "expected_return": "组合预期年化收益区间",
    "max_drawdown": "预期最大回撤",
    "suitability": "组合与客户风险承受能力的适配性说明",
    "concentration_risk": "组合集中度风险提示",
    "advice": "持有期建议与定期检视建议"
  },
  "adjustment_suggestions": [
    {"action": "保留/增配/减配/清仓", "item": "对象（持仓产品或资产类别）",
     "current_amount_wan": 数字(当前金额), "suggested_amount_wan": 数字(建议金额),
     "suggestion": "具体调仓建议（必须结合客户当前持仓）", "reason": "依据"}
  ]
}

硬性约束：
- 配置比例之和必须为 100%
- 所有文字部分必须中文，引用真实客户数据，禁止编造客户信息"""


MAPPING_PROMPT = """你刚才已为客户制定了战略配置方案：{allocation_json}

以下产品已由「生成式推荐」链路先行产出（含系统生成的推荐理由），它们是客户诉求驱动的推荐结果：
{preexisting_json}

现在请为每个资产类别，从候选产品池中挑选最合适的 1-3 个具体产品，输出 recommendations。
关键规则：
1. **优先沿用已推荐的产品**：上方「已推荐产品」中的产品应直接纳入最终推荐（可沿用其理由），不得遗漏
2. **覆盖所有 strategic 资产类别**：除已推荐产品外，每个类别至少应推荐 1 个产品
3. **配置金额与 target 比例对齐**：按 total_assets_wan × target% 计算该类别总配置金额，在该金额范围内分配各产品
4. **产品必须来自候选池**：product_id 必须在给定的候选产品列表中
5. **match_score 拉开差异**（60-95），匹配度高的策略产品更高分
6. **reason 必须绑定客户特征**（风险档/生命周期/持仓/诉求），禁止模板话术

输出必须是合法 JSON 数组（不要输出 markdown 代码块）：
[
  {{
    "product_id": "PROD-xxxxx",
    "category": "品类（与 strategic 中 asset_class 对应）",
    "match_score": 数字(0-100),
    "amount_wan": 数字,
    "reason": "推荐理由（绑定客户具体特征）"
  }}
]"""


def _parse_json(raw: str) -> Optional[dict]:
    """从 LLM 原始输出解析 JSON 对象（支持 markdown fence 包裹）。"""
    try:
        raw = raw.strip()
        if raw.startswith('{'):
            return json.loads(raw)
        m = re.search(r'```(?:json)?\s*(\{[\s\S]*?\})\s*```', raw)
        if m:
            return json.loads(m.group(1))
    except (json.JSONDecodeError, TypeError):
        logger.warning(f'Parse JSON failed, raw head: {raw[:300]!r}')
        return None
    logger.warning(f'No JSON object in raw head: {raw[:300]!r}')
    return None


def _parse_json_array(raw: str) -> Optional[list]:
    """从 LLM 原始输出解析 JSON 数组（支持 markdown fence 包裹）。"""
    try:
        raw = raw.strip()
        if raw.startswith('['):
            return json.loads(raw)
        m = re.search(r'```(?:json)?\s*(\[[\s\S]*?\])\s*```', raw)
        if m:
            return json.loads(m.group(1))
    except (json.JSONDecodeError, TypeError):
        logger.warning(f'Parse JSON array failed, raw head: {raw[:300]!r}')
        return None
    logger.warning(f'No JSON array in raw head: {raw[:300]!r}')
    return None


def _build_portfolio_overview(profile: dict) -> dict:
    """聚合真实持仓数据。"""
    holdings = profile.get('holdings', [])
    total = sum(float(h.get('amount', 0)) for h in holdings)
    dist: dict = {}
    for h in holdings:
        cat = h.get('category') or '其他'
        dist[cat] = dist.get(cat, 0) + float(h.get('amount', 0))
    distribution = [{'category': c, 'amount_wan': round(a / 10000, 2),
                     'ratio': round(a / total * 100, 1) if total else 0}
                    for c, a in sorted(dist.items(), key=lambda x: -x[1])]
    return {
        'total_assets_wan': round(total / 10000, 2),
        'distribution': distribution,
        'holdings': holdings[:20],
        'concentration_risk': (
            f"当前持仓共 {len(holdings)} 笔，集中于 {len(distribution)} 个品类；"
            f"最大品类占比 {distribution[0]['ratio']:.1f}%（{distribution[0]['category']}）。"
            if distribution else '当前无有效持仓数据。'
        ),
    }


# ---------- 规则兜底模板 ----------

FALLBACK_ALLOCATION = {
    'risk_profile': '', 'rationale': '规则化配置建议。',
    'strategic': [
        {'asset_class': '现金管理', 'target': 10, 'range': '5-15',
         'tool': '货币基金/通知存款', 'reason': '保持流动性'},
        {'asset_class': '固定收益', 'target': 30, 'range': '25-40',
         'tool': '纯债基金/固收理财', 'reason': '稳健打底'},
        {'asset_class': '权益类', 'target': 35, 'range': '25-45',
         'tool': '指数增强/主动权益', 'reason': '长期增值'},
        {'asset_class': '另类/保障', 'target': 15, 'range': '10-20',
         'tool': '增额寿险/保障计划', 'reason': '风险对冲与传承'},
        {'asset_class': '跨境配置', 'target': 10, 'range': '5-15',
         'tool': 'QDII/海外固收', 'reason': '分散地域风险'},
    ],
}
FALLBACK_RISK = {'expected_return': '7%-9%', 'max_drawdown': '-8%',
                 'suitability': '规则兜底适配', 'concentration_risk': '',
                 'advice': '建议每季度检视一次配置比例。'}
FALLBACK_ADJUSTMENT = [{'action': '检视', 'item': '当前持仓',
                        'current_amount_wan': 0, 'suggested_amount_wan': 0,
                        'suggestion': '建议结合新方案检视现有持仓。', 'reason': '规则兜底'}]


def _build_allocation_comparison(portfolio: dict, allocation_plan: dict) -> list:
    """构建"当前配置 vs 建议配置"逐行对比（含金额与变化）。"""
    total = portfolio.get('total_assets_wan', 0) or 0
    current = {d['category']: d['ratio'] for d in portfolio.get('distribution', [])}
    rows = []
    for s in (allocation_plan.get('strategic') or []):
        ac = s['asset_class']
        cur = current.get(ac, 0)
        tgt = s.get('target', 0)
        rows.append({
            'asset_class': ac,
            'current_ratio': round(cur, 1),
            'current_amount_wan': round(total * cur / 100, 2),
            'target_ratio': round(tgt, 1),
            'target_amount_wan': round(total * tgt / 100, 2),
            'change': round(tgt - cur, 1),
            'tool': s.get('tool', ''),
            'reason': s.get('reason', ''),
        })
    return rows


class ReportService:
    def __init__(self, db: Session):
        self.db = db
        self.profile_svc = ProfileService(db)
        self.candidate_svc = CandidatePool(db)

    async def generate_report(self, customer_id: str, instruction: str = '') -> dict:
        profile = await self.profile_svc.get_profile_with_holdings(customer_id)
        behaviors = await self.profile_svc.get_recent_behaviors(customer_id, 20)
        candidates = self.candidate_svc.get_candidates(profile.get('risk_level', 'C3'), limit=30)

        # 客户画像摘要
        profile_summary = {k: v for k, v in profile.items() if k != 'holdings'}
        profile_summary['holdings'] = profile.get('holdings', [])[:15]

        # 规则兜底：真实持仓聚合
        portfolio = _build_portfolio_overview(profile)
        risk_level = profile.get('risk_level', 'C3')

        user_msg = (
            f"客户画像：{json.dumps(profile_summary, ensure_ascii=False)}\n"
            f"近期行为：{json.dumps(behaviors, ensure_ascii=False)}\n"
            f"候选产品池：{json.dumps(candidates[:20], ensure_ascii=False)}\n"
            f"客户诉求：{instruction or '无'}"
        )

        # ========== Step 1: 战略配置 + 推荐链路（并行） ==========
        strategy = None
        preexisting_pids: set = set()
        preexisting_list: list = []

        async def _run_strategy():
            nonlocal strategy
            raw = await maas_gateway.chat_raw(
                [{'role': 'system', 'content': STRATEGY_PROMPT},
                 {'role': 'user', 'content': user_msg}],
                max_tokens=16384, model=settings.report_model,
            )
            parsed = _parse_json(raw)
            if parsed:
                strategy = parsed

        async def _run_recommend():
            nonlocal preexisting_pids, preexisting_list
            try:
                svc = RecommenderService(self.db)
                rec_result = await svc.recommend(customer_id, instruction, top_k=5)
                recs = rec_result.get('recommendations', []) or []
                for r in recs:
                    pid = r.get('product_id', '')
                    if not pid:
                        continue
                    preexisting_pids.add(pid)
                    preexisting_list.append({
                        'product_id': pid, 'name': r.get('name', ''),
                        'category': r.get('category', ''),
                        'match_score': r.get('match_score', 0),
                        'reason': r.get('reason', ''),
                        'amount_wan': r.get('amount_wan', 0),
                    })
            except Exception as e:
                logger.warning(f'Recommend failed in report: {type(e).__name__}: {str(e)[:100]}')

        await asyncio.gather(_run_strategy(), _run_recommend())

        # === 将「生成式推荐」链路的产品合并进候选池（防止被 limit=30 截断遗漏） ===
        if preexisting_pids:
            existing_ids = {c['product_id'] for c in candidates}
            missing_ids = preexisting_pids - existing_ids
            if missing_ids:
                from app.db.models import Product, ProductSid
                rows = self.db.query(Product, ProductSid).outerjoin(
                    ProductSid, Product.product_id == ProductSid.product_id
                ).filter(Product.product_id.in_(missing_ids)).all()
                for row in rows:
                    p, s = row.Product, row.ProductSid
                    candidates.append({
                        'product_id': p.product_id, 'name': p.name,
                        'category': p.category, 'risk_level': p.risk_level,
                        'risk_level_num': p.risk_level_num,
                        'expected_return': p.expected_return or '',
                        'maturity': p.maturity or '',
                        'sid': s.sid_str if s else '',
                    })
                logger.info(f'Report: merged {len(rows)} pre-recommended products into candidate pool')
            # 预推荐产品置顶，确保映射阶段在前 N 个候选内可见
            pre = [c for c in candidates if c['product_id'] in preexisting_pids]
            rest = [c for c in candidates if c['product_id'] not in preexisting_pids]
            candidates = pre + rest

        # 兜底值
        customer_summary = (strategy or {}).get('customer_summary', {})
        allocation_plan = (
            (strategy or {}).get('allocation_plan')
            if strategy and strategy.get('allocation_plan', {}).get('strategic')
            else FALLBACK_ALLOCATION
        )
        if not allocation_plan.get('risk_profile'):
            allocation_plan['risk_profile'] = f"{risk_level}-适配"
        risk_assessment = (strategy or {}).get('risk_assessment', {}) or FALLBACK_RISK
        adjustment_suggestions = (strategy or {}).get('adjustment_suggestions', []) or FALLBACK_ADJUSTMENT
        # 当前 vs 建议配置对比（后端规则计算，保证金额与比例一致）
        allocation_comparison = _build_allocation_comparison(portfolio, allocation_plan)

        # ========== Step 2: 产品映射（基于推荐链路结果 + 候选池） ==========
        total_assets = portfolio.get('total_assets_wan', 0) or 5000
        allocation_text = json.dumps({
            'total_assets_wan': total_assets,
            'strategic': allocation_plan.get('strategic', []),
        }, ensure_ascii=True)
        preexisting_json = json.dumps(preexisting_list, ensure_ascii=False) if preexisting_list else '（暂无已推荐产品）'

        mapping_msgs = [
            {'role': 'system', 'content': MAPPING_PROMPT.format(
                allocation_json=allocation_text, preexisting_json=preexisting_json)},
            {'role': 'user', 'content': (
                f"候选产品池（仅限这些产品）：\n"
                f"{json.dumps(candidates[:15], ensure_ascii=False)}\n"
                f"客户画像摘要：{profile.get('name', '')} / {risk_level} / "
                f"{profile.get('lifecycle_stage', '')} / "
                f"总资产 {total_assets}万 / 诉求：{instruction or '无'}"
            )},
        ]
        fallback_recs = []
        for c in candidates[:6]:
            source_label = '生成式推荐' if c['product_id'] in preexisting_pids else 'LLM推荐'
            fallback_recs.append({
                'product_id': c['product_id'], 'name': c['name'],
                'category': c.get('category', ''), 'risk_level': c.get('risk_level', ''),
                'expected_return': c.get('expected_return', ''),
                'match_score': 60, 'amount_wan': 0,
                'reason': '规则兜底：风险适配的候选产品。',
                'source_label': source_label,
            })
        mapping_raw = await maas_gateway.chat_raw(
            mapping_msgs, max_tokens=8192, model=settings.report_model,
        )
        mapping_list = _parse_json_array(mapping_raw)
        if mapping_list:
            cand_map = {c['product_id']: c for c in candidates}
            parsed_recs = []
            for r in mapping_list:
                pid = r.get('product_id', '')
                cand = cand_map.get(pid)
                if not cand:
                    continue
                parsed_recs.append({
                    'product_id': pid,
                    'name': cand['name'],
                    'category': r.get('category', cand.get('category', '')),
                    'risk_level': cand.get('risk_level', ''),
                    'expected_return': cand.get('expected_return', ''),
                    'match_score': min(100, max(0, float(r.get('match_score', 50)))),
                    'amount_wan': r.get('amount_wan', 0),
                    'reason': r.get('reason', ''),
                    'source_label': '生成式推荐' if pid in preexisting_pids else 'LLM推荐',
                })
            if parsed_recs:
                fallback_recs = parsed_recs

        # 如有战略配置但无产品映射的品类，补充一个候选池产品
        covered_cats = {r['category'] for r in fallback_recs}
        for s in (allocation_plan.get('strategic') or []):
            ac = s['asset_class']
            if ac not in covered_cats:
                filler = next((c for c in candidates if c.get('category', '') == ac), None)
                if filler:
                    source_label = '生成式推荐' if filler['product_id'] in preexisting_pids else 'LLM推荐'
                    fallback_recs.append({
                        'product_id': filler['product_id'], 'name': filler['name'],
                        'category': filler.get('category', ''),
                        'risk_level': filler.get('risk_level', ''),
                        'expected_return': filler.get('expected_return', ''),
                        'match_score': 55, 'amount_wan': 0,
                        'reason': f'补充配置：对应"{ac}"战略类别的产品。',
                        'source_label': source_label,
                    })

        report = {
            'report_id': f'rep-{uuid.uuid4().hex[:8]}',
            'customer': {
                'name': profile.get('name', ''),
                'risk_level': risk_level,
                'lifecycle': profile.get('lifecycle_stage', ''),
                'age': profile.get('age', ''),
                'occupation': profile.get('occupation', ''),
                'annual_income_wan': round(float(profile.get('annual_income') or 0) / 10000, 2),
                'asset_tier': profile.get('asset_tier', ''),
            },
            'customer_summary': customer_summary,
            'portfolio': portfolio,
            'allocation_plan': allocation_plan,
            'allocation_comparison': allocation_comparison,
            'recommendations': fallback_recs,
            'risk_assessment': risk_assessment,
            'adjustment_suggestions': adjustment_suggestions,
            'generated_at': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()),
        }
        return report