# v0.1.2 Release Note

发布日期：2026 年 9 月 30 日

---

欢迎体验 OpenJiuwen 智能体解决方案 v0.1.2！本版本聚焦企业级生产交付：智能体运行时提供工具安全护栏与安全通信接入，让智能体服务更可控；核心框架扩展支持父子任务管理与断点恢复、意图匹配调用及业务话术配置；企业级多智能体支持服务注册与发现、多模态数据传输及多智能体共运行时部署；通用智能体开源 DeepAnalyze 与 Loop Forest，并完成 EDPAgent 的统一 Redis 存储接入优化；新增知识工程组件 Knowledge Scaffold；社区文档提供覆盖 Java 与 Python 的开发指导。

---

## 🚀 新特性

### 🖥️ 智能体运行时

- **运行时工具安全护栏**：支持为工具调用配置分层权限策略，每次调用决策为放行、征询用户或拒绝；命中征询时挂起任务，经用户确认后从断点继续；命令类工具可沙箱执行，决策与执行全程留痕、可审计。
- **标准安全通信与认证接入**：支持加密传输与双向身份认证，满足企业安全接入要求；认证凭据与业务消息严格隔离、不混入消息内容；支持对接企业 A2A 网关。

### 🧩 核心框架扩展

- **父子任务管理与断点恢复**：插话时业务目标与进度自动留存，新请求作为子任务执行，完成后回归主任务断点；任务清单支持服务重启后续跑。
- **智能体感知与下游任务匹配调用**：快意图路径经规则完成识别与转调、不消耗模型调用；多候选意图呈现选项供用户确认。
- **业务话术配置**：可按调用提示、执行提示、结果引导等阶段配置展示话术，工具执行前后自动呈现，用户对工具执行状态与结果一目了然。

### 🌐 企业级多智能体

- **智能体服务注册与发现**：智能体实例上线自动注册、下线自动注销，调用方经注册中心发现可用实例；支持以企业现有 Nacos 承接注册与发现，无需单独部署注册组件，多套注册实现经统一配置切换。
- **A2A 协议多模态数据传输**：A2A 消息在文本之外支持文件、图片与结构化数据，可接收用户上传的文档与图片，也可在调用下游智能体时携带，端到端传递给下游系统处理；存量纯文本调用保持不变。
- **多智能体实例托管**：单个服务可经声明式配置同时托管多个智能体实例，每个实例独立配置业务场景、工作空间与模型等参数，调用方按实例名即可精准接入指定实例；实例间状态相互隔离，多业务场景交付不再重复部署。

### 🤖 通用智能体

- **DeepAnalyze 智能体**：面向深度文档分析与报告生成场景，提供带反幻觉条款与子智能体协作体系的分析能力，报告中的事实有来源、关键结论有多方依据，让深度分析更可信、可核。
- **Loop Forest 探索式智能体**：面向需要多路径尝试与反复验证的深度研究场景，支持多分支并行探索、上下文自动压缩与任务预算控制，让深度研究更充分、长任务执行更稳、成本更省。
- **EDPAgent**：支持统一 Redis 存储接入，会话与任务状态集中存储，一份配置即可复用企业现有 Redis，自研存储组件可经插件接入；服务重启状态不丢失，多实例部署状态可共享，让智能体服务更易融入企业存储环境。

### 🧱 知识工程组件

- **Knowledge Scaffold 知识工程脚手架**：面向知识包驱动的企业知识消费场景，支持知识包版本管理、业务数据接入与确定性执行沙箱，让知识消费更简单、结论有据可查。

### 📖 社区文档

- **智能体开发指导**：提供覆盖 Java 与 Python 双语言的开发指导，开发者可按「开发新智能体、存量智能体服务化、框架能力二次开发」三条路径各取所需；配套统一的开发流程、可复制的工程框架与按任务组织的开发指南，让开发者少走弯路、快速交付可上线的智能体应用。

---

## 📚 相关文档

- `common/README.md`：目录说明与正式 / 非正式版本的编译打包流程。

### 🖥️ 智能体运行时

- `common/example/toolguardrail-verify-demo/README.md`：工具护栏端到端验证示例。
- `common/agents/edp-agent-java/docs/快速入门/核心特性/versatile工作流调用特性.md`：EDPAgent 对接企业 A2A 网关的配置说明。
- `common/agent-runtime-ext-java/doc/configuration.md`：运行时扩展配置参考。

### 🧩 核心框架扩展

- `common/agent-core-ext-java/README.md`：核心框架扩展总览。
- `common/agent-core-ext-java/agent-core-ext-intent-suite/README.md`：意图套件说明（含快意图路径）。
- `common/agents/edp-agent-java/docs/快速入门/核心特性/话术管理特性.md`：通用 / 场景 / Skill 三级话术配置说明。

### 🌐 企业级多智能体

- `common/agent-bus/README.md`：智能体总线组件职责与转发关系。
- `common/agent-bus/agent-registry/README.md`：统一注册中心 SPI 与 rdc / nacos 客户端实现。
- `common/agent-bus/registry-discovery-center/README.md`：注册发现中心说明。
- `common/example/agent-bus-consumer-demo/README.md`：RDC / Nacos 双注册中心切换示例。
- `common/example/edp-agent-multipart-demo/README.md`：多模态文件提交示例。
- `common/agents/edp-agent-java/docs/index.md`：EDPAgent 文档导航。
- `common/example/edp-agent-config-driven-demo/README.md`：声明式多实例配置示例。

### 🤖 通用智能体

- `common/agents/deepanalyze-java/docs/README.md`：DeepAnalyze 文档索引。
- `common/agents/loop-forest/docs/task-config-reference.md`：任务配置参考（含「任务类型 → 推荐配置」参考矩阵）。
- `common/agents/edp-agent-java/docs/开发指南/Redis集成指南.md`：Redis 配置、部署模式与降级容错。
- `common/agents/edp-agent-java/docs/快速入门/核心特性/Redis状态持久化特性.md`：会话断点恢复与任务清单持久化说明。

### 🧱 知识工程组件

- `common/knowledge-scaffold/README.md`：模块总览、应用场景与开发指南。

### 📖 社区文档

- `guides/README.md`：开发指导入口（5 分钟上手、按目标选路径、双语言文档矩阵、推荐阅读顺序）。

---

## 🧪 构建与验证

扩展依赖 `agent-runtime-java` 0.1.3 与 `agent-core-java` 0.1.16。

```bash
# 智能体总线（按依赖顺序：统一注册 SPI → 注册发现中心 → 事件总线 → 网关）
mvn -f common/agent-bus/agent-registry/pom.xml clean install
mvn -f common/agent-bus/registry-discovery-center/pom.xml clean install
mvn -f common/agent-bus/event-bus/pom.xml clean install
mvn -f common/agent-bus/agent-gateway/pom.xml clean install

# 核心框架扩展（含工具护栏、意图套件）与运行时扩展
mvn -f common/agent-core-ext-java/pom.xml clean install
mvn -f common/agent-runtime-ext-java/pom.xml clean install

# 客户端 SDK 与验证工程（含 agent-client-sdk-for-jvm 交付物）
mvn -pl :agent-client-sdk-for-jvm -am install
mvn -f common/example/agent-client-demo/pom.xml clean install

# 代表性示例验证
mvn -f common/example/fast-intent-versatile-routing-demo/reactor/pom.xml clean install
mvn -f common/example/edp-agent-multipart-demo/pom.xml clean install
mvn -f common/example/edp-agent-config-driven-demo/pom.xml clean install
mvn -f common/example/agentcore-ext-multi-agent-runtime/pom.xml clean install

# 通用智能体
mvn -f common/agents/edp-agent-java/pom.xml clean install
mvn -f common/agents/versatile-agent-java/pom.xml clean install

# 探索式智能体 loop-forest
mvn -f common/agents/loop-forest/pom.xml clean install

# DeepAnalyze 智能体（独立部署，先装运行时扩展）
mvn -f common/agents/deepanalyze-java/pom.xml clean package
```

### Maven 坐标

```xml
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-client-sdk-for-jvm</artifactId>
    <version>0.1.2</version>
</dependency>
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>event-bus-sdk</artifactId>
    <version>0.1.2</version>
</dependency>
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-service-bus-consumer</artifactId>
    <version>0.1.2</version>
</dependency>
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-core-ext-intent-suite</artifactId>
    <version>0.1.2</version>
</dependency>
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-core-ext-tool-guardrail</artifactId>
    <version>0.1.2</version>
</dependency>
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-registry-spi</artifactId>
    <version>0.1.2</version>
</dependency>
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>edp-agent-engine</artifactId>
    <version>0.1.2</version>
</dependency>
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>deepanalyze-engine</artifactId>
    <version>0.1.2</version>
</dependency>
```

依赖要求：`com.openjiuwen:agent-runtime-java:0.1.3`、`com.openjiuwen:agent-core-java:0.1.16`。

---

## 🙏 致谢

感谢所有为 OpenJiuwen 智能体解决方案 v0.1.2 提交需求、Issue、Pull Request、设计评审、代码开发与测试验证的贡献者！
