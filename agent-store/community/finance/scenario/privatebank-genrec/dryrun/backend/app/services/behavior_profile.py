"""用户行为摘要：动作权重 × 时间衰减 → 偏好品类 / 加权风险档 / 置信度。

面向「行为作为画像修正项」的落地约定：
  · 行为摘要：先聚合成结构化偏好再使用，不直接把原始日志塞进向量/提示词；
  · 时间衰减：越久远的行为权重越低（半衰期可配），避免过期兴趣长期误导；
  · 置信度：不同动作信号强度不同（购买 > 加自选 > 咨询 > 浏览），条数越多越可信；
  · 降权：置信度不足时压低行为修正权重 β（β 上限保证行为不盖过画像）；
  · 冷启动：无行为（或置信度过低）时 β=0，完全回退画像。
"""
import datetime as dt
import logging

logger = logging.getLogger('genrec.behavior')

# 动作信号强度：购买/持仓 ≫ 加自选 ≫ 咨询 ≫ 浏览
ADOPT_ACTIONS = {'adopt', 'purchase', 'buy', 'hold'}   # 买入/持仓类动作（信号最强）
ACTION_CONF = {
    **{a: 1.0 for a in ADOPT_ACTIONS},
    'collect': 0.6, 'favorite': 0.6, 'watchlist': 0.6,
    'click': 0.4, 'consult': 0.4,
    'view': 0.15, 'browse': 0.15, 'exposure': 0.1,
}
HALF_LIFE_DAYS = 28.0      # 时间衰减半衰期（4 周）
BETA_MAX = 0.35            # 行为在画像向量中的占比上限（行为是修正项，不盖过画像）
CONF_FULL = 5.0            # 置信度达到该值时 β 取满
CONF_MIN = 1.0             # 置信度低于该值视为稀疏 → β 归零
TIGHTEN_MIN_CONF = 1.5     # 启用风险档收紧所需的最低置信度


def _risk_num(risk_level: str) -> int:
    """'R3' / 'C4' → 3 / 4；无法解析时回退 3。"""
    rl = risk_level or ''
    if len(rl) >= 2 and rl[1:].isdigit():
        return int(rl[1:])
    return 3


def _action_conf(action: str) -> float:
    return ACTION_CONF.get((action or '').lower(), 0.15)


def _decay(ts, now: dt.datetime) -> float:
    """指数时间衰减：w = 0.5 ^ (距今周数 / 半衰期)。"""
    if not ts:
        return 0.5
    days = max((now - ts).days, 0)
    return 0.5 ** (days / HALF_LIFE_DAYS)


def _to_dt(ts):
    if isinstance(ts, str) and ts:
        try:
            return dt.datetime.fromisoformat(ts)
        except ValueError:
            return None
    return ts


def holdings_as_behaviors(holdings: list) -> list:
    """持仓视为「adopt」行为（真实购买，信号最强），按开仓日参与时间衰减。"""
    out = []
    for h in holdings or []:
        out.append({
            'product_id': h.get('product_id') or '',
            'action_type': 'adopt',
            'category': h.get('category') or '',
            'risk_level': h.get('risk_level') or '',
            'timestamp': h.get('open_date') or '',
        })
    return out


def merge_signals(behaviors: list, holdings: list) -> list:
    """合并行为日志与持仓信号，并对同产品去重。

    真实业务中一笔成交会同时留下「买入」行为记录与持仓记录，若不去重会重复计入，
    放大既有持仓偏好（马太效应）。此处以持仓为准：丢弃行为侧同产品的买入类动作，
    浏览/点击等过程信号不受影响。
    """
    hs = holdings_as_behaviors(holdings)
    held = {h['product_id'] for h in hs if h['product_id']}
    kept = []
    for b in behaviors or []:
        action = str(b.get('action_type') or '').lower()
        # 同产品的买入类行为与持仓记录重复，丢弃行为侧那条（以持仓为准）
        if action in ADOPT_ACTIONS and b.get('product_id') in held:
            continue
        kept.append(b)
    return kept + hs


def score_behaviors(behaviors: list, now: dt.datetime = None) -> list:
    """逐条行为的贡献明细：动作权重 × 时间衰减 = 贡献分（与摘要口径一致）。

    返回每条的 {action_weight, decay, contribution}，供明细列表展示分解。
    """
    now = now or dt.datetime.now()
    out = []
    for b in behaviors or []:
        aw = _action_conf(b.get('action_type'))
        dec = _decay(_to_dt(b.get('timestamp')), now)
        out.append({'action_weight': round(aw, 2), 'decay': round(dec, 3),
                    'contribution': round(aw * dec, 3)})
    return out


def summarize_behaviors(behaviors: list, now: dt.datetime = None) -> dict:
    """把原始行为日志聚合成「行为摘要」。

    Returns:
        n                    行为条数
        confidence           置信度 = Σ(动作权重 × 时间衰减)
        beta                 行为修正权重（0..BETA_MAX；冷启动/稀疏时为 0）
        confident            置信度是否达到收紧门槛
        risk_num             加权风险档（整数，None 表示不可用）
        risk_label           'R3' / None
        preferred_categories 加权品类偏好 top3（名称）
        category_stats       加权品类偏好 top3（名称 + 占比）
        summary_text         一句话近况摘要（供向量编码 / 展示）
    """
    now = now or dt.datetime.now()
    rows = []
    for b in behaviors or []:
        risk = b.get('risk_level') or ''
        w = _action_conf(b.get('action_type')) * _decay(_to_dt(b.get('timestamp')), now)
        rows.append((w, b.get('category') or '', _risk_num(risk) if risk else None))

    confidence = sum(w for w, _, _ in rows)
    # 冷启动 / 稀疏：无行为或置信度不足 → 不启用行为修正
    if not rows or confidence < CONF_MIN:
        return {'n': len(rows), 'confidence': round(confidence, 3), 'beta': 0.0,
                'confident': False, 'risk_num': None, 'risk_label': None,
                'preferred_categories': [], 'category_stats': [], 'summary_text': ''}

    beta = BETA_MAX * min(1.0, confidence / CONF_FULL)

    # 加权风险档（仅计有风险档的行为）
    risk_rows = [(w, r) for w, _, r in rows if r is not None]
    risk_num = (round(sum(w * r for w, r in risk_rows) / sum(w for w, _ in risk_rows))
                if risk_rows else None)

    # 加权品类偏好 top3
    cat = {}
    for w, c, _ in rows:
        if c:
            cat[c] = cat.get(c, 0.0) + w
    tot_cat = sum(cat.values()) or 1.0
    top = sorted(cat.items(), key=lambda x: -x[1])[:3]
    preferred = [c for c, _ in top]
    category_stats = [{'name': c, 'ratio': round(100 * v / tot_cat)} for c, v in top]

    parts = []
    if top:
        parts.append('偏好品类 ' + '、'.join(f'{c}{round(100 * v / tot_cat)}%' for c, v in top))
    if risk_num:
        parts.append(f'实际风险档 R{risk_num}')
    parts.append(f'行为{len(rows)}条/置信度{confidence:.1f}')

    return {
        'n': len(rows), 'confidence': round(confidence, 3), 'beta': round(beta, 3),
        'confident': confidence >= TIGHTEN_MIN_CONF,
        'risk_num': risk_num, 'risk_label': f'R{risk_num}' if risk_num else None,
        'preferred_categories': preferred,
        'category_stats': category_stats,
        'summary_text': '客户近期' + '，'.join(parts),
    }
