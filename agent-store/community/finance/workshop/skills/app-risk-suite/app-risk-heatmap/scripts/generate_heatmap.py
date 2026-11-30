# -*- coding: utf-8 -*-
"""风险热力矩阵数据生成脚本。

根据应用列表生成四级风险分布热力矩阵数据（JSON），
可直接对接 ECharts / 前端渲染。

支持 --apps 参数读取 JSON 文件，也支持从 stdin 读取 JSON 输入。
依赖 PyYAML 加载 dimensions.yaml 获取维度定义与颜色。
"""

import argparse
import json
import logging
import os
import sys

import yaml

logging.basicConfig(level=logging.INFO, format='%(message)s')


DEFAULT_LEVELS = {'L3': 3, 'L2': 2, 'L1': 1}

LEVEL_ORDER = ['高风险', '中高风险', '中风险', '低风险']

DEFAULT_COLORS = {
    '高风险': '#c0392b',
    '中高风险': '#e67e22',
    '中风险': '#d4a017',
    '低风险': '#27ae60',
}


def load_dimensions(config_path=None):
    """加载 dimensions.yaml，返回维度配置字典。

    Args:
        config_path: 配置文件路径，默认为脚本同级目录的 ../../references/dimensions.yaml

    Returns:
        dict: dimensions.yaml 的完整内容
    """
    if config_path is None:
        script_dir = os.path.dirname(os.path.abspath(__file__))
        config_path = os.path.join(script_dir, '..', '..', 'references', 'dimensions.yaml')

    with open(config_path, 'r', encoding='utf-8') as f:
        return yaml.safe_load(f)


def classify_risk_local(dims, levels=None):
    """依据《风险分级方法》计算风险等级。

    短路判定：从高风险起逐级判断，命中即止。

    Args:
        dims: dict，含 scenario/scale/impact/dependency/complexity，值为 'L1'/'L2'/'L3'
        levels: dict，等级映射（L3→3, L2→2, L1→1）

    Returns:
        str: 风险等级（高风险/中高风险/中风险/低风险）
    """
    if levels is None:
        levels = DEFAULT_LEVELS

    s = levels.get(dims['scenario'], 1)
    sc = levels.get(dims['scale'], 1)
    im = levels.get(dims['impact'], 1)
    dep = levels.get(dims['dependency'], 1)
    cmp = levels.get(dims['complexity'], 1)

    first3 = [s, sc, im]
    l3_cnt = sum(1 for v in first3 if v >= 3)
    l2p_cnt = sum(1 for v in first3 if v >= 2)

    high_c1 = l3_cnt >= 2 and l2p_cnt == 3
    high_c2 = dep >= 3 and cmp >= 3
    if high_c1 and high_c2:
        return '高风险'

    mh_c1 = l3_cnt >= 1 and l2p_cnt == 3
    mh_c2 = (dep >= 3 and cmp >= 2) or (cmp >= 3 and dep >= 2)
    if mh_c1 and mh_c2:
        return '中高风险'

    m_c1 = l2p_cnt >= 2
    m_c2 = (dep >= 2 and cmp >= 2) or dep >= 3 or cmp >= 3
    if m_c1 and m_c2:
        return '中风险'

    return '低风险'


def generate_heatmap(apps, levels=None, colors=None):
    """根据应用列表生成热力矩阵数据。

    Args:
        apps: list[dict]，每个元素含 name 和 dims
        levels: dict，等级映射
        colors: dict，风险等级颜色

    Returns:
        dict: {matrix, stats, radar_data}
    """
    if levels is None:
        levels = DEFAULT_LEVELS
    if colors is None:
        colors = DEFAULT_COLORS

    # 按风险等级分组
    grouped = {lv: [] for lv in LEVEL_ORDER}
    dim_keys = ['scenario', 'scale', 'impact', 'dependency', 'complexity']
    dim_sums = {k: 0 for k in dim_keys}

    for app in apps:
        name = app.get('name', '')
        dims = app.get('dims', app)
        # 优先使用传入的 level，否则计算
        level = app.get('level')
        if not level:
            level = classify_risk_local(dims, levels)
        grouped.setdefault(level, []).append(name)

        # 累加五维数值
        for k in dim_keys:
            dim_sums[k] += levels.get(dims.get(k, 'L1'), 1)

    total = len(apps)

    # 生成矩阵数据
    matrix = []
    for lv in LEVEL_ORDER:
        names = grouped.get(lv, [])
        matrix.append({
            'level': lv,
            'count': len(names),
            'color': colors.get(lv, ''),
            'apps': names,
        })

    # 生成统计
    counts = {lv: len(grouped.get(lv, [])) for lv in LEVEL_ORDER}
    percentages = {
        lv: round(counts[lv] / total * 100, 1) if total > 0 else 0.0
        for lv in LEVEL_ORDER
    }

    stats = {
        'counts': counts,
        'total': total,
        'percentages': percentages,
    }

    # 生成五维均值雷达数据
    avg_values = [
        round(dim_sums['scenario'] / total, 2) if total > 0 else 0,
        round(dim_sums['scale'] / total, 2) if total > 0 else 0,
        round(dim_sums['impact'] / total, 2) if total > 0 else 0,
        round(dim_sums['dependency'] / total, 2) if total > 0 else 0,
        round(dim_sums['complexity'] / total, 2) if total > 0 else 0,
    ]

    radar_data = {
        'values': avg_values,
        'indicators': [
            {'name': '业务场景', 'max': 3, 'min': 0},
            {'name': '应用规模', 'max': 3, 'min': 0},
            {'name': '对客影响', 'max': 3, 'min': 0},
            {'name': '模型依赖', 'max': 3, 'min': 0},
            {'name': '模型复杂', 'max': 3, 'min': 0},
        ],
    }

    return {
        'matrix': matrix,
        'stats': stats,
        'radar_data': radar_data,
    }


def main():
    parser = argparse.ArgumentParser(description='风险热力矩阵数据生成工具')
    parser.add_argument('--apps', help='应用列表 JSON 文件路径（数组格式，每个元素含 name 和 dims）')
    parser.add_argument('--config', help='配置文件路径（dimensions.yaml）')
    parser.add_argument('--json', action='store_true', help='从 stdin 读取 JSON 输入')

    args = parser.parse_args()

    # 加载维度配置
    try:
        dims_config = load_dimensions(args.config)
        levels = {}
        lv_data = dims_config.get('levels', {})
        for k, v in lv_data.items():
            levels[k] = v.get('num', DEFAULT_LEVELS.get(k, 1)) if isinstance(v, dict) else v
        if not levels:
            levels = DEFAULT_LEVELS

        risk_meta = dims_config.get('risk_meta', {})
        colors = {k: v.get('color', DEFAULT_COLORS.get(k, '')) for k, v in risk_meta.items()}
        if not colors:
            colors = DEFAULT_COLORS
    except FileNotFoundError:
        levels = DEFAULT_LEVELS
        colors = DEFAULT_COLORS

    # 获取应用列表
    if args.json:
        apps = json.load(sys.stdin)
    elif args.apps:
        with open(args.apps, 'r', encoding='utf-8') as f:
            apps = json.load(f)
    else:
        logging.error(json.dumps({'error': '请通过 --apps 或 --json 提供应用列表'}, ensure_ascii=False))
        sys.exit(1)

    if not isinstance(apps, list):
        logging.error(json.dumps({'error': '应用列表必须是数组格式'}, ensure_ascii=False))
        sys.exit(1)

    result = generate_heatmap(apps, levels, colors)
    logging.info(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
