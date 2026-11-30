"""报告导出工具 —— 支持 Markdown / HTML / PDF / DOCX"""
import re
import io
import logging
from typing import Tuple

logger = logging.getLogger(__name__)


_HTML_TEMPLATE = '''<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>{title}</title>
<style>
body {{
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "Helvetica Neue", Arial, sans-serif;
    line-height: 1.8;
    color: #1e293b;
    max-width: 800px;
    margin: 40px auto;
    padding: 0 24px;
    background: #fff;
}}
h1 {{
    font-size: 28px;
    font-weight: 700;
    margin: 32px 0 16px;
    padding-bottom: 10px;
    border-bottom: 2px solid #e2e8f0;
    color: #0f172a;
}}
h2 {{
    font-size: 22px;
    font-weight: 700;
    margin: 28px 0 12px;
    padding-bottom: 8px;
    border-bottom: 1px solid #e2e8f0;
    color: #1e293b;
}}
h3 {{
    font-size: 17px;
    font-weight: 700;
    margin: 20px 0 8px;
    color: #334155;
}}
p {{
    margin-bottom: 12px;
}}
blockquote {{
    background: #f8fafc;
    border-left: 3px solid #cbd5e1;
    margin: 12px 0;
    padding: 10px 16px;
    border-radius: 0 6px 6px 0;
    color: #475569;
}}
ul, ol {{
    margin: 8px 0 12px 20px;
    padding: 0;
}}
li {{
    margin-bottom: 4px;
}}
a {{
    color: #1570EF;
    text-decoration: none;
}}
a:hover {{
    text-decoration: underline;
}}
table {{
    width: 100%;
    border-collapse: collapse;
    margin: 12px 0;
    font-size: 14px;
}}
th, td {{
    border: 1px solid #e2e8f0;
    padding: 8px 12px;
    text-align: left;
}}
th {{
    background: #f8fafc;
    font-weight: 600;
}}
hr {{
    border: none;
    border-top: 1px solid #e2e8f0;
    margin: 24px 0;
}}
code {{
    background: #f1f5f9;
    padding: 2px 6px;
    border-radius: 4px;
    font-size: 13px;
    font-family: "SF Mono", monospace;
}}
pre {{
    background: #1e293b;
    color: #e2e8f0;
    padding: 16px;
    border-radius: 8px;
    overflow-x: auto;
    font-size: 13px;
    line-height: 1.5;
}}
pre code {{
    background: transparent;
    padding: 0;
    color: inherit;
}}
.summary {{
    background: linear-gradient(135deg, #eff6ff 0%, #f0f9ff 100%);
    border-left: 4px solid #1570EF;
    border-radius: 8px;
    padding: 16px 20px;
    margin: 20px 0;
}}
.summary-label {{
    font-size: 12px;
    font-weight: 700;
    color: #1570EF;
    text-transform: uppercase;
    letter-spacing: 0.5px;
    margin-bottom: 6px;
}}
.meta {{
    font-size: 13px;
    color: #64748b;
    margin-bottom: 24px;
}}
.reference {{
    font-size: 13px;
    color: #475569;
    margin: 4px 0;
}}
</style>
</head>
<body>
{body}
</body>
</html>'''


MAX_FILE_BASE_LENGTH = 32


def _safe_filename(name: str) -> str:
    """将报告标题清理为简洁、合法的文件名主体。"""
    cleaned = re.sub(r'^[#\s]+', '', str(name or '').strip())
    cleaned = re.sub(r'[<>:"/\\|?*]', '_', cleaned)
    cleaned = re.sub(r'\s+', ' ', cleaned).strip(' .')
    cleaned = cleaned.strip('“”"\'《》')
    cleaned = re.sub(
        r'(?:深度研究报告|深度分析报告|研究报告|分析报告)$',
        '',
        cleaned,
    ).rstrip(' _-.')
    cleaned = cleaned[:MAX_FILE_BASE_LENGTH].rstrip(' _-.')
    return cleaned or '研究报告'


def _report_file_base(report: dict) -> str:
    """优先使用 LLM 报告标题命名，旧任务缺失时回退原主题。"""
    return _safe_filename(report.get('title') or report.get('topic') or '研究报告')


def _has_markdown_h1(content: str) -> bool:
    """判断正文是否已经包含一级标题，避免导出时重复添加。"""
    return bool(
        re.search(r'^#\s+.+$', content, re.MULTILINE)
        or re.search(r'^.+\n=+\s*$', content, re.MULTILINE)
    )


def _has_markdown_section(content: str, section_title: str) -> bool:
    """检测指定章节标题，兼容标题级别、编号和加粗格式。"""
    pattern = (
        r'^\s*#{1,6}\s+'
        r'(?:(?:\d+|[一二三四五六七八九十]+)[.、]\s*)?'
        r'(?:\*\*)?'
        + re.escape(section_title)
        + r'(?:\*\*)?\s*$'
    )
    return bool(re.search(pattern, content or '', re.MULTILINE))


def export_md(report: dict) -> Tuple[str, str]:
    """导出 Markdown 格式

    Returns: (content, filename)
    """
    content = report.get('content') or ''
    filename = f"{_report_file_base(report)}_研究报告.md"
    return content, filename


def export_html(report: dict) -> Tuple[str, str]:
    """导出 HTML 格式（内联 CSS）

    Returns: (content, filename)
    """
    import markdown as md_lib

    topic = report.get('topic', '研究报告')
    title = report.get('title', f'{topic} 研究报告')
    md_content = report.get('content') or ''

    # Markdown -> HTML body
    html_body = md_lib.markdown(
        md_content,
        extensions=['tables', 'fenced_code', 'nl2br'],
    )

    # 正文没有 H1 时才补充标题，兼容前端已清洗的 Markdown
    body_parts = [] if _has_markdown_h1(md_content) else [f'<h1>{title}</h1>']

    # 元信息
    total = report.get('total_nodes', 0)
    conclusive = report.get('conclusive_count', 0)
    inconclusive = report.get('inconclusive_count', 0)
    body_parts.append(
        f'<div class="meta">研究节点：{total} 个 | '
        f'结论明确：{conclusive} 个 | '
        f'待完善：{inconclusive} 个</div>'
    )

    # 正文优先，独立字段仅在缺少对应章节时兜底
    summary = report.get('summary', '')
    if summary and not _has_markdown_section(md_content, '研究摘要'):
        body_parts.append(
            f'<div class="summary">'
            f'<div class="summary-label">研究摘要</div>'
            f'<div>{summary}</div></div>'
        )

    findings = report.get('key_findings', [])
    if findings and not _has_markdown_section(md_content, '核心发现'):
        body_parts.append('<h2>核心发现</h2><ul>')
        for kf in findings:
            body_parts.append(
                f'<li><strong>[{kf.get("confidence", "")}]</strong> '
                f'{kf.get("finding", "")}</li>'
            )
        body_parts.append('</ul>')

    # 正文（已包含参考文献）
    body_parts.append(html_body)

    full_html = _HTML_TEMPLATE.format(
        title=title,
        body='\n'.join(body_parts),
    )

    filename = f"{_report_file_base(report)}_研究报告.html"
    return full_html, filename


def _ensure_gtk3_path() -> None:
    """尝试自动检测并添加 GTK3 路径到环境变量（Windows）"""
    import os
    import sys

    if sys.platform != 'win32':
        return

    # 常见 GTK3 安装路径
    gtk_paths = [
        r'D:\Program Files\GTK3-Runtime Win64\bin',
        r'D:\Program Files\GTK3-Runtime\bin',
        r'C:\Program Files\GTK3-Runtime Win64\bin',
        r'C:\Program Files\GTK3-Runtime\bin',
        r'C:\gtk\bin'
    ]

    for path in gtk_paths:
        if os.path.isdir(path):
            # 添加到 PATH
            current_path = os.environ.get('PATH', '')
            if path not in current_path:
                os.environ['PATH'] = path + os.pathsep + current_path
            # Python 3.8+ 需要显式添加 DLL 搜索路径
            if hasattr(os, 'add_dll_directory') and path not in [
                d.path for d in getattr(os, '_added_dll_directories', [])
            ]:
                try:
                    os.add_dll_directory(path)
                except Exception as e:
                    logger.debug('[export] 添加 DLL 目录失败 %s: %s', path, e)
            break


def export_pdf(report: dict) -> Tuple[bytes, str]:
    """导出 PDF 格式（使用 weasyprint）

    Returns: (bytes, filename)
    Raises: ImportError 如果 weasyprint 不可用
    """
    _ensure_gtk3_path()
    try:
        from weasyprint import HTML
    except (ImportError, OSError) as e:
        raise ImportError(
            'weasyprint 无法加载 GTK3 运行时库。\n'
            'Windows 用户请检查：\n'
            '1. 已安装 GTK3 Runtime（https://github.com/tschoonj/GTK-for-Windows-Runtime-Environment-Installer）\n'
            '2. 将 GTK3 的 bin 目录（如 D:\\Program Files\\GTK3-Runtime Win64\\bin）添加到系统 PATH 环境变量\n'
            '3. 重启后端服务使环境变量生效\n'
            '4. 如果仍无法解决，可尝试设置环境变量 WEASYPRINT_DLL_DIRECTORIES=D:\\Program Files\\GTK3-Runtime Win64\\bin'
        ) from e

    html_content, _ = export_html(report)
    filename = f"{_report_file_base(report)}_研究报告.pdf"

    buffer = io.BytesIO()
    HTML(string=html_content).write_pdf(buffer)
    buffer.seek(0)
    return buffer.read(), filename


def export_docx(report: dict) -> Tuple[bytes, str]:
    """导出 DOCX 格式（使用 python-docx）

    Returns: (bytes, filename)
    """
    from docx import Document
    from docx.shared import Inches, Pt, RGBColor
    from docx.enum.text import WD_ALIGN_PARAGRAPH

    topic = report.get('topic', '研究报告')
    title_text = report.get('title', f'{topic} 研究报告')
    filename = f"{_report_file_base(report)}_研究报告.docx"
    doc = Document()

    # 标题
    title = doc.add_heading(title_text, level=0)
    title.alignment = WD_ALIGN_PARAGRAPH.CENTER

    # 元信息
    total = report.get('total_nodes', 0)
    conclusive = report.get('conclusive_count', 0)
    inconclusive = report.get('inconclusive_count', 0)
    meta = doc.add_paragraph()
    meta.alignment = WD_ALIGN_PARAGRAPH.CENTER
    meta_run = meta.add_run(
        f'研究节点：{total} 个 | 结论明确：{conclusive} 个 | 待完善：{inconclusive} 个'
    )
    meta_run.font.size = Pt(10)
    meta_run.font.color.rgb = RGBColor(0x64, 0x70, 0x8B)

    doc.add_paragraph()  # 空行

    md_content = report.get('content') or ''

    # 正文优先，独立字段仅在缺少对应章节时兜底
    summary = report.get('summary', '')
    if summary and not _has_markdown_section(md_content, '研究摘要'):
        doc.add_heading('研究摘要', level=1)
        doc.add_paragraph(summary)

    findings = report.get('key_findings', [])
    if findings and not _has_markdown_section(md_content, '核心发现'):
        doc.add_heading('核心发现', level=1)
        for kf in findings:
            p = doc.add_paragraph(style='List Bullet')
            run = p.add_run(f'[{kf.get("confidence", "")}] ')
            run.bold = True
            p.add_run(kf.get('finding', ''))

    # 正文：文档标题已单独添加，去除正文开头的重复 H1
    md_content = re.sub(r'^\s*#\s+[^\n]*(?:\n|$)', '', md_content, count=1)
    md_content = re.sub(r'^\s*[^\n]+\n=+\s*(?:\n|$)', '', md_content, count=1)
    _md_to_docx(doc, md_content)

    buffer = io.BytesIO()
    doc.save(buffer)
    buffer.seek(0)
    return buffer.read(), filename


def _md_to_docx(doc: 'Document', md_content: str) -> None:
    """将 Markdown 内容简单解析并写入 docx"""
    lines = md_content.split('\n')
    i = 0
    while i < len(lines):
        line = lines[i].strip()

        if not line:
            i += 1
            continue

        # 标题
        if line.startswith('# '):
            doc.add_heading(line[2:], level=1)
            i += 1
            continue
        if line.startswith('## '):
            doc.add_heading(line[3:], level=2)
            i += 1
            continue
        if line.startswith('### '):
            doc.add_heading(line[4:], level=3)
            i += 1
            continue

        # 列表
        if line.startswith('- ') or line.startswith('* '):
            p = doc.add_paragraph(style='List Bullet')
            p.add_run(line[2:])
            i += 1
            continue
        if re.match(r'^\d+\.\s', line):
            # 使用普通段落+手动编号，避免 DOCX 全局编号连续递增
            p = doc.add_paragraph()
            p.add_run(line)
            i += 1
            continue

        # 引用块
        if line.startswith('>'):
            p = doc.add_paragraph()
            p.paragraph_format.left_indent = Inches(0.25)
            p.paragraph_format.space_after = Pt(6)
            run = p.add_run(line[1:].strip())
            run.italic = True
            run.font.color.rgb = RGBColor(0x47, 0x55, 0x69)
            i += 1
            continue

        # 代码块
        if line.startswith('```'):
            lang = line[3:].strip()
            code_lines = []
            i += 1
            while i < len(lines) and not lines[i].strip().startswith('```'):
                code_lines.append(lines[i])
                i += 1
            i += 1  # 跳过结束 ```
            if code_lines:
                p = doc.add_paragraph()
                p.paragraph_format.left_indent = Inches(0.25)
                p.paragraph_format.space_after = Pt(6)
                run = p.add_run('\n'.join(code_lines))
                run.font.name = 'Courier New'
                run.font.size = Pt(10)
                run.font.color.rgb = RGBColor(0x1e, 0x29, 0x3b)
            continue

        # 普通段落（处理内联格式）
        p = doc.add_paragraph()
        _add_inline_runs(p, line)
        i += 1


def _add_inline_runs(paragraph, text: str) -> None:
    """解析行内格式（粗体、斜体、链接）并添加 run"""
    # 简单的正则解析：粗体 **text**，斜体 *text*，链接 [text](url)
    pattern = r'(\*\*([^*]+)\*\*|\*([^*]+)\*|\[([^\]]+)\]\(([^)]+)\))'
    last_end = 0
    for match in re.finditer(pattern, text):
        start, end = match.span()
        # 前面的普通文本
        if start > last_end:
            paragraph.add_run(text[last_end:start])

        if match.group(2):  # 粗体
            run = paragraph.add_run(match.group(2))
            run.bold = True
        elif match.group(3):  # 斜体
            run = paragraph.add_run(match.group(3))
            run.italic = True
        elif match.group(4):  # 链接
            run = paragraph.add_run(match.group(4))
            run.underline = True
            run.font.color.rgb = RGBColor(0x15, 0x70, 0xEF)

        last_end = end

    if last_end < len(text):
        paragraph.add_run(text[last_end:])
