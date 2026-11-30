---
name: exercise-recommend
description: |
  根据学情数据与知识图谱，推荐难度适配、覆盖薄弱点的习题集，含难度/知识点/推荐理由。
  Triggers include: "推荐习题","个性化出题","错题变式","薄弱点强化","分层作业推荐","exercise recommend","question recommendation"
category: edu
metadata:
  zh_name: "习题推荐技能"
---

# Exercise Recommend（习题推荐）

## 适用场景

- 课后练习推荐：基于本节课学情，为每位学生推荐难度适配的习题集
- 错题变式训练：针对学生错题，推荐同类变式题巩固
- 薄弱点强化：根据学情诊断输出的薄弱知识点，定向推荐覆盖该点的习题
- 分层作业：为学困/中等/学优三类学生推荐不同难度梯度的题集
- 跨知识点综合：在单元复习时推荐覆盖多知识点、考查综合能力的题
- 避重不重复：基于已做题库，推荐未做过且不重复的题

## 输入参数说明

| 参数 | 必填 | 说明 |
|---|---|---|
| student_level | 是 | 学生水平，含 mastery_map（各概念掌握度）与 overall_score |
| weak_points | 否 | 薄弱知识点列表（若未提供，从 mastery < 0.6 自动推断） |
| knowledge_graph | 否 | 知识图谱，用于推荐前置/关联知识点习题 |
| done_exercises | 否 | 已做过的习题 id 列表，用于避重 |
| target_count | 否 | 推荐题数，默认 10，上限 30 |
| difficulty_mix | 否 | 难度配比，如 `{"easy":3,"medium":5,"hard":2}`，默认按学生水平自适应 |
| subject | 是 | 学科 |
| stage | 是 | 学段/年级 |
| scene | 否 | 场景：`after_class`（课后，默认）/ `review`（复习）/ `remedy`（补差）/ `advance`（拔高） |
| time_budget | 否 | 时间预算（分钟），用于控制题量与难度 |

## 输出结构

推荐结果按以下固定结构输出：

### 1. 推荐概览
- **学生水平**：overall_score 与整体掌握度评估
- **目标场景**：after_class / review / remedy / advance
- **题量分布**：按难度与知识点的题量分布表
- **预计总用时**：所有推荐题的预计作答时间之和

### 2. 推荐题列表
每题按以下字段输出：
```yaml
- id: "REC_001"
  external_id: "题库原 id（如有）"
  knowledge: ["压强差","浮力"]
  difficulty: 2            # 1-5
  difficulty_label: "中等" # 简单/中等/较难/挑战
  question_type: "选择题"  # 选择/填空/解答/证明/应用
  stem: "题干（完整可独立作答）"
  options:                 # 仅选择题
    - "A. ..."
    - "B. ..."
  answer: "B"
  analysis: "解析（含关键步骤与易错点）"
  estimated_time: 4        # 分钟
  recommend_reason:        # 推荐理由（多维度）
    coverage: "覆盖薄弱点：压强差"
    difficulty_match: "难度 2 与学生当前水平匹配"
    variation: "是错题 EX_017 的变式（改情境）"
    prerequisite: "前置概念'压力'已掌握(0.85)，可做"
  priority: 0.85           # 推荐优先级 0-1
```

### 3. 覆盖分析
- **薄弱点覆盖**：每个 weak_point 是否被至少 1 题覆盖
- **知识点分布**：各知识点被多少题考查
- **难度分布**：各难度档位的题数
- **未覆盖原因**：若有薄弱点未覆盖，说明原因（如题库缺题、前置未学）

### 4. 使用建议
- **作答顺序**：建议先做哪几道巩固信心、后做哪几道挑战
- **分批策略**：是否分批提交、每批几道
- **即时反馈**：哪几道建议做完立即对答案、哪几道可批量批改
- **后续动作**：做完后若正确率 < 60% 应回到哪个知识点重学

## 约束

1. **难度适配**：推荐题难度必须与学生当前水平匹配，不得全推难题或全推简单题
2. **薄弱点覆盖**：weak_points 中每个概念至少被 1 道题覆盖（除非题库缺题并说明原因）
3. **避重不重复**：done_exercises 中的题不再推荐，变式题需注明原题 id
4. **前置可做**：推荐题的前置概念学生应已掌握（mastery ≥ 0.6），否则标注"前置未学"
5. **理由可解释**：每题 recommend_reason 必须给出 coverage / difficulty_match / variation 至少一项具体理由
6. **题量可控**：推荐总数 ≤ target_count，预计总用时 ≤ time_budget（若超出按 priority 裁剪）

## 示例

**输入：**
```yaml
student_level:
  overall_score: 72
  mastery_map: {"浮力":0.7,"压强差":0.3,"阿基米德原理":0.5}
weak_points: ["压强差","阿基米德原理"]
done_exercises: ["EX_017","EX_023"]
target_count: 8
subject: 物理
stage: 初二
scene: remedy
time_budget: 40
```

**输出（节选）：**
```yaml
## 推荐概览
- 学生水平：overall=72，整体中等偏弱
- 目标场景：remedy（补差）
- 题量分布：
    by_difficulty: { easy: 2, medium: 4, hard: 2 }
    by_knowledge:  { 压强差: 4, 阿基米德原理: 3, 浮力: 1 }
- 预计总用时：35 分钟

## 推荐题列表
- id: "REC_001"
  knowledge: ["压强差"]
  difficulty: 1
  difficulty_label: "简单"
  question_type: "选择题"
  stem: "关于液体压强，下列说法正确的是（  ）"
  options:
    - "A. 液体压强只与液体密度有关"
    - "B. 液体压强只与深度有关"
    - "C. 液体压强与密度和深度都有关"
    - "D. 液体压强与容器形状有关"
  answer: "C"
  analysis: "液体压强公式 p=ρgh，与密度 ρ 和深度 h 都有关，与容器形状无关。"
  estimated_time: 2
  recommend_reason:
    coverage: "覆盖薄弱点：压强差"
    difficulty_match: "难度 1，补差起步题，建立信心"
    prerequisite: "前置'压力'已掌握(0.85)"
  priority: 0.9

- id: "REC_002"
  knowledge: ["压强差","浮力"]
  difficulty: 2
  difficulty_label: "中等"
  question_type: "解答题"
  stem: "画图说明浮力产生的原因，并标出压强差方向。"
  answer: "下表面压强大于上表面，压强差向上，产生向上浮力"
  analysis: "浮力本质是液体对物体上下表面的压力差，下表面深度更大→压强更大→压力更大→合力向上。"
  estimated_time: 5
  recommend_reason:
    coverage: "覆盖薄弱点：压强差，并联动浮力"
    difficulty_match: "难度 2，匹配学生当前水平"
    variation: "是错题 EX_017 的变式（由判断方向改为画图说明）"
  priority: 0.85

## 覆盖分析
- 薄弱点覆盖：
    压强差: 已覆盖（4 题）
    阿基米德原理: 已覆盖（3 题）
- 知识点分布：{压强差:4, 阿基米德原理:3, 浮力:1}
- 难度分布：{easy:2, medium:4, hard:2}
- 未覆盖原因：无

## 使用建议
- 作答顺序：先做 REC_001/REC_003（简单建立信心）→ 再做 REC_002/REC_004（中等巩固）→ 最后 REC_007/REC_008（挑战）
- 分批策略：分两批，第一批 5 道做完立即对答案，第二批 3 道
- 即时反馈：REC_001-005 建议即时对答案，REC_006-008 可批量批改
- 后续动作：若正确率 < 60%，回到"压强差"概念重学（推荐视频资源）
```

## 输出格式要求

最终交付一份完整 YAML 推荐结果，结构按"输出结构"四节顺序排列，不增不减；每题必须含 recommend_reason 与 priority。

## Prerequisites

- 建议输入：学情数据（薄弱知识点/掌握度）、知识图谱、题量/难度偏好
- 推荐结果须覆盖薄弱点并标注难度与推荐理由

## Reference Documents

- 无独立 references/ 目录：本 skill 为纯生成式，无外部脚本或模板依赖
