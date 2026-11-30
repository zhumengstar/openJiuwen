# WealthPilot 财富客户经理助手 Agent

| 中文名称 | 财富客户经理助手 Agent |
| ---- | --------------------- |
| 英文名称 | wealthpilot-agent |

> ⚠️ **合规声明**：本工程**不携带任何模拟/样例业务数据**（不含客户 PII、人名、机构名称、真实网关地址）。运行前请用 `workshop/mcp/wealth-mcp/scripts/make_templates.py` 生成空白 Excel 模板，自行填入已脱敏数据，规范见 [workshop/mcp/wealth-mcp/README.md](../../../workshop/mcp/wealth-mcp/README.md)「数据模板」。

基于 Java 17 / Spring Boot 3.2 + openJiuwen `agent-core-java` 的财富客户经理智能体：DeepAgent task-loop 编排客户/产品数据 MCP 工具与 6 个 workshop 技能（真源 `community/finance/workshop/skills/wealthpilot/`），提供客户 360、产品检索、到期提醒、资产配置诊断、营销文案初稿与客户初印象能力。行为基线源自 Python/FastAPI 参考实现（同一套 HTTP 契约，各代码 javadoc 留有对照记录）。

**本仓路径**：`community/finance/scenario/wealthpilot/agent/`

## 基本功能

- ReAct 智能对话：openJiuwen 运行时 DeepAgent task-loop，HTTP SSE 流式（`/api/sessions/{id}/chat`）；`CustomerConsistencyRail` 保证客户编号一致性、`ToolTrackingRail` 记录工具调用
- 客户 360 / 产品检索：经 `WealthMcpClient`（WebClient + Caffeine 缓存）调用财富数据 MCP，9 个工具（工具名/返回信封与 node v2.1.0 对齐，参数名统一 snake_case）
- 客户初印象：`/api/customers/{id}/first-impression/stream` 首屏 SSE 流式生成
- 管理页：MCP 服务 / 模型 / 技能热配置（连通性测试、技能导入导出 zip，文件系统真源）
- 数据面：`community/finance/workshop/mcp/wealth-mcp/`（Python 真源，:3101/:3102），`rest` / `excel` / `modules` / `bank-api` 四种数据源环境变量切换
- 前端：React SPA（Vite），构建产物 `dist/` 由后端直接托管

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 银行客户经理的财富业务对话助手（Web 入口） |
| 触发方式 | HTTP API（Bearer Token）；浏览器直接打开即 SPA |
| 输入 | 客户经理自然语言消息、会话 ID |
| 输出 | SSE 流式回复、客户 360 / 产品结构化结果、初印象总结 |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `wealthpilot-*`（Maven 多模块） | REST / 领域存储 / MCP 客户端 / openJiuwen 适配 |
| 技能引用声明 | `../skills/*.ref.yaml` | 指向 workshop 资产（6 个子 Skill，本目录不维护副本） |
| MCP 引用声明 | `../mcp/wealth-mcp.ref.yaml` | 指向 workshop 资产（Python MCP server ×2 + 四种数据源，本目录不维护副本） |
| 前端（内置） | `frontend/` | React SPA 源码（Vite 构建） |
| workshop 精品真源（Skill） | `community/finance/workshop/skills/wealthpilot/` | Skill 定义真源；开发仓运行时直接加载，发布包由 make-release.sh 拷贝内嵌 |
| workshop 精品真源（MCP） | `community/finance/workshop/mcp/wealth-mcp/` | 数据面真源；开发仓经 start-mcp.sh 直接定位，发布包由 make-release.sh 拷贝内嵌 |
| 验收 | `../testcase/` | UT（JUnit）+ E2E（启动脚本 + 探针） |

## 技术栈

- Java 17 / Spring Boot 3.2.5 / Spring Data JPA + SQLite（`hibernate-community-dialects`）/ Maven 3.9+
- SSE（Server-Sent Events）/ WebClient / MCP streamable-http / Reactor Core（Flux）
- openJiuwen `agent-core-java`（Agent 运行时）

## 架构图

简化版（Mermaid）：

```mermaid
flowchart TB
    UI[React SPA / Web] -->|HTTP / SSE| API[wealthpilot-api<br/>REST Controllers]
    API --> Auth[AuthInterceptor<br/>Bearer Token]
    API --> Agent
    subgraph Agent
        Runtime[OpenJiuwenAgentRuntime<br/>DeepAgent task-loop]
        Rails[Rails: CustomerConsistencyRail<br/>ToolTrackingRail]
    end
    Runtime --> Rails
    API --> MCP[WealthMcpClient<br/>WebClient + Caffeine Cache]
    MCP -->|streamable-http| S1[wealth-assistant-customer<br/>localhost:3101]
    MCP -->|streamable-http| S2[wealth-assistant-product<br/>localhost:3102]
    S1 & S2 -->|WEALTH_DATA_SOURCE| DS[rest / excel / modules / bank-api]
```

## 目录结构

```
agent/
├── README.md
├── metadata.json
├── pom.xml / make-release.sh
├── .env.example           # 凭证模板（禁止提交 .env）
├── wealthpilot-boot/      # 启动入口、配置、schema.sql
├── wealthpilot-api/       # REST DTOs & Controllers
├── wealthpilot-domain/    # JPA Entities、Repositories、StorageService
├── wealthpilot-mcp/       # MCP client SPI + WebClient 实现
├── wealthpilot-agent/     # AgentRuntime SPI + openJiuwen adapter
├── wealthpilot-common/    # 公共 DTOs & 工具
├── frontend/              # React SPA 源码（Vite；产物 dist/ 由后端托管）
├── start-backend.sh       # 后端启动（.env 装载 + 路径注入 + jar/dev 双模式）
└── start-mcp.sh           # 数据面起停（start|stop|restart|status）
```

## 快速开始

```bash
cd community/finance/scenario/wealthpilot/agent

# 1. 凭证（首次）：拷模板并填入真实模型网关地址/token
cp .env.example .env

# 2. 数据模板（仓库不带业务数据）：在 wealth-mcp 真源生成空白 Excel 并填入已脱敏数据
cd ../../../workshop/mcp/wealth-mcp        # 真源目录（发布包内为 mcp/wealth-mcp）
pip install -r requirements.txt -i https://pypi.tuna.tsinghua.edu.cn/simple
python scripts/make_templates.py          # 生成到 data/（已 gitignore）
cd -                                      # 返回 agent/；填写规范见 wealth-mcp/README.md「数据模板」

# 3. 前端（首次）：构建 SPA 产物（需 Node.js 18+）
cd frontend && npm install && npm run build && cd ..

# 4. 数据面（:3101/:3102）
bash start-mcp.sh

# 5. 后端（:8000，自动装载 .env、托管 frontend/dist）
bash start-backend.sh          # dev 模式（mvn install + spring-boot:run）
# WEALTHPILOT_RUN_MODE=jar bash start-backend.sh   # jar 模式（不依赖 Maven）
```

应用默认监听 `http://localhost:8000`（浏览器直接打开即 SPA）。验收探针见 [`../testcase/e2e/README.md`](../testcase/e2e/README.md)。

## 配置

`wealthpilot-boot/src/main/resources/application.yml`：

| 配置项 | 说明 | 默认值 |
|--------|------|--------|
| `wealthpilot.api-token` | Bearer Token | 空（未配置时 `/api/*` 全 401；`start-backend.sh` 经 `.env` 注入） |
| `wealthpilot.db-path` | SQLite 数据库路径 | `data/wealthpilot-java.db` |
| `wealthpilot.frontend-dist-path` | 前端构建产物目录 | 空（`start-backend.sh` 自动注入仓库 `frontend/dist`） |

openJiuwen 集成（`application.yml` 或环境变量）：

| 配置项 | 环境变量 | 说明 | 默认值 |
|--------|----------|------|--------|
| `wealthpilot.agent.openjiuwen.enabled` | `WEALTHPILOT_AGENT_OPENJIUWEN_ENABLED` | 是否启用 openJiuwen 运行时 | `true` |
| `wealthpilot.agent.openjiuwen.model-provider` | `WEALTHPILOT_AGENT_OPENJIUWEN_MODEL_PROVIDER` | 模型 Provider（OpenAI/OpenRouter 等） | `OpenAI` |
| `wealthpilot.agent.openjiuwen.api-base` | `WEALTHPILOT_LLM_BASE_URL` | LLM Base URL | `""` |
| `wealthpilot.agent.openjiuwen.model-name` | `WEALTHPILOT_LLM_MODEL` | 模型名称 | `""` |
| `wealthpilot.agent.openjiuwen.api-key` | `WEALTHPILOT_LLM_TOKEN` | API Key | `""` |
| `wealthpilot.agent.openjiuwen.max-iterations` | `WEALTHPILOT_AGENT_OPENJIUWEN_MAX_ITERATIONS` | ReAct 最大迭代次数 | `5` |

## 主要 API

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/health` | 健康检查 |
| GET | `/api/customers?search=` | 客户搜索（MCP 透传） |
| GET | `/api/customers/{id}/summary` | 客户 360 摘要（持仓/推荐/到期计数） |
| GET | `/api/products?keyword=&type=&riskRating=` | 产品搜索（MCP 透传） |
| GET/POST/PATCH/DELETE | `/api/sessions` | 会话 CRUD |
| GET | `/api/sessions/{id}/messages` | 消息列表 |
| POST | `/api/sessions/{id}/chat` | 对话 SSE（DeepAgent task-loop） |
| GET | `/api/customers/{id}/first-impression/stream` | 首屏印象 SSE（impression 模型流式） |
| GET/POST/PUT/DELETE | `/api/admin/mcp` | MCP 服务管理（含 `/{id}/test` 连通性） |
| GET/POST/PUT/DELETE | `/api/admin/model` | 模型管理（含 `/{id}/test`、`/test` 草稿 ping） |
| GET/POST/PUT/DELETE | `/api/admin/skills` | 技能管理（文件系统真源，含 `/export`、`/import` zip） |

除 `/api/health` 外，所有 `/api/**` 接口需携带 `Authorization: Bearer {api-token}`。

## 配置与安全

- 禁止提交 API Key；仅使用 `.env.example` 说明变量名
- 禁止提交业务数据：真源 `workshop/mcp/wealth-mcp/data/`（目录内 `.gitignore` 排除）、日志、SQLite 库均不入库
- 演示数据一律自行填入并脱敏（禁止真实客户 PII、真实机构名称），规范见 [workshop/mcp/wealth-mcp/README.md](../../../workshop/mcp/wealth-mcp/README.md)「数据模板」
