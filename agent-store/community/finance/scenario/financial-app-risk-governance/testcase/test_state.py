# -*- coding: utf-8 -*-
"""state.py 单元测试：运行时状态管理。

测试已知案例加载、自定义应用 CRUD、统计计算。
"""

import json
import os


class TestKnownApps:
    """已知案例加载测试。"""

    @staticmethod
    def test_get_all_apps_returns_22(app_ctx):
        """加载 22 条已知案例。"""
        from app.state import get_all_apps
        apps = get_all_apps()
        assert len(apps) == 22

    @staticmethod
    def test_known_apps_have_required_fields(app_ctx):
        """已知案例含 id/name/dims/official/computed/trace/source。"""
        from app.state import get_all_apps
        apps = get_all_apps()
        for a in apps:
            assert 'id' in a
            assert 'name' in a
            assert 'dims' in a
            assert 'official' in a
            assert 'computed' in a
            assert 'trace' in a
            assert a['source'] == 'known'

    @staticmethod
    def test_known_app_ids_start_with_k(app_ctx):
        """已知案例 id 以 k 开头。"""
        from app.state import get_all_apps
        apps = get_all_apps()
        for a in apps:
            assert a['id'].startswith('k')

    @staticmethod
    def test_find_app_known(app_ctx):
        """按 id 查找已知案例。"""
        from app.state import find_app
        app = find_app('k1')
        assert app is not None
        assert app['id'] == 'k1'

    @staticmethod
    def test_find_app_not_found(app_ctx):
        """查找不存在的 id 返回 None。"""
        from app.state import find_app
        assert find_app('nonexistent') is None

    @staticmethod
    def test_known_apps_dims_valid(app_ctx):
        """已知案例五维等级值合法。"""
        from app.state import get_all_apps
        apps = get_all_apps()
        valid_levels = {'L1', 'L2', 'L3'}
        for a in apps:
            for key in ['scenario', 'scale', 'impact', 'dependency', 'complexity']:
                assert a['dims'][key] in valid_levels


class TestCustomAppCRUD:
    """自定义应用增删测试。"""

    @staticmethod
    def test_add_custom_app(app_ctx):
        """新增自定义应用。"""
        from app.state import add_custom_app, get_all_apps
        dims = {'scenario': 'L3', 'scale': 'L2', 'impact': 'L3',
                'dependency': 'L3', 'complexity': 'L3'}
        app = add_custom_app('测试应用A', dims)
        assert app['id'].startswith('c')
        assert app['name'] == '测试应用A'
        assert app['source'] == 'custom'
        assert app['computed'] == '高风险'
        assert app['official'] is None

    @staticmethod
    def test_add_multiple_custom_apps(app_ctx):
        """新增多个自定义应用，id 自增。"""
        from app.state import add_custom_app
        dims = {k: 'L2' for k in ['scenario', 'scale', 'impact', 'dependency', 'complexity']}
        a1 = add_custom_app('应用1', dims)
        a2 = add_custom_app('应用2', dims)
        assert a1['id'] != a2['id']
        # id 数字递增
        n1 = int(a1['id'][1:])
        n2 = int(a2['id'][1:])
        assert n2 == n1 + 1

    @staticmethod
    def test_delete_custom_app(app_ctx):
        """删除自定义应用。"""
        from app.state import add_custom_app, delete_custom_app, find_app
        dims = {k: 'L1' for k in ['scenario', 'scale', 'impact', 'dependency', 'complexity']}
        app = add_custom_app('待删除应用', dims)
        ok, msg = delete_custom_app(app['id'])
        assert ok is True
        assert find_app(app['id']) is None

    @staticmethod
    def test_delete_known_app_fails(app_ctx):
        """删除已知案例失败。"""
        from app.state import delete_custom_app
        ok, msg = delete_custom_app('k1')
        assert ok is False
        assert '不可删除' in msg

    @staticmethod
    def test_delete_nonexistent_fails(app_ctx):
        """删除不存在的应用失败。"""
        from app.state import delete_custom_app
        ok, msg = delete_custom_app('c999')
        assert ok is False

    @staticmethod
    def test_persist_custom_app(app_ctx, tmp_data_dir):
        """自定义应用持久化到 JSON 文件。"""
        from app.state import add_custom_app
        dims = {'scenario': 'L2', 'scale': 'L2', 'impact': 'L2',
                'dependency': 'L2', 'complexity': 'L2'}
        add_custom_app('持久化测试', dims)
        # 读取 JSON 文件验证
        data_file = os.path.join(str(tmp_data_dir), 'custom_apps.json')
        with open(data_file, 'r', encoding='utf-8') as f:
            saved = json.load(f)
        assert len(saved) == 1
        assert saved[0]['name'] == '持久化测试'


class TestStats:
    """统计计算测试。"""

    @staticmethod
    def test_stats_total_22(app_ctx):
        """统计总数 = 22（已知案例）。"""
        from app.state import get_stats
        stats = get_stats()
        assert stats['total'] == 22

    @staticmethod
    def test_stats_counts_sum(app_ctx):
        """四级统计数量之和 = 总数。"""
        from app.state import get_stats
        stats = get_stats()
        total = sum(stats['counts'].values())
        assert total == stats['total']

    @staticmethod
    def test_stats_has_four_levels(app_ctx):
        """统计含四级。"""
        from app.state import get_stats
        stats = get_stats()
        for lv in ['高风险', '中高风险', '中风险', '低风险']:
            assert lv in stats['counts']
            assert lv in stats['percentages']

    @staticmethod
    def test_stats_with_custom_apps(app_ctx):
        """新增应用后统计更新。"""
        from app.state import get_stats, add_custom_app
        before = get_stats()
        dims = {k: 'L3' for k in ['scenario', 'scale', 'impact', 'dependency', 'complexity']}
        add_custom_app('高风险测试应用', dims)
        after = get_stats()
        assert after['total'] == before['total'] + 1
        assert after['counts']['高风险'] == before['counts']['高风险'] + 1

    @staticmethod
    def test_stats_percentages_sum(app_ctx):
        """百分比之和约等于 100。"""
        from app.state import get_stats
        stats = get_stats()
        total_pct = sum(stats['percentages'].values())
        assert abs(total_pct - 100.0) < 0.5
