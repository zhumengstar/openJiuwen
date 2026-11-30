# v0.1.3 Release Note

Release Date: November 2, 2026

---

Welcome to OpenJiuwen Agent Solution v0.1.3! This release focuses on enterprise multi-agent collaboration and stable agent service operation: the agent client adds a Node.js/TypeScript edition; enterprise multi-agent supports dynamic registration and discovery in direct mode, and the gateway now accepts standard A2A-protocol clients; the agent runtime provides overload protection, bidirectional metadata passing, secondary-development extension points, and dynamic Skill acquisition; core framework extensions upgrade the context compression mechanism and support migrating existing Studio agents to the Java technology stack; on the general-purpose agent side, DeepAnalyze gains deterministic orchestration and cross-validation capabilities, and the new Smartresearch Alpha deep-research agent and the MOA agent with intent recognition and dynamic execution capabilities are introduced; the knowledge engineering component adds a knowledge-package workbench, ontology graph replay, run observability, and Huawei Cloud CCE deployment.

---

## 🚀 New Features

### 🔌 Agent Client

- **TypeScript Agent Client**: Provides a TypeScript agent client for Node.js services and browser frontends, delivered as a single shared npm package. Node services no longer need to write protocol code themselves or bring in an extra Java service, lowering integration and maintenance costs.

### 🌐 Enterprise Multi-Agent

- **Dynamic Agent Registration and Discovery**: In direct mode, agents support dynamic registration and discovery — instances are sensed automatically on startup and removed automatically on shutdown, with weighted routing across multiple instances and automatic failover. When downstream services scale, upgrade, or fail, callers follow along automatically without any configuration changes.
- **Standard A2A Protocol Access**: The range of callers accepted by the agent gateway now extends to A2A-standard-compatible agent services. Streaming, non-streaming, and task-submission interactions can be completed without relying on the gateway's proprietary conventions, making it easier for standard clients to join the enterprise multi-agent network.

### 🖥️ Agent Runtime

- **Overload Protection for External Requests**: Agent services provide overload protection for external invocations. When overloaded, new requests are rejected promptly with an explicit temporarily-unavailable notice, accepted tasks are unaffected, and the service automatically recovers once the pressure subsides — avoiding long periods of unresponsiveness or unavailability.
- **Bidirectional Task Metadata Passing**: Both agent invocations and returned results can carry metadata, passed correctly throughout multi-turn interactions and task delegation without cross-contamination. Upstream business logic reads structured results directly, with no need to extract them from reply text.
- **Runtime Secondary-Development Extensions**: The agent runtime provides initialization extension points, so secondary developers can extend agents with guardrails and tools without modifying the original libraries. Extensions are packaged and deployed together with the original libraries and the runtime, never intruding on the original agent code.
- **Dynamic Skill Acquisition and Hot Loading**: Agents can automatically acquire authorized Skills from the Skill Hub. Skill additions, upgrades, and removals take effect on the next request without redeployment, and in-flight tasks are not disturbed — Skill operation and iteration no longer block the running of agent services.

### 🧩 Core Framework Extensions

- **Context Compression**: For enterprise long-task scenarios, provides two mechanisms — single-sentence compression and structured passive compression. User constraints, key decisions, and other information are no longer lost during compression, compression quality is more stable, and model invocation counts are bounded with no repeated idle consumption — long tasks run more reliably at lower cost.
- **Existing Agent Compatibility and Migration**: Existing agent applications orchestrated with Studio DSL can be loaded and executed directly on the Java edition. The 21 built-in node types cover common needs such as orchestration control, model inference, and Python scripts, and runtime behavior stays consistent with the original Studio version — enabling existing agents to migrate smoothly to the Java technology stack.

### 🤖 General-Purpose Agents

- **DeepAnalyze Agent**: A major upgrade in analysis trustworthiness. Introduces a deterministic orchestration and cross-validation framework, with strict execution per blueprint, independent answers from multiple perspectives, and item-by-item auditor review, making key conclusions more trustworthy. The underlying engine reuses the trace-forest and sub-agent execution capabilities that Loop Forest has contributed to the framework layer, so that the open-sourced assets now benefit other agents, with every run fully traced and replayable. Also adds a team template library for launching deep analysis from a template with a single sentence, and completes data permission governance: the agent is decoupled from upstream data, allowing independent delivery and replaceable upstream systems.
- **Smartresearch Alpha Deep-Research Agent**: For deep-research scenarios, automatically completes multi-source retrieval, content verification, and report writing, producing well-structured research reports. Report citations correspond to real retrieval sources and are traceable, preventing unsupported research conclusions. Ready to use out of the box, it also serves as a reference case for framework-based application-level development.
- **MOA Agent**: For composite business scenarios combining intent recognition and dynamic execution, provides both intent-recognition routing and dynamic planning-and-execution capabilities in one place — no need to introduce and configure two separate systems. It uniformly provides task planning, downstream delegation, local Skill execution, and user interaction.

### 🧱 Knowledge Engineering Component

- **Knowledge Scaffold**: Adds a knowledge-package workbench, ontology graph replay, run observability, and Huawei Cloud CCE deployment. The workbench centrally presents version contents and dependency diagnostics, so the runtime environment can be confirmed before use; the ontology graph can replay access paths based on actual session invocations, and Q&A results can be exported for retention; run records from all entry points are observable in a unified view, making knowledge consumption transparent and traceable; solving supports declarative evaluation and pluggable integration.

---

## ⚠️ Upgrade Notes

This release upgrades the upstream dependency agent-core-java from 0.1.16 to 0.1.17, introducing incompatible changes that may also affect applications and extensions developed with agent-solution. For details on the impact and suggested adaptations, see `releasenotes/ReleaseNote-v0.1.3-incompatibility.md` under “Related Documentation” below, or the incompatible change notes published by the agent-core-java community.

---

## 📚 Related Documentation

- `common/README.md`: Directory overview and the build and packaging workflows for official and unofficial releases.
- `releasenotes/ReleaseNote-v0.1.3-incompatibility.md`: Incompatible changes and suggested adaptations for the agent-core-java 0.1.16 → 0.1.17 upgrade.

### 🔌 Agent Client

- `common/agent-client/README.md`: Client component overview and integration instructions.

### 🌐 Enterprise Multi-Agent

- `common/agent-bus/README.md`: Agent bus component responsibilities and forwarding relationships.
- `common/agent-bus/registry-discovery-center/README.md`: Registry and discovery center, providing agent registration, discovery, health probing, and instance routing (PostgreSQL + RLS multi-tenant isolation).

### 🖥️ Agent Runtime

- `common/agent-runtime-ext-java/README.md`: Runtime extension overview (including dynamic Skill acquisition and secondary-development extension points).

### 🧩 Core Framework Extensions

- `common/agent-core-ext-java/README.md`: Core framework extension overview (including context compression, Studio DSL hosting, and the orchestration engine).

### 🤖 General-Purpose Agents

- `common/agents/versatile-agent-java/docs/index.md`: MOA (Versatile Agent) documentation index.
- `common/agents/deepanalyze-java/scenarios/README.md`: DeepAnalyze scenarios and templates.
- `common/agents/loop-forest/docs/task-config-reference.md`: Loop Forest task configuration reference (the building foundation of Smartresearch Alpha).

### 🧱 Knowledge Engineering Component

- `common/knowledge-scaffold/README.md`: Module overview, application scenarios, and getting-started materials.

---

## 🧪 Build and Verification

Extensions depend on `agent-runtime-java` 0.1.4 and `agent-core-java` 0.1.17.

```bash
# Agent bus (in dependency order: registry-discovery-center → event-bus → gateway)
mvn -f common/agent-bus/registry-discovery-center/pom.xml clean install
mvn -f common/agent-bus/event-bus/pom.xml clean install
mvn -f common/agent-bus/agent-gateway/pom.xml clean install

# Core framework extensions (including context compression, Studio DSL, orchestration engine) and runtime extensions
mvn -f common/agent-core-ext-java/pom.xml clean install
mvn -f common/agent-runtime-ext-java/pom.xml clean install

# Client SDK and verification project
mvn -pl :agent-client-sdk-for-jvm -am install
mvn -f common/example/agent-client-demo/pom.xml clean install

# Representative example verification
mvn -f common/example/fast-intent-versatile-routing-demo/reactor/pom.xml clean install
mvn -f common/example/edp-agent-multipart-demo/pom.xml clean install
mvn -f common/example/agentcore-ext-multi-agent-runtime/pom.xml clean install

# General-purpose agents
mvn -f common/agents/edp-agent-java/pom.xml clean install
mvn -f common/agents/versatile-agent-java/pom.xml clean install
mvn -f common/agents/smartresearch-alpha/pom.xml clean install

# DeepAnalyze agent (independently deployed; install runtime extensions and the orchestration engine first)
mvn -f common/agents/deepanalyze-java/pom.xml clean package
```

The TypeScript agent client and the knowledge engineering component are non-Maven deliverables: the former is published as an npm package; for the latter, see `common/knowledge-scaffold/consumer/docs/02-部署运维指南/构建部署运维指南.md` for build and deployment instructions.

### Maven Coordinates

```xml
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-client-sdk-for-jvm</artifactId>
    <version>0.1.3</version>
</dependency>
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>registry-discovery-center</artifactId>
    <version>0.1.3</version>
</dependency>
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-core-ext-context-compression</artifactId>
    <version>0.1.3</version>
</dependency>
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-core-ext-studio-dsl</artifactId>
    <version>0.1.3</version>
</dependency>
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-core-ext-orchestration</artifactId>
    <version>0.1.3</version>
</dependency>
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>smartresearch-alpha</artifactId>
    <version>0.1.3</version>
</dependency>
```

Dependencies: `com.openjiuwen:agent-runtime-java:0.1.4`, `com.openjiuwen:agent-core-java:0.1.17`.

---

## 🙏 Acknowledgements

Thanks to all contributors who submitted requirements, issues, pull requests, design reviews, code development, and test verification for OpenJiuwen Agent Solution v0.1.3!

---
