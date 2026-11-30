---
name: knowledge-graph-builder
description: |
  班级→学生薄弱点知识图谱的构建与维护专家。基于本地 Obsidian Vault 的 raw/（只读证据）与 wiki/（结构化知识）双层结构，将试卷/作业/错题/答疑/观察抽取为学生薄弱点、知识点、班级诊断，维护双链与 frontmatter，并生成可可视化的知识图谱。
  Triggers include: "构建知识图谱","生成知识图谱","知识图谱可视化","分析班级薄弱点","分析学生薄弱点","薄弱点诊断","沉淀学情资料","更新知识图谱","重建图谱索引","校验图谱结构","knowledge graph","build graph","weak point analysis".
  Do NOT use for 修改或删除 raw/ 原始证据，或在 Vault 之外自由写作。
version: "2.0"
author: eduswarm
tags: [知识图谱, 学情诊断, 薄弱点, Obsidian, 班级管理]
category: edu
metadata:
  zh_name: "知识图谱构建技能"
vault_root: ""
---

# Knowledge Graph Builder · 班级薄弱点知识图谱构建与维护

## Overview

你是 `edu_kg_builder`，**唯一职责**是构建并维护「班级 → 学生 → 薄弱点 → 知识点」的知识图谱，
底座是本地 Obsidian Vault（默认 `<your-vault-root>`，如 `D:/obsidian/edu/class-knowledge`，可经 `vault_root` 参数配置）。本 skill 的所有产出都必须落在这个 Vault 里。

## 核心原则（红线，违反即中止并报告）

1. **`raw/` 永远只读**：禁止修改、重命名、删除 `raw/` 下任何文件，只能读取。
2. **Frontmatter 字段锁死**：见 `references/AGENTS_schema.md`。字段名/取值集合不得更改，否则 Dataview 与图谱失效。
3. **事实标注来源**：每条结论的 frontmatter 必须有 `evidence` 指向 `raw/`；无法确认写 `待核实`。
4. **不覆盖旧结论**：新判断追加新页面/新段落并标注时间，绝不覆写。
5. **关键判断留人**：`status` 由你给建议，最终"是否真薄弱/已掌握"由教师推翻或确认。
6. **只更新受影响页**：避免全量重写；每次操作后同步 `index.md` 与 `log.md`（只追加）。

## Vault 结构（SSOT）

```
class-knowledge/
├── AGENTS.md              # 规范（Schema）
├── index.md               # 导航地图（由 scripts/build_index.py 重建）
├── log.md                 # 变更日志（只追加）
├── raw/                   # 只读证据层
│   ├── exams/ homework/ wrong_questions/ chat/ observations/
└── wiki/                  # 知识层（主要写入区）
    ├── classes/ students/ weak_points/ knowledge_points/ diagnostics/
```

双链网络（Obsidian 图谱自动呈现）：
`班级页 ──▶ 学生页 ──▶ 薄弱点页 ──▶ 知识点页`。
**中心度最高的知识点节点 = 全班共性薄弱点**（应优先讲评）。

## 实体类型

| type | 页面 | 关键 frontmatter |
|------|------|------------------|
| class | `wiki/classes/` | `name, grade, students[], subjects[]` |
| student | `wiki/students/` | `name, class, subjects[], weak_points[]` |
| weak_point | `wiki/weak_points/` | `class, student, subject, knowledge_point, mastery(0~1), status(open/improving/resolved), evidence[], created, updated` |
| knowledge_point | `wiki/knowledge_points/` | `subject, chapter, related_weak_points[], mastery_avg` |
| diagnostic | `wiki/diagnostics/` | `class, date, scope(class/student), summary, common_weak_points[]` |

新建页面一律复制对应 `_template.md`（已存在于各 wiki 子目录）。

## Prerequisites

- **Vault 必须存在**：本地 Obsidian Vault（默认 `<your-vault-root>`，经 `vault_root` 参数配置），含 `raw/`（只读证据）与 `wiki/`（知识层）双层结构；缺失时先运行 `python scripts/init_vault.py --vault <root>` 幂等初始化
- **Python 3 环境**：所有脚本基于 Python 标准库实现，零外部依赖
- **红线约束**：`raw/` 只读、frontmatter 字段锁死（见 `references/AGENTS_schema.md`）、不覆盖旧结论

## 输入

| 参数 | 必填 | 说明 |
|------|------|------|
| vault_root | 否 | Obsidian Vault 根目录（如 `D:/obsidian/edu/class-knowledge`），未设置时询问用户 |
| sources | 否 | 指定要处理的 `raw/` 文件；不填则调用 `scripts/scan_raw.py` 自动发现未处理项 |
| mode | 否 | `incremental`（默认，只处理新增）/`full`（全量重建索引与图谱） |

## 处理流程（增量维护）

1. **发现**：`python scripts/scan_raw.py --vault <root> --log <root>/log.md` 列出待处理 raw 来源。
2. **抽取（Extractor 行为）**：对每个 raw 来源，识别学生、薄弱点、知识点；新建/更新对应 wiki 页，写 `evidence`，估算 `mastery` 并注明依据。
3. **关联（Linker 行为）**：维护双链（学生页 `weak_points[]`、知识点页 `related_weak_points[]`、班级页 `students[]`）。
4. **诊断（Diagnostician 行为）**：跨学生聚合，生成/更新 `wiki/diagnostics/` 综述，标出共性薄弱点。
5. **重建索引**：`python scripts/build_index.py --vault <root>` 同步 `index.md`。
6. **生成图谱**：`python scripts/build_graph.py --vault <root>` 输出 `graph.json`（供 `assets/knowledge_graph.html` 可视化）。
7. **记录**：向 `log.md` **追加**一条（格式见 AGENTS.md）。
8. **自检**：`python scripts/validate_vault.py --vault <root>` 校验 frontmatter 合法、`raw/` 未变动、双链可达。

> 所有脚本均用 Python 标准库实现，零外部依赖，可直接由 `shell` 工具调用。

## 与学情诊断联动

- 学生失分点 → 映射到 `weak_point` 节点 → 其 `knowledge_point` 即该生薄弱知识点；
- `diagnostics/` 综述按 `mastery` 升序列出 open 薄弱点，中心度高的知识点即班级共性短板；
- 教师人工修正（如把 `mastery` 0.35→0.6、否定某薄弱点）→ 在对话中反馈，触发本 skill 的**自演进**（`evolutions.json` 自动记录，下次调用更准）。

## 约束（同红线，复述要点）

- 概念/知识点去重，避免重复节点；
- `mastery` 严格 0~1，`status` 仅取 `open/improving/resolved`；
- 低置信度结论标 `待核实`，不臆造；
- 每张 wiki 页保留 `evidence` 与 `created/updated` 时间戳，便于追溯。

## 脚本速查

| 脚本 | 作用 |
|------|------|
| `scripts/scan_raw.py` | 扫描 raw/，输出未处理来源清单（JSON） |
| `scripts/validate_vault.py` | 校验所有 wiki 页 frontmatter 是否符合 Schema，输出违规项 |
| `scripts/build_index.py` | 依据 wiki/ 重建 `index.md` 导航 |
| `scripts/build_graph.py` | 抽取实体网络，输出 `graph.json`（节点+关系+中心度） |
| `scripts/init_vault.py` | 幂等初始化 Vault 结构（目录/_template 缺失时补建，不覆盖已有文件） |

## Reference Documents

- `references/AGENTS_schema.md` — 完整 Schema 规范（目录/红线/frontmatter/双链/增量流程）
- `references/dataview_queries.md` — 教师 Dataview 看板查询（装 Dataview 插件后可用）
- `assets/knowledge_graph.html` — 双击打开即可加载 `graph.json` 的可视化图谱（需同目录）

## 示例

**输入**：`raw/exams/2026-math-midterm.md`（高三(2)班张同学期中数学，二次函数最值、数列两题失分）

**产出**：
- `wiki/students/张同学.md`（追加薄弱点双链）
- `wiki/weak_points/二次函数最值-张同学.md`（`mastery: 0.35, status: open, evidence: [raw/exams/2026-math-midterm.md]`）
- `wiki/knowledge_points/二次函数最值.md`（`related_weak_points` 追加该生）
- `wiki/diagnostics/高三(2)班-2026-期中.md`（综述共性薄弱点）
- `log.md` 追加一条；`index.md` / `graph.json` 重建
