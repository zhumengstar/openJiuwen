# AGENTS_schema.md — 班级知识图谱维护规范（Schema 速查）

> 本文件是 `knowledge-graph-builder` skill 的内联规范副本，对应 Vault 根目录 `AGENTS.md`。
> Agent 与人工编辑 Vault 时共同遵守。

## 目录结构（SSOT）
```
class-knowledge/
├── AGENTS.md              # 规范（Schema）
├── index.md               # 导航地图（scripts/build_index.py 重建）
├── log.md                 # 变更日志（只追加）
├── raw/                   # 只读证据层（严禁改写/删除）
│   ├── exams/ homework/ wrong_questions/ chat/ observations/
└── wiki/                  # 知识层（主要写入区）
    ├── classes/ students/ weak_points/ knowledge_points/ diagnostics/
```

## 红线
1. `raw/` 永远只读。
2. Frontmatter 字段锁死（见下表），禁止改名/改枚举。
3. 每条结论必须有 `evidence` 指向 raw/；无法确认写 `待核实`。
4. 不覆盖旧结论，新判断追加并标注时间。
5. `status` 关键判定留人工推翻。
6. 每次操作同步 `index.md` 与 `log.md`（只追加）。

## Frontmatter 规范
| type | 必需字段 |
|------|----------|
| class | name, grade |
| student | name, class |
| weak_point | class, student, subject, knowledge_point, mastery(0~1), status(open/improving/resolved), evidence[], created, updated |
| knowledge_point | subject |
| diagnostic | class, date, scope(class/student) |

## 双链命名
- 班级：`[[班级/<年级+班号>]]`
- 学生：`[[学生/<姓名>]]`
- 薄弱点：`[[薄弱点/<知识点>-<学生>]]`
- 知识点：`[[知识点/<知识点名>]]`

网络：`班级 → 学生 → 薄弱点 → 知识点`；中心度最高的知识点 = 共性薄弱点。

## 增量流程
读取 raw → 抽取(建/更新 wiki 页) → 关联(双链/index) → 诊断(diagnostics) → 重建索引 → 生成 graph.json → 追加 log → 自检(validate_vault)。
