# mcp — 金融精品 MCP

本目录位于 `workshop/mcp/`，存放跨场景可复用的精品 MCP 服务（**实现真源**）。场景侧通过 `scenario/*/mcp/*.ref.yaml` 引用。

## 目录定位

`mcp` 聚焦「连什么、调什么」——对接金融系统、数据源及第三方服务的标准化 MCP 实现。

## 当前资产（清单）

当前共 **1** 个 MCP 资产（不含模板 `_mcp_template`）。

| 英文名称 | 中文名称 | 关联场景 | 说明 |
|----------|----------|----------|------|
| `wealth-mcp` | 财富数据协议服务 | [`wealthpilot`](../../scenario/wealthpilot/) | 财富数据 MCP 服务器（客户 :3101 / 产品 :3102 共 9 个工具），`rest` / `excel` / `modules` / `bank-api` 四种数据源环境变量切换 |

## 与其他目录的关系

| 目录 | 职责 |
|------|------|
| `scenario/*/mcp/` | 场景侧引用入口 |
| `workshop/skills/` | 精品 Skill |
| `workshop/tools/` | 精品 Tools |

## 目录约定

```
<mcp-name>/
├── README.md          # 服务说明、配置与工具清单（含中英文名称表）
├── server.py          # 或其它服务入口
├── requirements.txt
└── .env.example
```

## 贡献说明

1. 说明鉴权、环境变量与部署依赖；不提交密钥
2. 真源只放本目录；场景侧加 ref
3. 遵循仓库 [贡献指南](../../../../CONTRIBUTING.md)
