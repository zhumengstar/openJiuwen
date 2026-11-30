# bond-assistant Agent 部署指南（Linux）

**agent-store** — 路径 `community/finance/scenario/bond-assistant/agent/`。

本文档描述本工程 **OpenJiuwen Agent** 服务的部署与验收。加载 workshop Skill `bond-quote-parse`，通过 `bond_parse_*` 工具完成语料模板、校验与解析；Skill **精品源**在 `community/finance/workshop/skills/bond-quote-parse`。

## 前置

- Python **3.11+**
- 同 monorepo 已存在 `community/finance/workshop/skills/bond-quote-parse`
- 已填写 `bond-assistant/agent/.env`（或场景约定路径下的 `.env`）：
  - **LLM**：`BOND_QUOTE_API_URL`、`BOND_QUOTE_API_KEY`、`BOND_QUOTE_MODEL_ID`（对话与解析共用）
- 从 Windows 复制文件后，建议 `sed -i 's/\r$//' .env scripts/*.sh`

## 1. 配置环境

```bash
cd community/finance/scenario/bond-assistant/agent
cp .env.example .env
# 编辑 .env
```

## 2. 一键部署 Agent HTTP 服务

```bash
./scripts/deploy_agent_linux.sh
```

验证：

```bash
curl -s http://127.0.0.1:8090/health
```

应见 `workshop_loaded: true`，以及已注册的 skill / 工具相关字段（端口以 `.env` 中 `BOND_AGENT_PORT` 为准，默认 `8090`）。

## 3. 停止服务

```bash
./scripts/stop_agent_linux.sh
```

## 4. 运行验收测试

```bash
export BOND_AGENT_URL=http://127.0.0.1:8090
./scripts/verify_agent_linux.sh
```
