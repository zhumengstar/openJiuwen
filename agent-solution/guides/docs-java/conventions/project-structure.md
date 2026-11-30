---
title: OpenJiuwen Java Agent 工程目录结构
description: 基于 agent-core-java 和 agent-runtime-java 的 Java Agent 工程目录、文件职责与分层边界
audience: both
---

# OpenJiuwen Java Agent 工程目录结构

本页说明新建 Java Agent 工程时「代码应该放在哪里、每个目录负责什么」。它是工程目录与文件职责的规范说明；
开发步骤查 [How-to 指南](../how-to/overview.md)，公开接口查 [API 文档](../api/agent-core-java.md) 和
runtime 的 [SPI 文档](../api/agent-runtime-java.md)，可复制代码查 [examples](../examples/overview.md)。

## 推荐工程骨架

基于 OpenJiuwen 创建服务时，推荐使用标准 Maven 工程，并在业务根包下保留 `agent/` 与 `service/` 两个一级职责边界：

```text
<project-root>/
├── pom.xml                                      # Maven 依赖、构建插件和启动类
├── src/
│   ├── main/
│   │   ├── java/<business-package>/
│   │   │   ├── agent/                            # agent-core-java 语义层
│   │   │   │   ├── <AgentName>Definition.java    # ReActAgent、WorkflowAgent、DeepAgent 或 Workflow 构造
│   │   │   │   ├── tool/                         # Tool 定义与执行体（按需创建）
│   │   │   │   └── rail/                         # AgentRail 或领域护栏（按需创建）
│   │   │   └── service/                          # agent-runtime-java 程序级服务层
│   │   │       ├── <AgentName>Application.java   # Spring Boot 启动入口
│   │   │       ├── <AgentName>Configuration.java # Bean、Runner、Handler 装配
│   │   │       └── protocol/rest/                # Custom REST 等协议适配（可选）
│   │   └── resources/
│   │       └── application.yml                   # 服务、模型、A2A、中间件配置
│   └── test/
│       ├── java/<business-package>/              # 语义、装配和协议测试
│       └── resources/                            # 测试专用配置（可选）
├── deploy/                                       # 部署样例（可选）
│   └── .env.example                              # 变量名与非敏感默认值
└── README.md                                     # 业务工程自己的启动说明
```

上面是职责骨架，不是要求每个工程机械创建所有二级目录。只有确实存在多组 Tool、Rail 或协议适配器时才创建对应子包；
一个最小服务可以把少量类型直接放在 `agent/` 或 `service/` 下。可独立构建的基线见
[最小 Agent Service](../examples/minimal-agent-service/)。

## 各目录职责

### `agent/`：Agent 语义层

这里定义基于 `agent-core-java` 的语义产物，包括 `ReActAgent`、`WorkflowAgent`、`DeepAgent` 和 `Workflow` 的构造、
Prompt、模型请求参数、Tool、Rail 以及业务相关的完成判定。该层不负责启动 Spring 服务，不维护跨请求的 runtime 状态。

| 文件或内容 | 应放什么 | 不应放什么 |
| --- | --- | --- |
| `<AgentName>Definition.java` | `AgentCard`、Agent 配置、Workflow DAG、Agent 实例构造 | `@SpringBootApplication`、`@Configuration`、Web 路由 |
| `tool/` 或业务子包 | `Tool`、`ToolCard`、`LocalFunction` 以及工具执行体 | A2A/SSE DTO、HTTP 协议 framing、服务生命周期 |
| `rail/` 或业务子包 | `AgentRail`、校验、护栏、重试、收尾或人工介入逻辑 | Spring Bean 生命周期、跨请求 Task 存储 |
| Workflow 相关类 | `Workflow`、组件、分支、输入输出映射与结构化结果 | Controller、Handler、服务端口配置 |
| DeepAgent 相关类 | DeepAgent 配置、Workspace、SubAgent 和任务完成语义 | 把 runtime 的服务托管逻辑塞进任务循环 |

`agent/` 默认只依赖 `agent-core-java`、业务类型和标准 Java 库。不要在这里导入 Spring、`agent-service-app`、
Web 客户端或 runtime 的 Handler 类型。

### `service/`：程序级服务层

这里把语义层产物接入 `agent-runtime-java`，负责 Spring 装配、生命周期、资源注册和协议托管：

| 文件或内容 | 应放什么 | 说明 |
| --- | --- | --- |
| `*Application.java` | `@SpringBootApplication` 和 `main` 方法 | Application 位于 `service/` 时显式扫描业务根包 |
| `*Configuration.java` | `@Bean`、配置属性、Agent 构造调用、`AgentHandler` 装配 | 本地 core Agent 通常交给 runtime adapter 的 Handler 托管 |
| `protocol/rest/` | Custom REST Controller、协议 DTO 和适配器 | 只做协议转换，不重写 Agent 推理循环 |
| `config/` | Spring `@ConfigurationProperties`、外部资源配置 | 与 `agent/` 中的纯 Java `Options` / `Spec` 区分 |
| 运行资源装配 | `Runner.resourceMgr()` 注册、外部客户端、生命周期钩子 | 只在服务层组合，不让语义层反向依赖服务层 |

基于 `agent-core-java` 的 `ReActAgent`、`WorkflowAgent` 或 `DeepAgent` 接入服务时，通常由
`JiuwenCoreAgentHandler` 托管；需要扩展能力时按对应 SPI 使用扩展 Handler。不要为了接入 Spring 而继承或复制框架的执行循环。

### `src/main/resources/`：配置资源层

`application.yml` 保存可版本化的非敏感配置，例如：

- `spring.application.name` 和 `openjiuwen.service.agent-id`；
- 服务端口、A2A Card、技能声明和远端 Agent 配置；
- 模型名称、超时、Workflow 或业务的非敏感默认参数；
- checkpointer、Redis、长期记忆和其他 runtime 能力的配置段。

密钥、真实内部地址、本机绝对路径和部署凭证必须通过环境变量、外部配置或 secret provider 注入，不能写入公共文档、
示例配置或提交到代码仓库。配置前缀也要区分：runtime 框架使用 `openjiuwen.service.*`，业务自己的配置使用独立前缀。

### `src/test/`：验证层

测试应跟随被测职责组织：

| 测试类型 | 主要验证内容 | 不能替代 |
| --- | --- | --- |
| 语义层测试 | Tool、Rail、Workflow DAG、Agent 构造和输入输出边界 | 真实模型、Web 服务和多副本状态 |
| 装配测试 | Spring Bean、Runner 注册、Handler 接线和配置绑定 | 真实 LLM 或外部 Agent 可达性 |
| 协议测试 | REST/A2A 状态、错误响应、流式帧和中断恢复 | 生产反向代理与真实网络拓扑 |
| 端到端测试 | 真进程、真实依赖、取消/断连/恢复和共享状态 | 未覆盖的其他协议或基础设施组合 |

需要真实模型、Redis、SkillHub 或远端 Agent 的测试必须明确标注环境依赖，不能伪装成离线单元测试。

## 按能力放置代码

| 能力 | `agent/` 中的内容 | `service/` 中的内容 |
| --- | --- | --- |
| ReAct Agent | `ReActAgent`、Prompt、ToolCard、Tool 执行体和 Rail | Handler、Runner 资源注册、A2A/REST 服务入口 |
| WorkflowAgent | `WorkflowAgent` 与一个或多个 `Workflow` DAG、组件和分支 | Handler、服务配置和协议暴露 |
| DeepAgent | DeepAgent、Workspace、任务完成 Rail、Tool 和 SubAgent 语义 | Handler、工作区生命周期和服务入口 |
| 自定义 REST | 不放 Controller 或协议 DTO | `service/protocol/rest/` 中的协议适配与路由 |
| SkillHub / 远端 A2A 工具 | Agent 使用能力的语义声明可放 `agent/` | SkillHub Provider、远端资源注入和 runtime 配置 |
| 外部 Agent 适配 | 只保留业务所需的语义转换 | 实现或装配 `AgentHandler`，管理 HTTP/SSE 与生命周期 |

`Tool`、`Rail`、`SubAgent` 的归属取决于它们承担的职责：直接参与 Agent 推理或任务编排的放在 `agent/`；负责服务托管、
协议转换、资源注入或生命周期管理的放在 `service/`。不要把这些概念简单按名称全部归入同一层。

## 依赖方向

```text
业务 Agent 工程：service/  ───────▶  agent/
                                  │
                                  ▼
                         agent-core-java

service/  ───────▶  agent-runtime-java / solution 扩展
agent/    ───────✕  Spring、runtime Handler、Web 协议和基础设施实现
```

具体约束如下：

1. `agent/` 不得反向依赖 `service/`；`service/` 可以调用 `agent/` 的定义和纯 Java 类型。
2. Agent 语义层不直接创建 Web 服务，不读取 Spring `Environment`，也不持有 Controller 或 `AgentHandler`。
3. `service/` 负责把外部框架类型转换为 core 类型；业务领域服务、数据库客户端等可以保留在既有业务层，
   不要为了目录整齐把所有业务代码强行搬入 `agent/`。
4. 当多个服务需要复用同一套 Agent 语义时，先抽取稳定的纯 Java 模块；只有发布边界和团队边界确实需要分离时才拆分 Maven module。

## 示例目录与实际工程的关系

`examples/` 是文档中的完整能力用例集合，不等于一个可以直接提交的业务工程。当前推荐优先参考
[ReAct 完整用例](../examples/react/)，它已经展示了 `agent/`、`service/` 和 `src/main/resources/` 的分层。

`examples/react/`、`examples/workflow/`、`examples/deepagent/` 和 `examples/versatile/` 已统一采用本页结构。
复制时保留职责边界，并根据业务内聚性调整二级 package；不要把 Java 文件移入 resources，也不要把协议装配移入 `agent/`。

示例中的 `com.openjiuwen.examples.*` 只是文档命名空间。复制到业务工程后必须替换为自己的业务根包，例如：

```text
com.openjiuwen.examples.react.agent.ReactAgentDefinition
    -> com.acme.expense.agent.ExpenseAgentDefinition
com.openjiuwen.examples.react.service.ReactAgentApplication
    -> com.acme.expense.service.ExpenseAgentApplication
```

同时修改 Java 文件的 `package`、`import`、Spring 组件扫描根包、Maven 的 `groupId` / `artifactId` / 启动类，以及 YAML 中
相互约束的 Agent 标识。

## 复制示例后的检查清单

1. 先按 [compatibility.md](../compatibility.md) 创建 Java 17 / Spring Boot 工程和 Maven 依赖。
2. 确认 Agent 定义、Tool、Rail、Workflow 和 SubAgent 语义代码位于 `agent/`。
3. 确认 Application、`@Configuration`、Handler、Runner 注册和协议适配位于 `service/`。
4. 确认 `application.yml` 位于 `src/main/resources/`，密钥和本机路径仅通过环境变量注入。
5. 替换示例包名、应用名、`openjiuwen.service.agent-id`、端口和启动类。
6. 先执行 `mvn -DskipTests package`，再按对应 how-to 验证真实启动、模型调用、A2A 或 REST 流程。
7. 检查 `agent/` 是否意外导入 Spring、runtime Handler 或 Web 协议类型。

## See also

- [项目工程规范](project-conventions.md)
- [Agent 源码用例](../examples/overview.md)
- [agent-core-java 接口文档](../api/agent-core-java.md)
- [agent-runtime-java 接口文档](../api/agent-runtime-java.md)
- [配置驱动 Agent](../how-to/config-driven-agent.md)
