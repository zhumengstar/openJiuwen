# risk-llm-coach · 风险智能交互 Web 演示


| 中文名称 | 银行风控智能交互可运行样板         |
| ---- | --------------------- |
| 英文名称 | risk-llm-coach-dryrun |

以自然语言对话方式统一编排 6 个银行风控引擎（全部**教学模拟数据**）：

| 诉求主题 | 引擎 |
|----------|------|
| 流动性覆盖率 LCR / NSFR / 缺口 / 挤兑 | bank-liqrisk-kit |
| 市场风险 VaR / sVaR / 标准法资本 / 压力 | bank-mktrisk-kit |
| 操作风险损失 / RCSA / KRI / 资本 | bank-oprisk-kit |
| FTP 内部资金定价 / 客户盈利 | bank-ftp-transfer-pricing |
| 债项违约概率 / 评分卡 / Logistic | debt-risk-logistic-model |
| 企业主体评级 / 违约概率 | entity-risk-logistic-model |

> ⚠️ 全部数据为随机合成模拟数据，监管系数为教学示意值；路由与讲解结果仅供
> 学习演示，不可直接用于银行生产合规与监管报送。

## 基本功能

- **对话式编排**：客户用一句话提出风险诉求，自动识别意图并路由到对应风控引擎
- **规则 + 大模型双路由**：关键词加权评分离线可用；配置 MAAS 后由大模型精化引擎与参数（调用失败自动沿用规则结果）
- **隔离执行**：以 `multiprocessing(spawn)` 子进程逐引擎隔离运行，规避同名包与依赖差异冲突
- **结果统一呈现**：指标卡片、结构化章节、计算过程摘要（Markdown）与引擎产物 PNG 图表
- **引擎文档在线查看**：按引擎查看业务介绍与算法规格（公式 ↔ 代码）文档
- **可选大模型讲解**：大模型生成自然语言总结，未配置时回退本地模板，任何环境均可运行

## 业务场景

| 维度 | 说明 |
|------|------|
| 演示对象 | 销售 Demo / 内部联调 / 风控场景教学演示 |
| 对应场景 | [`../`](../) `risk-llm-coach` |
| 依赖 Agent | [`../agent/coach/`](../agent/)（编排核心）及 6 个场景引擎（liqrisk / mktrisk / oprisk / ftp / debt / entity） |
| 输入 | 客户自然语言诉求（如「分析流动性覆盖率 LCR 是否达标」） |
| 输出 | 路由结果、指标卡片与章节、计算过程摘要、PNG 图表与业务文档 |

## 架构概览

```
浏览器聊天页 (frontend/index.html)
   │ POST /api/chat {message}
   ▼
FastAPI 后端 (backend/app.py, :5306)
   │ coach.coordinator.handle_message
   │   ├─ 路由：关键词规则（registry.engines.yaml）+ 大模型精化（可选）
   │   ├─ 执行：multiprocessing(spawn) 隔离子进程（run_job_file，单引擎隔离）
   │   └─ 讲解：大模型自然语言总结 / 回退模板
   ▼
6 个风控引擎 agent 包 → output/artifacts/{run}/result.json + PNG 图表
```

## 快速开始

```powershell
cd dryrun
pip install -r requirements.txt
# Windows：
.\start.ps1
# Linux/macOS：
bash start.sh
```

访问 **http://127.0.0.1:5306/** 打开聊天页；接口文档见 /docs。

手动启动：
```bash
python backend/app.py        # 后端 :5306
```

## API

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/chat` | 客户消息 → 路由+执行+讲解 |
| GET | `/api/engines` | 可编排引擎清单 |
| GET | `/api/engine/{id}/doc?kind=intro|algorithm` | 引擎业务逻辑/算法规格文档 |
| GET | `/api/artifact?path=...` | 引擎产物（`.png`/`.csv`/`.md`/`.json`；PNG 可内联） |
| GET | `/api/health` | 健康检查 |

## 大模型配置（可选）

复制 `.env.example` 为 `.env` 并填写 MAAS 配置后，路由精化与结果讲解由
大模型完成；未配置时自动回退本地关键词路由与讲解模板（任何环境可运行）。

## 目录说明

| 路径 | 说明 |
|------|------|
| `backend/app.py` | FastAPI 后端 |
| `frontend/index.html` | 聊天 + 结果展示单页 |
| `config.py` / `.env.example` | 共用配置 |
| `start.ps1` / `start.sh` | 启动脚本 |
| `../agent/coach/` | 编排核心（路由/执行器/讲解/文档读取） |

## 配置与安全

- 端口、脚本与环境变量通过 `.env` 覆盖（复制 `.env.example`），默认端口 5306
- 大模型配置仅放在 `.env`，禁止提交 API Key；未配置时自动回退本地关键词路由与讲解模板
- 引擎产物经 `/api/artifact` 受控访问（仅 `.png`/`.csv`/`.md`/`.json`），禁止目录穿越；全部数据为随机合成模拟，演示语料须脱敏
- 路由与讲解结果仅供学习演示，不替代任何监管口径

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | `../README.md` |
| Agent | `../agent/` |
| workshop Skill/MCP/Tool | 无引用 |

## License

Apache License 2.0，详见 ../LICENSE。
