# aml-case-assistant — 反洗钱案例研判助手 Skill 组合包

> 本文件是 **Skill 组合包（含多个子 Skill）** 根目录的标准 README。  
> - 组合包根目录：本 `README.md`（必填）  
> - 每个子 Skill：各自目录下的 `SKILL.md`（必填）  

| 中文名称 | 反洗钱案例研判助手 Skill 组合包 |
| ---- | ------------------- |
| 英文名称 | aml-case-assistant  |

覆盖反洗钱可疑交易案例结构化、调查提纲编制与投诉诉求初分等工作流，仅基于用户提供文本/结构化字段产出，不强制外部数据或 MCP。

## 基本功能

- 将可疑交易线索整理为结构化案例字段
- 生成反洗钱尽职调查提纲
- 对投诉内容进行诉求分类与初分
- 子 Skill 分工见下表

## 业务场景

| 维度 | 说明 |
|------|------|
| 关联场景 | [`../../../scenario/aml-case-assistant/`](../../../scenario/aml-case-assistant/) |
| 典型流程 | 接收可疑交易/投诉文本 → `complaint-intent-triage` 或 `aml-case-structurer` 初分/结构化 → `aml-investigation-outline` 生成调查提纲 → 交付研判材料 |
| 目标用户 | 反洗钱合规岗、案件调查人员、客诉处理人员 |

## 子 Skill 清单

| 子目录 | 中文名称 | 职责 | 可独立触发 |
|--------|----------|------|------------|
| `aml-case-structurer/` | 可疑交易案例结构化 | 将可疑交易线索整理为结构化案例字段 | 是 |
| `aml-investigation-outline/` | 反洗钱调查提纲 | 基于案例信息生成反洗钱尽职调查提纲 | 是 |
| `complaint-intent-triage/` | 投诉诉求初分 | 对投诉内容进行诉求分类与初分 | 是 |

每个子目录必须包含符合标准的 `SKILL.md`。

## 目录约定

```
aml-case-assistant/
├── README.md
├── aml-case-structurer/
│   └── SKILL.md
├── aml-investigation-outline/
│   └── SKILL.md
└── complaint-intent-triage/
    └── SKILL.md
```
