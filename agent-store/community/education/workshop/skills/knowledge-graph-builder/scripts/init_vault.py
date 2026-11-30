#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
init_vault.py — 幂等初始化班级知识图谱 Vault 结构。

仅当目录或 _template.md 缺失时补建；若 AGENTS.md / index.md / log.md 已存在则保留不覆盖。
（阶段一已手工建好结构，本脚本用于迁移/重建或修复缺失项。）

用法:
    python init_vault.py --vault "D:/obsidian/edu/class-knowledge"
"""
import argparse
import logging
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

RAW_SUBDIRS = ["exams", "homework", "wrong_questions", "chat", "observations"]
WIKI_SUBDIRS = ["classes", "students", "weak_points", "knowledge_points", "diagnostics"]

TEMPLATES = {
    "wiki/classes/_template.md": (
        "---\ntype: class\nname: 班级名\ngrade: \nstudents: []\n"
        "subjects: []\ntags: [班级]\n---\n\n# 班级：班级名\n"
    ),
    "wiki/students/_template.md": (
        "---\ntype: student\nname: 学生名\nclass: \ngsubjects: []\n"
        "weak_points: []\ntags: [学生]\n---\n\n# 学生：学生名\n"
    ),
    "wiki/weak_points/_template.md": (
        "---\ntype: weak_point\nclass: \nstudent: \nsubject: \n"
        "knowledge_point: \nmastery: \nstatus: open\n"
        "evidence: []\ncreated: \nupdated: \ntags: [薄弱点]\n---\n\n"
        "# 薄弱点：知识点-学生\n"
    ),
    "wiki/knowledge_points/_template.md": (
        "---\ntype: knowledge_point\nsubject: \nchapter: \n"
        "related_weak_points: []\nmastery_avg: \ntags: [知识点]\n---\n\n"
        "# 知识点：知识点名\n"
    ),
    "wiki/diagnostics/_template.md": (
        "---\ntype: diagnostic\nclass: \ndate: \nscope: class\nsummary: \n"
        "common_weak_points: []\ntags: [诊断]\n---\n\n# 诊断综述\n"
    ),
}

RAW_README = "# raw 子目录（只读层）\n\n本目录存放原始证据，Agent 严禁修改/删除，只能读取。\n"


def main():
    ap = argparse.ArgumentParser(description="初始化 Vault 结构（幂等）")
    ap.add_argument("--vault", default="D:/obsidian/edu/class-knowledge")
    args = ap.parse_args()
    vault = Path(args.vault)
    created = []

    vault.mkdir(parents=True, exist_ok=True)

    for sub in RAW_SUBDIRS:
        d = vault / "raw" / sub
        if not d.exists():
            d.mkdir(parents=True, exist_ok=True)
            created.append(str(d))
        readme = d / "README.md"
        if not readme.exists():
            readme.write_text(RAW_README, encoding="utf-8")
            created.append(str(readme))

    for sub in WIKI_SUBDIRS:
        d = vault / "wiki" / sub
        if not d.exists():
            d.mkdir(parents=True, exist_ok=True)
            created.append(str(d))

    for rel, content in TEMPLATES.items():
        f = vault / rel
        if not f.exists():
            f.write_text(content, encoding="utf-8")
            created.append(str(f))

    for name in ("AGENTS.md", "index.md", "log.md"):
        if not (vault / name).exists():
            created.append(f"(跳过已存在或需手工创建: {name})")

    _log.info("初始化完成。" if created else "结构已完整，无需补建。")
    for c in created:
        _log.info(" + %s", c)


if __name__ == "__main__":
    main()
