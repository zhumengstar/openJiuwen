# asset-custody-reconciliation-scene-demo — 资产托管对账场景 Skill 组合包

> 本文件是 **Skill 组合包（含多个子 Skill）** 根目录的 README。
> - 组合包根目录：本 `README.md`（必填）
> - 每个子 Skill：各自目录下的 `SKILL.md`（必填）

| 中文名称 | 资产托管对账场景 Skill 组合包 |
| ---- | ------------------- |
| 英文名称 | asset-custody-reconciliation-scene-demo  |

覆盖资产托管对账场景的邮件附件下载、PDF 确认单解析、系统指令匹配认领、字段级数据比对全流程。基于 Playwright 浏览器自动化与本地 Python 脚本产出，供智能体运行时加载执行托管产品申购指令的对账处理。

## 基本功能

- 登录对账系统，筛选并统计待认领的基金/资管计划申购指令
- 导出 126 邮箱 / Coremail 邮箱邮件清单并下载 PDF 附件（合并去重）
- 两阶段解析 PDF 确认单（原始数据提取 → AI 结构化提取份额、手续费等关键字段）
- 按投资组合 + 确认金额 + 日期匹配指令与邮件附件
- 字段级数据比对（金额/份额/手续费）并生成差异报告
- 认领指令、确认份额、填写手续费、上传附件并在比对通过后提交
- 子 Skill 分工见下表

## 业务场景

| 维度 | 说明 |
|------|------|
| 关联场景 | [`../../../scenario/asset-custody-reconciliation-scene-demo/`](../../../scenario/asset-custody-reconciliation-scene-demo/) |
| 典型流程 | 检查指令（`investment-reconciliation`）→ 下载附件（`email-client`）→ 解析 PDF（`pdf-parser`）→ 匹配与比对（`data-comparison`）→ 认领确认与提交（`investment-reconciliation`） |
| 目标用户 | 资产托管/运营条线对账人员 |

## 子 Skill 清单

| 子目录 | 中文名称 | 职责 | 可独立触发 |
|--------|----------|------|------------|
| `investment-reconciliation/` | 主机对账 | 指令认领与份额确认主流程编排（登录系统、匹配、认领、提交） | 是 |
| `email-client/` | 邮件客户端 | 导出邮件清单并下载附件（Coremail REST / 126 IMAP / 126 POP3） | 是 |
| `pdf-parser/` | PDF 确认单解析 | 两阶段流水线提取确认单结构化数据（原始数据 → AI 提取） | 是 |
| `data-comparison/` | 数据比对 | 比对系统数据与确认单解析结果，生成差异报告 | 是 |

每个子目录必须包含符合标准的 `SKILL.md`。

## 目录约定

```
asset-custody-reconciliation-scene-demo/
├── README.md
├── investment-reconciliation/
│   └── SKILL.md
├── email-client/
│   └── SKILL.md
├── pdf-parser/
│   └── SKILL.md
└── data-comparison/
    └── SKILL.md
```
