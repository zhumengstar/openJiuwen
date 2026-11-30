# workshop — 金融可复用能力件

存放跨场景复用的 Skill / MCP / Tool 精品真源。业务样板与 Agent 实现在 `../scenario/`，
Agent 构建系统放在本目录的 [`builder/`](builder/) 子目录。

## 子目录与当前资产（与各目录 README 清单一致）

| 目录 | 定位 | 当前资产 |
|------|------|----------|
| [skills/](skills/) | 精品 Skill | **20** 个目录（9 组合包 + 11 原子；不含模板）；按叶子 Skill 计 **66** |
| [mcp/](mcp/) | 精品 MCP | **1** 个：`wealth-mcp`（财富数据协议服务） |
| [tools/](tools/) | 精品 Tools | **无**（目录留空，仅 README + `.gitkeep`；本发布批次不对外上架 Tools） |
| [builder/](builder/) | Agent 构建系统 | **3** 个：`base` / `intent-agent-builder` / `scheduling-agent-builder` |

明细以各子目录 README 为准：

- Skills 清单（含组合包叶子展开）：[`skills/README.md`](skills/README.md)
- MCP 清单：[`mcp/README.md`](mcp/README.md)
- Tools 清单：[`tools/README.md`](tools/README.md)
- Builder 清单：[`builder/README.md`](builder/README.md)

## 与场景的关系

```
scenario/*/skills|mcp|tools ──*.ref.yaml──► workshop/*
```

- 无明确场景归属的能力件只留在本目录，不硬建场景
- 场景内不要长期保留能力件实现副本

## 贡献说明

1. 按类型放入 `skills/`、`mcp/` 或 `tools/`，并更新对应 README 资产表与本页汇总数字
2. 不提交密钥与未脱敏语料；敏感配置仅用 `.env.example`
3. 遵循仓库 [贡献指南](../../../CONTRIBUTING.md)
