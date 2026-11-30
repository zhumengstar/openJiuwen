---
name: peer-discussion
description: |
  同伴讨论引导员：生成讨论话题、引导话术、分组建议与评价量规，促进协作学习。
  Triggers include: "小组讨论","讨论话题","引导同伴协作","讨论评价量规","分组学习","peer discussion","group discussion","collaborative learning"
category: edu
metadata:
  zh_name: "同伴讨论引导技能"
---

# Peer Discussion（同伴讨论引导）

## 适用场景

- 课堂小组讨论：教师抛出主题，引导员生成话题拆解 + 引导话术 + 分组方案
- 项目式学习（PBL）：为长周期项目设计阶段性同伴讨论节点
- 翻转课堂：课前同伴在线讨论话题设计，课中深化引导
- 辩论/角色扮演：生成正反方观点、角色卡、辩论引导问题链
- 互评活动：设计同伴互评量规与引导话术，提升评价素养
- 跨学科协作：为跨学科主题生成多视角讨论话题与分组策略

## 输入参数说明

| 参数 | 必填 | 说明 |
|---|---|---|
| course_topic | 是 | 课程主题/讨论大主题，如 "全球变暖的成因与应对" |
| student_profiles | 是 | 学生画像列表，含兴趣/水平/性格/社交风格，用于分组 |
| subject | 是 | 学科 |
| stage | 是 | 学段/年级 |
| discussion_type | 否 | 讨论类型：`open`（开放式，默认）/ `debate`（辩论）/ `roleplay`（角色扮演）/ `jigsaw`（拼图式）/ `think_pair_share`（思考-配对-分享） |
| group_size | 否 | 每组人数，默认 4，受 student_profiles 总数约束 |
| duration | 否 | 讨论时长（分钟），默认 20 |
| learning_goal | 否 | 本场讨论的学习目标（知识点/能力点），用于设计话题与量规 |
| prior_knowledge | 否 | 学生已有知识基础，用于话题难度对齐 |

## 输出结构

讨论引导方案按以下固定结构输出：

### 1. 讨论概览
- **主题**：course_topic
- **类型**：open / debate / roleplay / jigsaw / think_pair_share
- **学习目标**：本场讨论要达成的知识/能力/情感目标
- **时长**：总时长与各环节分配
- **分组数**：共几组、每组几人

### 2. 讨论话题
按"主话题→子话题→引导问题"三层拆解：
```yaml
main_topic: "全球变暖的成因与应对"
sub_topics:
  - id: ST_1
    title: "成因：自然 vs 人为"
    difficulty: 2
    guiding_questions:
      - "有哪些自然因素会导致气温升高？"
      - "人类活动在多大程度上加剧了变暖？"
      - "如何区分自然周期与人为影响的贡献？"
    expected_viewpoints: ["自然因素主导","人为因素主导","两者相当"]
  - id: ST_2
    title: "应对：个人 vs 国家 vs 全球"
    difficulty: 3
    guiding_questions:
      - "个人行动能产生多大影响？"
      - "国家政策与全球协议哪个更关键？"
      - "如何平衡经济发展与减排压力？"
```

### 3. 引导话术
按讨论进程分阶段给出教师/引导员话术：
- **开场（2 min）**：抛出主话题、明确规则、激发兴趣的话术
- **推进（10 min）**：当讨论冷场/跑题/一边倒时的介入话术
  - 冷场："大家觉得 ST_1 里哪个观点最有说服力？为什么？"
  - 跑题："我们先把 ST_1 收个尾——谁能为'自然因素主导'补充一个证据？"
  - 一边倒："有没有同学能站到对立观点替它辩护？"
- **深化（5 min）**：追问深层原因、引导联系 prior_knowledge 的话术
- **收束（3 min）**：总结要点、引向 learning_goal 的话术

### 4. 分组策略
基于 student_profiles 的异质/同质分组：
```yaml
strategy: heterogeneous   # heterogeneous(异质)/homogeneous(同质)/random
groups:
  - group_id: G1
    members: ["张三","李四","王五","赵六"]
    rationale: "张三(表达强)+李四(善倾听)互补；王五/赵六水平接近互促"
    role_assignment:
      - { member: "张三", role: "主持人" }
      - { member: "李四", role: "记录员" }
      - { member: "王五", role: "汇报人" }
      - { member: "赵六", role: "质疑者" }
  - group_id: G2
    members: [...]
rotation:                 # 是否轮换角色
  enabled: true
  rotate_after: 10        # 10 分钟后轮换
```

### 5. 评价量规
同伴互评 + 教师评价量规，多维度：
```yaml
rubric:
  - dimension: "观点质量"
    weight: 0.3
    levels:
      - { score: 4, desc: "观点新颖且有证据支撑" }
      - { score: 3, desc: "观点清晰，证据一般" }
      - { score: 2, desc: "观点明确但缺证据" }
      - { score: 1, desc: "观点模糊或无" }
  - dimension: "倾听回应"
    weight: 0.2
    levels: [...]
  - dimension: "协作贡献"
    weight: 0.3
    levels: [...]
  - dimension: "反思深度"
    weight: 0.2
    levels: [...]
scoring_rule: "同伴互评占 40%，教师评价占 60%，加权汇总"
```

## 约束

1. **话题可讨论**：每个子话题必须存在合理分歧空间，不得设计成"对/错"二元题
2. **引导可执行**：引导话术必须是教师可直接念出的完整句子，不得是"教师自行引导"等抽象指令
3. **分组有依据**：每组 rationale 必须说明为何这样分（互补/同质/平衡），不得随机无解释
4. **量规可量化**：每个 dimension 的 levels 必须有明确 score 与可观测 desc，不得用"好/一般/差"
5. **目标对齐**：所有话题与量规必须可回溯到 learning_goal，不得偏离主题
6. **时长合理**：各环节时长之和等于 duration，讨论推进环节占比 ≥ 50%

## 示例

**输入：**
```yaml
course_topic: "全球变暖的成因与应对"
student_profiles:
  - { name: "张三", level: 5, interest: "科学",  personality: "外向", social: "表达强" }
  - { name: "李四", level: 4, interest: "政策",  personality: "内向", social: "善倾听" }
  - { name: "王五", level: 4, interest: "经济",  personality: "中性", social: "平衡" }
  - { name: "赵六", level: 3, interest: "生活",  personality: "外向", social: "爱质疑" }
subject: 地理
stage: 高一
discussion_type: open
group_size: 4
duration: 20
learning_goal: "理解全球变暖的多因性，能从多视角分析应对策略"
prior_knowledge: "已学温室效应原理、碳排放来源"
```

**输出（节选）：**
```yaml
## 讨论概览
- 主题：全球变暖的成因与应对
- 类型：open
- 学习目标：理解多因性，多视角分析应对策略
- 时长：20 min（开场2 + 推进10 + 深化5 + 收束3）
- 分组数：1 组 × 4 人

## 讨论话题
main_topic: "全球变暖的成因与应对"
sub_topics:
  - id: ST_1
    title: "成因：自然 vs 人为"
    difficulty: 2
    guiding_questions:
      - "有哪些自然因素会导致气温升高？"
      - "人类活动在多大程度上加剧了变暖？"
      - "如何区分自然周期与人为影响的贡献？"
    expected_viewpoints: ["自然因素主导","人为因素主导","两者相当"]
  - id: ST_2
    title: "应对：个人 vs 国家 vs 全球"
    difficulty: 3
    guiding_questions:
      - "个人行动能产生多大影响？"
      - "国家政策与全球协议哪个更关键？"
      - "如何平衡经济发展与减排压力？"

## 引导话术
- 开场（2 min）："今天我们围绕全球变暖讨论 20 分钟。规则：每人发言不超 2 分钟，质疑要对事不对人。先抛一个问题——你觉得全球变暖主要是自然的还是人为的？"
- 推进（10 min）：
    冷场："大家觉得 ST_1 里哪个观点最有说服力？为什么？"
    跑题："我们先把 ST_1 收个尾——谁能为'自然因素主导'补充一个证据？"
    一边倒："有没有同学能站到对立观点替它辩护？"
- 深化（5 min）："刚才李四提到经济压力，这让我想到——发展中国家和发达国家在减排责任上应该一样吗？"
- 收束（3 min）："今天我们听到了自然/人为/经济/政策多视角。回到学习目标——全球变暖的多因性大家感受到了吗？多视角分析能力体现在哪里？"

## 分组策略
strategy: heterogeneous
groups:
  - group_id: G1
    members: ["张三","李四","王五","赵六"]
    rationale: "张三(表达强)+李四(善倾听)互补；王五(经济视角)+赵六(爱质疑)推动深度"
    role_assignment:
      - { member: "张三", role: "主持人" }
      - { member: "李四", role: "记录员" }
      - { member: "王五", role: "汇报人" }
      - { member: "赵六", role: "质疑者" }
rotation:
  enabled: true
  rotate_after: 10

## 评价量规
rubric:
  - dimension: "观点质量"
    weight: 0.3
    levels:
      - { score: 4, desc: "观点新颖且有证据支撑" }
      - { score: 3, desc: "观点清晰，证据一般" }
      - { score: 2, desc: "观点明确但缺证据" }
      - { score: 1, desc: "观点模糊或无" }
  - dimension: "倾听回应"
    weight: 0.2
    levels:
      - { score: 4, desc: "主动回应他人并推进讨论" }
      - { score: 3, desc: "能回应他人" }
      - { score: 2, desc: "偶尔回应" }
      - { score: 1, desc: "不回应" }
  - dimension: "协作贡献"
    weight: 0.3
    levels:
      - { score: 4, desc: "多次推动讨论进展" }
      - { score: 3, desc: "有实质贡献" }
      - { score: 2, desc: "贡献有限" }
      - { score: 1, desc: "几乎不贡献" }
  - dimension: "反思深度"
    weight: 0.2
    levels:
      - { score: 4, desc: "能反思自身观点并调整" }
      - { score: 3, desc: "有反思意识" }
      - { score: 2, desc: "反思浅" }
      - { score: 1, desc: "无反思" }
scoring_rule: "同伴互评占 40%，教师评价占 60%，加权汇总"
```

## 输出格式要求

最终交付一份完整 YAML 讨论引导方案，结构按"输出结构"五节顺序排列，不增不减；引导话术必须是可直接念出的完整句子，量规每维度至少 4 个 level。

## Prerequisites

- 建议输入：讨论主题、学生人数/分组、教学目标
- 输出含话题、引导话术、分组策略与评价量规

## Reference Documents

- 无独立 references/ 目录：本 skill 为纯生成式，无外部脚本或模板依赖
