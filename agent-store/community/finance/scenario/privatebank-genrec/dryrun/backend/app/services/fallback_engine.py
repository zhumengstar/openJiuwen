"""规则引擎兜底：MaaS 不可达时基于结构化字段打分排序，支持解析客户诉求关键词（期限/收益/风险偏好），保证兜底结果也能响应客户输入。"""
import re


def _parse_maturity_days(maturity: str) -> int:
    """期限文本 → 天数。活期返回 0，越长越大。"""
    if not maturity or maturity == '活期':
        return 0
    m = re.match(r'(\d+)\s*(天|个月|年)', maturity)
    if not m:
        return 0
    n = int(m.group(1))
    unit = m.group(2)
    if unit == '天':
        return n
    if unit == '个月':
        return n * 30
    if unit == '年':
        return n * 365
    return 0


def _parse_expected_return(return_str: str) -> float:
    """'3.2-4.5%' 这类收益率文本 → 取区间下界作为保守估计值。"""
    if not return_str:
        return 0.0
    m = re.search(r'([\d.]+)', return_str)
    return float(m.group(1)) if m else 0.0


def _extract_intent(instruction: str) -> dict:
    """从客户诉求中提取关键信号。"""
    intent = {'short_term': False, 'high_yield': False, 'safe': False,
              'wealth_transfer': False, 'aggressive': False}
    if not instruction:
        return intent
    if re.search(r'(短期|取出|到期|年底|年末|灵活|随时|流动性|周转|三个月内)', instruction):
        intent['short_term'] = True
    if re.search(r'(更高收益|高收益|收益高|收益最大|多赚|利率高)', instruction):
        intent['high_yield'] = True
    if re.search(r'(保本|安全|稳健|稳定|保守|本金)', instruction):
        intent['safe'] = True
    if re.search(r'(传承|留给|后代|子女|保障)', instruction):
        intent['wealth_transfer'] = True
    if re.search(r'(进取|成长|高风险|激?进|最大化收益)', instruction):
        intent['aggressive'] = True
    return intent


def fallback_recommend(candidates: list, profile: dict, behaviors: list,
                       top_k: int = 5, instruction: str = '') -> list:
    risk_num = int(profile.get('risk_level', 'C3')[1]) if profile.get('risk_level') else 3
    intent = _extract_intent(instruction)
    behavior_product_ids = {b['product_id'] for b in behaviors}
    stage = profile.get('lifecycle_stage', '')

    scored = []
    for c in candidates:
        score = 50.0
        notes = []

        # 风险适配：等级差值越小得分越高
        risk_diff = abs(c.get('risk_level_num', 3) - risk_num)
        score += max(0, (5 - risk_diff) * 8)

        # 客户诉求：短期取出 → 偏好活期/短期限产品
        if intent['short_term']:
            days = _parse_maturity_days(c.get('maturity', ''))
            if days <= 90:
                score += 20
                notes.append('期限≤3个月，匹配短期取出需求')
            elif days <= 180:
                score += 5
                notes.append('半年内可到期')

        # 客户诉求：更高收益 → 偏好收益率较高的产品
        if intent['high_yield']:
            ret = _parse_expected_return(c.get('expected_return', ''))
            score += min(25, ret * 3)
            if ret >= 3.5:
                notes.append(f'预期收益{ret}%较高')

        # 客户诉求：保本/稳健 → 偏好低风险
        if intent['safe']:
            c_risk = c.get('risk_level_num', 3)
            if c_risk <= 2:
                score += 15
                notes.append('低风险档适配保本偏好')

        # 客户诉求：进取/高收益偏好 → 适度放开风险
        if intent['aggressive'] and not intent['safe']:
            c_risk = c.get('risk_level_num', 3)
            if c_risk >= 4:
                score += 10
                notes.append('高弹性产品匹配进取诉求')

        # 生命周期匹配
        if '传承' in stage and c['category'] in ('保险类', '信托/私募'):
            score += 10
            notes.append('契合财富传承阶段')
        elif '积累' in stage and c['category'] in ('权益基金', '混合基金'):
            score += 10
            notes.append('契合财富积累阶段')
        elif '稳定' in stage and c['category'] in ('固收+', '固收理财'):
            score += 10
            notes.append('契合财富稳定阶段')

        # 历史行为一致性
        if c['product_id'] in behavior_product_ids:
            score += 10
            notes.append('与近期浏览/买入行为一致')

        scored.append((score, c, notes))

    scored.sort(key=lambda x: -x[0])
    results = []
    for i, (score, c, notes) in enumerate(scored[:top_k]):
        reason = '、'.join(notes) if notes else '风险适配 + 生命周期匹配'
        results.append({
            'rank': i + 1,
            'product_id': c['product_id'],
            'name': c['name'],
            'category': c['category'],
            'risk_level': c['risk_level'],
            'expected_return': c['expected_return'],
            'maturity': c['maturity'],
            'sid': c['sid'],
            'match_score': round(min(100, score), 1),
            'reason': reason,
            'confidence': 0.7,
        })
    return results
