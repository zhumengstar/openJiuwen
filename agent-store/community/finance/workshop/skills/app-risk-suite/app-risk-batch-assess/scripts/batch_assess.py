# -*- coding: utf-8 -*-
"""批量应用风险评估脚本。

支持 CSV / Excel / JSON 三种格式批量导入应用清单，
自动执行五维风险分级，返回汇总结果（各等级数量/占比/明细）。

用法:
    python batch_assess.py --file apps.csv
    python batch_assess.py --file apps.xlsx
    python batch_assess.py --file apps.json
"""

import argparse
import csv
import json
import logging
import os
import sys

try:
    import yaml
except ImportError:
    yaml = None

try:
    from openpyxl import load_workbook
except ImportError:
    load_workbook = None

logging.basicConfig(level=logging.INFO, format='%(message)s')


# ======================= 常量 =======================
LEVEL_MAP = {'L1': 1, 'L2': 2, 'L3': 3}
VALID_LEVELS = {'L1', 'L2', 'L3'}
DIM_KEYS = ['scenario', 'scale', 'impact', 'dependency', 'complexity']
RISK_ORDER = ['高风险', '中高风险', '中风险', '低风险']

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
DEFAULT_DIMENSIONS_PATH = os.path.join(SCRIPT_DIR, '..', '..', 'references', 'dimensions.yaml')


# ======================= 分级引擎（内联，不依赖 Flask） =======================
def classify_risk(dims):
    """依据五维等级计算风险等级。

    判定规则（从高风险起逐级判断，命中即止）：
      - 高风险: 前三类中两类达 L3 且另一类≥L2，模型依赖与复杂度均达 L3
      - 中高风险: 前三类中一类达 L3 且另两类≥L2，模型两类中一类达 L3 且另一类≥L2
      - 中风险: 前三类中两类≥L2，模型两类均≥L2 或一类达 L3
      - 低风险: 兜底

    Args:
        dims: dict，含 scenario/scale/impact/dependency/complexity，值为 'L1'/'L2'/'L3'

    Returns:
        str: 风险等级
    """
    s = LEVEL_MAP.get(dims.get('scenario', 'L1'), 1)
    sc = LEVEL_MAP.get(dims.get('scale', 'L1'), 1)
    im = LEVEL_MAP.get(dims.get('impact', 'L1'), 1)
    dep = LEVEL_MAP.get(dims.get('dependency', 'L1'), 1)
    cmp = LEVEL_MAP.get(dims.get('complexity', 'L1'), 1)

    first3 = [s, sc, im]
    l3_cnt = sum(1 for x in first3 if x >= 3)
    l2p_cnt = sum(1 for x in first3 if x >= 2)

    # 高风险
    high_cond1 = l3_cnt >= 2 and l2p_cnt == 3
    high_cond2 = dep >= 3 and cmp >= 3
    if high_cond1 and high_cond2:
        return '高风险'

    # 中高风险
    if l3_cnt >= 1 and l2p_cnt == 3:
        cond2a = dep >= 3 and cmp >= 2
        cond2b = cmp >= 3 and dep >= 2
        if cond2a or cond2b:
            return '中高风险'

    # 中风险
    if l2p_cnt >= 2:
        cond2 = (dep >= 2 and cmp >= 2) or dep >= 3 or cmp >= 3
        if cond2:
            return '中风险'

    # 低风险（兜底）
    return '低风险'


# ======================= 文件解析 =======================
def detect_format(file_path):
    """根据文件扩展名自动识别格式。"""
    ext = os.path.splitext(file_path)[1].lower()
    if ext == '.csv':
        return 'csv'
    if ext in ('.xlsx', '.xls'):
        return 'xlsx'
    if ext == '.json':
        return 'json'
    return None


def _validate_dims(dims, row_num, name):
    """校验五维等级值，返回 (is_valid, dims_normalized, error_dict)。"""
    invalid = [k for k, v in dims.items() if v not in VALID_LEVELS]
    if invalid:
        return False, None, {
            'row': row_num,
            'name': name,
            'reason': '五维等级值无效: %s（需为 L1/L2/L3）' % ', '.join(invalid),
        }
    return True, dims, None


def parse_csv(file_path):
    """解析 CSV 文件。

    格式: 第一行表头跳过，每行6列: 名称,scenario,scale,impact,dependency,complexity
    """
    results = []
    errors = []
    with open(file_path, 'r', encoding='utf-8-sig') as f:
        reader = csv.reader(f)
        for idx, row in enumerate(reader):
            if idx == 0:
                continue
            if len(row) < 6:
                errors.append({'row': idx + 1, 'reason': '列数不足，需6列（名称+五维等级）'})
                continue
            name = row[0].strip()
            dims = {
                'scenario': row[1].strip().upper(),
                'scale': row[2].strip().upper(),
                'impact': row[3].strip().upper(),
                'dependency': row[4].strip().upper(),
                'complexity': row[5].strip().upper(),
            }
            ok, dims, err = _validate_dims(dims, idx + 1, name)
            if not ok:
                errors.append(err)
                continue
            results.append({'name': name, 'dims': dims})
    return results, errors


def parse_excel(file_path):
    """解析 Excel 文件。

    格式: 同 CSV，用 openpyxl load_workbook 读取。
    """
    if load_workbook is None:
        raise ImportError('读取 Excel 需要安装 openpyxl: pip install openpyxl')
    results = []
    errors = []
    wb = load_workbook(file_path, read_only=True, data_only=True)
    ws = wb.active
    for idx, row in enumerate(ws.iter_rows(values_only=True)):
        if idx == 0:
            continue
        if len(row) < 6:
            errors.append({'row': idx + 1, 'reason': '列数不足，需6列（名称+五维等级）'})
            continue
        name = str(row[0]).strip() if row[0] else ''
        dims = {
            'scenario': str(row[1]).strip().upper() if row[1] else '',
            'scale': str(row[2]).strip().upper() if row[2] else '',
            'impact': str(row[3]).strip().upper() if row[3] else '',
            'dependency': str(row[4]).strip().upper() if row[4] else '',
            'complexity': str(row[5]).strip().upper() if row[5] else '',
        }
        ok, dims, err = _validate_dims(dims, idx + 1, name)
        if not ok:
            errors.append(err)
            continue
        results.append({'name': name, 'dims': dims})
    wb.close()
    return results, errors


def parse_json(file_path):
    """解析 JSON 文件。

    格式: 数组，每个元素 {name, dims:{scenario,scale,impact,dependency,complexity}}
    """
    results = []
    errors = []
    with open(file_path, 'r', encoding='utf-8') as f:
        data = json.load(f)
    if not isinstance(data, list):
        raise ValueError('JSON 文件内容应为数组格式')
    for idx, item in enumerate(data):
        name = item.get('name', '')
        dims_raw = item.get('dims', {})
        if not isinstance(dims_raw, dict):
            errors.append({'row': idx + 1, 'name': name, 'reason': 'dims 字段格式错误，应为对象'})
            continue
        dims = {k: str(dims_raw.get(k, '')).strip().upper() for k in DIM_KEYS}
        ok, dims, err = _validate_dims(dims, idx + 1, name)
        if not ok:
            errors.append(err)
            continue
        results.append({'name': name, 'dims': dims})
    return results, errors


# ======================= 批量评估主流程 =======================
def run_batch_assess(file_path, fmt=None):
    """执行批量评估。

    Args:
        file_path: 输入文件路径
        fmt: 指定格式（csv/xlsx/json），不填则自动识别

    Returns:
        dict: {results, summary, errors}
    """
    if fmt is None:
        fmt = detect_format(file_path)
    if fmt is None:
        raise ValueError('无法识别文件格式，请通过 --format 指定（csv/xlsx/json）')

    if fmt == 'csv':
        apps, errors = parse_csv(file_path)
    elif fmt == 'xlsx':
        apps, errors = parse_excel(file_path)
    elif fmt == 'json':
        apps, errors = parse_json(file_path)
    else:
        raise ValueError('不支持的格式: %s' % fmt)

    results = []
    counts = {lv: 0 for lv in RISK_ORDER}

    for app in apps:
        level = classify_risk(app['dims'])
        counts[level] += 1
        results.append({
            'name': app['name'],
            'dims': app['dims'],
            'risk_level': level,
        })

    total = len(results)
    if total > 0:
        percentages = {lv: round(counts[lv] / total * 100, 1) for lv in RISK_ORDER}
    else:
        percentages = {lv: 0.0 for lv in RISK_ORDER}

    summary = {
        'counts': counts,
        'total': total,
        'percentages': percentages,
    }

    return {
        'results': results,
        'summary': summary,
        'errors': errors,
    }


# ======================= CLI 入口 =======================
def main():
    parser = argparse.ArgumentParser(description='批量应用风险评估脚本')
    parser.add_argument('--file', required=True, help='输入文件路径（CSV/Excel/JSON）')
    parser.add_argument('--format', default=None, choices=['csv', 'xlsx', 'json'],
                        help='文件格式，不填则自动识别')
    parser.add_argument('--dimensions', default=DEFAULT_DIMENSIONS_PATH,
                        help='dimensions.yaml 配置文件路径')
    args = parser.parse_args()

    if not os.path.exists(args.file):
        logging.error(json.dumps({'error': '文件不存在: %s' % args.file}, ensure_ascii=False))
        sys.exit(1)

    result = run_batch_assess(args.file, args.format)
    logging.info(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
