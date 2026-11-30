# tools — 金融精品 Tools

本目录位于 workshop/tools/，存放可被 Skill、MCP 或场景工程复用的工具资产（**实现真源**）。场景侧通过 scenario/*/tools/*.ref.yaml 引用。

## 当前资产（清单）

当前无已发布 Tools 资产（目录留空，仅保留本 README 与 .gitkeep）。

| 英文名称 | 中文名称 | 关联场景 | 说明 |
|----------|----------|----------|------|

## 与其他目录的关系

| 目录 | 职责 |
|------|------|
| scenario/*/tools/ | 场景侧引用入口 |
| workshop/skills/ | 精品 Skill |
| workshop/mcp/ | 精品 MCP |

## 目录约定

```
<tool-name>/
├── README.md          # 必填：用途、依赖、用法（含中英文名称表）
└── ...
```

## 贡献说明

1. 说明输入输出与运行环境；不提交密钥与未脱敏数据
2. 真源只放本目录；场景侧加 ref
3. 新增资产后同步更新本清单与 [../../README.md](../../README.md)
4. 遵循仓库 [贡献指南](../../../../CONTRIBUTING.md)
