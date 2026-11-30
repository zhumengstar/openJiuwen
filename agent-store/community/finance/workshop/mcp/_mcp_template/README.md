# <中文名称>协议服务

> 本文件是 **MCP（Model Context Protocol 服务）** 资产的标准 README 模板。  
> 精品真源位于 `workshop/mcp/<mcp-name>/`；场景侧通过 `*.ref.yaml` 引用。

| 中文名称 | `<中文名称>协议服务` |
| ---- | ------------ |
| 英文名称 | <mcp-name>   |

`<一句话：本 MCP 代理/提供什么能力。>`

## 基本功能

- `<如：stdio 工具 → 远端 HTTP API>`
- 暴露工具见「工具清单」

## 业务场景

| 维度 | 说明 |
|------|------|
| 为何用 MCP | `<沙箱隔离 / 统一鉴权 / 多客户端复用>` |
| 关联场景 | [`../../../scenario/<scenario-name>/`](../../../scenario/<scenario-name>/) 或「跨场景」 |
| 关联 Skill | `<skill-name 或无>` |
| 上游服务 | `<URL 或内部模块>` |

## 架构

```
Agent / Skill  →  MCP（stdio 或 HTTP）  →  上游 API / 本地能力
```

## 安装与配置

```bash
pip install -r requirements.txt
cp .env.example .env
# 填写上游地址与可选 API Key
```

| 变量 | 说明 |
|------|------|
| `<ENV_NAME>` | `<说明>` |

## 启动

```bash
python server.py
```

## 工具清单

| 工具名 | 作用 |
|--------|------|
| `<tool_name>` | `<一句话>` |

## 目录约定

```
<mcp-name>/
├── README.md                 # 必填
├── server.py                 # 入口
├── requirements.txt
└── .env.example
```

## 安全

- 禁止提交真实密钥；`.env` 不入库
- 上游地址与鉴权仅通过环境变量配置
