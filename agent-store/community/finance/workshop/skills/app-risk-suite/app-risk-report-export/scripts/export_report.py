# -*- coding: utf-8 -*-
"""监管报送 Excel 报表生成脚本（独立运行，不依赖 Flask）。

生成 6 个工作表：
  1. 封面 — 机构信息（8 项）+ 报送内容概览
  2. 监管报送矩阵 — 应用清单、五维等级、风险等级、管控要求
  3. 五维打分明细 — 每个应用的五大风险因素等级与定义
  4. 风险分级判定 — 四级规则判定过程
  5. 风险管控矩阵 — 四级风险等级管控要求
  6. 风险等级统计 — 各等级数量、占比

样式特性：专业配色（主色 #1A4D8F）、合并单元格、风险等级色带、
五维等级单元格着色、冻结表头、微软雅黑字体。

用法:
    python export_report.py --apps apps.json --cover cover.json --output report.xlsx
"""

import argparse
import datetime
import json
import logging
import os
import sys
from collections import namedtuple

import yaml
from openpyxl import Workbook
from openpyxl.styles import Font, PatternFill, Alignment, Border, Side
from openpyxl.utils import get_column_letter

logging.basicConfig(level=logging.INFO, format='%(message)s')


# ======================= 样式常量 =======================
C_PRIMARY = '1A4D8F'
C_PRIMARY_D = '133A6E'
C_PRIMARY_L = 'E8F0FB'
C_BORDER = 'BFC9D9'
C_ALT = 'F5F8FD'
C_TEXT = '1F2A44'
C_TEXT2 = '5B6680'
FONT_NAME = '微软雅黑'

thin = Side(style='thin', color=C_BORDER)
BORDER = Border(left=thin, right=thin, top=thin, bottom=thin)

CENTER = Alignment(horizontal='center', vertical='center', wrap_text=True)
LEFT = Alignment(horizontal='left', vertical='center', wrap_text=True)

StyleOpts = namedtuple('StyleOpts', ['fill_', 'font', 'align', 'border'])


def _font(size=10, bold=False, color=C_TEXT):
    return Font(name=FONT_NAME, size=size, bold=bold, color=color)


def _fill(c):
    """创建纯色填充。自动去除 # 前缀（YAML 配置颜色为 #RRGGBB，openpyxl 需要 RRGGBB）。"""
    if c.startswith('#'):
        c = c[1:]
    return PatternFill('solid', fgColor=c)


def _style_range(ws, rng, opts):
    for row in ws[rng]:
        for c in row:
            if opts.fill_:
                c.fill = opts.fill_
            if opts.font:
                c.font = opts.font
            if opts.align:
                c.alignment = opts.align
            if opts.border:
                c.border = opts.border


# ======================= 配置加载 =======================
SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
DEFAULT_DIMENSIONS_PATH = os.path.join(SCRIPT_DIR, '..', '..', 'references', 'dimensions.yaml')
DEFAULT_CONTROL_MATRIX_PATH = os.path.join(SCRIPT_DIR, '..', '..', 'references', 'control_matrix.yaml')


def load_yaml(path):
    """加载 YAML 配置文件。"""
    with open(path, 'r', encoding='utf-8') as f:
        return yaml.safe_load(f)


# ======================= 分级引擎（内联，不依赖 Flask） =======================
LEVEL_MAP = {'L3': 3, 'L2': 2, 'L1': 1}


def _level_num(lv):
    """L1/L2/L3 → 1/2/3。"""
    return LEVEL_MAP.get(lv, 0)


def classify_risk_local(dims):
    """不依赖 Flask 上下文的等级计算（用于 normalize 兜底）。"""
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
    mh_cond1 = l3_cnt >= 1 and l2p_cnt == 3
    mh_cond2a = dep >= 3 and cmp >= 2
    mh_cond2b = cmp >= 3 and dep >= 2
    if mh_cond1 and (mh_cond2a or mh_cond2b):
        return '中高风险'

    # 中风险
    mid_cond1 = l2p_cnt >= 2
    mid_cond2a = dep >= 2 and cmp >= 2
    mid_cond2 = mid_cond2a or dep >= 3 or cmp >= 3
    if mid_cond1 and mid_cond2:
        return '中风险'

    return '低风险'


def eval_all_levels_local(dims):
    """计算四级风险等级的全部判定条件，始终返回 4 条记录。

    用于监管报送报表的完整呈现，避免短路判定导致记录缺失。
    """
    s = LEVEL_MAP.get(dims.get('scenario', 'L1'), 1)
    sc = LEVEL_MAP.get(dims.get('scale', 'L1'), 1)
    im = LEVEL_MAP.get(dims.get('impact', 'L1'), 1)
    dep = LEVEL_MAP.get(dims.get('dependency', 'L1'), 1)
    cmp = LEVEL_MAP.get(dims.get('complexity', 'L1'), 1)

    first3 = [s, sc, im]
    l3_cnt = sum(1 for x in first3 if x >= 3)
    l2p_cnt = sum(1 for x in first3 if x >= 2)

    high_c1 = l3_cnt >= 2 and l2p_cnt == 3
    high_c2 = dep >= 3 and cmp >= 3
    mh_c1 = l3_cnt >= 1 and l2p_cnt == 3
    mh_c2 = (dep >= 3 and cmp >= 2) or (cmp >= 3 and dep >= 2)
    m_c1 = l2p_cnt >= 2
    m_c2 = (dep >= 2 and cmp >= 2) or dep >= 3 or cmp >= 3

    return [
        {'rule': '高风险', 'cond1': high_c1, 'cond2': high_c2,
         'd1': '前三类中两类达L3且另一类≥L2（L3数量=%d/3）' % l3_cnt,
         'd2': '模型依赖与复杂度均达L3（依赖=L%d，复杂=L%d）' % (dep, cmp)},
        {'rule': '中高风险', 'cond1': mh_c1, 'cond2': mh_c2,
         'd1': '前三类中一类达L3且另两类≥L2（L3数量=%d，L2+数量=%d/3）' % (l3_cnt, l2p_cnt),
         'd2': '模型两类中一类达L3且另一类≥L2（依赖=L%d，复杂=L%d）' % (dep, cmp)},
        {'rule': '中风险', 'cond1': m_c1, 'cond2': m_c2,
         'd1': '前三类中两类≥L2（L2+数量=%d/3）' % l2p_cnt,
         'd2': '模型两类均≥L2 或 一类达L3（依赖=L%d，复杂=L%d）' % (dep, cmp)},
        {'rule': '低风险', 'cond1': True, 'cond2': True,
         'd1': '未达到高/中高/中风险判定标准', 'd2': '符合其他金融监管要求'},
    ]


# ======================= 数据标准化 =======================
def _normalize_apps(raw):
    """补全 computed 字段，兼容前端传入格式。"""
    out = []
    for a in raw:
        dims = a.get('dims', a)
        out.append({
            'name': a.get('name', ''),
            'dims': dims,
            'official': a.get('official'),
            'computed': a.get('computed') or classify_risk_local(dims),
            'source': a.get('source', 'known'),
            'trace': a.get('trace'),
        })
    return out


# ======================= 主入口 =======================
def build_workbook(cover, apps_raw, dims_cfg, ctrl):
    """生成完整 Workbook。

    Args:
        cover: dict，封面机构信息（8 项选填）
        apps_raw: list[dict]，应用列表
        dims_cfg: dict，dimensions.yaml 配置
        ctrl: dict，control_matrix.yaml 配置

    Returns:
        openpyxl.Workbook
    """
    apps = _normalize_apps(apps_raw)
    order = ['高风险', '中高风险', '中风险', '低风险']
    apps.sort(key=lambda a: order.index(a['official'] or a['computed']))

    wb = Workbook()
    _build_cover(wb, cover, len(apps))
    _build_main_matrix(wb, apps, dims_cfg, ctrl)
    _build_detail(wb, apps, dims_cfg)
    _build_judgment(wb, apps, dims_cfg)
    _build_control(wb, dims_cfg, ctrl)
    _build_stats(wb, apps, dims_cfg, ctrl)
    return wb


# ======================= 工作表构建 =======================
def _build_cover(wb, cover, app_count):
    """封面页。"""
    ws = wb.active
    ws.title = '封面'
    ws.sheet_view.showGridLines = False
    widths = {'A': 2.5, 'B': 20, 'C': 14, 'D': 14, 'E': 14, 'F': 14, 'G': 14, 'H': 2.5}
    for col, w in widths.items():
        ws.column_dimensions[col].width = w

    # 顶部色带
    _style_range(ws, 'A1:H1', StyleOpts(fill_=_fill(C_PRIMARY_D), font=None, align=None, border=None))
    ws.row_dimensions[1].height = 6

    # 主标题
    ws.merge_cells('B2:G4')
    t = ws['B2']
    t.value = '银行业保险业人工智能应用\n风险分类分级监管报送'
    t.font = _font(22, True, 'FFFFFF')
    t.alignment = CENTER
    _style_range(ws, 'B2:G4', StyleOpts(fill_=_fill(C_PRIMARY), font=None, align=None, border=None))
    for r in range(2, 5):
        ws.row_dimensions[r].height = 30

    # 副标题
    ws.merge_cells('B5:G5')
    s = ws['B5']
    s.value = 'Risk Classification & Grading Report for AI Applications in Banking and Insurance'
    s.font = Font(name='Arial', size=9, italic=True, color='FFFFFF')
    s.alignment = CENTER
    _style_range(ws, 'B5:G5', StyleOpts(fill_=_fill(C_PRIMARY_D), font=None, align=None, border=None))
    ws.row_dimensions[5].height = 22

    # 报送机构信息标题栏
    ws.merge_cells('B7:G7')
    h = ws['B7']
    h.value = '一、报送机构信息'
    h.font = _font(12, True, 'FFFFFF')
    h.alignment = LEFT
    _style_range(ws, 'B7:G7', StyleOpts(fill_=_fill(C_PRIMARY), font=None, align=None, border=BORDER))
    ws.row_dimensions[7].height = 26

    fields = [
        ('机构名称', cover.get('org_name', '')),
        ('机构统一社会信用代码', cover.get('credit_code', '')),
        ('报告期', cover.get('report_period', '')),
        ('报送日期', cover.get('submit_date', '')),
        ('联系人', cover.get('contact_person', '')),
        ('联系电话', cover.get('contact_phone', '')),
        ('负责人签章', cover.get('leader_sign', '')),
        ('监管联系人', cover.get('regulator_contact', '')),
    ]
    start = 8
    for i, (label, value) in enumerate(fields):
        r = start + i
        ws.merge_cells('B%d:C%d' % (r, r))
        ws.merge_cells('D%d:G%d' % (r, r))
        lc = ws['B%d' % r]
        lc.value = label
        lc.font = _font(10.5, True, C_TEXT)
        lc.fill = _fill(C_PRIMARY_L)
        lc.alignment = LEFT
        vc = ws['D%d' % r]
        vc.value = value if value else '（未填写）'
        vc.font = _font(10.5, False, C_TEXT2 if not value else C_TEXT)
        vc.alignment = LEFT
        _style_range(ws, 'B%d:C%d' % (r, r),
                     StyleOpts(fill_=_fill(C_PRIMARY_L), font=None, align=None, border=BORDER))
        _style_range(ws, 'D%d:G%d' % (r, r),
                     StyleOpts(fill_=None, font=None, align=None, border=BORDER))
        ws.row_dimensions[r].height = 28

    # 报送内容概览
    ov_start = start + len(fields) + 1
    ws.merge_cells('B%d:G%d' % (ov_start, ov_start))
    oh = ws['B%d' % ov_start]
    oh.value = '二、报送内容概览'
    oh.font = _font(12, True, 'FFFFFF')
    oh.alignment = LEFT
    ov_opts = StyleOpts(fill_=_fill(C_PRIMARY), font=None, align=None, border=BORDER)
    _style_range(ws, 'B%d:G%d' % (ov_start, ov_start), ov_opts)
    ws.row_dimensions[ov_start].height = 26

    today = datetime.date.today().strftime('%Y年%m月%d日')
    overview = [
        ('报表名称', '银行业保险业人工智能应用风险分类分级监管报送矩阵'),
        ('应用总数', '%d 个' % app_count),
        ('风险维度', '业务场景重要性、应用规模、对客影响度、模型依赖度、模型复杂度（五维）'),
        ('风险等级', '高风险、中高风险、中风险、低风险（四级）'),
        ('报表生成日期', today),
        ('编制依据', '《银行业保险业人工智能应用风险分类分级》场景分类方法、风险分级方法、风险管控矩阵'),
    ]
    for i, (label, value) in enumerate(overview):
        r = ov_start + 1 + i
        ws.merge_cells('B%d:C%d' % (r, r))
        ws.merge_cells('D%d:G%d' % (r, r))
        lc = ws['B%d' % r]
        lc.value = label
        lc.font = _font(10.5, True, C_TEXT)
        lc.fill = _fill(C_PRIMARY_L)
        lc.alignment = LEFT
        vc = ws['D%d' % r]
        vc.value = value
        vc.font = _font(10.5, False, C_TEXT)
        vc.alignment = LEFT
        _style_range(ws, 'B%d:C%d' % (r, r),
                     StyleOpts(fill_=_fill(C_PRIMARY_L), font=None, align=None, border=BORDER))
        _style_range(ws, 'D%d:G%d' % (r, r),
                     StyleOpts(fill_=None, font=None, align=None, border=BORDER))
        ws.row_dimensions[r].height = 26

    # 底部说明
    note_r = ov_start + 1 + len(overview) + 1
    ws.merge_cells('B%d:G%d' % (note_r, note_r))
    n = ws['B%d' % note_r]
    n.value = '本报表由系统依据风险分级规则引擎自动生成，封面机构信息由报送机构填写，' \
              '五维打分明细与风险管控措施匹配金融监管报表模板。'
    n.font = _font(9, False, C_TEXT2)
    n.alignment = LEFT
    _style_range(ws, 'B%d:G%d' % (note_r, note_r),
                 StyleOpts(fill_=_fill(C_ALT), font=None, align=None, border=BORDER))
    ws.row_dimensions[note_r].height = 36


def _build_main_matrix(wb, apps, dims_cfg, ctrl):
    """Sheet2: 监管报送矩阵。"""
    risk_meta = dims_cfg['risk_meta']
    levels = dims_cfg['levels']

    risk_fill = {k: _fill(v['color']) for k, v in risk_meta.items()}
    risk_font_w = {k: _font(10, True, 'FFFFFF') for k in risk_meta}
    level_fill = {k: _fill(v['color']) for k, v in levels.items()}
    level_font_w = {k: _font(10, True, 'FFFFFF') for k in levels}

    ws = wb.create_sheet('监管报送矩阵')
    headers = ['序号', '应用名称', '业务场景重要性', '应用规模', '对客影响度',
               '模型依赖度', '模型复杂度', '风险等级', '风险代码', '上线前管控要求',
               '上线后管控要求', '应用来源']
    widths = [6, 20, 14, 10, 12, 12, 12, 10, 8, 60, 50, 10]
    for i, w in enumerate(widths):
        ws.column_dimensions[get_column_letter(i + 1)].width = w

    nc = len(headers)
    ws.merge_cells(start_row=1, start_column=1, end_row=1, end_column=nc)
    t = ws.cell(1, 1, '监管报送矩阵 — 人工智能应用风险分类分级')
    t.font = _font(13, True, 'FFFFFF')
    t.alignment = CENTER
    t.fill = _fill(C_PRIMARY_D)
    hdr_opts = StyleOpts(fill_=_fill(C_PRIMARY_D), font=None, align=None, border=BORDER)
    _style_range(ws, 'A1:%s1' % get_column_letter(nc), hdr_opts)
    ws.row_dimensions[1].height = 30

    for i, h in enumerate(headers):
        c = ws.cell(2, i + 1, h)
        c.font = _font(10.5, True, 'FFFFFF')
        c.fill = _fill(C_PRIMARY)
        c.alignment = CENTER
        c.border = BORDER
    ws.row_dimensions[2].height = 32
    ws.freeze_panes = 'A3'

    for idx, a in enumerate(apps):
        r = idx + 3
        lv = a['official'] or a['computed']
        m = ctrl[lv]
        pre = '\n'.join('%d. %s' % (j + 1, x) for j, x in enumerate(m['pre']))
        post = '\n'.join('%d. %s' % (j + 1, x) for j, x in enumerate(m['post']))
        row_vals = [idx + 1, a['name'], a['dims']['scenario'], a['dims']['scale'],
                    a['dims']['impact'], a['dims']['dependency'], a['dims']['complexity'],
                    lv, risk_meta[lv]['code'], pre, post,
                    '已知案例' if a['source'] == 'known' else '新增应用']
        for i, v in enumerate(row_vals):
            c = ws.cell(r, i + 1, v)
            c.border = BORDER
            c.font = _font(10)
            c.alignment = CENTER if i in (0, 2, 3, 4, 5, 6, 7, 8, 11) else LEFT
            if idx % 2 == 1:
                c.fill = _fill(C_ALT)
        # 五维等级着色
        for col_i, key in enumerate(['scenario', 'scale', 'impact', 'dependency', 'complexity'],
                                    start=3):
            cell = ws.cell(r, col_i)
            lvl = a['dims'][key]
            cell.fill = level_fill[lvl]
            cell.font = level_font_w[lvl]
        # 风险等级着色
        ws.cell(r, 8).fill = risk_fill[lv]
        ws.cell(r, 8).font = risk_font_w[lv]
        ws.cell(r, 9).fill = risk_fill[lv]
        ws.cell(r, 9).font = risk_font_w[lv]
        ws.row_dimensions[r].height = 90


def _build_detail(wb, apps, dims_cfg):
    """Sheet3: 五维打分明细。"""
    dimensions = dims_cfg['dimensions']
    dim_defs = dims_cfg['dimension_defs']
    levels = dims_cfg['levels']
    level_fill = {k: _fill(v['color']) for k, v in levels.items()}
    level_font_w = {k: _font(10, True, 'FFFFFF') for k in levels}

    ws = wb.create_sheet('五维打分明细')
    headers = ['应用名称', '风险因素', '评定等级', '等级分值', '等级名称', '定义说明']
    widths = [20, 16, 10, 10, 16, 60]
    for i, w in enumerate(widths):
        ws.column_dimensions[get_column_letter(i + 1)].width = w

    ws.merge_cells('A1:F1')
    t = ws.cell(1, 1, '五维打分明细 — 五大风险影响因素等级评估')
    t.font = _font(13, True, 'FFFFFF')
    t.alignment = CENTER
    t.fill = _fill(C_PRIMARY_D)
    _style_range(ws, 'A1:F1',
                 StyleOpts(fill_=_fill(C_PRIMARY_D), font=None, align=None, border=BORDER))
    ws.row_dimensions[1].height = 30

    for i, h in enumerate(headers):
        c = ws.cell(2, i + 1, h)
        c.font = _font(10.5, True, 'FFFFFF')
        c.fill = _fill(C_PRIMARY)
        c.alignment = CENTER
        c.border = BORDER
    ws.row_dimensions[2].height = 30
    ws.freeze_panes = 'A3'

    r = 3
    row_idx = 0
    for a in apps:
        for d in dimensions:
            lvl = a['dims'][d['key']]
            defn = next(x for x in dim_defs[d['key']] if x['lv'] == lvl)
            vals = [a['name'], d['name'], lvl, _level_num(lvl), defn['name'], defn['desc']]
            for i, v in enumerate(vals):
                c = ws.cell(r, i + 1, v)
                c.border = BORDER
                c.font = _font(10)
                c.alignment = CENTER if i in (2, 3, 4) else LEFT
                if row_idx % 2 == 1:
                    c.fill = _fill(C_ALT)
            ws.cell(r, 3).fill = level_fill[lvl]
            ws.cell(r, 3).font = level_font_w[lvl]
            ws.cell(r, 4).fill = level_fill[lvl]
            ws.cell(r, 4).font = level_font_w[lvl]
            ws.row_dimensions[r].height = 40
            r += 1
            row_idx += 1


def _build_judgment(wb, apps, dims_cfg):
    """Sheet4: 风险分级判定。"""
    risk_meta = dims_cfg['risk_meta']
    risk_fill = {k: _fill(v['color']) for k, v in risk_meta.items()}
    risk_font_w = {k: _font(10, True, 'FFFFFF') for k in risk_meta}

    ws = wb.create_sheet('风险分级判定')
    headers = ['应用名称', '风险等级',
               '高风险条件1', '高风险条件2', '中高风险条件1', '中高风险条件2',
               '中风险条件1', '中风险条件2', '低风险条件1', '低风险条件2', '最终判定']
    widths = [20, 10, 32, 30, 34, 30, 30, 30, 28, 28, 10]
    for i, w in enumerate(widths):
        ws.column_dimensions[get_column_letter(i + 1)].width = w

    ws.merge_cells('A1:K1')
    t = ws.cell(1, 1, '风险分级判定 — 四级规则判定过程')
    t.font = _font(13, True, 'FFFFFF')
    t.alignment = CENTER
    t.fill = _fill(C_PRIMARY_D)
    _style_range(ws, 'A1:K1',
                 StyleOpts(fill_=_fill(C_PRIMARY_D), font=None, align=None, border=BORDER))
    ws.row_dimensions[1].height = 30

    for i, h in enumerate(headers):
        c = ws.cell(2, i + 1, h)
        c.font = _font(10.5, True, 'FFFFFF')
        c.fill = _fill(C_PRIMARY)
        c.alignment = CENTER
        c.border = BORDER
    ws.row_dimensions[2].height = 32
    ws.freeze_panes = 'A3'

    def fmt_cond(v):
        return '满足' if v else '不满足'

    for idx, a in enumerate(apps):
        r = idx + 3
        lv = a['official'] or a['computed']
        t = eval_all_levels_local(a['dims'])
        row_vals = [a['name'], lv,
                    t[0]['d1'] + ' → ' + fmt_cond(t[0]['cond1']),
                    t[0]['d2'] + ' → ' + fmt_cond(t[0]['cond2']),
                    t[1]['d1'] + ' → ' + fmt_cond(t[1]['cond1']),
                    t[1]['d2'] + ' → ' + fmt_cond(t[1]['cond2']),
                    t[2]['d1'] + ' → ' + fmt_cond(t[2]['cond1']),
                    t[2]['d2'] + ' → ' + fmt_cond(t[2]['cond2']),
                    t[3]['d1'] + ' → ' + fmt_cond(t[3]['cond1']),
                    t[3]['d2'] + ' → ' + fmt_cond(t[3]['cond2']),
                    lv]
        for i, v in enumerate(row_vals):
            c = ws.cell(r, i + 1, v)
            c.border = BORDER
            c.font = _font(9.5)
            c.alignment = CENTER if i in (1, 10) else LEFT
            if idx % 2 == 1:
                c.fill = _fill(C_ALT)
        ws.cell(r, 2).fill = risk_fill[lv]
        ws.cell(r, 2).font = risk_font_w[lv]
        ws.cell(r, 11).fill = risk_fill[lv]
        ws.cell(r, 11).font = risk_font_w[lv]
        ws.row_dimensions[r].height = 72


def _build_control(wb, dims_cfg, ctrl):
    """Sheet5: 风险管控矩阵。"""
    risk_meta = dims_cfg['risk_meta']
    risk_fill = {k: _fill(v['color']) for k, v in risk_meta.items()}
    risk_font_w = {k: _font(10, True, 'FFFFFF') for k in risk_meta}

    ws = wb.create_sheet('风险管控矩阵')
    headers = ['风险等级', '上线前要求', '上线后要求']
    widths = [12, 75, 60]
    for i, w in enumerate(widths):
        ws.column_dimensions[get_column_letter(i + 1)].width = w

    ws.merge_cells('A1:C1')
    t = ws.cell(1, 1, '风险管控矩阵 — 四级风险等级管控要求')
    t.font = _font(13, True, 'FFFFFF')
    t.alignment = CENTER
    t.fill = _fill(C_PRIMARY_D)
    _style_range(ws, 'A1:C1',
                 StyleOpts(fill_=_fill(C_PRIMARY_D), font=None, align=None, border=BORDER))
    ws.row_dimensions[1].height = 30

    for i, h in enumerate(headers):
        c = ws.cell(2, i + 1, h)
        c.font = _font(10.5, True, 'FFFFFF')
        c.fill = _fill(C_PRIMARY)
        c.alignment = CENTER
        c.border = BORDER
    ws.row_dimensions[2].height = 30

    order = ['高风险', '中高风险', '中风险', '低风险']
    for idx, lv in enumerate(order):
        r = idx + 3
        m = ctrl[lv]
        pre = '\n'.join('%d. %s' % (j + 1, x) for j, x in enumerate(m['pre']))
        post = '\n'.join('%d. %s' % (j + 1, x) for j, x in enumerate(m['post']))
        c0 = ws.cell(r, 1, lv)
        c0.fill = risk_fill[lv]
        c0.font = risk_font_w[lv]
        c0.alignment = CENTER
        c0.border = BORDER
        c1 = ws.cell(r, 2, pre)
        c1.font = _font(10)
        c1.alignment = LEFT
        c1.border = BORDER
        c2 = ws.cell(r, 3, post)
        c2.font = _font(10)
        c2.alignment = LEFT
        c2.border = BORDER
        ws.row_dimensions[r].height = [150, 130, 80, 50][idx]


def _build_stats(wb, apps, dims_cfg, ctrl):
    """Sheet6: 风险等级统计。"""
    risk_meta = dims_cfg['risk_meta']
    risk_fill = {k: _fill(v['color']) for k, v in risk_meta.items()}
    risk_font_w = {k: _font(10, True, 'FFFFFF') for k in risk_meta}

    ws = wb.create_sheet('风险等级统计')
    headers = ['风险等级', '应用数量', '占比', '管控要点']
    widths = [14, 12, 12, 70]
    for i, w in enumerate(widths):
        ws.column_dimensions[get_column_letter(i + 1)].width = w

    ws.merge_cells('A1:D1')
    t = ws.cell(1, 1, '风险等级统计')
    t.font = _font(13, True, 'FFFFFF')
    t.alignment = CENTER
    t.fill = _fill(C_PRIMARY_D)
    _style_range(ws, 'A1:D1',
                 StyleOpts(fill_=_fill(C_PRIMARY_D), font=None, align=None, border=BORDER))
    ws.row_dimensions[1].height = 30

    for i, h in enumerate(headers):
        c = ws.cell(2, i + 1, h)
        c.font = _font(10.5, True, 'FFFFFF')
        c.fill = _fill(C_PRIMARY)
        c.alignment = CENTER
        c.border = BORDER
    ws.row_dimensions[2].height = 30

    order = ['高风险', '中高风险', '中风险', '低风险']
    counts = {lv: sum(1 for a in apps if (a['official'] or a['computed']) == lv) for lv in order}
    total = len(apps) or 1
    for idx, lv in enumerate(order):
        r = idx + 3
        pct = counts[lv] / total * 100
        vals = [lv, counts[lv], '%.1f%%' % pct, ctrl[lv]['pre'][0]]
        for i, v in enumerate(vals):
            c = ws.cell(r, i + 1, v)
            c.border = BORDER
            c.font = _font(10.5)
            c.alignment = CENTER if i in (0, 1, 2) else LEFT
        ws.cell(r, 1).fill = risk_fill[lv]
        ws.cell(r, 1).font = risk_font_w[lv]
        ws.row_dimensions[r].height = 32


# ======================= CLI 入口 =======================
def main():
    parser = argparse.ArgumentParser(description='监管报送 Excel 报表生成脚本')
    parser.add_argument('--apps', required=True, help='应用列表 JSON 文件路径')
    parser.add_argument('--cover', required=True, help='封面信息 JSON 文件路径')
    parser.add_argument('--output', default='report.xlsx', help='输出文件路径（默认 report.xlsx）')
    parser.add_argument('--dimensions', default=DEFAULT_DIMENSIONS_PATH,
                        help='dimensions.yaml 配置文件路径')
    parser.add_argument('--control-matrix', default=DEFAULT_CONTROL_MATRIX_PATH,
                        help='control_matrix.yaml 配置文件路径')
    args = parser.parse_args()

    # 加载配置
    if not os.path.exists(args.dimensions):
        logging.error(json.dumps({'error': '配置文件不存在: %s' % args.dimensions}, ensure_ascii=False))
        sys.exit(1)
    if not os.path.exists(args.control_matrix):
        logging.error(json.dumps({'error': '配置文件不存在: %s' % args.control_matrix}, ensure_ascii=False))
        sys.exit(1)
    dims_cfg = load_yaml(args.dimensions)
    ctrl = load_yaml(args.control_matrix)

    # 加载应用列表
    if not os.path.exists(args.apps):
        logging.error(json.dumps({'error': '应用列表文件不存在: %s' % args.apps}, ensure_ascii=False))
        sys.exit(1)
    with open(args.apps, 'r', encoding='utf-8') as f:
        apps_raw = json.load(f)

    # 加载封面信息
    if not os.path.exists(args.cover):
        logging.error(json.dumps({'error': '封面信息文件不存在: %s' % args.cover}, ensure_ascii=False))
        sys.exit(1)
    with open(args.cover, 'r', encoding='utf-8') as f:
        cover = json.load(f)

    # 生成报表
    wb = build_workbook(cover, apps_raw, dims_cfg, ctrl)
    output_path = os.path.abspath(args.output)
    wb.save(output_path)
    logging.info(json.dumps({'excel_path': output_path}, ensure_ascii=False))


if __name__ == '__main__':
    main()
