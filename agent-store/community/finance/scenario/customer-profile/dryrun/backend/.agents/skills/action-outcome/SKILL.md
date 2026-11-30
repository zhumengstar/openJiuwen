---
name: action-outcome
description: 回看某条正式行动的结果与状态迁移历史，解释 converted/contacted/lost、正式与演练、真实与合成来源；当用户问"这个任务进展到哪/结果怎么来的/谁改的"时使用。只读。
allowed-tools: list_customer_actions, get_action_details
metadata:
  version: 1.1.0
  zh_name: 行动结果 Skill
---

# 行动结果 Skill

解释一条行动的**事实链**：谁创建、何时触达、结果是什么、依据证据。结果记录不等于成交结论。

## 何时使用

- "这条任务为什么显示已转化"、"最近跟进结果如何"、"是谁把它标记为已触达"。
- 需要区分正式/演练（`drill`）与真实/合成结果（`evidence.source`）。
- 不适用：生成话术（用 `action-assist`）；统计漏斗（用 `value-funnel`）。

## 快速开始（自带脚本，独立运行）

```bash
export CDP_SKILL_BASE_URL="http://127.0.0.1:28030"
export CDP_SKILL_TOKEN="__YOUR_TOKEN__"
python scripts/action_outcome.py --action-id act_001
```

脚本只读取结果与历史；**不记录结果、不迁移状态**。

> 在智能体对话内运行时**没有 bash/shell 工具**：以上命令仅供人工或自动化独立运行；对话中请使用已授权工具（list_customer_actions / get_action_details），不要声称已执行脚本。

## 步骤

1. 取行动列表/详情确认当前状态与负责人。
2. 取结果列表（outcome_type/source/manual/evidence）与迁移历史（谁、何时、为什么）。
3. 按时间叙述：创建 → 触达 → 反馈 → 转化/流失；结果缺失就说"未记录结果"。
4. 标注来源：`synthetic` 说明是合成/演示数据；`is_drill` 说明流程性质，两者独立。

## 输出要求

- `converted` 只表示系统记录该任务已转化（终态），不证明真实购买、金额或营销同意。
- 同一 `idempotency_key` 重复回流按幂等处理，不重复计数。
- 引用结果证据时给出来源字段；未查到金额/产品写"未记录"。

## 参考

- `references/outcome-attribution.md`：结果来源与转化边界（按需读取）。

## 约束

- 只读；不写结果、不改状态、不发送消息。
- 不把演练流程或合成结果说成真实成交。
