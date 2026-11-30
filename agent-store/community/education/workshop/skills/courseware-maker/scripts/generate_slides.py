#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
辅助脚本：将 Markdown 课件转换为 HTML 片段
用于 EduSwarm 课件预览功能
"""

import logging
import sys
from typing import List

import markdown

# 使用具名 logger + 显式 handler，避免 basicConfig 修改根 logger 的全局副作用
_log = logging.getLogger(__name__)
if not _log.handlers:
    _handler = logging.StreamHandler(sys.stdout)
    _handler.setFormatter(logging.Formatter("%(message)s"))
    _log.addHandler(_handler)
_log.setLevel(logging.INFO)
_log.propagate = False


def split_markdown_slides(markdown_content: str) -> List[str]:
    """
    按 '---' 分割幻灯片，忽略 YAML frontmatter

    参数:
        markdown_content: 完整的 Markdown 课件内容

    返回:
        每页幻灯片的 Markdown 文本列表
    """
    lines = markdown_content.split("\n")
    slides = []
    current_slide = []
    in_frontmatter = False

    for line in lines:
        if line.strip() == "---":
            if not current_slide and not in_frontmatter:
                # 开始 frontmatter
                in_frontmatter = True
                continue
            elif in_frontmatter:
                # 结束 frontmatter
                in_frontmatter = False
                continue
            else:
                # 幻灯片分隔
                if current_slide:
                    slides.append("\n".join(current_slide))
                    current_slide = []
                continue

        if in_frontmatter:
            # 忽略 frontmatter 内容
            continue

        current_slide.append(line)

    if current_slide:
        slides.append("\n".join(current_slide))

    return slides


def markdown_to_html(md_text: str) -> str:
    """
    将 Markdown 转换为 HTML

    参数:
        md_text: 单页 Markdown 文本

    返回:
        对应的 HTML 字符串
    """
    extensions = ['extra', 'codehilite', 'fenced_code', 'tables']
    return markdown.markdown(md_text, extensions=extensions)


def generate_slides_html(markdown_content: str) -> List[str]:
    """
    将 Markdown 课件转换为 HTML 片段数组

    参数:
        markdown_content: 完整的 Markdown 课件内容

    返回:
        每页幻灯片的 HTML 字符串列表
    """
    slides_md = split_markdown_slides(markdown_content)
    slides_html = []

    for md in slides_md:
        if md.strip():
            slides_html.append(markdown_to_html(md))

    return slides_html


if __name__ == "__main__":
    # 测试示例
    sample = """---
title: 测试课件
subject: 测试学科
---
# 第一页
内容
---
# 第二页
- 要点1
- 要点2
"""
    htmls = generate_slides_html(sample)
    for i, h in enumerate(htmls):
        _log.info("Slide %d:\n%s\n", i + 1, h)