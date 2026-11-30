# v0.1.2 Release Note

Release Date: September 30, 2026

---

Welcome to OpenJiuwen Agent Solution v0.1.2! Focused on enterprise-grade production delivery: the agent runtime provides tool guardrails and secure communication integration, making agent services more controllable; core framework extensions support parent-child task management with breakpoint recovery, intent matching invocation, and business narration configuration; enterprise multi-agent support covers service registration and discovery, multimodal data transmission, and multi-agent shared-runtime deployment; the general-purpose agents open-source DeepAnalyze and Loop Forest, and complete the unified Redis storage integration optimization for EDPAgent; the new knowledge engineering component Knowledge Scaffold is added; community documentation provides development guidance covering both Java and Python.

---

## 🚀 New Features

### 🖥️ Agent Runtime

- **Runtime Tool Guardrails**: Supports layered permission policies for tool invocations, with every invocation decided as allow, ask-user, or deny; invocations that hit ask-user suspend the task and resume from the breakpoint after user confirmation; command-type tools can execute in a sandbox, with decisions and executions fully recorded and auditable.
- **Standard Secure Communication and Authentication Integration**: Supports encrypted transport and mutual identity authentication, meeting enterprise secure access requirements; authentication credentials are strictly separated from business messages and never mixed into message content; supports connecting to enterprise A2A gateways.

### 🧩 Core Framework Extensions

- **Parent-Child Task Management and Breakpoint Recovery**: When the user interjects, the business objective and progress are automatically preserved; the new request executes as a child task, and the main task resumes from its breakpoint after completion; task lists support resumption after service restarts.
- **Agent Perception and Downstream Task Matching Invocation**: The fast intent path recognizes and routes through rules, consuming no model invocations; multiple candidate intents present options for user confirmation.
- **Business Narration Configuration**: Display narration can be configured for invocation prompts, execution prompts, result guidance, and other stages, automatically presented before and after tool execution, giving users a clear view of tool execution status and results.

### 🌐 Enterprise Multi-Agent

- **Agent Service Registration and Discovery**: Agent instances register automatically on startup and deregister on shutdown, with callers discovering available instances through the registry; supports using the enterprise's existing Nacos for registration and discovery — no separate registry components to deploy — with multiple registry implementations switched via unified configuration.
- **Multimodal Data Transmission over the A2A Protocol**: Beyond text, A2A messages support files, images, and structured data — user-uploaded documents and images can be received, and multimodal data can also be carried when invoking downstream agents, delivered end to end to downstream systems for processing; existing plain-text invocations remain unchanged.
- **Multi-Instance Agent Hosting**: A single service can host multiple agent instances simultaneously via declarative configuration, with each instance independently configuring its business scenario, workspace, models, and other parameters; callers precisely reach a specific instance by instance name; state is isolated between instances, so multi-scenario delivery no longer requires repeated deployments.

### 🤖 General-Purpose Agents

- **DeepAnalyze Agent**: For deep document analysis and report generation scenarios, provides analysis capabilities with anti-hallucination clauses and a sub-agent collaboration system — facts in reports have sources, key conclusions have multiple supporting grounds, making deep analysis more trustworthy and verifiable.
- **Loop Forest Exploratory Agent**: For deep research scenarios requiring multi-path attempts and repeated verification, supports multi-branch parallel exploration, automatic context compression, and task budget control — making deep research more thorough, long-task execution more stable, and costs lower.
- **EDPAgent**: Supports unified Redis storage integration, with session and task state centrally stored — a single configuration reuses the enterprise's existing Redis, and self-developed storage components can be integrated via plugins; state survives service restarts and can be shared across instances in multi-instance deployments, making agent services easier to fit into enterprise storage environments.

### 🧱 Knowledge Engineering Component

- **Knowledge Scaffold**: For knowledge-package-driven enterprise knowledge consumption scenarios, supports knowledge package version management, business data access, and deterministic execution sandboxes — making knowledge consumption simpler and conclusions evidence-backed and verifiable.

### 📖 Community Documentation

- **Agent Development Guidance**: Provides development guidance covering both Java and Python, with developers choosing among three paths — developing new agents, servicing existing agents, and extending framework capabilities — as fits their needs; accompanied by a unified development process, copyable engineering frameworks, and task-oriented development guides, helping developers avoid detours and quickly deliver production-ready agent applications.

---

## 📚 Related Documentation

- `common/README.md`: Directory overview and the build and packaging workflows for official and unofficial releases.

### 🖥️ Agent Runtime

- `common/example/toolguardrail-verify-demo/README.md`: End-to-end verification demo of tool guardrails.
- `common/agents/edp-agent-java/docs/快速入门/核心特性/versatile工作流调用特性.md`: EDPAgent configuration for connecting to an enterprise A2A gateway.
- `common/agent-runtime-ext-java/doc/configuration.md`: Runtime extension configuration reference.

### 🧩 Core Framework Extensions

- `common/agent-core-ext-java/README.md`: Overview of core framework extensions.
- `common/agent-core-ext-java/agent-core-ext-intent-suite/README.md`: Intent suite documentation (including the fast intent path).
- `common/agents/edp-agent-java/docs/快速入门/核心特性/话术管理特性.md`: General / scenario / skill three-tier narration configuration.

### 🌐 Enterprise Multi-Agent

- `common/agent-bus/README.md`: Agent bus component responsibilities and forwarding relationships.
- `common/agent-bus/agent-registry/README.md`: Unified registry SPI and the rdc / nacos client implementations.
- `common/agent-bus/registry-discovery-center/README.md`: Registry discovery center documentation.
- `common/example/agent-bus-consumer-demo/README.md`: RDC / Nacos dual-registry switching demo.
- `common/example/edp-agent-multipart-demo/README.md`: Multimodal file submission demo.
- `common/agents/edp-agent-java/docs/index.md`: EDPAgent documentation navigation.
- `common/example/edp-agent-config-driven-demo/README.md`: Declarative multi-instance configuration demo.

### 🤖 General-Purpose Agents

- `common/agents/deepanalyze-java/docs/README.md`: DeepAnalyze documentation index.
- `common/agents/loop-forest/docs/task-config-reference.md`: Task configuration reference (including the "task type → recommended configuration" reference matrix).
- `common/agents/edp-agent-java/docs/开发指南/Redis集成指南.md`: Redis configuration, deployment modes, and degradation fault tolerance.
- `common/agents/edp-agent-java/docs/快速入门/核心特性/Redis状态持久化特性.md`: Session breakpoint recovery and task list persistence.

### 🧱 Knowledge Engineering Component

- `common/knowledge-scaffold/README.md`: Module overview, application scenarios, and development guide.

### 📖 Community Documentation

- `guides/README.md`: Entry point to the development guidance (5-minute quick start, choosing a path by goal, dual-language documentation matrix, and recommended reading order).

---

## 🧪 Build and Verification

The extensions depend on `agent-runtime-java` 0.1.3 and `agent-core-java` 0.1.16.

```bash
# Agent bus (in dependency order: unified registry SPI → registry discovery center → event bus → gateway)
mvn -f common/agent-bus/agent-registry/pom.xml clean install
mvn -f common/agent-bus/registry-discovery-center/pom.xml clean install
mvn -f common/agent-bus/event-bus/pom.xml clean install
mvn -f common/agent-bus/agent-gateway/pom.xml clean install

# Core framework extensions (including tool guardrails and intent suite) and runtime extensions
mvn -f common/agent-core-ext-java/pom.xml clean install
mvn -f common/agent-runtime-ext-java/pom.xml clean install

# Client SDK and verification project (including the agent-client-sdk-for-jvm artifact)
mvn -pl :agent-client-sdk-for-jvm -am install
mvn -f common/example/agent-client-demo/pom.xml clean install

# Representative demo verification
mvn -f common/example/fast-intent-versatile-routing-demo/reactor/pom.xml clean install
mvn -f common/example/edp-agent-multipart-demo/pom.xml clean install
mvn -f common/example/edp-agent-config-driven-demo/pom.xml clean install
mvn -f common/example/agentcore-ext-multi-agent-runtime/pom.xml clean install

# General-purpose agents
mvn -f common/agents/edp-agent-java/pom.xml clean install
mvn -f common/agents/versatile-agent-java/pom.xml clean install

# Exploratory agent loop-forest
mvn -f common/agents/loop-forest/pom.xml clean install

# DeepAnalyze agent (independent deployment; install the runtime extensions first)
mvn -f common/agents/deepanalyze-java/pom.xml clean package
```

### Maven Coordinates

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

Dependency requirements: `com.openjiuwen:agent-runtime-java:0.1.3`, `com.openjiuwen:agent-core-java:0.1.16`.

---

## 🙏 Acknowledgements

Thanks to all contributors who submitted requirements, issues, pull requests, design reviews, code development, and test verification for OpenJiuwen Agent Solution v0.1.2!
