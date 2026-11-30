# -*- coding: utf-8 -*-
"""五维评估指引脚本。

根据应用业务描述，通过关键词匹配推荐五维风险等级（L1/L2/L3），
引用维度定义给出推荐依据，并返回填写提示。

支持命令行参数调用和 stdin JSON 输入，输出 JSON 格式结果。
依赖 PyYAML 加载维度定义配置。
"""

import argparse
import json
import logging
import os
import sys

import yaml

logging.basicConfig(level=logging.INFO, format='%(message)s')


# 各维度关键词匹配规则（按优先级从高到低：L3 → L2 → L1，未命中则默认 L2）
KEYWORD_RULES = {
    'scenario': {
        'L3': ['核心', '交易', '资金'],
        'L2': ['非核心', '辅助', '内部'],
        'L1': ['办公', '文档'],
    },
    'scale': {
        'L3': ['千万', '亿', '大规模', '5000万'],
        'L2': ['百万', '中'],
        'L1': ['小', '内部'],
    },
    'impact': {
        'L3': ['核心', '重大', '损失', '隐私'],
        'L2': ['重要', '投诉'],
        'L1': ['轻微', '个别'],
    },
    'dependency': {
        'L3': ['自动', '无人', '完全依赖', '直接执行'],
        'L2': ['辅助', '建议', '确认'],
        'L1': ['洞察', '参考', '验证'],
    },
    'complexity': {
        'L3': ['大模型', '生成式', 'GPT'],
        'L2': ['深度学习', '神经网络'],
        'L1': ['统计', '传统'],
    },
}

DEFAULT_LEVEL = 'L2'

DIMENSION_KEYS = ['scenario', 'scale', 'impact', 'dependency', 'complexity']


def load_dimensions(config_path=None):
    """加载 dimensions.yaml，返回 dimension_defs 和 dimension_hints。

    Args:
        config_path: 配置文件路径，默认为脚本同级目录的 ../../references/dimensions.yaml

    Returns:
        tuple: (dimension_defs, dimension_hints)
    """
    if config_path is None:
        script_dir = os.path.dirname(os.path.abspath(__file__))
        config_path = os.path.join(script_dir, '..', '..', 'references', 'dimensions.yaml')

    with open(config_path, 'r', encoding='utf-8') as f:
        data = yaml.safe_load(f)

    dimension_defs = data.get('dimension_defs', {})
    dimension_hints = data.get('dimension_hints', {})
    return dimension_defs, dimension_hints


def match_level(dim_key, description):
    """根据描述中的关键词匹配维度等级。

    按 L3 → L2 → L1 顺序检查关键词，命中即返回对应等级。
    未命中任何关键词则返回默认等级 L2。

    Args:
        dim_key: 维度键名（scenario/scale/impact/dependency/complexity）
        description: 应用业务描述

    Returns:
        str: 推荐等级（L1/L2/L3）
    """
    rules = KEYWORD_RULES.get(dim_key, {})
    for level in ['L3', 'L2', 'L1']:
        keywords = rules.get(level, [])
        for kw in keywords:
            if kw in description:
                return level
    return DEFAULT_LEVEL


def build_rationale(dim_key, level, dimension_defs):
    """构建推荐依据，引用对应等级的 name 和 desc。

    Args:
        dim_key: 维度键名
        level: 推荐等级
        dimension_defs: 维度定义字典

    Returns:
        str: 推荐依据文本
    """
    defs = dimension_defs.get(dim_key, [])
    for d in defs:
        if d.get('lv') == level:
            return f"[{d['name']}] {d['desc']}"
    return f"未找到 {dim_key} 的 {level} 等级定义"


def recommend(description, dimension_defs=None, dimension_hints=None):
    """根据应用业务描述推荐五维风险等级。

    Args:
        description: 应用业务描述（自然语言）
        dimension_defs: 维度定义字典
        dimension_hints: 维度填写提示字典

    Returns:
        dict: {recommendation, rationale, hints}
    """
    if dimension_defs is None:
        dimension_defs = {}
    if dimension_hints is None:
        dimension_hints = {}

    recommendation = {}
    rationale = {}

    for key in DIMENSION_KEYS:
        level = match_level(key, description)
        recommendation[key] = level
        rationale[key] = build_rationale(key, level, dimension_defs)

    hints = {key: dimension_hints.get(key, '') for key in DIMENSION_KEYS}

    return {
        'recommendation': recommendation,
        'rationale': rationale,
        'hints': hints,
    }


def main():
    parser = argparse.ArgumentParser(description='五维评估指引 - 根据业务描述推荐风险等级')
    parser.add_argument('--description', help='应用业务描述（自然语言）')
    parser.add_argument('--app_name', help='应用名称')
    parser.add_argument('--config', help='配置文件路径（dimensions.yaml）')
    parser.add_argument('--json', action='store_true', help='从 stdin 读取 JSON 输入')

    args = parser.parse_args()

    try:
        dimension_defs, dimension_hints = load_dimensions(args.config)
    except FileNotFoundError:
        dimension_defs = {}
        dimension_hints = {}

    if args.json:
        input_data = json.load(sys.stdin)
        description = input_data.get('description', '')
        app_name = input_data.get('app_name', '')
    else:
        description = args.description or ''
        app_name = args.app_name or ''
        if not description:
            parser.error('--description 是必填参数（或使用 --json 从 stdin 读取）')

    result = recommend(description, dimension_defs, dimension_hints)

    output = {
        'app_name': app_name,
        'description': description,
        'recommendation': result['recommendation'],
        'rationale': result['rationale'],
        'hints': result['hints'],
    }

    logging.info(json.dumps(output, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
