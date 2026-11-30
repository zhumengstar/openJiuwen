<div align="right">

[English](README_en-US.md) | [简体中文主入口](../README.md)

</div>

# 🔬 什么是 knowledge-scaffold

**knowledge-scaffold** 是一个面向企业知识工程的 Agentic AI 平台。它将业务领域的对象、操作、计算口径与数据映射组织成结构化的**知识包**，并连接业务数据源。智能体据此读取知识、查询数据和执行脚本，保留执行记录，帮助减少术语误解、字段猜测和计算错误。

本模块位于 `agent-solution` 主仓的 `common/knowledge-scaffold/`，聚焦**运行期消费**：`consumer/` 包含 React 控制台、FastAPI 后端、工作区运行时与智能体评测平台；主循环基于 **openJiuwen**，版本以[后端依赖声明](../consumer/backend/requirements.txt)为准。运行时还包含独立鉴权服务和可选 Solver 服务。知识包建模工具由独立仓库维护。

## 应用场景

knowledge-scaffold 面向需要遵循**领域语义与既定计算口径**的场景：

- **工程变更影响分析**：基于变更单、物料映射、库存与供应数据分析成本和周期影响。
- **生产流程规划**：基于设备、批次、物料和容量知识辅助生产计划决策。

领域知识包以经过校验的 ZIP 形式提供，再导入消费端使用。

## 核心特性

> ✅ 当前版本可用 · 🚧 规划/建设中

- ✅ **知识包驱动的智能体**
    + 导入知识包后，智能体即获得该领域的业务对象、操作、查询边界与受控脚本。
    + 知识包内容可在控制台在线浏览（objects / operations / scripts / mappings，Markdown 渲染）。
- ✅ **统一业务数据入口**
    + 业务对象经 `mappings/object-data-mappings.json` 映射到真实数据源的表与字段，查询不推测表名或字段。
    + 可插拔 provider：NL2SQL HTTP、NL2SQL 模板、MindsDB、DataAgent、Neo4j、HugeGraph，按工作空间与本体独立配置。
- ✅ **多 Agent 编排**
    + ReAct 主循环组织模型推理、工具调用、结果写回与终止判断；复杂任务可拆分为独立子任务并发 fan-out/fan-in 后汇总。
    + 全程 SSE 流式输出（`agent-stream.v2`）：模型思考、工具调用、子任务进度实时呈现，配套 Trace 运行轨迹面板。
- ✅ **长期记忆与知识演化**
    + 用户级记忆注入与显式记忆沉淀；智能体在运行中提出知识操作演化建议，**经人工评审通过后方可落库**。
- ✅ **分层配置与访问控制**
    + 三层配置作用域：**全局**（模型池、联网搜索、运维监控平台接入、Agent 参数）→ **工作空间**（模型选用、本体私有数据源、运行参数、观测、MCP）→ **个人**（偏好、主题）。
    + 模型密钥仅存全局层；工作空间只引用模型 profile，不接触 API Key。
- ✅ **协议与 SDK 扩展**
    + A2A、ACP 适配层与 SDK，外部系统可集成同一套运行能力。

## 系统架构

```mermaid
flowchart LR
  Package["知识包 .zip"]
  User["用户 / 外部系统"] --> Console["知识工程控制台（React）"]
  User --> SDK["SDK / A2A / ACP"]
  Package --> Console
  Console --> API["FastAPI"]
  SDK --> API
  API --> Loop["Agentic Orchestrator + ReAct Loop（openjiuwen）"]
  Loop --> Tools["工具注册与执行"]
  Tools --> Knowledge["知识上下文读取"]
  Tools --> Data["业务数据检索"]
  Tools --> Scripts["受控脚本执行"]
  Tools --> Memory["长期记忆"]
  Data --> Providers["MindsDB / NL2SQL / 图数据库 Provider"]
  API --> Workspace["工作区运行时 .onto-runtime"]
  Evaluation["评测平台"] --> API
```

一次典型请求：从控制台或协议入口进入 FastAPI，由 `AgenticOrchestrator` 创建运行状态，ReAct Loop 调用模型并按需触发工具；工具侧读取知识上下文、查询业务数据、执行受控脚本或派生子 Agent，结果经 SSE 事件流实时返回前端。

- **控制台**（运行期）：登录、蒙版式新手引导、新建对话（含 Trace 运行轨迹面板）、知识包工作台（整包目录在线浏览）、三层作用域配置中心。
- **编排器 / ReAct 循环**（运行期）：运行生命周期、轮次限额、取消与用量统计。
- **工作区运行时**：知识包、数据连接、会话与运行配置在 `.onto-runtime/` 下按工作区隔离。
- **评测平台**：基于场景测试用例离线评测智能体质量。

# 📦 安装指导

## 使用 Docker Compose 快速安装

适用于 Linux / WSL2 上的完整运行时。准备 Git、Docker 和 Docker Compose v2；首次启动还需能获取固定版本的 JiuwenBox 源码。源码检出见[主入口](../README.md#启动完整运行时)。

从 **`agent-solution` 主仓根目录**进入 Consumer。以下复制操作仅用于首次创建 `.env`，已有配置应直接编辑：

```bash
cd common/knowledge-scaffold/consumer
cp backend/.env.example backend/.env
```

在当前目录的 `backend/.env` 中配置认证参数，将占位符替换为独立配置值：

```dotenv
AUTH_SERVER_URL=http://auth-server:5056
AUTH_SERVER_ISSUER=http://auth-server:5056
AUTH_SERVER_ADMIN_TOKEN=<至少16个字符的独立随机值>
AUTH_BOOTSTRAP_ADMIN_PASSWORD=<首次启动使用的独立强密码>
MCP_TOKEN_SECRET=<至少32个字符且与其他凭据不同的随机值>
```

仍在 `consumer/` 目录启动：

```bash
bash ./run_docker.sh latest all
```

该入口准备 JiuwenBox 镜像和运行目录，再启动 Backend、Frontend、MCP、auth-server 与 JiuwenBox。直接运行 Compose 前须自行完成相同准备；发布包安装使用包内的 `deploy/deploy.sh`，详见[部署说明](../consumer/deploy/README.md)。

默认服务地址：

| 服务 | 地址 |
| --- | --- |
| 后端 API | `http://localhost:5055` |
| 前端控制台 | `http://localhost:8888` |

发起推理前，在控制台的“配置中心 → 全局配置 → 模型池”添加模型并设为默认；也可以在 `backend/.env` 中提供初始模型配置：

```dotenv
LLM_BASE_URL=<openai-compatible-base-url>
LLM_MODEL=<model-id>
LLM_API_KEY=<api-key>
```

## 本地开发安装

先按 [Consumer 快速开始](../consumer/README.md#快速开始)启动独立 auth-server 并保持运行。后端与前端分别使用新终端，以下两个准备代码块都从**主仓根目录**开始。

后端（先创建并激活虚拟环境；已有 `.env` 时保留原文件）：

```bash
cd common/knowledge-scaffold/consumer/backend
python -m venv venv
source venv/bin/activate
python -m pip install -r requirements.txt
cp .env.example .env
```

在 `backend/.env` 中设置 `AUTH_SERVER_URL` 和 `AUTH_SERVER_ISSUER` 为 `http://localhost:5056`，与本地 auth-server 的 issuer 保持一致；配置相同的管理令牌及独立的 `MCP_TOKEN_SECRET` 后，在同一后端终端运行：

```bash
python run.py
```

前端：

```bash
cd common/knowledge-scaffold/consumer/frontend
npm install
npm run dev
```

本地开发默认地址：

| 服务 | 地址 |
| --- | --- |
| 后端 API | `http://localhost:5055` |
| 前端开发服务 | `http://localhost:6600` |

Windows 用户如果遇到 Python 依赖安装路径过长，可以先启用系统长路径支持；详见 [consumer/README.md](../consumer/README.md)。

# 🚀 快速上手

1. **登录** — 首次启动创建管理员 `admin`，使用配置的 `AUTH_BOOTSTRAP_ADMIN_PASSWORD` 直接登录；之后可在账号安全页面主动修改密码。登录后的操作向导会带你完成初始化（可跳过，顶栏可重新打开）。
2. **配置模型** — 配置中心 → 全局配置 → 模型池：添加模型（密钥加密存储、仅存全局层）并设置默认。
3. **导入知识包** — 知识包工作台 → 导入（.zip）。
4. **配置数据源** — 在知识包工作台选择已导入的知识包，打开“数据源”页签，选择 provider、填写配置并测试后保存。数据源只属于当前工作空间下的这个知识包。
5. **提问** — 新建对话，尝试知识包的典型问题，例如"制造物料 MAT-3021 对应哪些设计版本？"，并可在右侧 Trace 面板查看每一步工具调用明细。

**_注意：_**

* **_请使用能力较强的 OpenAI-compatible 模型；模型能力不足可能影响工具调用稳定性与回答质量。_**
* **_思考类模型分析质量更好但耗时明显增加；对响应速度有要求时建议优先使用非思考模型。_**

# 💻 开发指南

模块结构（相对于 `common/knowledge-scaffold/`）：

```text
.
├── consumer/                 # 运行期主应用：后端、前端、部署脚本、SDK 和应用文档
├── auth-server/              # 独立鉴权服务
├── contracts/                # Solver 契约与一致性检查
├── solvers/                  # 独立可选 Solver 服务
└── docs/                     # 模块文档（多语言 README 等）
```

运行数据默认存放在 `consumer/.onto-runtime/`，各服务测试位于各自模块内。

开发验证：以下代码块分别从**主仓根目录**执行；Python 命令使用对应虚拟环境，前端先安装依赖。

```bash
# 后端测试
cd common/knowledge-scaffold/consumer/backend
python -m pip install -r requirements-test.txt
PYTHONPATH=. python -m pytest tests
```

```bash
# 前端验证
cd common/knowledge-scaffold/consumer/frontend
npm run lint
npm test
npm run build
```

源码启动（从主仓根目录执行）：

```bash
cd common/knowledge-scaffold/consumer
bash ./run_docker.sh latest all
```

构建发布包使用 `consumer/build.sh`，安装使用发布包内的 `deploy/deploy.sh`，完整步骤见[部署说明](../consumer/deploy/README.md)。

文档地图：

| 文档 | 内容 |
| --- | --- |
| [consumer/README.md](../consumer/README.md) | 主应用完整启动、运行时目录、配置和架构说明 |
| [consumer/backend/README-CN.md](../consumer/backend/README-CN.md) | 后端模块、接口入口、运行配置和测试方式 |
| [consumer/frontend/README.md](../consumer/frontend/README.md) | 前端页面、开发命令、运行流和验证命令 |
| [consumer/sdk/README.md](../consumer/sdk/README.md) | SDK 目录与发布说明 |
| [consumer/deploy/README.md](../consumer/deploy/README.md) | 镜像构建、部署包和安装说明 |

# ❓ FAQ

- **控制台能打开但对话失败** — 在“配置中心 → 全局配置 → 模型池”确认默认模型和连通性；若使用 `.env` 提供初始模型配置，再检查 `LLM_*` 变量。
- **业务数据查询没有结果** — 知识包只会查询*当前工作空间 + 当前知识包*的数据源；在知识包工作台选择对应知识包，打开“数据源”页签检查配置并重新测试。
- **Windows 安装依赖报路径错误** — 启用系统长路径支持，详见 [consumer/README.md](../consumer/README.md)。

# 许可证

本模块使用与主仓一致的 [Apache License 2.0](../LICENSE)。
[NOTICE](../NOTICE) 记录项目版权与归属。
Consumer 发布包根目录携带上述两个文件，任一文件缺失或为空时中止构建。
第三方开源组件仍受各自的许可证与声明约束；分发前需按实际镜像内容核对。

# 🤝 贡献方式

欢迎围绕以下方向提交 Issue 和 Pull Request：

- 知识包格式、导入校验和示例案例
- 业务数据 provider、图数据库 provider 和工具扩展
- Agent Loop、子智能体编排、记忆与演化策略
- 评测平台、用例生成、trace 回放和质量指标
- 文档、部署脚本和开发体验改进

提交前请保持改动聚焦，并在 PR 中说明验证方式、影响范围和可能的兼容性变化。
