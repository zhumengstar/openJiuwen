# -*- coding: utf-8 -*-
"""案例检索脚本。

检索银行保险AI应用行业典型案例库（22条），支持按名称关键词、
风险等级、维度等级组合筛选。对每条案例计算 computed 等级。

支持 --keyword、--level、--dimension（可多次指定）参数。
不传任何参数则返回全部案例。

依赖 PyYAML 加载 known_cases.yaml 和 dimensions.yaml。
"""

import argparse
import json
import logging
import os
import sys

import yaml

logging.basicConfig(level=logging.INFO, format='%(message)s')


DEFAULT_LEVELS = {'L3': 3, 'L2': 2, 'L1': 1}

DIM_KEYS = ['scenario', 'scale', 'impact', 'dependency', 'complexity']


def load_known_cases(config_path=None):
    """加载 known_cases.yaml，返回案例列表。

    Args:
        config_path: 配置文件路径，默认为脚本同级目录的 ../../references/known_cases.yaml

    Returns:
        list[dict]: 案例列表
    """
    if config_path is None:
        script_dir = os.path.dirname(os.path.abspath(__file__))
        config_path = os.path.join(script_dir, '..', '..', 'references', 'known_cases.yaml')

    with open(config_path, 'r', encoding='utf-8') as f:
        data = yaml.safe_load(f)

    return data.get('cases', []) if isinstance(data, dict) else data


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


def parse_dimensions(dim_args):
    """解析 --dimension 参数列表，返回 {key: value} 字典。

    Args:
        dim_args: list[str]，如 ['scenario=L3', 'impact=L2']

    Returns:
        dict: {scenario: L3, impact: L2}
    """
    result = {}
    for arg in dim_args:
        if '=' not in arg:
            raise ValueError(f'--dimension 参数格式应为 key=value，如 scenario=L3，实际为: {arg}')
        key, value = arg.split('=', 1)
        result[key.strip()] = value.strip()
    return result


def filter_cases(cases, keyword=None, level=None, dimension_filters=None, levels=None):
    """按条件筛选案例。

    Args:
        cases: list[dict]，案例列表
        keyword: str，名称关键词（模糊匹配）
        level: str，风险等级过滤（按 official 等级）
        dimension_filters: dict，维度筛选 {scenario: L3, ...}
        levels: dict，等级映射

    Returns:
        list[dict]: 匹配的案例列表（含 computed 字段）
    """
    if dimension_filters is None:
        dimension_filters = {}

    matched = []
    for case in cases:
        name = case.get('name', '')

        # 关键词模糊匹配
        if keyword and keyword not in name:
            continue

        # 按官方等级过滤
        if level and case.get('official') != level:
            continue

        # 按维度等级过滤
        skip = False
        for dim_key, dim_val in dimension_filters.items():
            if case.get(dim_key) != dim_val:
                skip = True
                break
        if skip:
            continue

        # 构建 dims 字典并计算 computed 等级
        dims = {k: case.get(k, 'L1') for k in DIM_KEYS}
        computed = classify_risk_local(dims, levels)

        matched.append({
            'name': name,
            'dims': dims,
            'official': case.get('official', ''),
            'computed': computed,
            'source': 'known',
        })

    return matched


def main():
    parser = argparse.ArgumentParser(description='案例检索工具')
    parser.add_argument('--keyword', help='应用名称关键词（模糊匹配）')
    parser.add_argument('--level', help='风险等级过滤：高风险/中高风险/中风险/低风险')
    parser.add_argument('--dimension', action='append', default=[],
                        help='按维度筛选，格式如 scenario=L3（可多次指定）')
    parser.add_argument('--config', help='known_cases.yaml 配置文件路径')

    args = parser.parse_args()

    # 加载案例库
    try:
        cases = load_known_cases(args.config)
    except FileNotFoundError:
        logging.error(json.dumps({'error': '配置文件 known_cases.yaml 未找到'}, ensure_ascii=False))
        sys.exit(1)

    # 加载维度配置以获取等级映射
    try:
        dims_config = load_dimensions()
        levels = {}
        lv_data = dims_config.get('levels', {})
        for k, v in lv_data.items():
            levels[k] = v.get('num', DEFAULT_LEVELS.get(k, 1)) if isinstance(v, dict) else v
        if not levels:
            levels = DEFAULT_LEVELS
    except FileNotFoundError:
        levels = DEFAULT_LEVELS

    # 解析维度筛选参数
    dimension_filters = parse_dimensions(args.dimension) if args.dimension else {}

    # 筛选案例
    matched = filter_cases(cases, args.keyword, args.level, dimension_filters, levels)

    result = {
        'cases': matched,
        'total': len(matched),
    }

    logging.info(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
