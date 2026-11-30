---
name: ppt-craft-edu
description: |
  根据教案自动生成教学PPT大纲，含页面结构、配图建议与动画提示。
  Triggers include: "做课件","生成教学PPT","把教案转成幻灯片","设计课件大纲","课件结构","ppt","presentation","slides outline"
category: edu
metadata:
  zh_name: "课件生成助手技能"
---

# PPT Craft Edu（课件生成助手）

## 适用场景

- 教师根据已有教案快速生成课件大纲
- 新课课件框架搭建，再人工精修
- 单元复习课件结构生成
- 公开课课件骨架设计
- 将教学过程转化为可视化幻灯片结构

## 输入参数说明

| 参数 | 必填 | 说明 |
|---|---|---|
| lesson_plan | 是 | 教案内容，含教学目标、重难点、教学过程、作业等 |
| stage | 是 | 学段，决定语言风格与信息密度（小学宜图多字少，高中可文字密集） |
| subject | 否 | 学科，决定配图类型与示意风格 |
| slide_count | 否 | 期望幻灯片数量，不填则按教案环节自动估算 |
| style | 否 | 视觉风格：minimal/academic/vivid，默认 minimal |
| include_animation | 否 | 是否给出动画提示，默认 true |

## 输出结构

```yaml
title: 课件标题
subtitle: 副标题（课题/课时）
slides:
  - index: 1
    role: 封面/目录/导入/新知/例题/练习/总结/作业/结束
    title: 本页标题
    points:    # 要点列表
      - 要点1
      - 要点2
    visual:    # 配图建议
      type: 图表/示意图/实物图/公式/表格/无
      description: 具体配图描述
      source: 教材截图/自绘/网络合规素材
    animation:  # 动画提示
      - 对象: 动画方式与顺序说明
    speaker_note: 讲授提示（本页要说什么）
```

## 页面角色与对应环节映射

| 教案环节 | 课件页面角色 | 建议页数 |
|---|---|---|
| 课前 | 封面 + 目录 | 1-2 |
| 导入 | 导入页（情境/问题） | 1-2 |
| 探究 | 新知页（定义/定理/推导）+ 例题页 | 3-6 |
| 练习 | 练习页（分层） | 1-3 |
| 总结 | 总结页（思维导图/板书） | 1 |
| 作业 | 作业页 | 1 |
| 课后 | 结束页 | 1 |

## 约束

1. **信息量适中**：每页要点不超过 6 条，每条不超过 20 字；公式与长文本单独成页；避免"满屏文字"
2. **视觉层次清晰**：每页有明确标题，要点层级不超过 2 层；重点内容用色彩/字号区分
3. **环节对齐**：幻灯片顺序与教案教学过程顺序一致，不得跳过教案环节或新增教案未涉及内容
4. **配图有据**：配图建议须说明用途与来源，优先教材截图与自绘示意图，网络素材标注需确认授权
5. **动画服务教学**：动画提示须说明教学目的（如"分步呈现推导过程以引导学生跟随思考"），不得为动画而动画
6. **学段适配**：小学课件图多字少、色彩活泼；高中课件可公式与结构图为主、风格稳重

## 示例

**输入：**
```yaml
lesson_plan: |
  课题：函数单调性（高一数学）
  教学目标：说出单调性定义；用定义法证明
  教学过程：
    导入：气温图象引出"上升"的精确刻画
    探究：从图象到定义；定义法五步骤
    练习：基础判断 + 提高证明
    总结：思维导图
  作业：教材P79 1-3
stage: 高一
subject: 数学
style: minimal
```

**输出（节选）：**
```yaml
title: 函数的单调性
subtitle: 高一数学 · 人教版必修第一册 3.2.1
slides:
  - index: 1
    role: 封面
    title: 函数的单调性
    points: ["高一数学", "人教版必修第一册 3.2.1"]
    visual: {type: 无, description: 纯标题页}
    animation: []
    speaker_note: 引入课题，1分钟内进入
  - index: 2
    role: 导入
    title: 气温如何"精确地"上升？
    points:
      - "观察气温随时间变化图象"
      - "问题：如何用数学语言精确描述"上升"？"
      - ""x 增大 f(x) 也增大"够严谨吗？"
    visual:
      type: 图表
      description: 一日气温折线图，标注上升段
      source: 自绘
    animation:
      - 折线图: 先显示完整图，再高亮上升段
    speaker_note: 让学生尝试用自然语言描述，暴露不严谨
  - index: 3
    role: 新知
    title: 单调性定义
    points:
      - "设函数 f(x) 定义域为 D，区间 I⊆D"
      - "任意 x1,x2∈I，x1<x2"
      - "若 f(x1)<f(x2)，则 f(x) 在 I 上单调递增"
      - "关键词：某个区间 / 任意"
    visual:
      type: 示意图
      description: 递增图象 + 两点 x1,x2 标注
      source: 自绘
    animation:
      - 定义文字: 逐条呈现，"任意"二字最后红色高亮
    speaker_note: 强调"任意"不可少，举例反例
  - index: 4
    role: 新知
    title: 定义法证明五步骤
    points: ["取值", "作差", "变形", "定号", "结论"]
    visual: {type: 公式, description: 五步框图，配 f(x)=x² 在(0,+∞) 示例}
    animation:
      - 五步框图: 依次出现，每步配示例行
    speaker_note: 以 f(x)=x² 示范，重点停在"定号"步
  - index: 5
    role: 练习
    title: 分层练习
    points:
      - "基础：判断 f(x)=1/x 在(-∞,0) 单调性"
      - "提高：证明 f(x)=x+1/x 在[1,+∞) 单调递增"
    visual: {type: 无, description: 纯文字题干}
    animation: []
    speaker_note: 基础题口答，提高题板演
  - index: 6
    role: 总结
    title: 本课结构
    points: ["定义", "判定方法", "证明步骤"]
    visual: {type: 示意图, description: 思维导图三分支}
    animation:
      - 思维导图: 中心先出，三分支依次展开
    speaker_note: 师生共建，留时间抄记
  - index: 7
    role: 作业
    title: 课后作业
    points: ["教材 P79 第 1、2 题（基础）", "教材 P79 第 3 题（提高）"]
    visual: {type: 无, description: 无}
    animation: []
    speaker_note: 强调提高题注意定义域
```

## 输出格式要求

输出完整 YAML 课件大纲；本 skill 只产出大纲与配图/动画建议，不生成 .pptx 文件（实际制作可交给 ppt-creation skill）。

## Prerequisites

- 必填输入：教案内容（或知识点/教学目标）
- 本 skill 只产出 YAML 课件大纲与配图/动画建议，不生成 .pptx 文件

## Reference Documents

- 无独立 references/ 目录：本 skill 为纯生成式，无外部脚本或模板依赖
