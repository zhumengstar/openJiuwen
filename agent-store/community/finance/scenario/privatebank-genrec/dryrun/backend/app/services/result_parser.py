"""MaaS 返回结果解析与校验。"""
import json
import re
from typing import Optional


def parse_recommend_result(raw: str) -> Optional[list]:
    """从 MaaS 返回文本中提取 JSON 数组。"""
    try:
        raw = raw.strip()
        # 尝试直接解析
        if raw.startswith('['):
            return json.loads(raw)
        # 尝试从 markdown code block 提取
        m = re.search(r'```(?:json)?\s*(\[[\s\S]*?\])\s*```', raw)
        if m:
            return json.loads(m.group(1))
    except (json.JSONDecodeError, TypeError):
        return None
    return None


def normalize_recs(parsed: list, cand_map: dict) -> list:
    """校验并归一化推荐结果：按 SID 匹配已检索产品映射、补全字段。

    Args:
        parsed: LLM 输出的 JSON 数组（含 sid/name/match_score/reason/confidence）
        cand_map: {sid: 产品信息 dict}，来自 search_products / get_product_by_sid 检索缓存
    """
    results = []
    for i, r in enumerate(parsed):
        sid = r.get('sid', '')
        if sid not in cand_map:
            continue
        cand = cand_map[sid]
        results.append({
            'rank': i + 1,
            'product_id': cand['product_id'],
            'name': cand['name'],  # 名称由系统映射，不含 LLM 输出
            'category': cand['category'],
            'risk_level': cand['risk_level'],
            'expected_return': cand['expected_return'],
            'maturity': cand['maturity'],
            'sid': sid,
            'match_score': min(100, max(0, float(r.get('match_score', 50)))),
            'reason': r.get('reason', f'匹配{cand["category"]}品类，{cand["risk_level"]}风险档位'),
            'confidence': min(1, max(0, float(r.get('confidence', 0.5)))),
        })
    return results
