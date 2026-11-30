# bond-assistant — 债券报价助手 DryRun

| 中文名称 | 债券报价助手 DryRun  |
| ---- | -------------- |
| 英文名称 | bond-assistant |

Web 前台 + Flask 业务后台 + OpenJiuwen Agent 端到端样板：演示群聊语料整理、报价解析、采纳与 MySQL 落库。

## 基本功能

- Web 前台：登录、房间、语料展示、报价采纳与落库（MySQL）
- Flask 业务后台：房间 / 聊天 / 采纳 API；解析经场景 Agent 编排（读取 Skill 提示词资产）
- OpenJiuwen Agent 对话：ReActAgent + `bond-quote-parse` Skill + `bond_parse_*` 工具
- 验收：`testcase/ut`（BCCP 无 LLM）与 `testcase/e2e`（解析工具链）

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 固收销售、交易员、运营人员 |
| 典型触发 | 收到债券申购群聊消息，需整理结构化报价表 |
| 金融子域 | 固收 |
| 输入 | 群聊语料、Excel/CSV/Markdown 空白或填好模板 |
| 输出 | 结构化报价表（BCCP）、采纳落库记录 |
| 演示对象 | 销售 Demo / 内部联调 / 验收 |
| 对应场景 | [`../`](../) bond-assistant |
| 依赖 Agent | [`../agent/`](../agent/)；本目录亦含可独立启动的 `agent/` |

## 架构概览

```
Web / Agent
  →  Agent 解析编排（bond_quote）+ Skill（模板 / 提示词 / 流程）
业务后台（房间、聊天、采纳、落库）← MySQL
```

## 快速开始

```bash
# 1. 进入目录
cd community/finance/scenario/bond-assistant/dryrun

# 2. 按系统打开部署文档并完成：配置 .env → 建库 → bootstrap → 下载前端资源 → 启动 → 登录验收
#    Windows: README_windows.md
#    Ubuntu:  README_ubuntu.md
```

部署文档索引：

| 系统 | 文档 |
|------|------|
| **Windows** | [README_windows.md](README_windows.md) |
| **Ubuntu** | [README_ubuntu.md](README_ubuntu.md) |

后续若增加其他系统，将新增对应 `README_<系统>.md`。

**与同机其他工程并存时端口建议**：本样板默认 Nginx `8510` / Flask `8511`（见 `.env.example`）；Agent 对话服务默认 `8090`（`BOND_AGENT_PORT`）。请按实际环境错开占用端口。

## 目录说明

| 路径 | 说明 |
|------|------|
| `frontend/` | 登录、房间、语料、报价展示 |
| `backend/` | Flask 业务 API；解析调用场景 Agent 编排 |
| `agent/` | Agent HTTP 服务（Skill + `bond_parse_*`） |
| `sql/init_bond_all.sql` | 建库建表与演示数据（样例为代号风格） |
| `scripts/` | bootstrap / start / stop / vendor 下载 |
| `testcase/` | `ut`（无 LLM）与 `e2e`（解析工具链） |

## 配置与安全

- 敏感配置仅放 `.env`（见 `.env.example`），禁止提交密钥
- 演示 SQL / 用例中的发行人为「示例*」占位（如 `示例投资发展有限公司`），券种代码可用代号（如 `25YT04`），不含真实机构名

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | [`../README.md`](../README.md) |
| Agent | [`../agent/README.md`](../agent/README.md) |
| workshop Skill | [`../../../workshop/skills/bond-quote-parse/`](../../../workshop/skills/bond-quote-parse/) |
