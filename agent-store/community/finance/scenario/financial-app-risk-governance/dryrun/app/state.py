# -*- coding: utf-8 -*-
"""运行时应用状态管理。

已知案例来自 YAML 配置（只读），新增应用持久化到 data/custom_apps.json。
"""

import json
import os
from flask import current_app
from app.engine import classify_risk


# 数据文件路径（懒初始化，在 app context 内调用）
_DATA_FILE = None


def _get_data_file():
    """获取数据文件路径（懒初始化，在 app context 内调用）。"""
    global _DATA_FILE
    if _DATA_FILE is None:
        data_dir = current_app.config.get('USER_DATA_DIR')
        if data_dir:
            _DATA_FILE = os.path.join(data_dir, 'custom_apps.json')
        else:
            root = current_app.root_path
            _DATA_FILE = os.path.join(os.path.dirname(root), 'data', 'custom_apps.json')
    return _DATA_FILE


def _ensure_data_dir():
    """确保 data 目录存在。"""
    d = os.path.dirname(_get_data_file())
    os.makedirs(d, exist_ok=True)


def _load_custom_apps():
    """从 JSON 文件加载新增应用列表。"""
    path = _get_data_file()
    if not os.path.exists(path):
        return []
    try:
        with open(path, 'r', encoding='utf-8') as f:
            data = json.load(f)
        return data if isinstance(data, list) else []
    except (json.JSONDecodeError, IOError):
        return []


def _save_custom_apps(apps):
    """将新增应用列表保存到 JSON 文件。"""
    _ensure_data_dir()
    path = _get_data_file()
    with open(path, 'w', encoding='utf-8') as f:
        json.dump(apps, f, ensure_ascii=False, indent=2)


def _compute_next_id(apps):
    """根据已有应用列表计算下一个自增 ID。"""
    max_id = 0
    for a in apps:
        aid = a.get('id', '')
        if aid.startswith('c'):
            try:
                num = int(aid[1:])
                if num > max_id:
                    max_id = num
            except ValueError:
                pass
    return max_id + 1


def _init_known_apps():
    """从配置加载已知案例，附加 computed/trace 字段。"""
    cases = current_app.config['KNOWN_CASES']['cases']
    name_counts = {}
    for c in cases:
        name_counts[c['name']] = name_counts.get(c['name'], 0) + 1

    apps = []
    for i, c in enumerate(cases):
        dims = {k: c[k] for k in ['scenario', 'scale', 'impact', 'dependency', 'complexity']}
        r = classify_risk(dims)
        apps.append({
            'id': 'k%d' % (i + 1),
            'name': c['name'],
            'dims': dims,
            'official': c['official'],
            'computed': r['level'],
            'trace': r['trace'],
            'source': 'known',
            'note': '同名应用存在多种业务配置（不同维度组合）' if name_counts[c['name']] > 1 else '',
        })
    return apps


def get_all_apps():
    """返回全部应用（已知 + 持久化新增）。"""
    known = _init_known_apps()
    custom = _load_custom_apps()
    return known + custom


def find_app(app_id):
    """按 id 查找应用。"""
    for a in get_all_apps():
        if a['id'] == app_id:
            return a
    return None


def add_custom_app(name, dims):
    """新增应用，保存到 JSON 文件，返回新建的应用对象。"""
    custom = _load_custom_apps()
    next_id = _compute_next_id(custom)

    r = classify_risk(dims)
    app = {
        'id': 'c%d' % next_id,
        'name': name,
        'dims': dict(dims),
        'official': None,
        'computed': r['level'],
        'trace': r['trace'],
        'source': 'custom',
        'note': '',
    }
    custom.append(app)
    _save_custom_apps(custom)
    return app


def delete_custom_app(app_id):
    """删除新增应用。已知案例不可删。返回 (是否成功, 消息)。"""
    custom = _load_custom_apps()
    target = None
    for a in custom:
        if a['id'] == app_id:
            target = a
            break
    if not target:
        return False, '应用不存在或为已知案例（不可删除）'
    custom = [a for a in custom if a['id'] != app_id]
    _save_custom_apps(custom)
    return True, '已删除应用「%s」' % target['name']


def get_stats():
    """四级统计。"""
    apps = get_all_apps()
    counts = {'高风险': 0, '中高风险': 0, '中风险': 0, '低风险': 0}
    for a in apps:
        lv = a['official'] or a['computed']
        counts[lv] = counts.get(lv, 0) + 1
    total = len(apps)
    return {
        'counts': counts,
        'total': total,
        'percentages': {k: round(v / total * 100, 1) if total else 0.0 for k, v in counts.items()},
    }
