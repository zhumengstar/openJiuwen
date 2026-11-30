---
title: OpenJiuwen Python Agent 工程目录结构
description: 基于 openjiuwen agent-core 的 Agent 工程目录、文件职责和分层边界。
audience: both
status: verified
---

# OpenJiuwen Python Agent 工程目录结构

本页是 Python Agent 工程目录结构的唯一规范说明。它回答“代码应该放在哪里、每个目录负责什么”；开发步骤查 [How-to](../how-to/overview.md)，公开接口查 [API](../api/overview.md) 和 [SPI](../spi/overview.md)，可复制源码查 [examples](../examples/overview.md)。

## 标准工程骨架

新建基于 `openjiuwen` agent-core 的 Agent 工程时，按“语义层 / 服务层 / 资源层”组织。下面的目录是职责骨架，`service/` 和 `agent/` 内部的二级包可按业务内聚性调整：

```text
<project-root>/
├── pyproject.toml                         # 依赖、打包范围和启动入口
├── src/
│   └── <business_package>/
│       ├── __init__.py
│       ├── agent/                          # agent-core 语义层
│       │   ├── __init__.py
│       │   ├── definition.py               # Agent / Workflow / DeepAgent 构造
│       │   ├── <tool_name>.py              # Tool Card 与业务执行体
│       │   └── <rail_or_domain>.py         # Rail 或语义层业务辅助类型
│       └── service/                        # 程序级服务层
│           ├── __init__.py
│           ├── configuration.py            # 宿主配置和运行资源登记
│           ├── handler.py                  # Handler 或异构框架 adapter
│           ├── application.py              # 组合根、应用工厂和 main()
│           └── protocol/                   # 自定义 REST 等协议 adapter（可选）
├── resources/
│   └── application.yml                    # 资源与宿主配置
├── deploy/
│   └── .env.example                        # 部署环境样例，不含密钥
└── tests/                                  # 装配、协议和业务边界测试
```

完整起点见[独立最小工程](../examples/minimal-agent-service/README.md)。复制整个目录后修改 `pyproject.toml`、包名、资源配置和测试；不要只复制构建文件，否则缺少与依赖坐标配套验证过的组合根和装配门禁。其他类型或协议示例是源码骨架，不保证每个目录都是可独立发布的 Python 包。

## 各目录职责

### `agent/`：Agent 语义层

这里定义 Agent 的业务语义和 `openjiuwen` agent-core 产物，不负责启动 Web 服务或维护 runtime 状态：

| 文件或内容 | 应放什么 | 不应放什么 |
|---|---|---|
| `definition.py` | `AgentCard`、Prompt、模型配置、Agent/Workflow/DeepAgent 构造，以及语义层产物的数据类 | `AgentHandler`、FastAPI 路由、TaskStore、HTTP 客户端装配 |
| `<tool_name>.py` | Tool Card、参数 schema 和 Tool 执行体；执行体应有独立的纯函数测试 | A2A/SSE DTO、协议 framing、运行资源登记 |
| `<rail_or_domain>.py` | Rail、完成判定、校验、重规划、收尾或人工介入等语义逻辑 | runtime 生命周期、协议错误信封、跨请求 Task 状态 |
| SubAgent 相关模块 | DeepAgent 或其他 agent-core 语义中的 SubAgent 定义与编排 | runtime 对 SubAgent 的独立托管配置；当前 runtime 没有统一的 SubAgent 接线 |

`agent/` 只能依赖 `openjiuwen` agent-core、业务纯 Python 类型和标准库。不得导入 `agent_runtime`、FastAPI、Starlette、Uvicorn、A2A SDK、Redis 等服务或基础设施依赖。

### `service/`：程序级服务层

这里把语义层产物接入 runtime，负责应用装配、生命周期和协议托管：

| 文件或内容 | 应放什么 | 说明 |
|---|---|---|
| `configuration.py` | `HostConfig`、配置读取、资源登记、`build_handler()` | 读取宿主旋钮，登记 Agent、Workflow、Tool 等运行资源 |
| `handler.py` | `AgentHandler` 实现、`AgentCoreHandler` 装配或异构框架 adapter | 基于 agent-core 的 Agent 通常复用 `AgentCoreHandler`；只有异构框架才自行实现 SPI |
| `application.py` | `create_a2a_app` / `create_rest_app` 的组合根、`build_app()`、`main()` | 连接 Handler、Store、Channel、生命周期和 Web 入口，不重写 Agent 推理循环 |
| `protocol/` | 自定义 REST 的 Channel、DTO 和协议转换 | 只转换协议边界，不调用模型、不维护 Task、不构造第二套执行编排 |
| `resources/` wiring | 外部依赖的启动钩子和宿主装配 | 需要区分宿主配置与 runtime 的 `openjiuwen.service` 配置树 |

`service/` 可以依赖 `agent/` 和 runtime 的公开 API，但 `agent/` 不得反向依赖 `service/`。框架、协议和基础设施私有类型应在 adapter 内转换，不进入 Agent 语义层或 runtime domain。

### `resources/`：配置资源层

`resources/application.yml` 保存可版本化的非敏感配置，例如 Agent 标识、A2A Card、技能项和宿主默认参数。密钥、真实网关地址和本机路径不能写入其中；敏感值通过环境变量或 secret provider 注入。

要区分两个配置命名空间：宿主自己的 `runtime:` 段由 `HostConfig` 读取；runtime 的配置根是 `openjiuwen.service:`，由 runtime `ConfigLoader` 读取。runtime 不自动加载 `.env`，启动方必须显式装载。

### `deploy/`：部署样例层

`deploy/.env.example` 只列出变量名、非敏感默认值和必要说明，不包含真实密钥、开发机绝对路径或内部地址。复制为 `.env` 后由 shell、容器或部署平台注入；`.env` 不应提交到仓库。

### `tests/`：验证层

测试按证据层级组织：

| 测试类型 | 证明什么 | 不能证明什么 |
|---|---|---|
| 语义层测试 | Tool、Rail、Workflow 或 Agent 构造和业务边界 | 真实模型、Web 服务和多副本状态 |
| 装配门禁 | import 闭包、分层红线、资源登记、Handler 和 Card 接线 | 真实模型端点可达 |
| 协议测试 | A2A/REST 的状态、错误信封、SSE 原始 framing | 生产反向代理和真实网络行为 |
| 部署级测试 | 真进程、真 socket、取消/断连/恢复和共享状态 | 未覆盖的其他协议或基础设施组合 |

测试应放在被测工程内，并使用 `PYTHONPATH=src:$RUNTIME_ROOT python -m pytest -q tests` 运行。需要真实模型、Redis、远端 Agent 或部署环境的用例不能伪装成不出网的装配门禁。

## 按 Agent 类型放置代码

三类基于 `openjiuwen` agent-core 的语义 Agent 共用同一目录骨架，只是 `agent/definition.py` 中的核心产物不同：

| Agent 类型 | `agent/` 主要内容 | `service/` 主要内容 |
|---|---|---|
| ReAct Agent | `ReActAgentConfig`、Prompt、Tool Card 与执行体 | 资源登记、`AgentCoreHandler`、A2A/REST 组合根 |
| Workflow | Workflow DAG、组件、结构化输出校验和分支 | 工作流资源登记、执行入口选择、组合根 |
| DeepAgent | DeepAgent、Workspace、完成判定 Rail、Tool 和 SubAgent 语义 | 运行资源登记、Handler、服务入口；不重写任务循环 |

协议闭环示例（`a2a/`、`rest/`、`interactive/`、`deepseek/`）的 `agent/` 可能刻意为空，因为它们的确定性替身实现的是 runtime 的 `AgentHandler` SPI，属于服务层对象，应放在 `service/handler.py`。不要因为目录为空就把 Handler 放回 `agent/`。

## 复制示例后的检查清单

从[独立最小工程](../examples/minimal-agent-service/README.md)或某个类型示例复制后，至少同步检查：

1. `src/<business_package>/` 的包名、模块导入和启动入口。
2. `pyproject.toml` 的项目名、打包范围、依赖组和入口模块。
3. `resources/application.yml` 中的 Agent 标识、Card、技能项和配置命名空间。
4. `deploy/.env.example` 中的端口、模型变量和非敏感默认值。
5. `service/configuration.py` 的资源登记与 `AgentCoreHandler` 标识是否一致。
6. `tests/` 是否覆盖分层红线、装配接线和对应协议的真实 wire。

## See also

- [项目工程规范](project-conventions.md)
- [完整源码用例](../examples/overview.md)
- [Agent 开发路径](../how-to/agent-development-path.md)
- [独立最小工程](../examples/minimal-agent-service/README.md)
- [ReAct Agent 目录结构规范示范](../examples/react/README.md)
