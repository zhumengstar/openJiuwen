---
name: action-assist
description: 为已存在的正式行动生成受控话术草稿，并在生成结束时重验依据、资格与同意；生成不等于发送。当客户经理需要针对某条待办行动准备沟通内容，或需要判断某行动当前是否可执行时使用。
allowed-tools: list_customer_actions, get_action_assist
metadata:
  version: 1.1.0
  zh_name: 行动助手 Skill
---

# 行动助手 Skill

基于**已存在的正式行动**生成沟通草稿。草稿只是建议文本，不等于触达事实，也不改变行动状态。

## 何时使用

- 需要为某条行动（`action_id`）准备拜访/外呼话术草稿。
- 需要判断该行动当前是否被依据变化、资格或同意阻断。
- 不适用：发起行动、迁移状态、记录结果（走正式接口，不由本 Skill 直接写）。

## 快速开始（自带脚本，独立运行）

本 Skill 自带脚本，**不依赖本项目代码**；复制整个 `action-assist/` 目录即可运行：

```bash
export CDP_SKILL_BASE_URL="http://127.0.0.1:28030"
export CDP_SKILL_TOKEN="__YOUR_TOKEN__"   # 不要把真实 token 写进文档/仓库
python scripts/action_gate.py --action-id act_001
```

常用参数：`--json`（原始决策）、`--fail-if-blocked`（被阻断时以退出码 5 结束，便于自动化串联）。

脚本只读调用服务端"行动协助"入口（服务端重验并留审计），不发送任何消息、不写结果。

> 在智能体对话内运行时**没有 bash/shell 工具**：以上命令仅供人工或自动化独立运行；对话中请使用已授权工具 `get_action_assist`（与脚本同一服务端入口），不要声称已执行脚本。

## 步骤

1. 调用 `get_action_assist(action_id=...)` 取行动协助决策：依据是否变化、资格合同、指标硬门、同意决策。
2. 任一环节不允许（`allow=false`）→ 如实说明阻断原因，**不输出草稿**，也不要再次索要草稿文本。
3. 允许 → 若要给模型草稿，把草稿全文放进 `draft_text` 再调用一次 `get_action_assist`：服务端会在草稿产出后重验并记录 `draft_source=llm`；不传 `draft_text` 得到的是服务端模板草稿（`draft_source=template`，非模型生成）。两种都标注"未发送"。
4. 生成期间若出现撤权/同意到期/依据变化，停止输出（结束门禁；运行结束服务端会再重验一次，阻断时以服务端结论为准）。

## 输出要求

- 明确区分：行动事实（状态/负责人/revision）、依据、资格、同意四类信息。
- 阻断时给出可执行下一步（如"恢复同意""重新确认依据"），不承诺一定能通过。
- 引用权威日期字段，不自行换算。

## 参考

- `references/assist-gate.md`：阻断原因码、门禁顺序与话术红线（按需读取）。

## 约束

- 不自行放宽资格（required/alternatives/指标阈值/政策版本）。
- 不把草稿当已触达；不写回客户 State；不创建/完成行动。
- 不发送短信/App 消息；真实触达必须走渠道预检→确认→执行流程。
