# -*- coding: utf-8 -*-
"""定级差异分析脚本。

对比文档定级（official）与规则计算定级（computed），识别差异并解释原因。
支持从 JSON 文件加载应用列表或使用内置案例库。

依赖 PyYAML 加载已知案例和维度定义配置。
"""

import argparse
import json
import logging
import os
import sys

import yaml

logging.basicConfig(level=logging.INFO, format='%(message)s')


DEFAULT_LEVELS = {'L3': 3, 'L2': 2, 'L1': 1}

LEVEL_ORDER = ['低风险', '中风险', '中高风险', '高风险']

DIMENSION_KEYS = ['scenario', 'scale', 'impact', 'dependency', 'complexity']


def load_known_cases(config_path=None):
    """加载 known_cases.yaml，返回案例列表。

    Args:
        config_path: 配置文件路径，默认为脚本同级目录的 ../../references/known_cases.yaml

    Returns:
        list: 案例列表
    """
    if config_path is None:
        script_dir = os.path.dirname(os.path.abspath(__file__))
        config_path = os.path.join(script_dir, '..', '..', 'references', 'known_cases.yaml')

    with open(config_path, 'r', encoding='utf-8') as f:
        data = yaml.safe_load(f)

    return data.get('cases', [])


def classify_risk_local(dims):
    """依据风险分级规则计算风险等级（内联实现，不依赖 Flask）。

    判定规则（任一等级的条件 1 与条件 2 同时满足即定级为该等级）：
      - 高风险：  条件1=前三类中两类达 L3 且另一类≥L2；条件2=模型依赖与复杂度均达 L3
      - 中高风险：条件1=前三类中一类达 L3 且另两类≥L2；条件2=模型两类中一类达 L3 且另一类≥L2
      - 中风险：  条件1=前三类中两类≥L2；条件2=模型两类均≥L2 或 一类达 L3
      - 低风险：  兜底等级

    Args:
        dims: dict，含 scenario/scale/impact/dependency/complexity，值为 'L1'/'L2'/'L3'

    Returns:
        str: 风险等级（高风险/中高风险/中风险/低风险）
    """
    s = DEFAULT_LEVELS.get(dims['scenario'], 2)
    sc = DEFAULT_LEVELS.get(dims['scale'], 2)
    im = DEFAULT_LEVELS.get(dims['impact'], 2)
    dep = DEFAULT_LEVELS.get(dims['dependency'], 2)
    cmp = DEFAULT_LEVELS.get(dims['complexity'], 2)

    first3 = [s, sc, im]
    l3_cnt = sum(1 for v in first3 if v >= 3)
    l2p_cnt = sum(1 for v in first3 if v >= 2)

    # 高风险条件
    high_c1 = l3_cnt >= 2 and l2p_cnt == 3
    high_c2 = dep >= 3 and cmp >= 3
    if high_c1 and high_c2:
        return '高风险'

    # 中高风险条件
    mh_c1 = l3_cnt >= 1 and l2p_cnt == 3
    mh_c2 = (dep >= 3 and cmp >= 2) or (cmp >= 3 and dep >= 2)
    if mh_c1 and mh_c2:
        return '中高风险'

    # 中风险条件
    m_c1 = l2p_cnt >= 2
    m_c2 = (dep >= 2 and cmp >= 2) or dep >= 3 or cmp >= 3
    if m_c1 and m_c2:
        return '中风险'

    return '低风险'


def analyze_gap_reason(app, computed):
    """分析差异原因，定位导致偏差的具体维度条件。

    Args:
        app: 应用数据（含五维等级和 official）
        computed: 规则计算定级

    Returns:
        str: 差异原因描述
    """
    official = app['official']
    s = DEFAULT_LEVELS.get(app['scenario'], 2)
    sc = DEFAULT_LEVELS.get(app['scale'], 2)
    im = DEFAULT_LEVELS.get(app['impact'], 2)
    dep = DEFAULT_LEVELS.get(app['dependency'], 2)
    cmp = DEFAULT_LEVELS.get(app['complexity'], 2)

    first3 = [s, sc, im]
    l3_cnt = sum(1 for v in first3 if v >= 3)
    l2p_cnt = sum(1 for v in first3 if v >= 2)

    official_idx = LEVEL_ORDER.index(official) if official in LEVEL_ORDER else 1
    computed_idx = LEVEL_ORDER.index(computed) if computed in LEVEL_ORDER else 1

    reasons = []

    if official_idx > computed_idx:
        # official 高于 computed —— 规则未能覆盖文档定级
        high_c1 = l3_cnt >= 2 and l2p_cnt == 3
        high_c2 = dep >= 3 and cmp >= 3
        mh_c1 = l3_cnt >= 1 and l2p_cnt == 3
        mh_c2 = (dep >= 3 and cmp >= 2) or (cmp >= 3 and dep >= 2)

        if official == '高风险' and computed == '中高风险':
            if not high_c1:
                reasons.append(f'前三类 L3 数量={l3_cnt}（需≥2）或 L2+数量={l2p_cnt}（需=3）未满足高风险条件1')
            if not high_c2:
                reasons.append(f'模型依赖=L{dep}、复杂度=L{cmp}（需均达L3）未满足高风险条件2')
        elif official == '中高风险' and computed == '中风险':
            if not mh_c1:
                reasons.append(f'前三类 L3 数量={l3_cnt}（需≥1）或 L2+数量={l2p_cnt}（需=3）未满足中高风险条件1')
            if not mh_c2:
                reasons.append(f'模型依赖=L{dep}、复杂度=L{cmp}（需一类达L3且另一类≥L2）未满足中高风险条件2')
        elif official == '中风险' and computed == '低风险':
            reasons.append(f'前三类 L2+数量={l2p_cnt}（需≥2）或模型两类条件未满足中风险判定')

        if not reasons:
            reasons.append(f'规则计算定级({computed})低于文档定级({official})，建议检查维度条件是否过严')

    elif official_idx < computed_idx:
        # official 低于 computed —— 规则定级高于文档定级
        reasons.append(f'规则计算定级({computed})高于文档定级({official})，建议检查维度条件是否过宽')
        if l3_cnt >= 2:
            reasons.append(f'前三类中 L3 数量={l3_cnt}，可能触发更高等级条件1')
        if dep >= 3 and cmp >= 3:
            reasons.append(f'模型依赖=L{dep}、复杂度=L{cmp}均达L3，触发更高等级条件2')

    return '；'.join(reasons) if reasons else '差异原因不明'


def analyze(apps, scope='all'):
    """对应用列表执行差异分析。

    Args:
        apps: 应用列表（每条含五维等级，有 official 字段的可对比）
        scope: 分析范围（all/known/custom）

    Returns:
        dict: {gaps, summary, suggestions}
    """
    comparable = [a for a in apps if a.get('official')]
    gaps = []
    by_level = {}

    for app in comparable:
        dims = {k: app.get(k, 'L2') for k in DIMENSION_KEYS}
        computed = classify_risk_local(dims)
        official = app['official']

        if computed != official:
            reason = analyze_gap_reason(app, computed)
            gap_key = f'{official}→{computed}'
            by_level[gap_key] = by_level.get(gap_key, 0) + 1
            gaps.append({
                'name': app.get('name', ''),
                'official': official,
                'computed': computed,
                'reason': reason,
            })

    total_compared = len(comparable)
    total_gaps = len(gaps)
    gap_rate = round(total_gaps / total_compared, 4) if total_compared > 0 else 0.0

    suggestions = []
    if gaps:
        # 统计主要差异模式
        for gap_key, count in sorted(by_level.items(), key=lambda x: -x[1]):
            official_lvl, computed_lvl = gap_key.split('→')
            official_idx = LEVEL_ORDER.index(official_lvl) if official_lvl in LEVEL_ORDER else 1
            computed_idx = LEVEL_ORDER.index(computed_lvl) if computed_lvl in LEVEL_ORDER else 1
            if official_idx > computed_idx:
                suggestions.append(
                    f'存在 {count} 例文档定级({official_lvl})高于规则定级({computed_lvl})，'
                    f'建议关注相关场景的规则条件是否过严，可考虑放宽判定阈值'
                )
            else:
                suggestions.append(
                    f'存在 {count} 例规则定级({computed_lvl})高于文档定级({official_lvl})，'
                    f'建议检查对应应用的维度赋值是否偏高或规则条件是否过宽'
                )

    return {
        'gaps': gaps,
        'summary': {
            'total_gaps': total_gaps,
            'total_compared': total_compared,
            'gap_rate': gap_rate,
            'by_level': by_level,
        },
        'suggestions': suggestions,
    }


def main():
    parser = argparse.ArgumentParser(description='定级差异分析 - 对比文档定级与规则计算定级')
    parser.add_argument('--apps', help='应用列表 JSON 文件路径（不传则使用内置案例库）')
    parser.add_argument('--scope', choices=['all', 'known', 'custom'], default='all',
                        help='分析范围：all/known/custom，默认 all')
    parser.add_argument('--config', help='维度定义配置文件路径（dimensions.yaml）')
    parser.add_argument('--json', action='store_true', help='从 stdin 读取 JSON 输入')

    args = parser.parse_args()

    if args.json:
        input_data = json.load(sys.stdin)
        apps = input_data.get('apps', input_data.get('cases', []))
        scope = input_data.get('scope', args.scope)
    elif args.apps:
        with open(args.apps, 'r', encoding='utf-8') as f:
            apps = json.load(f)
        if isinstance(apps, dict):
            apps = apps.get('apps', apps.get('cases', []))
        scope = args.scope
    else:
        try:
            apps = load_known_cases()
        except FileNotFoundError:
            apps = []
        scope = args.scope

    if not apps:
        logging.error(json.dumps({'error': '未找到应用数据'}, ensure_ascii=False, indent=2))
        sys.exit(1)

    if scope == 'known':
        apps = [a for a in apps if a.get('official')]
    elif scope == 'custom':
        apps = [a for a in apps if not a.get('official')]

    result = analyze(apps, scope)
    logging.info(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
