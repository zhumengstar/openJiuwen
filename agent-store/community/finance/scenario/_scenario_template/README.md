# <中文场景名>

> 本文件是 **业务场景** 资产的标准 README 模板。  
> 复制本目录为 `scenario/<scenario-name>/` 后，按下方字段填写并删除本提示块。  
> 英文名称与目录名一致，使用短横线英文词（如 `bond-assistant`），不要用数字编号。

| 中文名称 | `<中文场景名>`       |
| ---- | --------------- |
| 英文名称 | <scenario-name> |

`<一句话概述：本场景解决什么问题。>`

## 基本功能

- `<功能点 1>`
- `<功能点 2>`

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | `<如：投行销售、风控分析师>` |
| 典型触发 | `<如：收到报价群消息、贷后检查到期>` |
| 金融子域 | `<如：固收 / 零售银行 / 合规>` |
| 输入 | `<语料、表单、API…>` |
| 输出 | `<结构化结果、报告、工单…>` |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `agent/` | 有内容 / 空 | Agent 实现；有内容时须有 `agent/README.md` |
| `dryrun/` | 有内容 / 空 | 可运行样板；有内容时须有 `dryrun/README.md` |
| `skills/` | 有内容 / 空 / 仅引用 | 多为 `*.ref.yaml` → `workshop/skills` |
| `mcp/` | 有内容 / 空 / 仅引用 | 多为 `*.ref.yaml` → `workshop/mcp` |
| `tools/` | 有内容 / 空 / 仅引用 | 多为 `*.ref.yaml` → `workshop/tools` |
| `dataset/` | 有内容 / 空 | 脱敏样例数据 |
| `model/` | 有内容 / 空 | 模型相关资产 |
| `doc/` | 有内容 / 空 | 额外文档 |
| `testcase/` | 有内容 / 空 | 测试用例 |

## workshop 引用

- skill: `<skill-name 或「无」>`
- mcp: `<mcp-name 或「无」>`
- tool: `<tool-name 或「无」>`

## 如何运行

优先查看 `dryrun/` 下 README；无 dryrun 时查看 `agent/` 下 README。
