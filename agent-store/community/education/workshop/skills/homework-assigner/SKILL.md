---
name: homework-assigner
description: |
  根据学情数据分层布置作业，支持基础/提高/拓展三层难度与按课堂分发。
  Triggers include: "布置作业","分层作业","个性化作业","根据学情发作业","assign homework","homework assignment","layered homework"
category: edu
metadata:
  zh_name: "作业分发助手技能"
---

# Homework Assigner（作业分发助手）

## 适用场景

- 班级日常分层作业布置
- 单元复习分层练习分配
- 针对性补弱或培优作业
- 走读/选考分层走班作业分发
- 大班额下个性化作业包生成

## 输入参数说明

| 参数 | 必填 | 说明 |
|---|---|---|
| student_profile | 是 | 学情数据，每生含掌握水平、薄弱知识点、近期错题标签 |
| knowledge_points | 是 | 本次作业需覆盖的目标知识点 |
| question_bank | 是 | 作业题库，每题含难度、知识点标签、预计用时 |
| total_time | 否 | 作业总用时上限（分钟），默认 45 |
| layers | 否 | 分层方案，默认 基础/提高/拓展 三层 |
| assignment_date | 否 | 作业布置日期，用于多日均衡 |

## 学情数据格式

```yaml
students:
  - id: 学号
    name: 姓名
    level: 掌握水平（薄弱/中等/优秀，或 1-5）
    weak_points: [薄弱知识点]
    recent_errors: [近期错题标签]
```

## 输出结构

```yaml
assignment_id: 作业批次
date: 布置日期
layers:
  - layer: 基础层
    target_students: [适用学生]
    objective: 巩固基础，达成目标知识点的最低要求
    questions:
      - id: 题号
        knowledge: 知识点
        estimated_time: 预计用时
    total_time: 本层预计总用时
  - layer: 提高层
    target_students: [适用学生]
    objective: 综合应用，达成目标知识点的中等要求
    questions: [...]
    total_time: ...
  - layer: 拓展层
    target_students: [适用学生]
    objective: 灵活迁移，挑战性目标
    questions: [...]
    total_time: ...
coverage_report:
  - knowledge: 知识点
    covered_in: [覆盖的层与题号]
individual_overrides:  # 个别学生个性化调整
  - student: 学号
    adjustment: 调整说明（加减题、替换）
    reason: 调整理由
```

## 分层判定规则

| 学生 level | 默认分配层 | 附加策略 |
|---|---|---|
| 薄弱 / 1-2 | 基础层 | 额外补薄弱点针对性题，减拓展题 |
| 中等 / 3 | 提高层 | 可选做拓展层第 1 题 |
| 优秀 / 4-5 | 拓展层 | 免做部分基础重复题，加挑战题 |

## 约束

1. **分层依据学情**：学生归层必须基于 student_profile.level 与 weak_points，不得随机或按学号分配
2. **总量适中**：每层总用时不超过 total_time；基础层用时 ≤ total_time×60%，留余量给提高/拓展
3. **覆盖目标知识点**：三层合并必须覆盖 knowledge_points 中全部知识点；每知识点至少在一层出现
4. **薄弱优先**：学生 weak_points 中的知识点必须在本人作业中出现至少 1 题
5. **难度匹配**：基础层题目难度 ≤ 中等，提高层 = 中等-较难，拓展层 = 较难-挑战；不得错配
6. **不重复**：同生作业内题目不重复；连续多日同一知识点不连发同型题（若提供 assignment_date 与历史）
7. **可执行**：每题预计用时之和与 total_time 偏差不超过 15%

## 示例

**输入：**
```yaml
students:
  - {id: S01, name: 张三, level: 薄弱, weak_points: ["根的判别式"], recent_errors: ["边界遗漏"]}
  - {id: S02, name: 李四, level: 中等, weak_points: [], recent_errors: ["计算失误"]}
  - {id: S03, name: 王五, level: 优秀, weak_points: [], recent_errors: []}
knowledge_points: ["一元二次方程解法", "根的判别式"]
question_bank:
  - {id: Q1, difficulty: 基础, knowledge: "一元二次方程解法", time: 5}
  - {id: Q2, difficulty: 基础, knowledge: "根的判别式", time: 6}
  - {id: Q3, difficulty: 中等, knowledge: "根的判别式", time: 8}
  - {id: Q4, difficulty: 较难, knowledge: "一元二次方程解法", time: 12}
  - {id: Q5, difficulty: 挑战, knowledge: "根的判别式", time: 15}
total_time: 30
```

**输出：**
```yaml
assignment_id: HW-20260806
date: 2026-08-06
layers:
  - layer: 基础层
    target_students: [S01]
    objective: 巩固解法与判别式基础，重点补边界遗漏
    questions:
      - {id: Q1, knowledge: "一元二次方程解法", estimated_time: 5}
      - {id: Q2, knowledge: "根的判别式", estimated_time: 6}
    total_time: 11
  - layer: 提高层
    target_students: [S02]
    objective: 综合应用判别式
    questions:
      - {id: Q2, knowledge: "根的判别式", estimated_time: 6}
      - {id: Q3, knowledge: "根的判别式", estimated_time: 8}
    total_time: 14
  - layer: 拓展层
    target_students: [S03]
    objective: 挑战性综合
    questions:
      - {id: Q4, knowledge: "一元二次方程解法", estimated_time: 12}
      - {id: Q5, knowledge: "根的判别式", estimated_time: 15}
    total_time: 27
coverage_report:
  - {knowledge: "一元二次方程解法", covered_in: ["基础层Q1", "拓展层Q4"]}
  - {knowledge: "根的判别式", covered_in: ["基础层Q2", "提高层Q2/Q3", "拓展层Q5"]}
individual_overrides:
  - student: S01
    adjustment: "增加边界值单独验证提示卡"
    reason: "recent_errors 含边界遗漏，需针对性强化"
```

## 输出格式要求

输出完整 YAML 作业分配方案，含三层、覆盖报告与个性化调整。每生作业包可直接下发。

## Prerequisites

- 必填输入：学情数据与题库（或知识点要求）
- 支持基础/提高/拓展三层；可按课堂分发

## Reference Documents

- 无独立 references/ 目录：本 skill 为纯生成式，无外部脚本或模板依赖
