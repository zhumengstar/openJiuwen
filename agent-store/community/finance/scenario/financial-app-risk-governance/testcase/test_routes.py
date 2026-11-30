# -*- coding: utf-8 -*-
"""routes.py 单元测试：API 端点与页面路由。

使用 Flask test_client 测试所有路由的 HTTP 语义正确性。
"""

import io


class TestPageRoutes:
    """页面路由测试。"""

    @staticmethod
    def test_index_page(client):
        """主页返回 200。"""
        r = client.get('/')
        assert r.status_code == 200

    @staticmethod
    def test_add_page(client):
        """新增页返回 200。"""
        r = client.get('/add')
        assert r.status_code == 200

    @staticmethod
    def test_heat_page(client):
        """热力矩阵页返回 200。"""
        r = client.get('/heat')
        assert r.status_code == 200

    @staticmethod
    def test_control_page(client):
        """管控矩阵页返回 200。"""
        r = client.get('/control')
        assert r.status_code == 200

    @staticmethod
    def test_export_page(client):
        """导出页返回 200。"""
        r = client.get('/export')
        assert r.status_code == 200

    @staticmethod
    def test_page_contains_app_name(client):
        """页面包含系统名称。"""
        r = client.get('/')
        assert b'\xe9\x87\x91\xe8\x9e\x8dAI' in r.data or '金融AI' in r.data.decode('utf-8')


class TestApiApps:
    """GET /api/apps 测试。"""

    @staticmethod
    def test_get_apps_returns_22(client):
        """返回 22 条应用。"""
        r = client.get('/api/apps')
        assert r.status_code == 200
        data = r.get_json()
        assert data['ok'] is True
        assert data['count'] == 22
        assert len(data['apps']) == 22

    @staticmethod
    def test_get_apps_have_required_fields(client):
        """应用含必要字段。"""
        r = client.get('/api/apps')
        data = r.get_json()
        for a in data['apps']:
            assert 'id' in a
            assert 'name' in a
            assert 'dims' in a
            assert 'computed' in a


class TestApiClassify:
    """POST /api/classify 测试。"""

    @staticmethod
    def test_classify_high_risk(client):
        """评估高风险。"""
        r = client.post('/api/classify', json={
            'dims': {'scenario': 'L3', 'scale': 'L2', 'impact': 'L3',
                     'dependency': 'L3', 'complexity': 'L3'}
        })
        assert r.status_code == 200
        data = r.get_json()
        assert data['ok'] is True
        assert data['level'] == '高风险'
        assert 'trace' in data
        assert 'radar_data' in data

    @staticmethod
    def test_classify_low_risk(client):
        """评估低风险。"""
        r = client.post('/api/classify', json={
            'dims': {k: 'L1' for k in ['scenario', 'scale', 'impact', 'dependency', 'complexity']}
        })
        data = r.get_json()
        assert data['level'] == '低风险'

    @staticmethod
    def test_classify_missing_dims(client):
        """缺少维度返回 400。"""
        r = client.post('/api/classify', json={'dims': {'scenario': 'L3'}})
        assert r.status_code == 400
        data = r.get_json()
        assert data['ok'] is False
        assert 'missing' in data

    @staticmethod
    def test_classify_empty_body(client):
        """空请求体返回 400。"""
        r = client.post('/api/classify', json={})
        assert r.status_code == 400

    @staticmethod
    def test_classify_radar_data_structure(client):
        """radar_data 含 values 和 indicators。"""
        r = client.post('/api/classify', json={
            'dims': {k: 'L2' for k in ['scenario', 'scale', 'impact', 'dependency', 'complexity']}
        })
        data = r.get_json()
        assert 'values' in data['radar_data']
        assert 'indicators' in data['radar_data']
        assert len(data['radar_data']['values']) == 5
        assert len(data['radar_data']['indicators']) == 5


class TestApiAddApp:
    """POST /api/apps 测试。"""

    @staticmethod
    def test_add_app_success(client):
        """成功新增应用。"""
        r = client.post('/api/apps', json={
            'name': '测试应用',
            'dims': {'scenario': 'L3', 'scale': 'L2', 'impact': 'L3',
                     'dependency': 'L3', 'complexity': 'L3'}
        })
        assert r.status_code == 200
        data = r.get_json()
        assert data['ok'] is True
        assert data['app']['name'] == '测试应用'
        assert data['app']['computed'] == '高风险'
        assert data['app']['id'].startswith('c')

    @staticmethod
    def test_add_app_no_name(client):
        """无应用名称返回 400。"""
        r = client.post('/api/apps', json={
            'dims': {k: 'L2' for k in ['scenario', 'scale', 'impact', 'dependency', 'complexity']}
        })
        assert r.status_code == 400

    @staticmethod
    def test_add_app_missing_dims(client):
        """缺少维度返回 400。"""
        r = client.post('/api/apps', json={
            'name': '测试应用',
            'dims': {'scenario': 'L2'}
        })
        assert r.status_code == 400
        data = r.get_json()
        assert 'missing' in data


class TestApiDeleteApp:
    """DELETE /api/apps/<id> 测试。"""

    @staticmethod
    def test_delete_custom_app(client):
        """删除自定义应用成功。"""
        # 先新增
        r = client.post('/api/apps', json={
            'name': '待删除',
            'dims': {k: 'L1' for k in ['scenario', 'scale', 'impact', 'dependency', 'complexity']}
        })
        app_id = r.get_json()['app']['id']
        # 再删除
        r2 = client.delete('/api/apps/%s' % app_id)
        assert r2.status_code == 200
        assert r2.get_json()['ok'] is True

    @staticmethod
    def test_delete_known_app_fails(client):
        """删除已知案例失败。"""
        r = client.delete('/api/apps/k1')
        assert r.status_code == 400
        assert r.get_json()['ok'] is False


class TestApiBatch:
    """POST /api/apps/batch 测试。"""

    @staticmethod
    def test_batch_add_success(client):
        """批量新增成功。"""
        r = client.post('/api/apps/batch', json={
            'apps': [
                {'name': '批量应用1', 'dims': {'scenario': 'L3', 'scale': 'L2', 'impact': 'L3',
                                                'dependency': 'L3', 'complexity': 'L3'}},
                {'name': '批量应用2', 'dims': {'scenario': 'L1', 'scale': 'L1', 'impact': 'L1',
                                                'dependency': 'L1', 'complexity': 'L2'}},
            ]
        })
        assert r.status_code == 200
        data = r.get_json()
        assert data['ok'] is True
        assert data['total_added'] == 2
        assert data['total_errors'] == 0

    @staticmethod
    def test_batch_add_with_errors(client):
        """批量新增含错误数据。"""
        r = client.post('/api/apps/batch', json={
            'apps': [
                {'name': '正常应用', 'dims': {'scenario': 'L2', 'scale': 'L2', 'impact': 'L2',
                                               'dependency': 'L2', 'complexity': 'L2'}},
                {'name': '', 'dims': {'scenario': 'L2', 'scale': 'L2', 'impact': 'L2',
                                      'dependency': 'L2', 'complexity': 'L2'}},
                {'name': '缺维度', 'dims': {'scenario': 'L2'}},
            ]
        })
        data = r.get_json()
        assert data['total_added'] == 1
        assert data['total_errors'] == 2

    @staticmethod
    def test_batch_empty_list(client):
        """空列表返回 400。"""
        r = client.post('/api/apps/batch', json={'apps': []})
        assert r.status_code == 400


class TestApiBatchUpload:
    """POST /api/apps/batch_upload 测试。"""

    @staticmethod
    def test_upload_csv(client):
        """上传 CSV 文件批量导入。"""
        csv_content = '应用名称,业务场景,应用规模,对客影响,模型依赖,模型复杂\n测试CSV应用,L3,L2,L3,L3,L3\n'
        data = {
            'file': (io.BytesIO(csv_content.encode('utf-8-sig')), 'test.csv'),
        }
        r = client.post('/api/apps/batch_upload', data=data, content_type='multipart/form-data')
        assert r.status_code == 200
        result = r.get_json()
        assert result['ok'] is True
        assert result['total_added'] == 1

    @staticmethod
    def test_upload_no_file(client):
        """未上传文件返回 400。"""
        r = client.post('/api/apps/batch_upload', data={}, content_type='multipart/form-data')
        assert r.status_code == 400


class TestApiBatchTemplate:
    """GET /api/apps/batch_template 测试。"""

    @staticmethod
    def test_download_template(client):
        """下载批量导入模板。"""
        r = client.get('/api/apps/batch_template')
        assert r.status_code == 200
        assert 'spreadsheet' in r.content_type
        assert len(r.data) > 0


class TestApiDimensions:
    """GET /api/dimensions 测试。"""

    @staticmethod
    def test_get_dimensions(client):
        """获取五维定义。"""
        r = client.get('/api/dimensions')
        assert r.status_code == 200
        data = r.get_json()
        assert data['ok'] is True
        assert 'dimensions' in data
        assert 'levels' in data
        assert 'risk_meta' in data
        assert 'dimension_defs' in data
        assert len(data['dimensions']) == 5


class TestApiControlMatrix:
    """GET /api/control_matrix 测试。"""

    @staticmethod
    def test_get_control_matrix(client):
        """获取管控矩阵。"""
        r = client.get('/api/control_matrix')
        assert r.status_code == 200
        data = r.get_json()
        assert data['ok'] is True
        assert 'control_matrix' in data
        for lv in ['高风险', '中高风险', '中风险', '低风险']:
            assert lv in data['control_matrix']
            assert 'pre' in data['control_matrix'][lv]
            assert 'post' in data['control_matrix'][lv]


class TestApiStats:
    """GET /api/stats 测试。"""

    @staticmethod
    def test_get_stats(client):
        """获取统计。"""
        r = client.get('/api/stats')
        assert r.status_code == 200
        data = r.get_json()
        assert data['ok'] is True
        assert data['total'] == 22
        assert 'counts' in data
        assert 'percentages' in data


class TestExportGenerate:
    """POST /export/generate 测试。"""

    @staticmethod
    def test_generate_excel(client):
        """生成 Excel 报表。"""
        r = client.post('/export/generate', data={
            'org_name': '测试银行',
            'credit_code': '91100000000000000X',
            'report_period': '2026年度',
            'submit_date': '2026-10-12',
            'contact_person': '联系人甲',
            'contact_phone': '138****0000',
            'leader_sign': '经理甲',
            'regulator_contact': '员工甲',
        })
        assert r.status_code == 200
        assert 'spreadsheet' in r.content_type
        assert len(r.data) > 1000  # Excel 文件应有一定大小

    @staticmethod
    def test_generate_excel_empty_cover(client):
        """空封面信息也能生成报表。"""
        r = client.post('/export/generate', data={})
        assert r.status_code == 200
