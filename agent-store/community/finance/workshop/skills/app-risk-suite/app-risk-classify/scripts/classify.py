# -*- coding: utf-8 -*-
"""AI应用风险定级引擎 - 核心分级脚本。

支持命令行参数调用和 stdin JSON 批量输入，输出 JSON 格式结果。
依赖 PyYAML 加载等级映射配置，配置文件不存在时使用内置默认映射。
"""

import argparse
import json
import logging
import os
import sys

import yaml

logging.basicConfig(level=logging.INFO, format='%(message)s')


DEFAULT_LEVELS = {'L3': 3, 'L2': 2, 'L1': 1}

RADAR_INDICATORS = [
    {'name': '业务场景', 'max': 3.4, 'min': 0},
    {'name': '应用规模', 'max': 3.4, 'min': 0},
    {'name': '对客影响', 'max': 3.4, 'min': 0},
    {'name': '模型依赖', 'max': 3.4, 'min': 0},
    {'name': '模型复杂', 'max': 3.4, 'min': 0},
]


def load_levels(config_path=None):
    """加载 dimensions.yaml，返回等级映射字典。

    如果未指定 config_path，默认使用脚本同级目录的 ../../references/dimensions.yaml。
    """
    if config_path is None:
        script_dir = os.path.dirname(os.path.abspath(__file__))
        config_path = os.path.join(script_dir, '..', '..', 'references', 'dimensions.yaml')

    with open(config_path, 'r', encoding='utf-8') as f:
        data = yaml.safe_load(f)

    if isinstance(data, dict):
        levels = data.get('levels', data)
    else:
        levels = {}
    if not levels:
        levels = DEFAULT_LEVELS
    return levels


def to_numeric(level_str, levels):
    """将等级字符串（如 L3）转换为数值。"""
    if isinstance(level_str, int):
        return level_str
    val = levels.get(level_str)
    if val is not None:
        if isinstance(val, dict):
            return val.get('num', 0)
        return val
    try:
        return int(level_str)
    except (ValueError, TypeError) as e:
        raise ValueError(f"无效的等级值: {level_str}，应为 L1/L2/L3") from e


def eval_all_levels(dims, levels=None):
    """计算四级全部判定条件。

    Args:
        dims: dict，包含 scenario, scale, impact, dependency, complexity 的等级字符串
        levels: dict，等级映射（L3→3, L2→2, L1→1）

    Returns:
        dict，包含 trace（判定过程数组）和 metrics（中间计算指标）
    """
    if levels is None:
        levels = DEFAULT_LEVELS

    scenario = to_numeric(dims['scenario'], levels)
    scale = to_numeric(dims['scale'], levels)
    impact = to_numeric(dims['impact'], levels)
    dep = to_numeric(dims['dependency'], levels)
    cmp = to_numeric(dims['complexity'], levels)

    first3 = [scenario, scale, impact]
    l3_cnt = sum(1 for v in first3 if v >= 3)
    l2p_cnt = sum(1 for v in first3 if v >= 2)

    # 高风险条件
    high_c1 = l3_cnt >= 2 and l2p_cnt == 3
    high_c2 = dep >= 3 and cmp >= 3

    # 中高风险条件
    mh_c1 = l3_cnt >= 1 and l2p_cnt == 3
    mh_c2 = (dep >= 3 and cmp >= 2) or (cmp >= 3 and dep >= 2)

    # 中风险条件
    m_c1 = l2p_cnt >= 2
    m_c2 = (dep >= 2 and cmp >= 2) or dep >= 3 or cmp >= 3

    trace = [
        {
            'rule': '高风险',
            'cond1': high_c1,
            'cond2': high_c2,
            'd1': f'前三类中L3数量={l3_cnt}（需≥2），L2+数量={l2p_cnt}（需=3）',
            'd2': f'模型依赖度={dep}（需≥3），模型复杂度={cmp}（需≥3）',
        },
        {
            'rule': '中高风险',
            'cond1': mh_c1,
            'cond2': mh_c2,
            'd1': f'前三类中L3数量={l3_cnt}（需≥1），L2+数量={l2p_cnt}（需=3）',
            'd2': f'模型依赖度={dep}，模型复杂度={cmp}（需一类≥3且另一类≥2）',
        },
        {
            'rule': '中风险',
            'cond1': m_c1,
            'cond2': m_c2,
            'd1': f'前三类中L2+数量={l2p_cnt}（需≥2）',
            'd2': f'模型依赖度={dep}，模型复杂度={cmp}（需两类均≥2，或一类≥3）',
        },
        {
            'rule': '低风险',
            'cond1': False,
            'cond2': False,
            'd1': '兜底判定：以上级别均未命中',
            'd2': '',
        },
    ]

    return {
        'trace': trace,
        'metrics': {
            'scenario': scenario,
            'scale': scale,
            'impact': impact,
            'dependency': dep,
            'complexity': cmp,
            'l3_cnt': l3_cnt,
            'l2p_cnt': l2p_cnt,
        },
    }


def classify_risk(dims, levels=None):
    """短路判定：从高风险起逐级判断，命中即止。

    Returns:
        str: 风险等级（高风险/中高风险/中风险/低风险）
    """
    result = eval_all_levels(dims, levels)
    for item in result['trace']:
        if item['rule'] == '低风险':
            continue
        if item['cond1'] or item['cond2']:
            return item['rule']
    return '低风险'


def classify(name, dims, levels=None):
    """返回完整定级结果。

    Args:
        name: 应用名称
        dims: dict，五维等级字符串
        levels: dict，等级映射

    Returns:
        dict: {name, level, trace, radar_data}
    """
    result = eval_all_levels(dims, levels)
    metrics = result['metrics']

    level = '低风险'
    for item in result['trace']:
        if item['rule'] == '低风险':
            continue
        if item['cond1'] or item['cond2']:
            level = item['rule']
            break

    radar_data = {
        'values': [
            metrics['scenario'],
            metrics['scale'],
            metrics['impact'],
            metrics['dependency'],
            metrics['complexity'],
        ],
        'indicators': RADAR_INDICATORS,
    }

    return {
        'name': name,
        'level': level,
        'trace': result['trace'],
        'radar_data': radar_data,
    }


def main():
    parser = argparse.ArgumentParser(description='AI应用风险定级引擎')
    parser.add_argument('--name', help='应用名称')
    parser.add_argument('--scenario', help='业务场景重要性：L1/L2/L3')
    parser.add_argument('--scale', help='应用规模：L1/L2/L3')
    parser.add_argument('--impact', help='对客影响度：L1/L2/L3')
    parser.add_argument('--dependency', help='模型依赖度：L1/L2/L3')
    parser.add_argument('--complexity', help='模型复杂度：L1/L2/L3')
    parser.add_argument('--config', help='配置文件路径（dimensions.yaml）')
    parser.add_argument('--json', action='store_true', help='从 stdin 读取 JSON 输入')

    args = parser.parse_args()

    levels = None
    try:
        levels = load_levels(args.config)
    except FileNotFoundError:
        levels = None

    if args.json:
        input_data = json.load(sys.stdin)
        name = input_data.get('name', '')
        dims = input_data.get('dims', input_data)
        result = classify(name, dims, levels)
        logging.info(json.dumps(result, ensure_ascii=False, indent=2))
        return

    if not args.name:
        parser.error('--name 是必填参数（或使用 --json 从 stdin 读取）')

    required_fields = ['scenario', 'scale', 'impact', 'dependency', 'complexity']
    for field in required_fields:
        if not getattr(args, field):
            parser.error(f'--{field} 是必填参数')

    dims = {
        'scenario': args.scenario,
        'scale': args.scale,
        'impact': args.impact,
        'dependency': args.dependency,
        'complexity': args.complexity,
    }

    result = classify(args.name, dims, levels)
    logging.info(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
