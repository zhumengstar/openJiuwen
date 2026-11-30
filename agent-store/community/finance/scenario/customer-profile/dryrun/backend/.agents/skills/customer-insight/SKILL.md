---
name: customer-insight
description: 解读单个客户的受控画像、行为事件与状态演化（意图/关系/指标/有效窗口/核验状态），用于拜访前准备与日常查询；当需要了解某位客户当前有效需求、关系或行动，或询问"这个客户现在怎么样"时使用。只读，不绕过服务端授权门卫。
allowed-tools: get_customer_states, list_customer_actions
metadata:
  version: 1.1.0
  zh_name: 客户洞察 Skill
---

# 客户洞察 Skill

只读解读单个客户：先说清"事实/客户陈述/推断/争议/未知"，再给经营切入建议。

## 何时使用

- 拜访/外呼前准备：需要该客户当前有效状态、有效窗口与核验情况。
- 日常查询："某客户现在有什么需求/关系/指标/待办"。
- 变化追溯：需要区分当前版本与历史版本（被取代/撤回/到期/纠错）。

不适用：批量圈选客户名单（用名单经营能力）；生成话术草稿（用 `action-assist` Skill）。

## 快速开始（自带脚本，独立运行）

本 Skill 自带只读取数脚本，**不依赖本项目代码**；把整个 `customer-insight/` 目录复制到任意位置即可运行：

```bash
export CDP_SKILL_BASE_URL="http://127.0.0.1:28030"   # 或 --base-url
export CDP_SKILL_TOKEN="__YOUR_TOKEN__"   # 或 --token；不要把真实 token 写进文档/仓库
python scripts/customer_brief.py --customer-id cust001
```

常用参数：`--include-history`（含历史版本）、`--with-actions`（同时列出行动）、`--json`（机器可读）、`--purpose`（业务用途，默认由服务端绑定）。

脚本只调用服务端公开接口，授权/脱敏/窗口裁决都在服务端完成；脚本不写任何数据。

> 在智能体对话内运行时**没有 bash/shell 工具**：以上命令仅供人工或自动化独立运行；对话中请使用已授权工具（get_customer_states / list_customer_actions），不要声称已执行脚本。

## 步骤

1. 取当前受控状态（含有效窗口、`verification`、`is_current_effective`）。
2. 需要时补该客户行动（状态、依据是否变化、同意是否允许）。
3. 按主题归纳：需求 / 关系 / 指标 / 风险，逐条给出证据与窗口。
4. 明确标注"有效推断"或"已核验"；无独立核验记录时不得称"已确认"。
5. 给 1—3 条可执行建议，说明依据；不承诺收益、不替代合规审查。

## 输出要求

- 三时间分开：业务发生时间 / 系统接收时间 / 状态生效时间；引用 `display_*` 权威日期，不自行换算。
- 非当前版本必须给出成因（`superseded`/`revoked`/`expired`/`future`/`corrected`）。
- 不确定就写"未知/本次未返回"，不得推断为"不存在"。

## 参考

- `references/state-semantics.md`：字段语义、窗口规则、核验口径（按需读取，不必一次全读）。

## 约束

- 只读：不创建任务、不迁移状态、不写回画像、不改同意。
- 工具/脚本返回已由服务端完成授权与脱敏；不请求超出当前用途与接收方范围的数据。
- 不自行放宽授权、不猜测账号、不据缺失字段断言"系统未记录"。
