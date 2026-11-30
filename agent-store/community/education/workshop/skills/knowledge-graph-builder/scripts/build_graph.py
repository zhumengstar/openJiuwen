#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
build_graph.py — 抽取 Vault 实体网络，输出 graph.json（节点+关系+中心度），
供 assets/knowledge_graph.html 可视化。

用法:
    python build_graph.py --vault "D:/obsidian/edu/class-knowledge"
    python build_graph.py --vault "..." --out "graph.json"

节点: class / student / weak_point / knowledge_point
关系:
    class   -[has_student]-> student      (来自 student.class 或 class.students[])
    student -[has_weak]->    weak_point    (来自 student.weak_points[])
    weak_point -[about]->    knowledge_point (来自 weak_point.knowledge_point)
中心度(度) 用于识别共性薄弱点：knowledge_point 被越多 weak_point 指向越重要。
"""
import argparse
import json
import logging
import re
import sys
from collections import defaultdict
from pathlib import Path

# 使用具名 logger + 显式 handler，避免 basicConfig 修改根 logger 的全局副作用
_log = logging.getLogger(__name__)
if not _log.handlers:
    _handler = logging.StreamHandler(sys.stdout)
    _handler.setFormatter(logging.Formatter("%(message)s"))
    _log.addHandler(_handler)
_log.setLevel(logging.INFO)
_log.propagate = False


def parse_frontmatter(text: str):
    if not text.startswith("---"):
        return {}, text
    m = re.match(r"^---\s*\n(.*?)\n---\s*\n?(.*)$", text, re.S)
    if not m:
        return {}, text
    fm_text, body = m.group(1), m.group(2)
    data = {}
    for line in fm_text.splitlines():
        mm = re.match(r"^([\w]+):\s*(.*)$", line)
        if not mm:
            continue
        k, v = mm.group(1), mm.group(2).strip()
        if v.startswith("[") and v.endswith("]"):
            inner = v[1:-1].strip()
            items = [x.strip().strip('"').strip("'") for x in inner.split(",") if x.strip()]
            data[k] = items
        else:
            data[k] = v
    return data, body


def strip_brackets(val):
    """'[[学生/张同学]]' -> '张同学'；'二次函数最值' -> '二次函数最值'"""
    m = re.match(r"^\[\[([^\]]+)\]\]$", val.strip())
    if m:
        return m.group(1).split("/")[-1]
    return val.strip()


def main():
    ap = argparse.ArgumentParser(description="生成知识图谱 graph.json")
    ap.add_argument("--vault", default="D:/obsidian/edu/class-knowledge")
    ap.add_argument("--out", default=None)
    args = ap.parse_args()
    vault = Path(args.vault)
    wiki = vault / "wiki"

    nodes = {}        # id -> {id,label,type,props}
    links = []        # {source,target,relation}

    def add_node(nid, label, ntype, props=None):
        if nid not in nodes:
            nodes[nid] = {"id": nid, "label": label, "type": ntype, "props": props or {}}

    def title_of(p: Path):
        for line in p.read_text(encoding="utf-8", errors="ignore").splitlines():
            if line.startswith("# "):
                return line[2:].strip()
        return p.stem

    if wiki.exists():
        for p in sorted(wiki.rglob("*.md")):
            if p.name.startswith("_") or p.parent.name not in (
                "classes", "students", "weak_points", "knowledge_points", "diagnostics"):
                continue
            data, _ = parse_frontmatter(p.read_text(encoding="utf-8", errors="ignore"))
            t = data.get("type")
            stem = p.stem
            title = title_of(p)
            if t == "class":
                add_node(f"class::{stem}", title, "class", {"grade": data.get("grade")})
                for s in data.get("students", []):
                    links.append({"source": f"class::{stem}",
                                  "target": f"student::{strip_brackets(s)}", "relation": "has_student"})
            elif t == "student":
                add_node(f"student::{stem}", title, "student", {"class": data.get("class")})
                for w in data.get("weak_points", []):
                    links.append({"source": f"student::{stem}",
                                  "target": f"weak::{strip_brackets(w)}", "relation": "has_weak"})
            elif t == "weak_point":
                add_node(f"weak::{stem}", title, "weak_point",
                         {"mastery": data.get("mastery"), "status": data.get("status")})
                kp = data.get("knowledge_point")
                if kp:
                    links.append({"source": f"weak::{stem}",
                                  "target": f"kp::{strip_brackets(kp)}", "relation": "about"})
            elif t == "knowledge_point":
                add_node(f"kp::{stem}", title, "knowledge_point",
                         {"subject": data.get("subject"), "mastery_avg": data.get("mastery_avg")})
                for w in data.get("related_weak_points", []):
                    links.append({"source": f"kp::{stem}",
                                  "target": f"weak::{strip_brackets(w)}", "relation": "has_weak"})

    # 中心度（入度）：knowledge_point 被多少 weak_point 指向
    indeg = defaultdict(int)
    for link in links:
        indeg[link["target"]] += 1
    for nid, n in nodes.items():
        n["degree"] = indeg.get(nid, 0)
    common_weak = sorted(
        [n for n in nodes.values() if n["type"] == "knowledge_point"],
        key=lambda x: x["degree"], reverse=True)

    graph = {
        "nodes": list(nodes.values()),
        "links": links,
        "common_weak_points": [{"id": n["id"], "label": n["label"], "degree": n["degree"]}
                               for n in common_weak if n["degree"] > 0],
    }
    out = Path(args.out) if args.out else (vault / "graph.json")
    out.write_text(json.dumps(graph, ensure_ascii=False, indent=2), encoding="utf-8")
    _log.info("graph.json 已生成：%d 节点, %d 关系, 共性薄弱点 %d 个",
              len(graph["nodes"]), len(graph["links"]), len(graph["common_weak_points"]))


if __name__ == "__main__":
    main()
