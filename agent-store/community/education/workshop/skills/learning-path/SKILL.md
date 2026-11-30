---
name: learning-path
description: |
  基于知识图谱前置关系与学生掌握度，生成个性化学习路径，含有序学习节点、推荐资源与里程碑。
  Triggers include: "学习路径","学习计划","学习序列","补差路径","个性化复习计划","learning path","study plan","remediation path"
category: edu
metadata:
  zh_name: "学习路径规划技能"
---

# Learning Path（学习路径规划）

## 适用场景

- 单元复习前：基于学情诊断结果，为每位学生生成个性化复习序列
- 新章节预习：根据前置关系确定预习节点顺序，避免跳跃式学习
- 补差辅导：针对薄弱知识点回溯前置缺口，生成"补漏→巩固→迁移"三段路径
- 寒暑假规划：长周期学习路径，含里程碑与阶段性检测点
- 分层教学：为学困/中等/学优三类学生生成不同深度与节奏的路径

## 输入参数说明

| 参数 | 必填 | 说明 |
|---|---|---|
| target_concept | 是 | 目标知识点（路径终点），如 "阿基米德原理应用" |
| current_mastery | 是 | 学生当前各概念掌握度 map，如 `{"浮力":0.7,"压强差":0.3}` |
| knowledge_graph | 是 | 知识图谱（节点 + PREREQUISITE 关系），用于拓扑排序与前置回溯 |
| student_profile | 否 | 学生画像（学习风格、可用时长、目标难度），影响节奏与资源类型 |
| path_type | 否 | 路径类型：`remedy`（补差，默认）/ `preview`（预习）/ `review`（复习）/ `advance`（拔高） |
| time_budget | 否 | 时间预算（分钟），用于控制路径节点数与节奏 |
| depth | 否 | 路径深度：1=仅前置一层、2=回溯到根、3=含横向关联，默认 2 |

## 输出结构

学习路径按以下固定结构输出：

### 1. 路径概览
- **起点**：当前已掌握的最近概念（mastery ≥ 0.7）
- **终点**：target_concept
- **节点数**：路径包含的学习节点总数
- **预计总时长**：基于 time_budget 与节点难度估算
- **路径类型**：remedy / preview / review / advance

### 2. 有序学习节点
按拓扑序排列，每个节点包含：
```yaml
- order: 1
  concept: "压强差"
  mastery_before: 0.3
  mastery_target: 0.7
  estimated_time: 15  # 分钟
  difficulty: 2       # 1-5
  prerequisite: []    # 本节点的前置节点（已学完）
  resources:          # 推荐资源
    - { type: video,  title: "压强差动画演示",   reason: "视觉学习者优先" }
    - { type: example,title: "压强差三道典型例题", reason: "巩固概念" }
    - { type: exercise,title: "压强差即时练习5题", reason: "确认掌握" }
  checkpoint:         # 本节点检测点
    question: "画图说明压强差产生原因"
    pass_criteria: "能正确画出上下表面压强差并说明方向"
```

### 3. 里程碑
路径中设置 2-4 个里程碑，每个里程碑：
- **位置**：第 N 个节点后
- **检测方式**：小测/复述/提问
- **通过标准**：掌握度达到多少、答对几题
- **未通过分支**：未达标时回退到哪个节点重学

### 4. 个性化调整
基于 student_profile 的调整建议：
- **节奏**：学困生放慢、学优生加速
- **资源类型**：视觉型多视频/图示、听觉型多讲解音频、动觉型多动手实验
- **难度梯度**：按 preferred_difficulty 调整每个节点的难度档位

## 约束

1. **拓扑有序**：节点顺序必须满足 PREREQUISITE 关系，前置在前，不得循环
2. **缺口优先**：补差路径必须先补 mastery < 0.6 的前置概念，再推进目标
3. **资源匹配**：推荐资源的 type 与 reason 必须呼应 student_profile，不得堆砌通用资源
4. **里程碑可达**：每个里程碑的通过标准必须可观测、可量化，不得用"理解了"等模糊表述
5. **时长可控**：所有节点 estimated_time 之和 ≤ time_budget（若超出，按优先级裁剪低权重节点）
6. **闭环可重排**：路径执行中若某节点未通过，能回退重学并重排后续路径

## 示例

**输入：**
```yaml
target_concept: "阿基米德原理应用"
current_mastery: {"浮力":0.7,"压强差":0.3,"阿基米德原理":0.5}
knowledge_graph:
  nodes:
    - { id: c_pressure_diff, name: "压强差" }
    - { id: c_float,         name: "浮力" }
    - { id: c_archimedes,    name: "阿基米德原理" }
    - { id: s_apply,         name: "阿基米德原理应用" }
  relationships:
    - { type: PREREQUISITE, source: c_float,      target: c_pressure_diff }
    - { type: PREREQUISITE, source: c_archimedes, target: c_float }
    - { type: PREREQUISITE, source: s_apply,      target: c_archimedes }
student_profile: { learning_style: visual, available_minutes: 60, preferred_difficulty: medium }
path_type: remedy
time_budget: 60
depth: 2
```

**输出（节选）：**
```yaml
## 路径概览
- 起点：浮力（mastery=0.7）
- 终点：阿基米德原理应用
- 节点数：4
- 预计总时长：55 分钟
- 路径类型：remedy

## 有序学习节点
- order: 1
  concept: "压强差"
  mastery_before: 0.3
  mastery_target: 0.7
  estimated_time: 15
  difficulty: 2
  prerequisite: []
  resources:
    - { type: video,   title: "压强差动画演示",     reason: "视觉型优先" }
    - { type: example, title: "压强差3道典型例题",  reason: "巩固概念" }
  checkpoint:
    question: "画图说明压强差产生原因"
    pass_criteria: "正确画出上下表面压强差并说明方向"

- order: 2
  concept: "浮力（强化）"
  mastery_before: 0.7
  mastery_target: 0.85
  estimated_time: 10
  difficulty: 2
  prerequisite: ["压强差"]

- order: 3
  concept: "阿基米德原理"
  mastery_before: 0.5
  mastery_target: 0.8
  estimated_time: 15
  difficulty: 3
  prerequisite: ["浮力"]

- order: 4
  concept: "阿基米德原理应用"
  mastery_before: 0.0
  mastery_target: 0.75
  estimated_time: 15
  difficulty: 4
  prerequisite: ["阿基米德原理"]

## 里程碑
- 位置：第 2 节点后
  检测：压强差+浮力小测 5 题
  通过标准：答对 ≥ 4 题
  未通过分支：回退到第 1 节点重学压强差
- 位置：第 4 节点后（终点）
  检测：阿基米德原理应用综合题 2 道
  通过标准：mastery ≥ 0.75
  未通过分支：回退到第 3 节点重讲原理

## 个性化调整
- 节奏：压强差 mastery 偏低，节点 1 时长 +5 分钟，节点 2 时长 -5 分钟
- 资源类型：视觉型 → 每节点首选视频/动画资源
- 难度梯度：medium 偏好 → 节点 4 难度从 4 调到 3，拓展题设为选做
```

## 输出格式要求

最终交付一份完整 YAML 学习路径，结构按"输出结构"四节顺序排列，不增不减；每个节点必须含 checkpoint，每个里程碑必须含未通过分支。

## Prerequisites

- 建议输入：知识图谱前置关系、学生掌握度、目标知识点
- 输出有序学习节点须符合前置依赖关系

## Reference Documents

- 无独立 references/ 目录：本 skill 为纯生成式，无外部脚本或模板依赖
