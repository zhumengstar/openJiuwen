# <中文名称>可运行样板

> 本文件是 **DryRun（可运行样板）** 资产的标准 README 模板。  
> 当 `scenario/<scenario-name>/dryrun/` 有实质内容（非仅 `.gitkeep`）时必须提供本文件。

| 中文名称 | `<中文名称>可运行样板`          |
| ---- | ---------------------- |
| 英文名称 | <scenario-name>-dryrun |

`<一句话：本 DryRun 演示什么。>`

## 基本功能

- `<端到端能力 1，如：Web 对话 + 解析 + 落库>`
- `<端到端能力 2>`

## 业务场景

| 维度 | 说明 |
|------|------|
| 演示对象 | `<销售 Demo / 内部联调 / 验收>` |
| 对应场景 | [`../`](../) `<scenario-name>` |
| 依赖 Agent | `<../agent 或本目录内嵌>` |

## 架构概览

```
<前端 / CLI>  →  <后端 / Agent>  →  <Skill / MCP / 外部服务>
```

## 快速开始

```bash
# 1. 配置
cp .env.example .env

# 2. 安装依赖
# <pip install -r requirements.txt | npm install | …>

# 3. 启动
# <启动命令>

# 4. 验收
# <打开 URL / 跑脚本 / 期望结果>
```

## 目录说明

| 路径 | 说明 |
|------|------|
| `<frontend/>` | `<说明>` |
| `<backend/>` | `<说明>` |
| `<scripts/>` | `<说明>` |

## 配置与安全

- 敏感配置仅放 `.env`（参考 `.env.example`），禁止提交密钥
- 演示语料须脱敏

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | `../README.md` |
| Agent | `../agent/` |
| workshop Skill/MCP/Tool | `../../../workshop/…` |
