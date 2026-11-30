# -*- coding: utf-8 -*-
"""风险分级规则引擎。

严格依据《风险分级方法》实现四级判定：
  高风险 → 中高风险 → 中风险 → 低风险

判定规则（任一等级的条件 1 与条件 2 同时满足即定级为该等级）：
  - 高风险：  条件1=前三类中两类达 L3 且另一类≥L2；条件2=模型依赖与复杂度均达 L3
  - 中高风险：条件1=前三类中一类达 L3 且另两类≥L2；条件2=模型两类中一类达 L3 且另一类≥L2
  - 中风险：  条件1=前三类中两类≥L2；条件2=模型两类均≥L2 或 一类达 L3
  - 低风险：  兜底等级

说明：
  - 前三类 = 业务场景重要性、应用规模、对客影响度
  - 模型两类 = 模型依赖度、模型复杂度
"""

from flask import current_app


def _lvl_num(lv):
    """L1/L2/L3 → 1/2/3。"""
    levels = current_app.config['DIMENSIONS']['levels']
    return levels[lv]['num']


def eval_all_levels(dims):
    """计算四级风险等级的全部判定条件，始终返回 4 条记录。

    用于监管报送报表的完整呈现，避免短路判定导致记录缺失。

    Args:
        dims: dict，含 scenario/scale/impact/dependency/complexity，值为 'L1'/'L2'/'L3'

    Returns:
        list[dict]，每条含 rule/cond1/cond2/d1/d2
    """
    s = _lvl_num(dims['scenario'])
    sc = _lvl_num(dims['scale'])
    im = _lvl_num(dims['impact'])
    dep = _lvl_num(dims['dependency'])
    cmp = _lvl_num(dims['complexity'])

    first3 = [s, sc, im]
    l3_cnt = sum(1 for x in first3 if x >= 3)        # 前三类中 L3 数量
    l2p_cnt = sum(1 for x in first3 if x >= 2)       # 前三类中 L2 及以上数量

    high_c1 = l3_cnt >= 2 and l2p_cnt == 3
    high_c2 = dep >= 3 and cmp >= 3
    mh_c1 = l3_cnt >= 1 and l2p_cnt == 3
    mh_c2 = (dep >= 3 and cmp >= 2) or (cmp >= 3 and dep >= 2)
    m_c1 = l2p_cnt >= 2
    m_c2a = dep >= 2 and cmp >= 2
    m_c2b = dep >= 3 or cmp >= 3
    m_c2 = m_c2a or m_c2b

    return [
        {'rule': '高风险', 'cond1': high_c1, 'cond2': high_c2,
         'd1': '前三类中两类达L3且另一类≥L2（L3数量=%d/3）' % l3_cnt,
         'd2': '模型依赖与复杂度均达L3（依赖=L%d，复杂=L%d）' % (dep, cmp)},
        {'rule': '中高风险', 'cond1': mh_c1, 'cond2': mh_c2,
         'd1': '前三类中一类达L3且另两类≥L2（L3数量=%d，L2+数量=%d/3）' % (l3_cnt, l2p_cnt),
         'd2': '模型两类中一类达L3且另一类≥L2（依赖=L%d，复杂=L%d）' % (dep, cmp)},
        {'rule': '中风险', 'cond1': m_c1, 'cond2': m_c2,
         'd1': '前三类中两类≥L2（L2+数量=%d/3）' % l2p_cnt,
         'd2': '模型两类均≥L2 或 一类达L3（依赖=L%d，复杂=L%d）' % (dep, cmp)},
        {'rule': '低风险', 'cond1': True, 'cond2': True,
         'd1': '未达到高/中高/中风险判定标准', 'd2': '符合其他金融监管要求'},
    ]


def classify_risk(dims):
    """依据《风险分级方法》计算风险等级，并返回判定过程。

    trace 为「短路」判定过程：从高风险起逐级判断，命中即止（用于界面展示）。

    Args:
        dims: dict，五维等级

    Returns:
        dict: {level: str, trace: list[dict]}
    """
    all_lv = eval_all_levels(dims)
    trace = []
    level = '低风险'
    for t in all_lv:
        trace.append(t)
        if t['rule'] != '低风险' and t['cond1'] and t['cond2']:
            level = t['rule']
            break
    return {'level': level, 'trace': trace}
