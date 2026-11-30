"""
Badcase 分析报告 HTML：顶部总体区 + 左侧列表 + 右侧详情。
"""

import html as html_module
import json as json_lib
import logging
import re
from datetime import datetime, timezone


logger = logging.getLogger(__name__)


def _esc(s):
    if s is None:
        return ""
    return html_module.escape(str(s), quote=False)


def _esc_attr(s):
    """用于 HTML 属性（如 title=""）。"""
    if s is None:
        return ""
    return html_module.escape(str(s), quote=True)


def markdown_to_html_basic(text):
    if not text:
        return ""
    text = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    text = re.sub(r"^### (.*?)$", r"<h3>\1</h3>", text, flags=re.MULTILINE)
    text = re.sub(r"^## (.*?)$", r"<h2>\1</h2>", text, flags=re.MULTILINE)
    text = re.sub(r"^# (.*?)$", r"<h1>\1</h1>", text, flags=re.MULTILINE)
    text = re.sub(r"\*\*(.*?)\*\*", r"<strong>\1</strong>", text)
    text = re.sub(r"\*(.*?)\*", r"<em>\1</em>", text)
    text = re.sub(r"^[-*] (.*?)$", r"<li>\1</li>", text, flags=re.MULTILINE)
    return text.replace("\n", "<br>")


def markdown_to_html_simple(text):
    """second.py 使用的轻量 md"""
    if not text:
        return ""
    h = text
    h = re.sub(r"\*\*(.+?)\*\*", r"<strong>\1</strong>", h)
    h = re.sub(r"```(.+?)```", r"<pre>\1</pre>", h, flags=re.DOTALL)
    return h.replace("\n", "<br>")


def clean_json_eval_text(text):
    if not text:
        return ""
    text = re.sub(r"```json\s*", "", text)
    text = re.sub(r"```\s*$", "", text)
    text = re.sub(r"```", "", text)
    text = text.strip()
    try:
        text = text.replace("&quot;", '"').replace("&lt;", "<").replace("&gt;", ">")
        data = json_lib.loads(text)
        formatted = [f"**{k}**: {v}" for k, v in data.items()]
        return "\n\n".join(formatted)
    except Exception:
        return text


def _flatten_eval_text_for_classify(raw):
    """原始评估字符串 + JSON 内各字段值，便于关键词判断。"""
    if raw is None:
        return ""
    t = str(raw).strip()
    if not t:
        return ""
    parts = [t]
    try:
        t2 = re.sub(r"```json\s*", "", t, flags=re.IGNORECASE)
        t2 = re.sub(r"```", "", t2).strip()
        t2 = t2.replace("&quot;", '"').replace("&lt;", "<").replace("&gt;", ">")
        data = json_lib.loads(t2)
        if isinstance(data, dict):
            for v in data.values():
                parts.append(str(v))
    except Exception as exc:  # noqa: BLE001
        logger.debug("评估文本 JSON 解析失败，按原始文本处理：%s", exc)
    return "\n".join(parts)


def classify_eval_pass_fail(raw):
    """
    根据评估结果文本粗分类：通过 / 不通过 / 未判定。
    优先识别否定，再识别肯定（避免「未通过」中含「通过」误判）。
    """
    blob = _flatten_eval_text_for_classify(raw)
    if not blob.strip():
        return "unknown"
    if blob.strip() == "评估失败" or "评估出错" in blob:
        return "unknown"
    low = blob.lower()
    if any(k in blob for k in ("不通过", "未通过", "不合格", "不符合", "未满足", "未达标", "未能通过")):
        return "fail"
    if '"pass": false' in low or '"passed": false' in low or '"通过": false' in low:
        return "fail"
    m_line = re.search(r"(结论|结果)\s*[:：]\s*(.+?)(?:\n|$)", blob)
    if m_line:
        tail = m_line.group(2).strip()
        if "不通过" in tail or tail.startswith("否"):
            return "fail"
        if "通过" in tail and "不通过" not in tail:
            return "pass"
    if any(k in blob for k in ("审核通过", "予以通过", "评估通过")):
        return "pass"
    if "通过" in blob or "合格" in blob:
        return "pass"
    if len(blob) < 500 and re.search(r"(是否通过|通过审核)\s*[:：]\s*是", blob):
        return "pass"
    if '"pass": true' in low or '"passed": true' in low:
        return "pass"
    return "unknown"


FOUR_DIM_FIELDS = (
    ("准确性", "准确性评估"),
    ("合规性", "合规性评估"),
    ("完整性", "完整性评估"),
    ("逻辑性", "逻辑性评估"),
)


def four_dim_status_cell(raw_eval):
    cat = classify_eval_pass_fail(raw_eval)
    if cat == "pass":
        cls, txt = "pass-cell", "通过"
    elif cat == "fail":
        cls, txt = "fail-cell", "不通过"
    else:
        cls, txt = "unk-cell", "未判定"
    return f'<td class="dim-status {cls}">{txt}</td>'


def format_four_dim_case_matrix_html(results, stats_headline="四维逐项一览（每行一个 Case）"):
    """表头：Case + 四维列；每行一个 Case，格内为通过/不通过/未判定。"""
    headers = "".join(f"<th>{_esc(label)}</th>" for label, _ in FOUR_DIM_FIELDS)
    head_row = f'<tr><th class="eval-matrix-case-col">Case</th>{headers}</tr>'
    ncol = 1 + len(FOUR_DIM_FIELDS)
    body_rows = []
    if not results:
        body_rows.append(f'<tr><td class="eval-matrix-case-col" colspan="{ncol}">无 Case 数据</td></tr>')
    else:
        for i, r in enumerate(results, 1):
            uid = r.get("序号", i)
            tip = f"点击查看详情 · 序号：{uid}"
            cells = "".join(four_dim_status_cell(r.get(key)) for _, key in FOUR_DIM_FIELDS)
            body_rows.append(
                f'<tr class="eval-matrix-row" data-index="{i}" onclick="showCasePanel({i})" title="{_esc_attr(tip)}">'
                f'<td class="eval-matrix-case-col">Case {i}</td>{cells}</tr>'
            )
    tbody = "\n        ".join(body_rows)
    return f"""    <div class="eval-stats-wrap">
      <div class="eval-stats-head">{_esc(stats_headline)}</div>
      <div class="eval-matrix-scroll">
        <table class="eval-matrix-table">
          <thead>{head_row}</thead>
          <tbody>
        {tbody}
          </tbody>
        </table>
      </div>
      <p class="eval-stats-note">每格为基于该 Case 对应评估文本关键词解析的「通过 / 不通过 / 未判定」，仅供参考；点击行可跳转至下方该 Case 详情。</p>
    </div>"""


SHARED_CSS = """
        * { box-sizing: border-box; }
        body {
            font-family: 'Segoe UI', 'Microsoft YaHei', Tahoma, sans-serif;
            margin: 0;
            background: #eef1f4;
            color: #222;
        }
        .report-wrap { max-width: 1800px; margin: 0 auto; padding: 16px 20px 24px; }
        .summary-pane {
            background: #fff;
            border-right: 1px solid #dde3ea;
            display: flex;
            flex-direction: column;
            max-height: calc(100vh - 90px);
            overflow-y: auto;
            padding: 16px 16px 20px;
        }
        .summary-pane h1 { margin: 0 0 8px; font-size: 22px; color: #1b5e20; border-bottom: none; }
        .summary-pane .meta { color: #666; font-size: 13px; margin-bottom: 12px; }
        .stats {
            display: flex; gap: 12px; flex-wrap: wrap;
            margin-top: 12px;
        }
        .stat-item {
            flex: 1; min-width: 120px;
            text-align: center;
            padding: 14px;
            background: #e8f5e9;
            border-radius: 8px;
        }
        .stat-number { font-size: 28px; font-weight: bold; color: #2e7d32; }
        .stat-label { font-size: 13px; color: #555; margin-top: 4px; }
        .eval-stats-wrap {
            margin-top: 16px;
            padding: 14px 16px;
            background: #f8fafc;
            border: 1px solid #dce4f0;
            border-radius: 10px;
        }
        .eval-stats-head {
            font-size: 14px;
            font-weight: 700;
            color: #0d47a1;
            margin-bottom: 10px;
        }
        .eval-matrix-scroll {
            margin-top: 4px;
            max-height: min(55vh, 520px);
            overflow: auto;
            border-radius: 8px;
            border: 1px solid #e3eaf5;
            background: #fff;
        }
        .eval-matrix-table {
            width: 100%;
            border-collapse: collapse;
            font-size: 13px;
        }
        .eval-matrix-table th, .eval-matrix-table td {
            border: 1px solid #d0dce8;
            padding: 8px 10px;
            text-align: center;
        }
        .eval-matrix-case-col {
            text-align: left !important;
            white-space: nowrap;
            font-weight: 600;
            color: #37474f;
        }
        .eval-matrix-table thead th {
            background: #e3f2fd;
            font-weight: 600;
            color: #0d47a1;
            position: sticky;
            top: 0;
            z-index: 2;
            box-shadow: 0 1px 0 #d0dce8;
        }
        .eval-matrix-row { cursor: pointer; transition: background .12s; }
        .eval-matrix-row:hover { background: #e8f5e9; }
        .eval-matrix-row.active { background: #dff3e1 !important; }
        .eval-matrix-table tbody tr:nth-child(even) { background: #fafcfc; }
        .eval-matrix-table tbody tr:nth-child(even):hover { background: #e8f5e9; }
        .dim-status.pass-cell { color: #1b5e20; font-weight: 700; }
        .dim-status.fail-cell { color: #b71c1c; font-weight: 700; }
        .dim-status.unk-cell { color: #757575; font-weight: 500; }
        .eval-stats-note {
            margin: 10px 0 0;
            font-size: 11px;
            color: #789;
            line-height: 1.4;
        }
        .overall-section {
            margin-top: 16px; padding-top: 12px; border-top: 1px solid #e0e0e0;
        }
        .overall-section h2 { font-size: 15px; margin: 0 0 8px; color: #333; }
        details.sum-details { background: #fafafa; border: 1px solid #e0e0e0; border-radius: 8px; padding: 8px 12px; }
        details.sum-details summary { cursor: pointer; font-weight: 600; color: #1565c0; }
        .sys-preview {
            white-space: pre-wrap; word-break: break-word;
            font-size: 13px; line-height: 1.5; max-height: 320px; overflow-y: auto;
            margin-top: 8px; padding: 10px; background: #fff; border-radius: 6px; border: 1px solid #eee;
        }
        .report-layout {
            display: grid;
            grid-template-columns: minmax(460px, 34%) 300px 1fr;
            align-items: stretch;
            min-height: calc(100vh - 36px);
            background: #fff;
            border-radius: 10px;
            box-shadow: 0 1px 3px rgba(0,0,0,.08);
            overflow: hidden;
        }
        .case-sidebar {
            width: auto; flex-shrink: 0;
            background: #f8faf8;
            border-right: 1px solid #dde7dd;
            display: flex;
            flex-direction: column;
            max-height: calc(100vh - 90px);
        }
        .case-sidebar-title {
            padding: 12px 14px;
            font-weight: 700;
            font-size: 14px;
            color: #1b5e20;
            border-bottom: 1px solid #dde7dd;
            background: #eef6ef;
        }
        .case-nav-scroll { overflow-y: auto; flex: 1; }
        .case-nav-item {
            display: block; width: 100%;
            text-align: left;
            padding: 10px 14px;
            border: none;
            border-bottom: 1px solid #e8ebe8;
            background: transparent;
            cursor: pointer;
            font-size: 13px;
            line-height: 1.35;
            transition: background .15s;
        }
        .case-nav-item:hover { background: #eef2ee; }
        .case-nav-item.active {
            background: #e8f5e9;
            border-left: 4px solid #4caf50;
            padding-left: 10px;
        }
        .case-nav-num { font-weight: 700; color: #2e7d32; display: block; margin-bottom: 4px; }
        .case-nav-id { font-size: 12px; color: #666; display: block; }
        .case-nav-preview {
            font-size: 12px; color: #888;
            display: block;
            margin-top: 6px;
            max-height: 2.6em;
            overflow: hidden;
        }
        .case-main {
            flex: 1;
            min-width: 0;
            overflow-y: auto;
            max-height: calc(100vh - 90px);
            border-left: 1px solid #dde7dd;
            padding: 16px 20px 24px;
        }
        .case-panel { display: none; }
        .case-panel.active { display: block; }
        .case-panel h3 {
            font-size: 15px; color: #37474f;
            margin: 18px 0 10px;
            padding-bottom: 6px;
            border-bottom: 1px solid #eceff1;
        }
        .case-panel h3:first-child { margin-top: 0; }
        .content, .param-content, .info-content {
            white-space: pre-wrap; word-wrap: break-word;
            font-family: Consolas, Monaco, monospace;
            font-size: 13px;
            background: #f9f9f9;
            padding: 10px 12px;
            border-radius: 6px;
            border: 1px solid #e0e0e0;
            max-height: 360px;
            overflow-y: auto;
        }
        .markdown-content { line-height: 1.55; white-space: normal; }
        .markdown-content li { margin-left: 1.2em; }
        .badcase-info {
            padding: 12px;
            background: #fff8e1;
            border-radius: 8px;
            border-left: 4px solid #ff9800;
            margin-bottom: 12px;
        }
        .badcase-title { font-weight: 700; color: #e65100; margin-bottom: 8px; }
        .info-item { margin-top: 10px; }
        .info-label { font-weight: 600; color: #444; margin-bottom: 4px; font-size: 13px; }
        .param-section {
            margin: 10px 0;
            padding: 12px;
            background: #f5f9fc;
            border-radius: 8px;
            border-left: 4px solid #2196f3;
        }
        .param-title { font-weight: 600; color: #1565c0; margin-bottom: 6px; font-size: 13px; }
        .evaluation-grid {
            display: grid;
            grid-template-columns: repeat(2, 1fr);
            gap: 12px;
            margin-top: 10px;
        }
        @media (max-width: 1200px) {
            .evaluation-grid { grid-template-columns: 1fr; }
            .report-layout { grid-template-columns: 1fr; min-height: auto; }
            .summary-pane, .case-sidebar, .case-main { max-height: none; }
            .summary-pane { border-right: none; border-bottom: 1px solid #dde7dd; }
            .case-sidebar { border-right: none; border-bottom: 1px solid #dde7dd; }
            .case-main { border-left: none; }
        }
        .evaluation-item { border: 1px solid #ddd; border-radius: 8px; overflow: hidden; }
        .evaluation-title { background: #2196f3; color: #fff; padding: 8px 12px; font-size: 13px; font-weight: 600; }
        .evaluation-content { padding: 12px; background: #fafafa; font-size: 13px; }
        .evaluation-prompts-grid {
            display: grid;
            grid-template-columns: repeat(2, 1fr);
            gap: 12px;
            margin-top: 10px;
        }
        .prompt-item { border: 1px solid #ddd; border-radius: 8px; overflow: hidden; }
        .prompt-title { background: #9c27b0; color: #fff; padding: 8px 12px; font-size: 12px; font-weight: 600; }
        .prompt-content {
            padding: 10px;
            background: #f3e5f5;
            white-space: pre-wrap;
            font-family: Consolas, Monaco, monospace;
            font-size: 11px;
            max-height: 380px;
            overflow-y: auto;
        }
        details { margin: 8px 0; }
        summary {
            cursor: pointer;
            padding: 8px 10px;
            background: #e3f2fd;
            border-radius: 6px;
            font-weight: 600;
            font-size: 13px;
        }
        summary:hover { background: #bbdefb; }
        .empty-hint { padding: 40px; text-align: center; color: #888; }
"""


def build_stage1_report_html(results, system_prompt, title="Badcase 分析报告"):
    total_count = len(results)
    success_count = sum(1 for r in results if r.get("优化后的输出"))
    pct = success_count / total_count * 100 if total_count else 0
    gen_time = datetime.now(timezone.utc).astimezone().strftime("%Y-%m-%d %H:%M:%S")
    sys_snip = _esc((system_prompt or "")[:3000]) + ("…" if system_prompt and len(system_prompt) > 3000 else "")
    four_stats_html = format_four_dim_case_matrix_html(results)

    nav_parts = []
    panel_parts = []

    for i, result in enumerate(results, 1):
        uid = result.get("序号", i)
        uin = result.get("用户输入") or ""
        preview = _esc(uin.replace("\n", " ")[:56])
        if len(uin) > 56:
            preview += "…"

        nav_parts.append(
            f"""<button type="button" class="case-nav-item" data-index="{i}"
onclick="showCasePanel({i})" title="{_esc_attr(uin[:200])}">
<span class="case-nav-num">Case {i}</span>
<span class="case-nav-id">序号：{_esc(uid)}</span>
<span class="case-nav-preview">{preview or "（无用户输入）"}</span>
</button>"""
        )

        params = result.get("完整参数") or {}
        acc = markdown_to_html_basic(clean_json_eval_text(result.get("准确性评估", "评估失败")))
        comp = markdown_to_html_basic(clean_json_eval_text(result.get("合规性评估", "评估失败")))
        full_m = markdown_to_html_basic(clean_json_eval_text(result.get("完整性评估", "评估失败")))
        logic = markdown_to_html_basic(clean_json_eval_text(result.get("逻辑性评估", "评估失败")))

        ap = result.get("准确性评估提示词", "")
        cp = result.get("合规性评估提示词", "")
        fp = result.get("完整性评估提示词", "")
        lp = result.get("逻辑性评估提示词", "")

        active = " active" if i == 1 else ""

        panel_parts.append(
            f"""
<div class="case-panel{active}" id="case-panel-{i}" data-index="{i}">
  <h3>📋 Badcase 原始信息</h3>
  <div class="badcase-info">
    <div class="badcase-title">📌 用户输入</div>
    <div class="info-content">{_esc(result.get("用户输入", ""))}</div>
    <div class="info-item">
      <div class="info-label">📤 原始输出</div>
      <div class="info-content">{_esc(result.get("原始输出", ""))}</div>
    </div>
    <div class="info-item">
      <div class="info-label">🔍 审核意见</div>
      <div class="info-content">{_esc(result.get("审核意见", "无"))}</div>
    </div>
    <div class="info-item">
      <div class="info-label">✅ 正确的回答备注</div>
      <div class="info-content">{_esc(result.get("正确的回答备注", "无"))}</div>
    </div>
  </div>
  <h3>📌 提取的参数</h3>
  <div class="param-section">
    <div class="param-title">⏰ startTime</div>
    <div class="param-content">{_esc(params.get("startTime", "空"))}</div>
  </div>
  <div class="param-section">
    <div class="param-title">❓ question</div>
    <div class="param-content">{_esc(params.get("question", "空"))}</div>
  </div>
  <div class="param-section">
    <div class="param-title">💬 answer</div>
    <div class="param-content">{_esc(params.get("answer", "空"))}</div>
  </div>
  <div class="param-section">
    <div class="param-title">📝 history</div>
    <div class="param-content">{_esc(params.get("history", "空"))}</div>
  </div>
  <div class="param-section">
    <div class="param-title">📚 referList</div>
    <div class="param-content">{_esc(params.get("referList", "空"))}</div>
  </div>
  <h3>💡 优化建议</h3>
  <div class="content markdown-content">{markdown_to_html_basic(result.get("优化建议", "无"))}</div>
  <h3>✨ 优化后的输出</h3>
  <div class="content">{_esc(str(result.get("优化后的输出", "")))}</div>
  <h3>🧠 思考过程</h3>
  <details><summary>点击展开思考过程</summary><div class="content">{_esc(str(result.get("优化后的思考过程", "")))}</div></details>
  <h3>📊 四维评估结果</h3>
  <div class="evaluation-grid">
    <div class="evaluation-item">
      <div class="evaluation-title">✅ 准确性</div>
      <div class="evaluation-content markdown-content">{acc}</div>
    </div>
    <div class="evaluation-item">
      <div class="evaluation-title">🔒 合规性</div>
      <div class="evaluation-content markdown-content">{comp}</div>
    </div>
    <div class="evaluation-item">
      <div class="evaluation-title">📖 完整性</div>
      <div class="evaluation-content markdown-content">{full_m}</div>
    </div>
    <div class="evaluation-item">
      <div class="evaluation-title">🔗 逻辑性</div>
      <div class="evaluation-content markdown-content">{logic}</div>
    </div>
  </div>
  <h3>📝 四维评估提示词（实际提交给大模型）</h3>
  <div class="evaluation-prompts-grid">
    <div class="prompt-item">
      <div class="prompt-title">✅ 准确性</div>
      <details><summary>展开</summary><div class="prompt-content">{markdown_to_html_basic(ap)}</div></details>
    </div>
    <div class="prompt-item">
      <div class="prompt-title">🔒 合规性</div>
      <details><summary>展开</summary><div class="prompt-content">{markdown_to_html_basic(cp)}</div></details>
    </div>
    <div class="prompt-item">
      <div class="prompt-title">📖 完整性</div>
      <details><summary>展开</summary><div class="prompt-content">{markdown_to_html_basic(fp)}</div></details>
    </div>
    <div class="prompt-item">
      <div class="prompt-title">🔗 逻辑性</div>
      <details><summary>展开</summary><div class="prompt-content">{markdown_to_html_basic(lp)}</div></details>
    </div>
  </div>
</div>"""
        )

    nav_html = "\n".join(nav_parts) if nav_parts else '<p class="empty-hint">无 Case 数据</p>'
    panels_html = "\n".join(panel_parts) if panel_parts else ""

    return f"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>{_esc(title)}</title>
<style>{SHARED_CSS}</style>
</head>
<body>
<div class="report-wrap">
  <div class="report-layout">
    <aside class="summary-pane">
      <h1>📊 {_esc(title)}</h1>
      <p class="meta">生成时间：{gen_time}</p>
      <div class="stats">
        <div class="stat-item"><div class="stat-number">{total_count}</div><div class="stat-label">总处理 Case 数</div></div>
        <div class="stat-item"><div class="stat-number">{success_count}</div><div class="stat-label">分析成功数</div></div>
        <div class="stat-item"><div class="stat-number">{pct:.1f}%</div><div class="stat-label">成功率</div></div>
      </div>
{four_stats_html}
      <div class="overall-section">
        <h2>📋 基线系统提示词（system_prompts.md）</h2>
        <details class="sum-details"><summary>点击展开 / 收拢</summary>
          <div class="sys-preview">{sys_snip}</div>
        </details>
      </div>
    </aside>
    <aside class="case-sidebar">
      <div class="case-sidebar-title">Badcase 列表</div>
      <div class="case-nav-scroll">{nav_html}</div>
    </aside>
    <main class="case-main" id="case-main-area">
      {panels_html if panels_html else '<div class="empty-hint">暂无详情</div>'}
    </main>
  </div>
</div>
<script>
function showCasePanel(ix) {{
  document.querySelectorAll('.case-panel').forEach(function(el) {{
    el.classList.toggle('active', el.dataset.index === String(ix));
  }});
  document.querySelectorAll('.case-nav-item').forEach(function(btn) {{
    btn.classList.toggle('active', btn.dataset.index === String(ix));
  }});
  document.querySelectorAll('.eval-matrix-row').forEach(function(row) {{
    row.classList.toggle('active', row.dataset.index === String(ix));
  }});
  var main = document.getElementById('case-main-area');
  if (main) main.scrollTop = 0;
}}
document.addEventListener('DOMContentLoaded', function() {{
  if (document.querySelector('.case-panel')) showCasePanel(1);
}});
</script>
</body>
</html>
"""


def build_stage2_report_html(results, system_prompt, title="Badcase 分析报告（使用新系统提示词）"):
    total_count = len(results)
    success_count = sum(1 for r in results if r.get("优化后的输出"))
    pct = success_count / total_count * 100 if total_count else 0
    gen_time = datetime.now(timezone.utc).astimezone().strftime("%Y-%m-%d %H:%M:%S")
    sys_snip = _esc((system_prompt or "")[:3000]) + ("…" if system_prompt and len(system_prompt) > 3000 else "")
    four_stats_html = format_four_dim_case_matrix_html(
        results,
        stats_headline="二阶段回测 · 四维逐项一览（每行一个 Case）",
    )

    nav_parts = []
    panel_parts = []

    for i, result in enumerate(results, 1):
        uid = result.get("序号", i)
        uin = result.get("用户输入") or ""
        preview = _esc(uin.replace("\n", " ")[:56])
        if len(uin) > 56:
            preview += "…"

        nav_parts.append(
            f"""<button type="button" class="case-nav-item" data-index="{i}"
onclick="showCasePanel({i})" title="{_esc_attr(uin[:200])}">
<span class="case-nav-num">Case {i}</span>
<span class="case-nav-id">序号：{_esc(uid)}</span>
<span class="case-nav-preview">{preview or "（无用户输入）"}</span>
</button>"""
        )

        params = result.get("完整参数") or {}
        acc = markdown_to_html_simple(clean_json_eval_text(result.get("准确性评估", "评估失败")))
        comp = markdown_to_html_simple(clean_json_eval_text(result.get("合规性评估", "评估失败")))
        full_m = markdown_to_html_simple(clean_json_eval_text(result.get("完整性评估", "评估失败")))
        logic = markdown_to_html_simple(clean_json_eval_text(result.get("逻辑性评估", "评估失败")))

        ap = result.get("准确性评估提示词", "")
        cp = result.get("合规性评估提示词", "")
        fp = result.get("完整性评估提示词", "")
        lp = result.get("逻辑性评估提示词", "")

        active = " active" if i == 1 else ""

        panel_parts.append(
            f"""
<div class="case-panel{active}" id="case-panel-{i}" data-index="{i}">
  <h3>📋 Badcase 原始信息</h3>
  <div class="param-section">
    <div class="param-title">📌 用户输入</div>
    <div class="param-content">{_esc(result.get("用户输入", "无"))}</div>
  </div>
  <div class="param-section">
    <div class="param-title">💬 原始输出</div>
    <div class="param-content">{_esc(result.get("原始输出", "无"))}</div>
  </div>
  <div class="param-section">
    <div class="param-title">🔍 审核意见</div>
    <div class="param-content">{_esc(result.get("审核意见", "无"))}</div>
  </div>
  <div class="param-section">
    <div class="param-title">✅ 正确的回答备注</div>
    <div class="param-content">{_esc(result.get("正确的回答备注", "无"))}</div>
  </div>
  <h3>📌 提取的参数</h3>
  <div class="param-section">
    <div class="param-title">⏰ startTime</div>
    <div class="param-content">{_esc(params.get("startTime", "空"))}</div>
  </div>
  <div class="param-section">
    <div class="param-title">❓ question</div>
    <div class="param-content">{_esc(params.get("question", "空"))}</div>
  </div>
  <div class="param-section">
    <div class="param-title">💬 answer</div>
    <div class="param-content">{_esc(params.get("answer", "空"))}</div>
  </div>
  <div class="param-section">
    <div class="param-title">📝 history</div>
    <div class="param-content">{_esc(params.get("history", "空"))}</div>
  </div>
  <div class="param-section">
    <div class="param-title">📚 referList</div>
    <div class="param-content">{_esc(params.get("referList", "空"))}</div>
  </div>
  <h3>✨ 使用新系统提示词的输出</h3>
  <div class="content">{_esc(str(result.get("优化后的输出", "")))}</div>
  <h3>📊 四维评估结果</h3>
  <div class="evaluation-grid">
    <div class="evaluation-item">
      <div class="evaluation-title">✅ 准确性</div>
      <div class="evaluation-content markdown-content">{acc}</div>
    </div>
    <div class="evaluation-item">
      <div class="evaluation-title">🔒 合规性</div>
      <div class="evaluation-content markdown-content">{comp}</div>
    </div>
    <div class="evaluation-item">
      <div class="evaluation-title">📖 完整性</div>
      <div class="evaluation-content markdown-content">{full_m}</div>
    </div>
    <div class="evaluation-item">
      <div class="evaluation-title">🔗 逻辑性</div>
      <div class="evaluation-content markdown-content">{logic}</div>
    </div>
  </div>
  <h3>📝 四维评估提示词</h3>
  <div class="evaluation-prompts-grid">
    <div class="prompt-item">
      <div class="prompt-title">✅ 准确性</div>
      <details><summary>展开</summary><div class="prompt-content">{markdown_to_html_simple(ap)}</div></details>
    </div>
    <div class="prompt-item">
      <div class="prompt-title">🔒 合规性</div>
      <details><summary>展开</summary><div class="prompt-content">{markdown_to_html_simple(cp)}</div></details>
    </div>
    <div class="prompt-item">
      <div class="prompt-title">📖 完整性</div>
      <details><summary>展开</summary><div class="prompt-content">{markdown_to_html_simple(fp)}</div></details>
    </div>
    <div class="prompt-item">
      <div class="prompt-title">🔗 逻辑性</div>
      <details><summary>展开</summary><div class="prompt-content">{markdown_to_html_simple(lp)}</div></details>
    </div>
  </div>
</div>"""
        )

    nav_html = "\n".join(nav_parts) if nav_parts else '<p class="empty-hint">无 Case 数据</p>'
    panels_html = "\n".join(panel_parts) if panel_parts else ""

    return f"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>{_esc(title)}</title>
<style>{SHARED_CSS}</style>
</head>
<body>
<div class="report-wrap">
  <div class="report-layout">
    <aside class="summary-pane">
      <h1>📊 {_esc(title)}</h1>
      <p class="meta">生成时间：{gen_time}</p>
      <div class="stats">
        <div class="stat-item"><div class="stat-number">{total_count}</div><div class="stat-label">总处理 Case 数</div></div>
        <div class="stat-item"><div class="stat-number">{success_count}</div><div class="stat-label">分析成功数</div></div>
        <div class="stat-item"><div class="stat-number">{pct:.1f}%</div><div class="stat-label">成功率</div></div>
      </div>
{four_stats_html}
      <div class="overall-section">
        <h2>📋 新系统提示词（本任务综合结果）</h2>
        <details class="sum-details"><summary>点击展开 / 收拢</summary>
          <div class="sys-preview">{sys_snip}</div>
        </details>
      </div>
    </aside>
    <aside class="case-sidebar">
      <div class="case-sidebar-title">Badcase 列表</div>
      <div class="case-nav-scroll">{nav_html}</div>
    </aside>
    <main class="case-main" id="case-main-area">
      {panels_html if panels_html else '<div class="empty-hint">暂无详情</div>'}
    </main>
  </div>
</div>
<script>
function showCasePanel(ix) {{
  document.querySelectorAll('.case-panel').forEach(function(el) {{
    el.classList.toggle('active', el.dataset.index === String(ix));
  }});
  document.querySelectorAll('.case-nav-item').forEach(function(btn) {{
    btn.classList.toggle('active', btn.dataset.index === String(ix));
  }});
  document.querySelectorAll('.eval-matrix-row').forEach(function(row) {{
    row.classList.toggle('active', row.dataset.index === String(ix));
  }});
  var main = document.getElementById('case-main-area');
  if (main) main.scrollTop = 0;
}}
document.addEventListener('DOMContentLoaded', function() {{
  if (document.querySelector('.case-panel')) showCasePanel(1);
}});
</script>
</body>
</html>
"""


def _rate_percent(v):
    return f"{float(v) * 100:.1f}%"


def _status_chip(raw_eval):
    cat = classify_eval_pass_fail(raw_eval)
    if cat == "pass":
        return '<span class="chip chip-pass">通过</span>'
    if cat == "fail":
        return '<span class="chip chip-fail">不通过</span>'
    return '<span class="chip chip-unknown">未判定</span>'


def _build_compare_matrix_rows(base_results, final_results):
    rows = []
    for i, b in enumerate(base_results, 1):
        f = final_results[i - 1] if i - 1 < len(final_results) else {}
        cells = []
        for _, key in FOUR_DIM_FIELDS:
            cells.append(f"<td>{_status_chip(b.get(key))}<span class='sep'>→</span>{_status_chip(f.get(key))}</td>")
        rows.append(
            f"<tr class='compare-row' data-index='{i}' onclick='showCase({i})'>"
            f"<td class='sticky-col'>Case {i}</td>{''.join(cells)}</tr>"
        )
    return "\n".join(rows)


def _build_iteration_rows(results):
    rows = []
    for i, r in enumerate(results, 1):
        cells = "".join(f"<td>{_status_chip(r.get(key))}</td>" for _, key in FOUR_DIM_FIELDS)
        rows.append(
            f"<tr class='iter-row' data-index='{i}' onclick='showCase({i})'>"
            f"<td class='sticky-col'>Case {i}</td>{cells}</tr>"
        )
    return "\n".join(rows)


def _render_param_sections(result):
    params = result.get("完整参数") or {}
    return (
        f'<div class="param-section"><div class="param-title">⏰ startTime</div>'
        f'<div class="param-content">{_esc(params.get("startTime", "空"))}</div></div>'
        f'<div class="param-section"><div class="param-title">❓ question</div>'
        f'<div class="param-content">{_esc(params.get("question", "空"))}</div></div>'
        f'<div class="param-section"><div class="param-title">💬 answer</div>'
        f'<div class="param-content">{_esc(params.get("answer", "空"))}</div></div>'
        f'<div class="param-section"><div class="param-title">📝 history</div>'
        f'<div class="param-content">{_esc(params.get("history", "空"))}</div></div>'
        f'<div class="param-section"><div class="param-title">📚 referList</div>'
        f'<div class="param-content">{_esc(params.get("referList", "空"))}</div></div>'
    )


def _render_eval_grid(result):
    acc = markdown_to_html_basic(clean_json_eval_text(result.get("准确性评估", "评估失败")))
    comp = markdown_to_html_basic(clean_json_eval_text(result.get("合规性评估", "评估失败")))
    full_m = markdown_to_html_basic(clean_json_eval_text(result.get("完整性评估", "评估失败")))
    logic = markdown_to_html_basic(clean_json_eval_text(result.get("逻辑性评估", "评估失败")))
    return f"""
<div class="evaluation-grid">
  <div class="evaluation-item"><div class="evaluation-title">✅ 准确性</div><div class="evaluation-content markdown-content">{acc}</div></div>
  <div class="evaluation-item"><div class="evaluation-title">🔒 合规性</div><div class="evaluation-content markdown-content">{comp}</div></div>
  <div class="evaluation-item"><div class="evaluation-title">📖 完整性</div><div class="evaluation-content markdown-content">{full_m}</div></div>
  <div class="evaluation-item"><div class="evaluation-title">🔗 逻辑性</div><div class="evaluation-content markdown-content">{logic}</div></div>
</div>"""


def _render_eval_prompts_grid(result, prompt_title="📝 四维评估提示词"):
    ap = markdown_to_html_basic(result.get("准确性评估提示词", ""))
    cp = markdown_to_html_basic(result.get("合规性评估提示词", ""))
    fp = markdown_to_html_basic(result.get("完整性评估提示词", ""))
    lp = markdown_to_html_basic(result.get("逻辑性评估提示词", ""))
    return f"""
<h4>{prompt_title}</h4>
<div class="evaluation-prompts-grid">
  <div class="prompt-item"><div class="prompt-title">✅ 准确性</div><details><summary>展开</summary><div class="prompt-content">{ap}</div></details></div>
  <div class="prompt-item"><div class="prompt-title">🔒 合规性</div><details><summary>展开</summary><div class="prompt-content">{cp}</div></details></div>
  <div class="prompt-item"><div class="prompt-title">📖 完整性</div><details><summary>展开</summary><div class="prompt-content">{fp}</div></details></div>
  <div class="prompt-item"><div class="prompt-title">🔗 逻辑性</div><details><summary>展开</summary><div class="prompt-content">{lp}</div></details></div>
</div>"""


def _render_stage_block(title, result, show_suggestion=False, show_reasoning=False):
    suggestion_html = ""
    if show_suggestion:
        suggestion_html = f"""
<h4>💡 优化建议</h4>
<div class="content markdown-content">{markdown_to_html_basic(result.get("优化建议", "无"))}</div>"""
    reasoning_html = ""
    if show_reasoning:
        reasoning_html = f"""
<h4>🧠 思考过程</h4>
<details><summary>点击展开思考过程</summary><div class="content">{_esc(str(result.get("优化后的思考过程", "")))}</div></details>"""
    return f"""
<section class="stage-block">
  <h3>{_esc(title)}</h3>
  {suggestion_html}
  <h4>✨ 优化后的输出</h4>
  <div class="content">{_esc(str(result.get("优化后的输出", "")))}</div>
  {reasoning_html}
  <h4>📊 四维评估结果</h4>
  {_render_eval_grid(result)}
  {_render_eval_prompts_grid(result)}
</section>"""


def build_combined_iterative_report_html(report_data):
    baseline = report_data.get("baseline") or {}
    final = report_data.get("final") or {}
    iterations = report_data.get("iterations") or []
    base_results = baseline.get("results") or []
    final_results = final.get("results") or base_results
    total = len(base_results)
    success_count = sum(1 for r in final_results if r.get("优化后的输出"))
    success_rate = (success_count / total * 100) if total else 0
    threshold = float(report_data.get("threshold", 0.9))
    accepted_iter = report_data.get("accepted_iteration")
    terminated_reason = report_data.get("terminated_reason", "")
    generated_at = _esc(
        report_data.get(
            "generated_at",
            datetime.now(timezone.utc).astimezone().strftime("%Y-%m-%d %H:%M:%S"),
        )
    )

    nav_parts = []
    panel_parts = []
    for i, b in enumerate(base_results, 1):
        uin = b.get("用户输入") or ""
        nav_parts.append(
            f"""<button class="case-nav-item" data-index="{i}" onclick="showCase({i})">
<span class="case-nav-num">Case {i}</span>
<span class="case-nav-preview">{_esc(uin.replace(chr(10), ' ')[:60])}</span>
</button>"""
        )
        f = final_results[i - 1] if i - 1 < len(final_results) else {}

        iter_blocks = []
        for it in iterations:
            ir = (it.get("results") or [])
            rr = ir[i - 1] if i - 1 < len(ir) else {}
            iter_blocks.append(
                f"""<div class="tab-panel iter-tab-panel" data-tab="iter-{it.get('index')}">
  {_render_stage_block(f'迭代 {it.get("index")} 业务结果（新提示词）', rr, show_suggestion=False, show_reasoning=False)}
  <details><summary>查看该轮提示词</summary><pre>{_esc(it.get('prompt', ''))}</pre></details>
</div>"""
            )
        common_params_result = b if (b.get("完整参数") or {}) else f
        panel_parts.append(
            f"""<div class="case-panel" data-index="{i}">
  <h3>📋 Case {i} 原始信息</h3>
  <div class="badcase-info">
    <div class="badcase-title">📌 用户输入</div>
    <div class="info-content">{_esc(b.get('用户输入', ''))}</div>
    <div class="info-item">
      <div class="info-label">💬 原始输出</div>
      <div class="info-content">{_esc(b.get('原始输出', ''))}</div>
    </div>
    <div class="info-item">
      <div class="info-label">🔍 审核意见</div>
      <div class="info-content">{_esc(b.get('审核意见', ''))}</div>
    </div>
    <div class="info-item">
      <div class="info-label">✅ 正确的回答备注</div>
      <div class="info-content">{_esc(b.get('正确的回答备注', '无'))}</div>
    </div>
  </div>
  <h3>📌 提取的参数</h3>
  {_render_param_sections(common_params_result)}
  <div class="tab-panel" data-tab="compare">
    {_render_stage_block("阶段一（老提示词）业务结果", b, show_suggestion=True, show_reasoning=True)}
    {_render_stage_block("最终达标版本（新提示词）业务结果", f, show_suggestion=False, show_reasoning=False)}
  </div>
  {''.join(iter_blocks)}
</div>"""
        )

    compare_rows = _build_compare_matrix_rows(base_results, final_results)
    iter_tab_btns = []
    iter_tab_contents = []
    top_tab_contents = []

    compare_prompt_html = f"""
<div class="prompt-compare-grid">
  <div class="prompt-compare-item">
    <div class="prompt-compare-title">🆕 最终系统提示词（达标版本）</div>
    <details><summary>点击展开 / 收拢</summary><pre>{_esc(final.get("prompt", ""))}</pre></details>
  </div>
</div>"""
    for it in iterations:
        idx = it.get("index")
        stats = it.get("stats") or {}
        iter_tab_btns.append(
            f'<button class="tab-btn" data-tab="iter-{idx}" '
            f'onclick="switchTab(\'iter-{idx}\')">迭代 {idx}</button>'
        )
        stat_parts = []
        for dim, _ in FOUR_DIM_FIELDS:
            s = stats.get(dim) or {}
            stat_parts.append(f"<span>{_esc(dim)} {_rate_percent(s.get('rate', 0))}</span>")
        iter_tab_contents.append(
            f"""<div class="tab-panel left-tab-panel" data-tab="iter-{idx}">
  <div class="left-subhead">迭代 {idx}（{'达标' if it.get('accepted') else '未达标'}）</div>
  <div class="rate-row">{' '.join(stat_parts)}</div>
  <div class="matrix-wrap"><table class="matrix">
    <thead><tr><th class="sticky-col">Case</th>
    {''.join(f'<th>{_esc(d)}</th>' for d, _ in FOUR_DIM_FIELDS)}</tr></thead>
    <tbody>{_build_iteration_rows(it.get('results') or [])}</tbody>
  </table></div>
</div>"""
        )

    baseline_stats = baseline.get("stats") or {}
    final_stats = final.get("stats") or {}
    summary_rows = []
    for dim, _ in FOUR_DIM_FIELDS:
        bs = baseline_stats.get(dim) or {}
        fs = final_stats.get(dim) or {}
        summary_rows.append(
            f"<tr><th>{_esc(dim)}</th>"
            f"<td>{_rate_percent(bs.get('rate', 0))}</td>"
            f"<td>{_rate_percent(fs.get('rate', 0))}</td></tr>"
        )

    top_tab_contents.append(
        f"""<div class="tab-panel top-tab-panel active" data-tab="compare">
  <div class="right-top-title">当前展示：最终版本（主对比使用）</div>
  <div class="stats">
    <div class="stat"><div class="n">{total}</div><div class="l">总处理 Case 数</div></div>
    <div class="stat"><div class="n">{success_count}</div><div class="l">最终版分析成功数</div></div>
    <div class="stat"><div class="n">{success_rate:.1f}%</div><div class="l">最终版成功率</div></div>
  </div>
  <div class="prompt-wrap">
    {compare_prompt_html}
  </div>
</div>"""
    )

    for it in iterations:
        ir = it.get("results") or []
        ok = sum(1 for r in ir if r.get("优化后的输出"))
        rate = (ok / len(ir) * 100) if ir else 0
        top_tab_contents.append(
            f"""<div class="tab-panel top-tab-panel" data-tab="iter-{it.get('index')}">
  <div class="right-top-title">当前展示：迭代 {it.get('index')}（{'达标' if it.get('accepted') else '未达标'}）</div>
  <div class="stats">
    <div class="stat"><div class="n">{len(ir)}</div><div class="l">总处理 Case 数</div></div>
    <div class="stat"><div class="n">{ok}</div><div class="l">分析成功数</div></div>
    <div class="stat"><div class="n">{rate:.1f}%</div><div class="l">成功率</div></div>
  </div>
  <div class="prompt-wrap">
    <div class="prompt-compare-item">
      <div class="prompt-compare-title">🆕 迭代 {it.get('index')} 系统提示词</div>
      <details><summary>点击展开 / 收拢</summary><pre>{_esc(it.get('prompt', ''))}</pre></details>
    </div>
  </div>
</div>"""
        )

    return f"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>Badcase 迭代总报告</title>
<style>
* {{ box-sizing: border-box; }}
body {{ margin: 0; font-family: 'Segoe UI', 'Microsoft YaHei', sans-serif; background:#eef1f4; color:#1f2d3d; }}
.wrap {{ max-width: 1900px; margin: 0 auto; padding: 12px; }}
.layout {{ display:grid; grid-template-columns:minmax(560px,36%) 1fr; min-height: calc(100vh - 24px); background:#fff; border-radius:10px; overflow:hidden; box-shadow:0 2px 8px rgba(0,0,0,.08); }}
.left,.right-main {{ overflow:auto; max-height: calc(100vh - 24px); }}
.left {{ border-right:1px solid #dde3ea; padding:14px; }}
.right-main {{ padding:12px; display:flex; flex-direction:column; gap:10px; }}
.right-top {{ background:#fff; border:1px solid #dde3ea; border-radius:8px; padding:10px; }}
.prompt-wrap {{ margin-top:10px; border:1px solid #dde3ea; border-radius:8px; padding:8px; background:#fafcff; }}
.prompt-compare-grid {{ display:grid; grid-template-columns:1fr; gap:8px; }}
.prompt-compare-item {{ border:1px solid #e1e7f0; border-radius:8px; background:#fff; padding:8px; }}
.prompt-compare-title {{ font-size:13px; font-weight:700; color:#1b5e20; margin-bottom:4px; }}
.legacy-prompt-wrap {{ margin-top:10px; border:1px solid #d9e3ee; border-radius:8px; background:#fff; padding:8px; }}
.legacy-prompt-wrap summary {{ cursor:pointer; font-weight:700; color:#1565c0; }}
.right-bottom {{ display:grid; grid-template-columns:280px 1fr; gap:0; min-height:0; flex:1; border:1px solid #dde3ea; border-radius:8px; overflow:hidden; }}
.mid {{ border-right:1px solid #dde3ea; background:#f8faf8; overflow:auto; }}
.right {{ padding:12px 14px; overflow:auto; }}
h1 {{ margin:0 0 6px; color:#1b5e20; font-size:22px; }}
.meta {{ color:#666; font-size:12px; margin-bottom:10px; }}
.stats {{ display:flex; gap:8px; }}
.stat {{ flex:1; background:#e8f5e9; border-radius:8px; text-align:center; padding:8px; }}
.stat .n {{ font-size:24px; font-weight:700; color:#2e7d32; }}
.stat .l {{ font-size:12px; color:#555; }}
.right-top-title {{ font-size:13px; font-weight:700; color:#0d47a1; margin:2px 0 8px; }}
.state-line {{ margin:10px 0; padding:8px; border-radius:8px; background:{'#e8f5e9' if accepted_iter else '#fff3e0'}; color:{'#1b5e20' if accepted_iter else '#e65100'}; font-size:13px; font-weight:600; }}
.tabs {{ display:flex; gap:8px; flex-wrap:wrap; margin:10px 0; }}
.tab-btn {{ border:1px solid #cfd8dc; background:#fff; border-radius:16px; padding:5px 12px; cursor:pointer; font-size:12px; }}
.tab-btn.active {{ background:#1976d2; color:#fff; border-color:#1976d2; }}
.tab-panel {{ display:none; }}
.tab-panel.active {{ display:block; }}
.left-subhead {{ font-size:13px; font-weight:700; color:#0d47a1; margin-bottom:8px; }}
.rate-row {{ display:flex; flex-wrap:wrap; gap:8px; font-size:12px; color:#455a64; margin-bottom:8px; }}
.matrix-wrap {{ border:1px solid #d9e3ee; border-radius:8px; overflow:auto; max-height:52vh; background:#fff; }}
.matrix {{ width:100%; border-collapse:collapse; font-size:12px; }}
.matrix th,.matrix td {{ border:1px solid #d9e3ee; padding:6px 8px; text-align:center; }}
.matrix thead th {{ background:#e3f2fd; position:sticky; top:0; z-index:1; }}
.sticky-col {{ text-align:left !important; white-space:nowrap; font-weight:700; }}
.compare-row,.iter-row {{ cursor:pointer; }}
.compare-row.active,.iter-row.active {{ background:#dff3e1; }}
.chip {{ display:inline-block; border-radius:10px; padding:2px 8px; font-size:11px; font-weight:700; }}
.chip-pass {{ background:#e8f5e9; color:#1b5e20; }}
.chip-fail {{ background:#ffebee; color:#b71c1c; }}
.chip-unknown {{ background:#eeeeee; color:#616161; }}
.sep {{ color:#9e9e9e; margin:0 4px; }}
.mid-title {{ padding:12px 12px 8px; font-weight:700; color:#1b5e20; border-bottom:1px solid #dde7dd; }}
.case-nav-item {{ width:100%; border:none; border-bottom:1px solid #e8ebe8; text-align:left; background:transparent; padding:10px 12px; cursor:pointer; }}
.case-nav-item.active {{ background:#e8f5e9; border-left:4px solid #4caf50; padding-left:8px; }}
.case-nav-num {{ display:block; font-weight:700; color:#2e7d32; }}
.case-nav-preview {{ font-size:12px; color:#607d8b; }}
.case-panel {{ display:none; }}
.case-panel.active {{ display:block; }}
.kv {{ margin:10px 0; }}
pre {{ margin:6px 0 0; padding:10px; background:#f9f9f9; border:1px solid #e0e0e0; border-radius:6px; white-space:pre-wrap; word-break:break-word; font-size:12px; max-height:220px; overflow:auto; }}
.mini-table {{ width:100%; border-collapse:collapse; font-size:12px; margin-top:8px; }}
.mini-table th,.mini-table td {{ border:1px solid #dde3ea; padding:6px 8px; text-align:left; }}
.iter-box-head {{ font-weight:700; color:#37474f; margin-top:10px; }}
.stage-block {{ margin-top: 10px; padding: 12px; background: #f9fbff; border: 1px solid #dce5ef; border-radius: 8px; }}
.stage-block h3 {{ margin: 0 0 8px; font-size: 15px; color: #1b5e20; }}
.stage-block h4 {{ margin: 12px 0 6px; font-size: 14px; color: #37474f; }}
.content, .param-content, .info-content {{
  white-space: pre-wrap; word-wrap: break-word;
  font-family: Consolas, Monaco, monospace; font-size: 12px;
  background: #fff; padding: 10px; border-radius: 6px; border: 1px solid #e0e0e0;
  max-height: 220px; overflow-y: auto;
}}
.badcase-info {{ padding: 12px; background: #fff8e1; border-radius: 8px; border-left: 4px solid #ff9800; }}
.badcase-title {{ font-weight: 700; color: #e65100; margin-bottom: 8px; }}
.info-item {{ margin-top: 8px; }}
.info-label {{ font-weight: 600; color: #444; margin-bottom: 4px; font-size: 12px; }}
.param-section {{ margin: 8px 0; padding: 10px; background: #f5f9fc; border-radius: 8px; border-left: 3px solid #2196f3; }}
.param-title {{ font-weight: 600; color: #1565c0; margin-bottom: 4px; font-size: 12px; }}
.evaluation-grid {{ display: grid; grid-template-columns: repeat(2, 1fr); gap: 10px; margin-top: 8px; }}
.evaluation-item {{ border: 1px solid #ddd; border-radius: 8px; overflow: hidden; }}
.evaluation-title {{ background: #2196f3; color: #fff; padding: 6px 10px; font-size: 12px; font-weight: 600; }}
.evaluation-content {{ padding: 10px; background: #fafafa; font-size: 12px; max-height: 220px; overflow-y:auto; }}
.evaluation-prompts-grid {{ display: grid; grid-template-columns: repeat(2, 1fr); gap: 10px; margin-top: 8px; }}
.prompt-item {{ border: 1px solid #ddd; border-radius: 8px; overflow: hidden; }}
.prompt-title {{ background: #9c27b0; color: #fff; padding: 6px 10px; font-size: 12px; font-weight: 600; }}
.prompt-content {{ padding: 10px; background: #f3e5f5; white-space: pre-wrap; font-family: Consolas, Monaco, monospace; font-size: 11px; max-height: 280px; overflow-y: auto; }}
.markdown-content {{ line-height: 1.5; white-space: normal; }}
.markdown-content li {{ margin-left: 1.2em; }}
@media (max-width: 1260px) {{
  .layout {{ grid-template-columns:1fr; min-height:auto; }}
  .left,.right-main,.mid,.right {{ max-height:none; }}
  .right-bottom {{ grid-template-columns:1fr; }}
  .evaluation-grid, .evaluation-prompts-grid {{ grid-template-columns: 1fr; }}
}}
</style>
</head>
<body>
<div class="wrap">
  <div class="layout">
    <aside class="left">
      <h1>📊 Badcase 迭代总报告</h1>
      <div class="meta">生成时间：{generated_at}</div>
      <div class="stats">
        <div class="stat"><div class="n">{total}</div><div class="l">总处理 Case 数</div></div>
        <div class="stat"><div class="n">{len(iterations)}</div><div class="l">已执行迭代轮次</div></div>
        <div class="stat"><div class="n">{int(report_data.get('max_iterations', 5))}</div><div class="l">最大迭代轮次</div></div>
      </div>
      <div class="state-line">{'已达标结束（迭代 ' + str(accepted_iter) + '）' if accepted_iter else '未达标终止（达到最大迭代轮次）'}，阈值：{threshold:.0%}{'，原因：' + _esc(terminated_reason) if terminated_reason else ''}</div>

      <div class="tabs">
        <button class="tab-btn active" data-tab="compare" onclick="switchTab('compare')">最终对比</button>
        {''.join(iter_tab_btns)}
      </div>

      <div class="tab-panel left-tab-panel active" data-tab="compare">
        <div class="left-subhead">老提示词 vs 最终新提示词（仅最终达标版参与主对比）</div>
        <table class="mini-table">
          <thead><tr><th>维度</th><th>老提示词通过率</th><th>最终新提示词通过率</th></tr></thead>
          <tbody>{''.join(summary_rows)}</tbody>
        </table>
        <div class="matrix-wrap" style="margin-top:8px;">
          <table class="matrix">
            <thead><tr><th class="sticky-col">Case</th>{''.join(f'<th>{_esc(d)}</th>' for d, _ in FOUR_DIM_FIELDS)}</tr></thead>
            <tbody>{compare_rows}</tbody>
          </table>
        </div>
        <div class="legacy-prompt-wrap">
          <details>
            <summary>📋 旧系统提示词（点击展开 / 收拢）</summary>
            <pre>{_esc(baseline.get("prompt", ""))}</pre>
          </details>
        </div>
      </div>

      {''.join(iter_tab_contents)}
    </aside>

    <section class="right-main">
      <div class="right-top">
        {''.join(top_tab_contents)}
      </div>
      <div class="right-bottom">
        <aside class="mid">
          <div class="mid-title">Badcase 列表</div>
          {''.join(nav_parts) if nav_parts else '<p style="padding:12px;color:#888;">无 Case 数据</p>'}
        </aside>
        <main class="right" id="case-main-area">
          {''.join(panel_parts) if panel_parts else '<div class="empty-hint">暂无详情</div>'}
        </main>
      </div>
    </section>
  </div>
</div>
<script>
var activeTab = 'compare';
function switchTab(tab) {{
  activeTab = tab;
  document.querySelectorAll('.tab-btn').forEach(function(btn) {{
    btn.classList.toggle('active', btn.dataset.tab === tab);
  }});
  document.querySelectorAll('.left-tab-panel, .iter-tab-panel, .tab-panel').forEach(function(p) {{
    if (!p.dataset.tab) return;
    p.classList.toggle('active', p.dataset.tab === tab);
  }});
  var activeCase = document.querySelector('.case-panel.active');
  if (activeCase) {{
    showCase(Number(activeCase.dataset.index || '1'));
  }}
}}
function showCase(ix) {{
  document.querySelectorAll('.case-panel').forEach(function(el) {{
    el.classList.toggle('active', el.dataset.index === String(ix));
  }});
  document.querySelectorAll('.case-nav-item').forEach(function(btn) {{
    btn.classList.toggle('active', btn.dataset.index === String(ix));
  }});
  document.querySelectorAll('.compare-row, .iter-row').forEach(function(row) {{
    row.classList.remove('active');
  }});
  var rowSel = activeTab === 'compare' ? '.compare-row' : '.iter-row';
  document.querySelectorAll(rowSel).forEach(function(row) {{
    if (row.dataset.index === String(ix)) row.classList.add('active');
  }});
  document.querySelectorAll('.case-panel .tab-panel').forEach(function(p) {{
    if (!p.dataset.tab) return;
    p.classList.toggle('active', p.dataset.tab === activeTab);
  }});
  var main = document.getElementById('case-main-area');
  if (main) main.scrollTop = 0;
}}
document.addEventListener('DOMContentLoaded', function() {{
  switchTab('compare');
  if (document.querySelector('.case-panel')) showCase(1);
}});
</script>
</body>
</html>"""
