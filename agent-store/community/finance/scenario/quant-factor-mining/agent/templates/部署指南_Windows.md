# 部署指南 — Windows

本文档描述 **量化因子挖掘助手** OpenJiuwen Agent 的部署与验收。

能力路径：**workshop Skill + 大模型 + Agent 本地 factor_core**（校验 / 合成面板回测）。**不依赖 MCP。**

## 前置

- 已存在 `community\finance\workshop\skills\quant-factor-mining\SKILL.md`
- 配置 `.env`：
  - `FACTOR_AGENT_API_URL` / `FACTOR_AGENT_API_KEY` / `FACTOR_AGENT_MODEL_ID`
  - 无 LLM 联调时可设 `FACTOR_DEMO_MODE=1`

## 部署

```powershell
cd community\finance\scenario\quant-factor-mining\agent
.\scripts\deploy_agent_windows.ps1
.\scripts\verify_agent_windows.ps1
```

`deploy` 会校验 workshop Skill 存在、安装包并启动 `quant-factor-agent-serve`（默认 8092）。

`GET /health` 应包含 `workshop_loaded: true` 与 `skills`。

## API

| 路径 | 说明 |
|------|------|
| `GET /health` | 健康检查 |
| `POST /api/v1/chat/stream` | 对话 SSE；可选 `"demo": true` |
