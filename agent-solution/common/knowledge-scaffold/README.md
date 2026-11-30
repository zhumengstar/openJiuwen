# knowledge-scaffold

[English](docs/README_en-US.md) | 简体中文

`knowledge-scaffold` 是一个面向企业知识工程的 Agentic AI 平台。它把领域对象、业务规则、确定性脚本、数据映射和评测用例组织成可版本化的**知识包**，让智能体在明确的知识语义、数据边界和执行规则内完成问答、查询与计算。

平台解决的核心问题不是“让大模型记住更多内容”，而是减少企业场景中的术语误解、字段猜测、规则编造和数值错算：

- 领域概念、关系和操作由知识包定义；
- 业务对象通过映射连接真实企业数据；
- 复杂数值计算可由知识包中的 Python 脚本确定性执行；
- 推理过程保留知识读取、数据查询、工具调用和脚本执行记录；
- 知识包支持多版本共存，会话可以锁定创建时使用的知识版本。

> 当前公开运行时边界包含 Consumer、统一鉴权和可选 Solver 服务。完整运行需要配置模型服务、认证参数和业务数据源，推荐在 Linux 或 WSL2 中使用 Docker Compose 部署；知识包建模工作台由独立仓库维护。

## 为什么使用 knowledge-scaffold

通用大模型擅长语言理解和任务规划，但企业推理还需要可控的知识、数据与计算。knowledge-scaffold 将不同职责放到最适合的执行层：

| 企业场景中的问题 | knowledge-scaffold 的处理方式 |
| --- | --- |
| 模型不了解内部术语和对象关系 | 使用知识包中的对象、关系、别名和操作定义建立领域语义 |
| 模型猜测数据库表名或字段名 | 使用对象数据映射和独立 Provider 查询真实数据 |
| 多步数值计算容易漏算、错算 | 将计算交给知识包脚本，在 JiuwenBox 沙箱中执行 |
| 知识包升级影响已有推理 | 同一知识包多版本共存，会话锁定所使用的版本 |
| 推理过程难以定位问题 | 通过 SSE Trace、工具调用、脚本记录和评测结果追踪执行链路 |

## 核心组成

| 模块 | 目录 | 作用 |
| --- | --- | --- |
| 知识消费与推理 | [`consumer/`](consumer/) | React 控制台、FastAPI、openJiuwen Agent Runtime、MCP、SDK 和部署脚本 |
| 知识包建模 | 独立建模仓库 | 从业务资料生成、检查、评测、优化和导出知识包；不属于 Consumer 发布包 |
| 统一鉴权 | [`auth-server/`](auth-server/) | 独立 OAuth2/OIDC 子集服务，供 Consumer 运行时使用 |

## 核心能力

### 知识包导入与版本管理

- Consumer 导入经过校验的知识包并提供对象、操作、脚本和映射浏览；知识包由独立建模工具生成。
- 支持同一知识包多个版本共存、激活版本切换和按版本查看内容；
- 已被会话引用的版本不能直接删除，避免历史会话失去执行语义；
- 支持旧知识包导入、对象别名和字段别名转换。

### 知识驱动的 Agent 推理

- Agent 主循环基于 openJiuwen，使用 ReAct 模式组织规划、工具调用和结果回写；安装版本以[后端依赖声明](consumer/backend/requirements.txt)为准；
- openJiuwen ContextEngine 管理模型上下文窗口；
- 支持知识读取、业务数据查询、脚本执行、联网搜索、长期记忆和子 Agent 编排；
- 通过 `agent-stream.v2` SSE 协议输出回答、思考摘要、工具进度、子任务进度和最终状态；
- 明确选择知识包创建的会话会锁定当时的知识包版本，切换激活版本只影响新会话。

### 企业数据连接

业务数据源按 `workspace_id + ontology_id` 隔离配置。同一知识包的多个版本共享知识包级数据连接；版本锁定的是知识语义，不会复制业务数据。

| Provider | 用途 |
| --- | --- |
| `nl2sql_http` | 调用标准 NL2SQL HTTP 服务 |
| `nl2sql_template` | 优先使用知识包 SQL 模板，未命中时回退 NL2SQL 服务 |
| `mindsdb` | 调用 MindsDB Agent 或查询能力 |
| `dataagent` | 调用 DataAgent REST 服务 |
| `neo4j` | 查询 Neo4j 实体、关系和路径 |
| `hugegraph` | 查询 HugeGraph 图数据 |

### 安全执行、协议与可观测性

- 知识包脚本通过 `execute_script` 执行；默认 `legacy` 保持本地兼容，显式启用 `prefer` 后优先提交给独立 JiuwenBox 容器，并在不支持时审计后回落本地；
- JiuwenBox 使用只读运行时挂载、策略文件、Unix Domain Socket 和容器隔离约束脚本权限；
- MCP 服务作为独立进程运行，支持 Streamable HTTP 和 SSE；
- 后端提供 A2A 与 ACP 适配接口，复用同一套编排器和工作空间权限；
- 支持会话 Trace、工具调用明细，以及纯本地的运行观测（总览、运行列表、运行详情）。

## 典型场景

### 生产流程规划

生产流程场景可以覆盖批次计划、设备负荷、缓冲容量、产品产出、能耗、成本和经营指标评估。推理链路将模型擅长的理解与规划和确定性计算分开：

```text
批次计划结构化输入
  → 知识包操作路由
  → 业务数据源查询
  → JiuwenBox 确定性脚本计算
  → 负荷、容量和经营指标结论
```

### 工程变更影响分析

工程变更场景可以覆盖设计变更、物料映射、库存与供应、生产进度、成本和切换周期分析：

```text
变更单或物料问题
  → 知识包对象与字段映射
  → 企业数据查询
  → 变更影响、成本和周期分析
```

## 五分钟快速启动

### 前置条件

- Linux 或 WSL2；
- Git；
- Docker 20.10+；
- Docker Compose v2；
- 能够访问 GitCode，首次启动会拉取固定版本的 JiuwenSwarm/JiuwenBox 源码；
- 端口 `5055`、`7488` 和 `8888` 空闲。

### 启动完整运行时

本模块位于 `agent-solution` 主仓的 `common/knowledge-scaffold/`。首次检出源码：

```bash
git clone --branch common https://gitcode.com/openJiuwen/agent-solution.git
cd agent-solution/common/knowledge-scaffold/consumer
```

已有主仓检出时，从主仓根目录执行以下命令进入同一位置：

```bash
cd common/knowledge-scaffold/consumer
```

以下源码启动命令均在该 `consumer/` 目录执行。首次创建环境文件；已有文件时直接编辑，保留已有配置：

```bash
cp backend/.env.example backend/.env
```

编辑当前目录下的 `backend/.env`，将下列占位符替换为自行配置的值：

```dotenv
AUTH_SERVER_URL=http://auth-server:5056
AUTH_SERVER_ISSUER=http://auth-server:5056
AUTH_SERVER_ADMIN_TOKEN=<至少16个字符的独立随机值>
AUTH_BOOTSTRAP_ADMIN_PASSWORD=<首次启动使用的独立强密码>
MCP_TOKEN_SECRET=<至少32个字符且与其他凭据不同的随机值>
```

仍在 `consumer/` 目录启动服务：

```bash
bash ./run_docker.sh latest all
```

Solver 为独立可选服务，不随默认启动，也不进入 Consumer 发布包。需要联调时，先单独构建 Solver 镜像，再显式启用 overlay：

```bash
bash ../solvers/ortools/build_image.sh latest amd
SOLVER_SERVICE_TOKEN_FILE=/path/to/solver-token bash ./run_docker.sh latest solver
```

`run_docker.sh` 会先构建固定提交的 JiuwenBox 镜像，再通过 Compose 启动 backend、frontend、auth-server、MCP 和 JiuwenBox。源码部署使用该脚本完成镜像和运行目录准备；直接调用 Compose 前须自行完成同样的准备，保证 JiuwenBox 镜像标签一致且认证配置完整。发布包安装使用包内的 `deploy/deploy.sh`，步骤见[部署说明](consumer/deploy/README.md)。

| 服务 | 地址 |
| --- | --- |
| 控制台 | `http://localhost:8888` |
| Consumer API | `http://localhost:5055` |
| MCP 健康检查 | `http://localhost:7488/health` |

首次登录使用 `admin` 和你配置的 `AUTH_BOOTSTRAP_ADMIN_PASSWORD`，必须先修改初始密码，再使用新密码重新登录。登录页提供注册状态和“首次部署 / 账号初始化说明”；关闭自助注册时，普通使用者应联系管理员获取账号。后续可在账号安全页面主动改密。登录后进入“配置中心 → 全局配置 → 模型池”，添加 OpenAI-compatible 模型并设为默认模型，再发起推理。`users.json` 创建后可从环境中移除该初始密码。

初始密码复制工具（如部署者自行提供）只能获取初始临时密码；完成改密后，该值和旧会话失效。新密码不要写回初始密码工具。升级已有用户文件不会自动把所有账号设为待改密，迁移与吊销语义见[首次登录安全决策](docs/decisions/2026-10-07-first-login-security.md)。

管理员代建账号或重置密码时设置的是临时密码，用户登录后必须自行改密，完成后才能访问工作台。重置后旧密码和旧会话立即失效；自助注册使用本人设置的密码，不额外要求首次改密。

### 首次完成一次推理

1. 创建或选择工作空间；
2. 在全局模型池添加模型，并为工作空间选择模型 Profile；
3. 在知识包工作台导入 `.zip` 知识包；
4. 为知识包配置数据源并执行连接测试；
5. 新建对话并选择知识包，然后发送问题；
6. 在对话右侧查看知识读取、数据查询、工具调用和脚本执行过程。

知识包建模工作台不属于 Consumer 运行时发布范围。需要建模能力时，请使用独立的建模仓库和其配套部署说明；Consumer 只负责导入并运行已生成的知识包。

## 系统架构

[![knowledge-scaffold 系统架构](docs/images/knowledge-scaffold-system-architecture.png)](docs/images/knowledge-scaffold-system-architecture.svg)

各层职责如下：

| 层次 | 核心职责 | 主要实现 |
| --- | --- | --- |
| 应用与接入层 | 面向使用者、评测人员和外部系统提供入口 | Consumer 控制台、Agent Eval、HTTP/SDK/MCP/A2A/ACP |
| 知识与智能体平台层 | 完成知识增强推理和任务执行编排 | openJiuwen ReAct Runtime、ContextEngine、工具与子 Agent |
| 平台公共服务层 | 提供跨应用复用的身份、工作空间、知识包、数据连接、协议和记录服务 | auth-server、Consumer API、知识包版本服务、Provider 管理、Trace 与评测记录 |
| 执行与资源层 | 提供模型、企业数据、安全计算、持久化和运行基础设施 | 模型服务、Neo4j/MySQL/HugeGraph 等数据源、JiuwenBox、SQLite、Docker |

## 知识包结构与版本语义

当前运行时知识包使用 `kind: ontology-package`、`schema_version: 0.1`：

```text
<knowledge-package>/
├── manifest.yaml                   # ID、名称、版本、语言和启用状态
├── index.md                        # 知识包总入口
├── objects/                        # 业务对象、属性、别名和数据语义
├── operations/                     # 业务流程、计算规则和工具路由
├── scripts/                        # 确定性脚本及调用说明
└── mappings/
    └── object-data-mappings.json   # 对象属性到真实数据字段的映射
```

导入后，同一知识包的版本存放在工作空间运行时中：

```text
.onto-runtime/workspaces/<workspace_id>/ontologies/<ontology_id>/
├── manifest.yaml                   # active_version 与版本清单
└── versions/
    ├── 1.0.0/
    └── 1.1.0/
```

明确选择知识包创建的会话会锁定当时的版本。后续切换激活版本只影响新会话；已有会话继续使用原版本，以保证上下文和执行结果一致。

## 仓库结构

```text
.
├── consumer/                 # 运行期主应用、MCP、SDK、沙箱与发布脚本
│   ├── backend/              # FastAPI、openJiuwen Runtime、工具与测试
│   ├── frontend/             # React + Vite 控制台
│   ├── deploy/               # 发布、升级、备份和回滚
│   └── sdk/                  # Python / TypeScript SDK
├── auth-server/              # 独立认证与用户服务
├── contracts/                # Solver 契约与一致性检查
├── solvers/                  # 独立可选 Solver 服务
└── docs/                     # 仓库级设计与说明文档
```

## 开发与验证

服务镜像只安装生产依赖，Python 测试使用 `consumer/backend/requirements-test.txt`。下面每个代码块都从 **`agent-solution` 主仓根目录**独立执行。

Consumer 后端（完整测试依赖包含鉴权与 Solver 服务）：

```bash
cd common/knowledge-scaffold/consumer/backend
python3.11 -m venv /tmp/knowledge-scaffold-tests
/tmp/knowledge-scaffold-tests/bin/python -m pip install -r requirements-test.txt
PYTHONPATH=. /tmp/knowledge-scaffold-tests/bin/python -m pytest tests
```

Consumer 前端（先按前端 README 安装依赖）：

```bash
cd common/knowledge-scaffold/consumer/frontend
npm run lint
npm test
npm run build
```

独立鉴权服务：

```bash
cd common/knowledge-scaffold/auth-server
PYTHONPATH=. /tmp/knowledge-scaffold-tests/bin/python -m pytest tests -q
```

模块的环境准备、本地启动和测试依赖以各自 README 为准。

## 文档导航

| 文档 | 内容 |
| --- | --- |
| [consumer/README.md](consumer/README.md) | Consumer 运行时、工具、配置和目录结构 |
| [consumer/backend/README-CN.md](consumer/backend/README-CN.md) | 后端模块与环境变量参考 |
| [consumer/frontend/README.md](consumer/frontend/README.md) | 前端架构、开发和验证 |
| [consumer/deploy/README.md](consumer/deploy/README.md) | 部署、升级、迁移、备份和回滚 |
| [auth-server/README.md](auth-server/README.md) | 鉴权端点、配置和数据目录 |

## 许可证

本模块采用 [Apache License 2.0](LICENSE)，许可证原文与主仓一致。
[NOTICE](NOTICE) 记录项目版权与归属说明。
Consumer 发布脚本会将这两个文件复制到发布包根目录，任一文件缺失或为空时中止构建。
第三方开源组件仍受各自的许可证与声明约束；分发前需按实际镜像内容核对。

## 参与贡献

提交 Issue 前，请先搜索是否已有相同问题，并按照仓库模板提供：

- 问题描述；
- 现状与证据；
- 影响；
- 期望行为；
- 范围与非目标；
- 验收标准；
- 关联与依赖。

提交 Pull Request 时请保持改动聚焦，并在说明中写清目标、实现方式、实际执行的验证命令、兼容性或迁移影响以及关联 Issue。不要提交真实密钥、客户数据、运行时数据库、日志或构建产物。

常用提交类型为 `feat:`、`fix:`、`docs:`、`test:` 和 `refactor:`。涉及特定模块时，可以在说明中标明 `consumer` 或 `auth-server`。

- [提交 Issue](https://gitcode.com/openJiuwen/agent-solution/issues)
- [查看 Pull Request](https://gitcode.com/openJiuwen/agent-solution/pulls)

## 安全问题

请勿在公开 Issue 中粘贴访问令牌、密码、利用细节、客户数据或生产日志。如果问题可能导致认证或授权绕过、跨工作空间数据访问、密钥泄漏、注入、沙箱逃逸或敏感信息暴露，请只提交不包含敏感细节的 `[P0][安全]` 影响摘要，并请求维护者建立私密沟通渠道。

普通功能缺陷和不涉及安全影响的性能问题继续使用 GitCode Issue。

## 版本与变更

- 本模块随主仓 `common` 分支进行开发与集成；
- 发布包由 `consumer/deploy/build_release.sh` 构建，生产部署、升级和回滚见 [consumer/deploy/README.md](consumer/deploy/README.md)；
- 用户可感知的行为变化、配置迁移和兼容性影响应记录在对应 Pull Request 中；
- 版本演进可通过[主仓 common 分支](https://gitcode.com/openJiuwen/agent-solution/tree/common)和 [Pull Request](https://gitcode.com/openJiuwen/agent-solution/pulls) 查询。
