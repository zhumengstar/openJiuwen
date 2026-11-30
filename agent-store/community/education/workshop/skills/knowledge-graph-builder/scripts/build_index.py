#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
build_index.py — 依据 wiki/ 页面重建 index.md 导航地图。

用法:
    python build_index.py --vault "D:/obsidian/edu/class-knowledge"

仅重建 index.md 中由本脚本管理的区块（以 <!--AUTO:START--> <!--AUTO:END--> 标记），
不破坏人工书写的其他内容。
"""
import argparse
import logging
import re
import sys
from pathlib import Path

# 使用具名 logger + 显式 handler，避免 basicConfig 修改根 logger 的全局副作用
_log = logging.getLogger(__name__)
if not _log.handlers:
    _handler = logging.StreamHandler(sys.stdout)
    _handler.setFormatter(logging.Formatter("%(message)s"))
    _log.addHandler(_handler)
_log.setLevel(logging.INFO)
_log.propagate = False

AUTO_START = "<!--AUTO:START-->"
AUTO_END = "<!--AUTO:END-->"


def collect(vault: Path):
    wiki = vault / "wiki"
    classes, students, weak, kps, diag = [], [], [], [], []
    if not wiki.exists():
        return classes, students, weak, kps, diag

    def title(p: Path):
        for line in p.read_text(encoding="utf-8", errors="ignore").splitlines():
            if line.startswith("# "):
                return line[2:].strip()
        return p.stem

    for p in sorted((wiki / "classes").glob("*.md")) if (wiki / "classes").exists() else []:
        if not p.name.startswith("_"):
            classes.append((p.stem, title(p)))
    for p in sorted((wiki / "students").glob("*.md")) if (wiki / "students").exists() else []:
        if not p.name.startswith("_"):
            students.append((p.stem, title(p)))
    for p in sorted((wiki / "weak_points").glob("*.md")) if (wiki / "weak_points").exists() else []:
        if not p.name.startswith("_"):
            weak.append((p.stem, title(p)))
    for p in sorted((wiki / "knowledge_points").glob("*.md")) if (wiki / "knowledge_points").exists() else []:
        if not p.name.startswith("_"):
            kps.append((p.stem, title(p)))
    for p in sorted((wiki / "diagnostics").glob("*.md")) if (wiki / "diagnostics").exists() else []:
        if not p.name.startswith("_"):
            diag.append((p.stem, title(p)))
    return classes, students, weak, kps, diag


def render(classes, students, weak, kps, diag):
    lines = [AUTO_START, ""]
    lines.append("## 班级清单")
    for stem, t in classes:
        lines.append(f"- [[班级/{t}]]")
    if not classes:
        lines.append("- （暂无）")
    lines.append("")
    lines.append("## 学生索引")
    for stem, t in students:
        lines.append(f"- [[学生/{t}]]")
    if not students:
        lines.append("- （暂无）")
    lines.append("")
    lines.append("## 知识点索引（共性薄弱点优先）")
    for stem, t in kps:
        lines.append(f"- [[知识点/{t}]]")
    if not kps:
        lines.append("- （暂无）")
    lines.append("")
    lines.append("## 薄弱点清单")
    for stem, t in weak:
        lines.append(f"- [[薄弱点/{t}]]")
    if not weak:
        lines.append("- （暂无）")
    lines.append("")
    lines.append("## 诊断综述")
    for stem, t in diag:
        lines.append(f"- [[diagnostics/{t}]]")
    if not diag:
        lines.append("- （暂无）")
    lines.append("")
    lines.append(AUTO_END)
    return "\n".join(lines)


def main():
    ap = argparse.ArgumentParser(description="重建 index.md")
    ap.add_argument("--vault", default="D:/obsidian/edu/class-knowledge")
    args = ap.parse_args()
    vault = Path(args.vault)
    index = vault / "index.md"

    data = collect(vault)
    block = render(*data)

    if index.exists():
        text = index.read_text(encoding="utf-8", errors="ignore")
        pattern = re.compile(re.escape(AUTO_START) + r".*?" + re.escape(AUTO_END), re.S)
        if pattern.search(text):
            text = pattern.sub(block, text)
        else:
            text = text.rstrip() + "\n\n" + block + "\n"
        index.write_text(text, encoding="utf-8")
    else:
        header = "# 班级知识图谱 · 导航地图\n\n> 本页由 build_index.py 自动维护区块，人工内容请写在区块之外。\n"
        index.write_text(header + "\n" + block + "\n", encoding="utf-8")
    _log.info("index.md 已重建（班级%d 学生%d 知识点%d 薄弱点%d 诊断%d）",
              len(data[0]), len(data[1]), len(data[3]), len(data[2]), len(data[4]))


if __name__ == "__main__":
    main()
