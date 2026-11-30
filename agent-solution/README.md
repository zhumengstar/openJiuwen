# openJiuwen agent-solution

[Chinese Version](README.zh.md) | [English Version](README.md)

## Introduction

**openJiuwen agent-solution** is an openJiuwen extension solution repository for Agent application integration and general industry scenarios.

The current version contains multiple independent modules under `common`, covering the agent client, agent bus, runtime extensions, core framework extensions, the self-evolution engine, and concrete Agent implementations. This repository does not reimplement runtime capabilities such as HTTP ingress, A2A protocol support, remote card discovery and communication, or session orchestration. Those capabilities are provided by `agent-runtime-java`; the Agent execution core is provided by `agent-core-java`.

## Quick Start

### Requirements

- **Java**: JDK 17+
- **Build tool**: Maven 3.9+
- **Runtime dependency**: `com.openjiuwen:agent-runtime-java:0.1.3`
- **Execution core dependency**: `com.openjiuwen:agent-core-java:0.1.16`

### Building and Managing Versions

The repository-root `pom.xml` is the shared parent for non-example Java modules and the aggregation entry point. It manages the Solution release version, Core/Runtime and third-party dependency versions, and build plugin versions. Modules declare only their actual dependencies and module-specific build settings. Java examples are built separately after installing the non-example modules; examples are never deployed. Java 17 is the compilation baseline, including `versatile-orchestration-demo`.

```bash
mvn install                                  # non-example modules and their unit tests
mvn install -Pmechanism                      # Core/Runtime extensions
mvn install -Pbusiness                       # EDP/Versatile; dependencies must be installed
mvn install -DskipTests                      # skip test execution
mvn -pl :agent-service-adapters-agentcore-ext -am install
```

The default release scope remains Gateway, Event Bus, RDC, JVM Client SDK, Core/Runtime extensions, and EDP/Versatile. The default reactor also compiles and tests `edpa-alpha`, `pev`, and `loop-forest`. These modules and the PEV `agents` parent skip remote deployment, release source/Javadoc attachment and signing, while retaining local installation. Group POMs retain local build entry points and specific settings without maintaining versions.

`common/example/pom.xml` only aggregates the Java examples; it is not their parent. Each example retains its own version, parent, dependency versions and packaging configuration. Examples set `maven.deploy.skip=true` in their own POM or existing example group parent and do not inherit the production release profile. Updating the production `revision` does not automatically update example dependencies.

The Solution version is defined only by `revision` in the repository-root `pom.xml` (currently `0.1.2`). Child POMs reference `${revision}` in their parent coordinates and inherit their own version. Use `-Drevision=...` to override the release version for a build. The root parent defines dependency and plugin version properties, without a shared `dependencyManagement` or `pluginManagement`. Modules declare their own dependencies and plugins using these properties, for example `<version>${agent-core-java.version}</version>`. BOM imports, transitive version overrides and build settings belong to the consuming module or its group POM; they do not add JAR dependencies automatically.

During install/deploy, the Flatten plugin resolves only Maven CI-friendly version variables such as `${revision}`, retaining inheritance and dependency management. Maven installs/publishes the generated `.flattened-pom.xml`; do not upload source POMs directly. Publish the shared parent and inherited group parents along with their children so consumers can resolve them. Generated POMs are ignored by Git.

For sources, Javadoc and signing, run `mvn -Pall,central-release verify` from the repository root with GPG configured in your environment. Manual Maven Central upload uses the generated release artifacts and resolved POMs, including signatures and required checksums; it does not require `distributionManagement` or the Central publishing plugin. Shared license, developer and SCM metadata is inherited from the root parent. Explicitly select a build scope such as `all` when enabling the release profile. Before building a leaf independently, install the shared parent with `mvn -N install` from the repository root and any group parent it inherits. Cross-module dependencies must be installed or available from a Maven repository; use the root build with `-pl :<artifactId> -am` to build the required reactor modules together.

### Build Extension Modules

```powershell
mvn -f common\agent-core-ext-java\pom.xml clean install
mvn -f common\agents\pom.xml clean install
mvn -f common\agent-runtime-ext-java\pom.xml clean install
```

### Build Example Projects

After installing the non-example modules from the repository root, build Java examples separately with `-DskipTests` to compile main and test sources and package the examples without running tests. Omit `-DskipTests` to run ordinary unit tests, including tests with local mock fixtures. Examples containing service/model acceptance tests exclude them by default in their own POM; enable them with `-Pexample-acceptance` after preparing the required environment. From the repository root, use `mvn -f common/example/pom.xml clean package -Pexample-acceptance` to run the example acceptance build. Examples that use Core memory or Runtime demo support also require those upstream artifacts to be installed or available from the Maven repository.

```powershell
mvn -f common\example\pom.xml clean package -DskipTests
mvn -f common\example\versatile-a2a-adapter-demo\pom.xml clean install
mvn -f common\example\agentcore-ext-remote-a2a-tool-demo\pom.xml clean install
mvn -f common\example\agentcore-ext-deepagent-remote-a2a-demo\pom.xml clean install
mvn -f common\example\multi-deep-research-demo\pom.xml clean install
```

## Architecture

Non-example Java modules under `common` share version management through the parent POM and support both aggregate and independent builds. Build inheritance does not change their runtime responsibilities. Non-Maven projects, including Python modules, are unaffected.

| Module | Description |
|--------|-------------|
| `common/agent-client` | Agent client SDK (`agent-client-sdk-for-jvm`) that encapsulates service invocation, local tool collaboration, and streaming display. |
| `common/agent-bus` | Agent bus: `agent-gateway` (A2A ingress gateway), `event-bus` (forwarding bus), and `registry-discovery-center` (registry/discovery center); all can be deployed independently. |
| `common/agent-runtime-ext-java` | Maven parent project for runtime extensions; aggregates the service spec extension, the custom REST entry point, and the Versatile / AgentCore-ext / AgentScope adapters. |
| `agent-service-adapters-agentcore-ext` | Reuses remote A2A card registration results discovered by the runtime, injects remote agents as tools before the AgentCore handler executes, and delegates remote calls through `a2a_delegate` interrupts. |
| `agent-service-adapters-versatile` | Implements the runtime `AgentHandler` SPI and adapts query requests to remote HTTP/SSE workflow services. |
| `common/agent-runtime-ext-python` | Python SDK for hosting agents embedded in a host process. |
| `common/agent-core-ext-java` | Pure SDK extensions for `agent-core-java`; aggregates the `agent-core-ext-react-rails`, `agent-core-ext-intent-suite`, and `agent-core-ext-studio-dsl` feature jars. |
| `common/agent-evolve` | Agent self-evolution projects: `evoagent` (self-evolving meta agent), `evoagent-adapter` (sidecar adapter), and `toolkits`. |
| `common/agents` | Concrete Agent implementations: `edp-agent-java`, `edp-agent-python`, `edpa-alpha`, `pev`, and `versatile-agent-java`. |
| `common/example` | Example projects for runtime extension adapters, A2A exposure, remote delegation, and runtime wiring. |

Design details:

- [agentcore-ext.md](common/agent-runtime-ext-java/doc/features/agentcore-ext.md)
- [versatile-adapter.md](common/agent-runtime-ext-java/doc/features/versatile-adapter.md)

## Features

- **AgentCore remote A2A tool injection**: installs remote agents discovered from runtime remote agent cards as AgentCore-visible tools.
- **Interrupt mechanism**: converts remote tool calls into delegate interrupts that can be handled by the runtime, and injects remote results back into AgentCore after resume.
- **HTTP/SSE workflow adaptation**: converts runtime query requests into remote workflow service calls and consumes SSE or line-stream responses.
- **ReAct cognitive rails**: explicit Java rails for verification, replanning, and failure degradation without automatic framework wiring.
- **PEV Agent**: a self-contained Plan-Execute-Verify-Diagnose-Dispatch implementation built on `agent-core-java`.

## Project Structure

```text
agent-solution
|-- common
|   |-- agent-bus
|   |   |-- agent-gateway
|   |   |-- event-bus
|   |   `-- registry-discovery-center
|   |-- agent-client
|   |   `-- agent-client-sdk-for-jvm
|   |-- agent-core-ext-java
|   |   |-- agent-core-ext-intent-suite
|   |   |-- agent-core-ext-react-rails
|   |   `-- agent-core-ext-studio-dsl
|   |-- agent-runtime-ext-java
|   |   |-- agent-service-adapters
|   |   |   |-- agent-service-adapters-agentcore-ext
|   |   |   |-- agent-service-adapters-agentscope
|   |   |   |-- agent-service-adapters-versatile
|   |   |   `-- agent-service-adapters-versatile-controller-handoff
|   |   |-- agent-service-app
|   |   |   `-- agent-service-app-custom-rest
|   |   |-- agent-service-bus-consumer
|   |   `-- agent-service-spec-ext
|   |-- agent-runtime-ext-python
|   |-- agent-evolve
|   |   |-- evoagent
|   |   |-- evoagent-adapter
|   |   `-- toolkits
|   |-- agents
|   |   |-- edp-agent-java
|   |   |-- edp-agent-python
|   |   |-- edpa-alpha
|   |   |-- pev
|   |   `-- versatile-agent-java
|   `-- example
|-- CONTRIBUTING.md
|-- LICENSE
|-- pom.xml
|-- README.md
|-- README.zh.md
`-- releasenotes
```

## Examples

```text
common/example
|-- agent-bus-consumer-demo
|-- agent-client-demo
|-- agent-gateway-demo
|-- agentcore-ext-client-tool-deepagent-demo
|-- agentcore-ext-deepagent-remote-a2a-demo
|-- agentcore-ext-remote-a2a-tool-demo
|-- agentscope-a2a-interrupt-demo
|-- bank-intent-routing-a2a-demo
|-- edp-agent-config-driven-demo
|-- edp-agent-integration-demo
|-- instance-route-query-demo
|-- multi-deep-research-demo
|-- multi-react-travel-demo
|-- registry-discovery-center-demo
|-- skillhub-runtime-demo
|-- versatile-a2a-adapter-demo
|-- versatile-controller-handoff-demo
|-- versatile-intent-boot
`-- versatile-orchestration-demo
```

## Maven Coordinates

```xml
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-service-adapters-agentcore-ext</artifactId>
    <version>0.1.1</version>
</dependency>

<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-service-adapters-versatile</artifactId>
    <version>0.1.1</version>
</dependency>

<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-core-ext-react-rails</artifactId>
    <version>0.1.1</version>
</dependency>

<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>pev</artifactId>
    <version>0.1.1</version>
</dependency>
```

## Contributing

We welcome issues, pull requests, design discussions, documentation improvements, code contributions, and usage feedback. See [CONTRIBUTING.md](CONTRIBUTING.md) before contributing.

## License

This project is licensed under the [Apache License 2.0](LICENSE).
