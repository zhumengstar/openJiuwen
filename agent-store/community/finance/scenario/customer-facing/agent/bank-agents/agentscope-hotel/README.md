# AgentScope Hotel Demo

用 AgentScope 写的差旅酒店规划 Agent,通过 openjiuwen runtime 的 **AgentScope Adapter** 纳管,对外暴露标准 A2A 端点。示例价值:

- 展示"外部智能体框架(AgentScope) → openjiuwen runtime"的最小接入路径
- 展示 hotel 场景的三个业务工具:`hotel_search`(纯查询)/ `hotel_detail`(纯查询)/ `book_hotel`(**触发 confirmation 中断**)
- 展示如何用 AgentScope 的 `permission` 机制表达"某些工具必须用户确认才能执行",并让中断沿 A2A 透传给上游

配套上游示例:solution 仓 `common/example/multi-react-travel-demo/agent-trip`(纯 openjiuwen ReActAgent,通过 A2A 委托本 hotel)。

---

## 项目定位

```text
┌──────────────────────────┐  A2A JSON-RPC  ┌────────────────────────────────┐
│ 上游 openjiuwen agent    │ ────────────→  │ agentscope-hotel(本工程)       │
│ (如 travel-trip / 客户端)│                │ Spring Boot :18120             │
└──────────────────────────┘                │ ┌────────────────────────────┐ │
                                             │ │ openjiuwen runtime         │ │
                                             │ │ + AgentScope Adapter       │ │
                                             │ └────────────┬───────────────┘ │
                                             │              ↓                  │
                                             │      AgentScope ReActAgent     │
                                             │      + hotel_search / detail / │
                                             │        book_hotel(ASK)         │
                                             └────────────────────────────────┘
```

**依赖坐标**:

- `com.openjiuwen:agent-service-app`(openjiuwen runtime,提供 A2A JSON-RPC 端点)
- `com.openjiuwen:agent-service-adapters-agentscope`(AgentScope Adapter,把 AgentScope agent 翻译成 `AgentHandler`)
- `io.agentscope:agentscope-core` + `agentscope-extensions-model-openai`(AgentScope 本身)

## 目录结构与分层原理

工程遵循 openjiuwen 编码规范的 **"agent/ 语义层 + runtime/ 服务层"** 分层。摘录规范原文:

> `agent/` 只承载 Agent 自身语义,默认不 import Spring 或 runtime 类型;Tool、Rail 和 Workflow DAG 也归入该层。
> `runtime/` 可以依赖 `agent/`,负责实例构造、Bean 装配、Runner 注册、Handler 与协议暴露;`agent/` 不得反向依赖 `runtime/`。
> 语义层的 `Options` / `Spec` 保持纯 Java;Spring `@ConfigurationProperties` 放在 runtime 层。

按这个规范,本工程 8 个 Java 文件分布如下:

```
src/main/java/com/openjiuwen/example/agentscopehotel/
├── agent/                          ← 语义层(纯 Java,不依赖 Spring)
│   ├── HotelAgentDefinition.java   ← Agent 定义:构造 ReActAgent + Toolkit + 权限规则
│   ├── HotelSystemPrompt.java      ← 系统提示词常量
│   ├── tool/
│   │   └── HotelTools.java         ← 3 个 @Tool 方法(search / detail / book)
│   └── mock/
│       ├── Hotel.java              ← 数据模型(record)
│       ├── Room.java               ← 数据模型(record)
│       └── MockHotelInventory.java ← 从 hotels.json 加载,支持中英文城市名归一化
│
└── runtime/                        ← 服务层(Spring Boot 装配)
    └── AgentscopeHotelApplication.java  ← @SpringBootApplication + 4 个 @Bean
```

### `agent/` 目录 —— Agent 语义层

**职责**:定义"这个 agent 是什么、能做什么"——包括角色定义、工具、权限规则、数据模型。

**约束**:

- **不 import Spring 任何东西**(check 一下就知道:`import org.springframework.*` 应该 0 处)
- 只依赖 `agent-core-java`(基础 Tool 抽象)、`agentscope-core`(AgentScope 类型)、以及自己 package 内的类
- 可以复用到别的 runtime(如换成非 Spring 的启动方式,`agent/` 代码不用改一行)

**核心文件**:

| 文件 | 职责 |
|---|---|
| `HotelAgentDefinition.java` | 静态工厂 `build(Model, MockHotelInventory) → ReActAgent`。构造 AgentScope ReActAgent,注册 Toolkit,挂载权限规则(book_hotel 走 ASK) |
| `HotelSystemPrompt.java` | 系统提示词 `TEXT` 常量。定义 agent 角色、工具使用规则、预订前必须确认的强约束 |
| `tool/HotelTools.java` | 三个 `@Tool` 方法:`hotel_search`(按城市/日期/差标查候选)、`hotel_detail`(查单店房型)、`book_hotel`(受 ASK 权限保护,真正执行才生成 orderId) |
| `mock/Hotel.java` / `Room.java` | JSON 反序列化用的 record |
| `mock/MockHotelInventory.java` | 加载 `resources/mock/hotels.json`,内存查询,支持中英文城市名归一化 |

### `runtime/` 目录 —— 服务层

**职责**:把 `agent/` 层的语义**接入 Spring Boot 世界**——负责应用启动、Bean 装配、协议端点暴露。

**约束**:

- 可以 import Spring,但**只做装配**,不写业务逻辑
- 依赖 `agent/` 层,反过来 `agent/` 不能依赖 `runtime/`
- Application 类的 `scanBasePackages` 显式设为业务根包,避免误扫描到框架内部

**核心文件**:

| 文件 | 职责 |
|---|---|
| `AgentscopeHotelApplication.java` | Spring Boot 入口 + 4 个 `@Bean`:<br/>1. `MockHotelInventory` — 数据源单例<br/>2. `Model deepSeekModel(...)` — 从 `@Value` 读 LLM 配置构造 `OpenAIChatModel`<br/>3. `ReActAgent hotelReactAgent(...)` — 调 `HotelAgentDefinition.build(...)` 拼装 agent<br/>4. `AgentScopeAgentHandler hotelAgentHandler(...)` — 用 openjiuwen 的 `AgentScopeAgentHandler.forReActAgent(agent)` 把 AgentScope agent 桥接进 openjiuwen runtime SPI |

`agent-service-app` 的 auto-configuration 会自动扫到 `AgentScopeAgentHandler` Bean,给它挂上标准 A2A JSON-RPC 端点(`/a2a` + `/.well-known/agent-card.json`),客户端就能通过 A2A 调用了。

### 为什么这样分层?

对比反例:如果把所有代码都平铺在一个包下,或者把 Spring `@Bean` 声明写到 `HotelAgentDefinition` 里,会带来:

- **难以复用**:换个非 Spring 环境(如作为库嵌入到别的应用)就要大改
- **难以测试**:agent 语义要单元测试时被迫拉起 Spring 上下文
- **违反 openjiuwen "库层无 Spring"原则**

分成 `agent/` + `runtime/` 后,`agent/` 就是可以脱离 Spring 独立跑的纯 Java 库,`runtime/` 只是把它包装成一个 Web 服务而已——两者可以独立演进、独立测试。

## 构建

```bash
# 需要 JDK 17,Maven 3.9+
mvn -Dmaven.repo.local=.m2/repository clean package -DskipTests
# 产出 target/agentscope-hotel-demo-0.1.0.jar(约 59 MB,Spring Boot fat jar)
```

## 运行

三个必填环境变量(模型服务相关,任意兼容接口均可):

```bash
export DEEPSEEK_API_KEY="__YOUR_API_KEY__"
export DEEPSEEK_BASE_URL="__YOUR_BASE_URL__"
export DEEPSEEK_MODEL="__YOUR_MODEL_ID__"

java -jar target/agentscope-hotel-demo-0.1.0.jar
# 监听 18120,agent-card: http://localhost:18120/.well-known/agent-card.json
```

可选环境变量:`AGENTSCOPE_HOTEL_PORT`(默认 18120)。

## 与上游 travel-trip 的接线

上游 `travel-trip`(端口 8092)在 `application.yml` 里声明:

```yaml
openjiuwen:
  service:
    a2a:
      remote-agents:
        - name: "travel-hotel"
          url: ${TRAVEL_HOTEL_A2A_URL:}
          timeout-seconds: 300
```

启动 trip 时 `export TRAVEL_HOTEL_A2A_URL=http://localhost:18120` 即可让 trip 自动通过 A2A 委托本 hotel。

客户端向 trip:8092/a2a 发 A2A JSON-RPC 请求,trip LLM 决定调 `travel-hotel` 工具时会经 A2A 转发到本 hotel,hotel 内部 LLM 再决定调 `hotel_search` / `hotel_detail` / `book_hotel` 完成业务。

## 中断 & 恢复

`book_hotel` 挂载了 `PermissionBehavior.ASK` 规则(见 `HotelAgentDefinition.askBeforeBooking()`)。调用流程:

1. AgentScope ReActAgent 决定调 `book_hotel` → permission 引擎拦截 → 抛 `RequireUserConfirmEvent`
2. openjiuwen `AgentScopeAgentHandler` 把该事件翻成 A2A `TASK_STATE_INPUT_REQUIRED`(metadata 里带 `_interrupt.payload.kind=confirmation`)
3. 中断沿 A2A 一路上抛到最终客户端
4. 客户端提交续轮请求(带原 `taskId` + `_interrupt.payload.kind`)→ 沿 A2A 传回本 hotel → AgentScope 恢复执行 → 真调 `HotelTools.bookHotel(...)` → 返回 `orderId`

## 相关文档

- openjiuwen 编码规范:见 openjiuwen 文档中心 `conventions/project-conventions.md`
- AgentScope Adapter 特性文档:`agent-runtime-ext-java/doc/features/agentscope-adapter.md`
- 客户端集成指导:`dist/CLIENT-INTEGRATION-GUIDE.md`
