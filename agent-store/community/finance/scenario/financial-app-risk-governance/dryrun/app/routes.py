# -*- coding: utf-8 -*-
"""路由：页面（SPA 单模板渲染）+ API（JSON）+ Excel 导出。

所有页面路由统一渲染 index.html，通过 active 参数区分当前激活的标签页。
所有 API 路由返回 JSON。
Excel 导出路由返回 xlsx 文件下载。
"""

import io
import csv
import datetime
import logging
from flask import (
    Blueprint, render_template, request, jsonify, send_file,
    current_app,
)

logger = logging.getLogger(__name__)
from openpyxl import Workbook, load_workbook
from openpyxl.styles import Font, PatternFill, Alignment

from app import state
from app.engine import classify_risk, eval_all_levels
from app.excel_builder import build_workbook

bp = Blueprint('main', __name__)


# ======================= 页面路由（SPA 单模板） =======================
@bp.route('/')
def index():
    """主页：应用总览。"""
    return render_template('index.html', active='index')


@bp.route('/add')
def add():
    """新增应用评估。"""
    return render_template('index.html', active='add')


@bp.route('/heat')
def heat():
    """四级热力矩阵。"""
    return render_template('index.html', active='heat')


@bp.route('/control')
def control():
    """风险管控矩阵。"""
    return render_template('index.html', active='control')


@bp.route('/export')
def export():
    """封面信息填写页。"""
    return render_template('index.html', active='export')


# ======================= API 路由 =======================
@bp.route('/api/apps')
def api_apps():
    """所有应用 JSON。"""
    apps = state.get_all_apps()
    return jsonify({'ok': True, 'count': len(apps), 'apps': apps})


@bp.route('/api/apps', methods=['POST'])
def api_add_app():
    """新增应用评估。

    Body: {"name": str, "dims": {scenario,scale,impact,dependency,complexity}}
    Returns: 新建的应用对象（含 computed/trace）
    """
    data = request.get_json(force=True, silent=True) or {}
    name = (data.get('name') or '').strip()
    dims = data.get('dims') or {}

    if not name:
        return jsonify({'ok': False, 'error': '请填写应用名称'}), 400

    required = ['scenario', 'scale', 'impact', 'dependency', 'complexity']
    missing = [k for k in required if not dims.get(k)]
    if missing:
        return jsonify({'ok': False, 'error': '请完整选择五大风险因素等级', 'missing': missing}), 400

    app = state.add_custom_app(name, dims)
    return jsonify({'ok': True, 'app': app})


@bp.route('/api/apps/batch', methods=['POST'])
def api_batch_add_apps():
    """批量新增应用评估（JSON 方式）。

    Body: {"apps": [{"name": str, "dims": {scenario,scale,impact,dependency,complexity}}, ...]}
    Returns: {"ok": True, "added": [...], "errors": [...], "total_added": int}
    """
    data = request.get_json(force=True, silent=True) or {}
    apps_list = data.get('apps') or []

    if not apps_list or not isinstance(apps_list, list):
        return jsonify({'ok': False, 'error': '请提供应用列表（apps 数组）'}), 400

    result = _process_batch_apps(apps_list)
    return jsonify(result)


@bp.route('/api/apps/batch_upload', methods=['POST'])
def api_batch_upload():
    """批量新增应用评估（文件上传方式）。

    接受 CSV (.csv) 或 Excel (.xlsx) 文件，解析后批量导入。
    文件格式：第一列为应用名称，后续五列依次为 scenario/scale/impact/dependency/complexity。
    表头行（第一行）自动跳过。
    """
    file = request.files.get('file')
    if not file or not file.filename:
        return jsonify({'ok': False, 'error': '请选择要上传的文件'}), 400

    filename = file.filename.lower()
    dim_keys = ['scenario', 'scale', 'impact', 'dependency', 'complexity']
    apps_list = []
    parse_errors = []

    try:
        if filename.endswith('.csv'):
            # CSV 文件解析
            stream = io.TextIOWrapper(file.stream, encoding='utf-8-sig', errors='replace')
            reader = csv.reader(stream)
            for i, row in enumerate(reader):
                if i == 0:
                    continue  # 跳过表头
                if len(row) < 6:
                    if any(cell.strip() for cell in row):
                        parse_errors.append({'row': i + 1, 'name': '', 'error': '字段不足（需要 6 列：名称+五维等级）'})
                    continue
                name = row[0].strip()
                dims = {}
                for j in range(5):
                    dims[dim_keys[j]] = row[j + 1].strip().upper()
                apps_list.append({'name': name, 'dims': dims})

        elif filename.endswith('.xlsx') or filename.endswith('.xls'):
            # Excel 文件解析
            wb = load_workbook(filename=file.stream, read_only=True, data_only=True)
            ws = wb.active
            for i, row in enumerate(ws.iter_rows(values_only=True)):
                if i == 0:
                    continue  # 跳过表头
                values = [str(v).strip() if v is not None else '' for v in row]
                if len(values) < 6:
                    if any(values):
                        parse_errors.append({'row': i + 1, 'name': '', 'error': '字段不足（需要 6 列：名称+五维等级）'})
                    continue
                name = values[0]
                dims = {}
                for j in range(5):
                    dims[dim_keys[j]] = values[j + 1].upper()
                apps_list.append({'name': name, 'dims': dims})
            wb.close()

        else:
            return jsonify({'ok': False, 'error': '不支持的文件格式，请上传 .csv 或 .xlsx 文件'}), 400

    except Exception:
        logger.exception('文件解析失败')
        return jsonify({'ok': False, 'error': '文件解析失败'}), 400

    if not apps_list:
        return jsonify({'ok': False, 'error': '文件中未找到有效数据行'}), 400

    result = _process_batch_apps(apps_list)
    # 合并解析阶段的错误
    result['errors'] = parse_errors + result['errors']
    result['total_errors'] = len(result['errors'])
    return jsonify(result)


@bp.route('/api/apps/batch_template', methods=['GET'])
def api_batch_template():
    """下载批量导入 Excel 模板。

    生成包含表头、示例数据和使用说明的 xlsx 模板文件。
    """
    wb = Workbook()

    # Sheet 1: 导入数据
    ws = wb.active
    ws.title = '导入数据'
    headers = ['应用名称', '业务场景', '应用规模', '对客影响', '模型依赖', '模型复杂']
    header_fill = PatternFill('solid', fgColor='1A4D8F')
    header_font = Font(name='微软雅黑', size=11, bold=True, color='FFFFFF')
    center = Alignment(horizontal='center', vertical='center')

    for col, h in enumerate(headers, 1):
        cell = ws.cell(row=1, column=col, value=h)
        cell.fill = header_fill
        cell.font = header_font
        cell.alignment = center

    # 示例数据
    examples = [
        ['智能投顾系统', 'L3', 'L2', 'L3', 'L3', 'L3'],
        ['智能审批助手', 'L2', 'L3', 'L2', 'L2', 'L3'],
        ['文档摘要生成', 'L1', 'L1', 'L1', 'L1', 'L2'],
    ]
    example_font = Font(name='微软雅黑', size=10, color='5B6680')
    for row_idx, row_data in enumerate(examples, 2):
        for col_idx, val in enumerate(row_data, 1):
            cell = ws.cell(row=row_idx, column=col_idx, value=val)
            cell.font = example_font
            cell.alignment = center

    # 列宽
    ws.column_dimensions['A'].width = 22
    for col in 'BCDEF':
        ws.column_dimensions[col].width = 12

    # Sheet 2: 使用说明
    ws2 = wb.create_sheet('使用说明')
    notes = [
        ['批量导入模板使用说明', ''],
        ['', ''],
        ['1. 文件格式', '支持 .xlsx 和 .csv 两种格式'],
        ['2. 表头行', '第一行为表头，导入时自动跳过'],
        ['3. 数据行', '从第二行开始，每行一个应用'],
        ['4. 列说明', ''],
        ['   A列 - 应用名称', '应用的名称（必填，不能为空）'],
        ['   B列 - 业务场景', '业务场景重要性等级：L1 / L2 / L3'],
        ['   C列 - 应用规模', '应用规模等级：L1 / L2 / L3'],
        ['   D列 - 对客影响', '对客影响度等级：L1 / L2 / L3'],
        ['   E列 - 模型依赖', '模型依赖度等级：L1 / L2 / L3'],
        ['   F列 - 模型复杂', '模型复杂度等级：L1 / L2 / L3'],
        ['', ''],
        ['5. 等级说明', ''],
        ['   L1', '低风险因素（绿色）'],
        ['   L2', '中风险因素（黄色）'],
        ['   L3', '高风险因素（红色）'],
        ['', ''],
        ['6. 注意事项', ''],
        ['', '等级值不区分大小写（l1 和 L1 等效）'],
        ['', '表头行不可删除，但可修改列标题文字'],
        ['', '空行会被自动跳过'],
        ['', '示例数据行可删除或覆盖'],
    ]
    title_font = Font(name='微软雅黑', size=14, bold=True, color='1A4D8F')
    section_font = Font(name='微软雅黑', size=11, bold=True, color='133A6E')
    normal_font = Font(name='微软雅黑', size=10, color='1F2A44')
    left = Alignment(horizontal='left', vertical='center', wrap_text=True)

    for row_idx, (col_a, col_b) in enumerate(notes, 1):
        ca = ws2.cell(row=row_idx, column=1, value=col_a)
        cb = ws2.cell(row=row_idx, column=2, value=col_b)
        if row_idx == 1:
            ca.font = title_font
        elif col_a and col_a[0].isdigit():
            ca.font = section_font
            cb.font = normal_font
        else:
            ca.font = normal_font
            cb.font = normal_font
        ca.alignment = left
        cb.alignment = left

    ws2.column_dimensions['A'].width = 24
    ws2.column_dimensions['B'].width = 52

    buf = io.BytesIO()
    wb.save(buf)
    buf.seek(0)

    return send_file(
        buf,
        download_name='批量导入模板_人工智能应用风险评估.xlsx',
        as_attachment=True,
        mimetype='application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
    )


def _process_batch_apps(apps_list):
    """处理批量应用列表：校验 + 导入。返回结果字典。"""
    required = ['scenario', 'scale', 'impact', 'dependency', 'complexity']
    valid_levels = {'L1', 'L2', 'L3'}
    added = []
    errors = []

    for i, item in enumerate(apps_list):
        name = (item.get('name') or '').strip()
        dims = item.get('dims') or {}

        if not name:
            errors.append({'row': i + 1, 'name': '', 'error': '应用名称为空'})
            continue

        missing = [k for k in required if not dims.get(k)]
        if missing:
            errors.append({'row': i + 1, 'name': name, 'error': '缺少维度: %s' % ', '.join(missing)})
            continue

        invalid = [k for k in required if dims[k] not in valid_levels]
        if invalid:
            errors.append({'row': i + 1, 'name': name, 'error': '无效等级值: %s（应为 L1/L2/L3）' % ', '.join(invalid)})
            continue

        app = state.add_custom_app(name, dims)
        added.append(app)

    return {
        'ok': True,
        'total_added': len(added),
        'total_errors': len(errors),
        'added': added,
        'errors': errors,
    }


@bp.route('/api/apps/<app_id>', methods=['DELETE'])
def api_delete_app(app_id):
    """删除新增应用。已知案例不可删。"""
    ok, msg = state.delete_custom_app(app_id)
    if not ok:
        return jsonify({'ok': False, 'error': msg}), 400
    return jsonify({'ok': True, 'message': msg})


@bp.route('/api/classify', methods=['POST'])
def api_classify():
    """仅评估，不保存。用于新增应用页面的「评估风险等级」按钮。

    Body: {"dims": {...}}
    Returns: {level, trace, radar_data}
    """
    data = request.get_json(force=True, silent=True) or {}
    dims = data.get('dims') or {}
    required = ['scenario', 'scale', 'impact', 'dependency', 'complexity']
    missing = [k for k in required if not dims.get(k)]
    if missing:
        return jsonify({'ok': False, 'error': '请完整选择五大风险因素等级', 'missing': missing}), 400

    r = classify_risk(dims)
    dims_cfg = current_app.config['DIMENSIONS']
    radar_data = {
        'values': [dims_cfg['levels'][dims[k]]['num'] for k in required],
        'indicators': [{'name': d['short'], 'max': 3.4, 'min': 0}
                       for d in dims_cfg['dimensions']],
    }
    return jsonify({'ok': True, 'level': r['level'], 'trace': r['trace'], 'radar_data': radar_data})


@bp.route('/api/dimensions')
def api_dimensions():
    """五维定义 + 等级定义 + 风险元数据（用于前端表单与弹窗）。"""
    dims = current_app.config['DIMENSIONS']
    return jsonify({
        'ok': True,
        'dimensions': dims['dimensions'],
        'levels': dims['levels'],
        'risk_meta': dims['risk_meta'],
        'dimension_defs': dims['dimension_defs'],
        'dimension_hints': dims['dimension_hints'],
    })


@bp.route('/api/control_matrix')
def api_control_matrix():
    """风险管控矩阵 JSON。"""
    return jsonify({'ok': True, 'control_matrix': current_app.config['CONTROL_MATRIX']})


@bp.route('/api/stats')
def api_stats():
    """四级统计。"""
    return jsonify({'ok': True, **state.get_stats()})


# ======================= Excel 导出 =======================
@bp.route('/export/generate', methods=['POST'])
def export_generate():
    """生成 Excel：封面信息 + 当前应用数据，返回 xlsx 下载。"""
    cover_fields = [
        'org_name', 'credit_code', 'report_period', 'submit_date',
        'contact_person', 'contact_phone', 'leader_sign', 'regulator_contact',
    ]
    cover = {f: (request.form.get(f) or '').strip() for f in cover_fields}

    apps = state.get_all_apps()
    wb = build_workbook(cover, apps)

    buf = io.BytesIO()
    wb.save(buf)
    buf.seek(0)

    today = datetime.date.today().strftime('%Y%m%d')
    org = cover.get('org_name', '')
    suffix = ('_' + org) if org else ''
    fname = '监管报送矩阵_人工智能应用风险分类分级%s_%s.xlsx' % (suffix, today)

    return send_file(
        buf, download_name=fname, as_attachment=True,
        mimetype='application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
    )
