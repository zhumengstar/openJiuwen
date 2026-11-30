# Dataview 查询（教师看板）

> 在 Obsidian 安装 **Dataview** 插件后，可在任意笔记插入以下代码块（```dataview ... ```）。
> 前提：wiki 下各页 frontmatter 遵循 AGENTS_schema.md。

## 1. 某班所有未解决薄弱点（按掌握度升序，优先看最弱的）
```dataview
TABLE student AS 学生, subject AS 学科, knowledge_point AS 知识点, mastery AS 掌握度, status AS 状态
FROM "wiki/weak_points"
WHERE class = "高三(2)班" AND status != "resolved"
SORT mastery ASC
```

## 2. 某学生全部薄弱点
```dataview
TABLE knowledge_point AS 知识点, mastery AS 掌握度, status AS 状态, updated AS 更新
FROM "wiki/weak_points"
WHERE student = "张同学"
SORT mastery ASC
```

## 3. 全库掌握度最低的 Top 10 薄弱点（跨班）
```dataview
TABLE class AS 班级, student AS 学生, knowledge_point AS 知识点, mastery AS 掌握度
FROM "wiki/weak_points"
WHERE status != "resolved"
SORT mastery ASC
LIMIT 10
```

## 4. 共性薄弱知识点（被引用最多的知识点）
```dataview
TABLE subject AS 学科, length(related_weak_points) AS 关联薄弱点数, mastery_avg AS 平均掌握度
FROM "wiki/knowledge_points"
SORT length(related_weak_points) DESC
```

## 5. 近期诊断综述
```dataview
TABLE class AS 班级, date AS 日期, scope AS 范围, summary AS 结论
FROM "wiki/diagnostics"
SORT date DESC
LIMIT 20
```
