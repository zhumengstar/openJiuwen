---
name: nba-plan
description: 解释单个客户的下一个最佳行动（NBA）候选：命中依据、被排除原因、目标产品与有效期；当用户问"这个客户下一步做什么/有什么推荐/为什么没推荐"时使用。NBA 是规则建议，不是客户 State。
allowed-tools: get_customer_states, list_customer_actions
metadata:
  version: 1.1.0
  zh_name: NBA 建议 Skill
---

# NBA 建议 Skill

把"系统为什么推荐/不推荐这个动作"讲清楚。**NBA 不是 State**，不改写客户需求，也不放宽资格。

## 何时使用

- "这个客户下一步做什么合适"、"为什么没有推荐"。
- 需要把建议与当前有效意图、可执行行动对齐。
- 不适用：生成话术（用 `action-assist`）；行动效果统计（用 `value-funnel`）。

## 快速开始（自带脚本，独立运行）

```bash
export CDP_SKILL_BASE_URL="http://127.0.0.1:28030"
export CDP_SKILL_TOKEN="__YOUR_TOKEN__"
python scripts/nba_plan.py --customer-id cust001
```

脚本只读 NBA 与状态接口；不发起行动、不发送消息。

> 在智能体对话内运行时**没有 bash/shell 工具**：以上命令仅供人工或自动化独立运行；对话中请使用已授权工具（get_customer_states / list_customer_actions），不要声称已执行脚本。

## 步骤

1. 取当前有效状态（确认依据仍有效）。
2. 取 NBA 候选：优先讲 `eligible=true` 的命中依据、目标产品与 `expires_at`。
3. 对 `eligible=false` 的候选说明排除原因（如无当前有效意图），"不适合 ≠ 低优先级"。
4. 如已有同类待办行动，说明避免重复创建。

## 输出要求

- 建议必须可追溯：`basis_refs`（如 `intent:education_fund`）与政策版本。
- 到期后建议失效：`expires_at` 之后不得当作仍然有效。
- 产品表述以正式材料为准；不承诺收益、不替代风险测评。

## 约束

- 不把 NBA 说成客户已确认需求，也不写回 State。
- 不自行放宽资格（required/alternatives/指标阈值）。
