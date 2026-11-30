# -*- coding: utf-8 -*-
"""管控矩阵查询脚本。

根据风险等级查询对应的上线前/上线后管控要求。
不传 --level 参数时返回全部四级管控矩阵。

依赖 PyYAML 加载 control_matrix.yaml 配置文件。
"""

import argparse
import json
import logging
import os
import sys

import yaml

logging.basicConfig(level=logging.INFO, format='%(message)s')


def load_control_matrix(config_path=None):
    """加载 control_matrix.yaml，返回管控矩阵字典。

    Args:
        config_path: 配置文件路径，默认为脚本同级目录的 ../../references/control_matrix.yaml

    Returns:
        dict: 四级风险等级的管控要求
    """
    if config_path is None:
        script_dir = os.path.dirname(os.path.abspath(__file__))
        config_path = os.path.join(script_dir, '..', '..', 'references', 'control_matrix.yaml')

    with open(config_path, 'r', encoding='utf-8') as f:
        return yaml.safe_load(f)


def query_control(level, matrix=None):
    """查询单个风险等级的管控要求。

    Args:
        level: 风险等级（高风险/中高风险/中风险/低风险）
        matrix: 管控矩阵字典，为 None 时自动加载

    Returns:
        dict: {level, color, pre_controls, post_controls}
    """
    if matrix is None:
        matrix = load_control_matrix()

    entry = matrix.get(level)
    if entry is None:
        raise ValueError(f"无效的风险等级: {level}，应为 高风险/中高风险/中风险/低风险")

    return {
        'level': level,
        'color': entry.get('color', ''),
        'pre_controls': entry.get('pre', []),
        'post_controls': entry.get('post', []),
    }


def query_all(matrix=None):
    """查询全部四级管控矩阵。

    Args:
        matrix: 管控矩阵字典，为 None 时自动加载

    Returns:
        list[dict]: 四级管控要求列表，按 高风险→中高风险→中风险→低风险 排序
    """
    if matrix is None:
        matrix = load_control_matrix()

    order = ['高风险', '中高风险', '中风险', '低风险']
    return [query_control(lv, matrix) for lv in order if lv in matrix]


def main():
    parser = argparse.ArgumentParser(description='管控矩阵查询工具')
    parser.add_argument('--level', help='风险等级：高风险/中高风险/中风险/低风险（不填则返回全部）')
    parser.add_argument('--config', help='配置文件路径（control_matrix.yaml）')

    args = parser.parse_args()

    try:
        matrix = load_control_matrix(args.config)
    except FileNotFoundError:
        logging.error(json.dumps({'error': '配置文件 control_matrix.yaml 未找到'}, ensure_ascii=False))
        sys.exit(1)

    if args.level:
        try:
            result = query_control(args.level, matrix)
        except ValueError as e:
            logging.error(json.dumps({'error': str(e)}, ensure_ascii=False))
            sys.exit(1)
    else:
        result = query_all(matrix)

    logging.info(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
