# 基于社区源码构建 MOA Agent 指南（agent-solution v0.1.3）

本文说明如何以社区开源的 MOA 基座（`agent-solution` v0.1.3）为依赖，**不修改任何基座源码与配置**，在业务工程内通过 `pom.xml + 启动类 + 外部配置 + Skill 资产` 增量构建可运行的 MOA Agent，并以「L1 意图分发 → L2 理财购买」组网为例完成端到端验收。

工程采用 **`framework` 公共父 POM/BOM + 多个业务 Agent 子工程** 的布局：基座依赖版本、公共依赖、插件配置全部集中在 `framework/pom.xml`，L1/L2 只保留自身坐标与 `mainClass`，避免每个业务工程重复声明。

- 源码地址：<https://gitcode.com/openJiuwen/agent-solution/tags/v0.1.3>
- 基座模块：`common/agents/moa-agent`
- 组网参考：`common/agents/moa-agent-demo`（L1/L2 双进程示例）

---

## 1. 总体思路

| 事项 | 做法 |
|---|---|
| 基座源码 | 只 `install` 到本地 Maven 仓库，**禁止修改** |
| 公共骨架 | `framework` 父 POM（`packaging=pom`），parent 继承 `com.openjiuwen:agent-solution-parent:0.1.3`，集中 BOM、公共依赖与插件版本 |
| 业务工程 | 独立 Maven 工程，parent 指向 `com.openjiuwen.finance:finance-moa-framework`，不再重复声明依赖 |
| 业务能力 | 全部通过**外部 YAML + Skill 资产 + 下游 A2A 服务**注入 |
| 代码量 | 只需要一个 `@SpringBootApplication` 启动类 |
| 模型信息 | 只保留环境变量占位，密钥、地址、模型名不落配置文件 |

组网位置由部署配置决定，同一个基座既可以做 L1（入口/分发），也可以做 L2（本地 Skill 编排）：

```text
前端 / 调用方
   └─▶ L1 MOA Agent（意图识别 + 分发，无本地 Skill）
         └─ A2A ─▶ L2 MOA Agent（本地 Skill 引擎 + A2A 下游业务服务）
                       ├─ A2A ─▶ versatile-* 业务 Agent
                       └─ SCRIPT ─▶ 沙箱（jiuwenbox）内的 MCP 调用
```

---

## 2. 前置条件

| 依赖 | 要求 | 说明 |
|---|---|---|
| JDK | 17 及以上 | 基座编译目标 `java.version=17` |
| Maven | 3.9.x | `mvn -v` 可执行（已加入 PATH） |
| settings.xml | 已配置可访问的镜像/仓库 | 默认使用 `~/.m2/settings.xml` 或 `$MAVEN_HOME/conf/settings.xml`，也可用 `-s` 显式指定 |
| 模型服务 | OpenAI 兼容接口 | 通过环境变量注入 |
| Python 3.10+ | 仅 L2 的 SCRIPT 类 Skill 需要 | 本地联调 Mock 也需要 |
| Docker + jiuwenbox | 仅 L2 的 SCRIPT 类 Skill 需要 | 默认网关 `http://127.0.0.1:8321` |

基座版本（以根 POM 为准，业务工程无需重复声明）：

```text
agent-solution-parent   0.1.3
agent-core-java         0.1.17
agent-runtime-java      0.1.4
spring-boot             4.0.7
java.version            17
```

---

## 3. 构建并安装 MOA 基座

在**社区源码仓库根目录**执行（只构建安装，不改源码）：

```bash
mvn -s <path-to-settings.xml> -pl common/agents/moa-agent -am install -DskipTests
```

说明：

- `mvn` 需已在 PATH 中；未加入 PATH 时用 `"$MAVEN_HOME/bin/mvn.cmd"`（Windows）或 `"$MAVEN_HOME/bin/mvn"`（Linux/macOS）代替。
- `-s` 可省略：省略时使用 Maven 默认 settings（用户级 `~/.m2/settings.xml`，否则 `$MAVEN_HOME/conf/settings.xml`）。
- `-am` 会一并构建并安装 MOA 依赖的仓库内模块，保证本地仓库版本一致；旧版本 JAR 不会自动包含后来合入的修复。
- `package` 会同时产出普通库 `target/moa-agent-0.1.3.jar` 和可执行包 `target/moa-agent-0.1.3-exec.jar`。业务工程引用**普通库**（无 classifier）。
- 校验是否安装成功：

```bash
mvn dependency:get -Dartifact=com.openjiuwen:moa-agent:0.1.3
```

> 基座自带 `META-INF/spring/...AutoConfiguration.imports`，业务工程无需 `@ComponentScan("com.moaagent")`，也不需要手动 Import 配置类。

### 3.1 安装公共父工程 framework

基座安装完成后，在业务侧 `agent/framework` 目录执行一次（后续 L1/L2 都从这里继承）：

```bash
mvn -s <path-to-settings.xml> -f framework/pom.xml clean install -DskipTests
```

- 该工程 `packaging=pom`，不产出业务 JAR，仅把 `finance-moa-framework:0.1.0` 的 POM 与依赖/插件管理安装到本地仓库；
- `<scm>` 中通过源码连接声明社区仓库与 `v0.1.3` 标签（`scm:git:https://gitcode.com/openJiuwen/agent-solution.git`），版本仍由 `agent-solution-parent:0.1.3` 统一提供；
- 校验：本地仓库出现 `<localRepository>/com/openjiuwen/finance/finance-moa-framework/0.1.0/finance-moa-framework-0.1.0.pom`。

安装顺序固定为：**基座 `moa-agent` → `framework` → L1/L2**。


---

## 4. 业务工程骨架

以「L1 + L2 + framework」为例，目录布局如下（三个目录同级）：

```text
agent/
├── framework/                        # 公共父 POM/BOM（packaging=pom）
│   └── pom.xml
├── l1-moa-agent/
│   ├── pom.xml                       # parent → finance-moa-framework
│   ├── assets/
│   │   └── config/
│   │       ├── remote-agents.yml     # 下游 A2A 地址 + 候选包路径
│   │       └── pack.yaml             # 候选目录（意图 → 子智能体）
│   ├── shell/
│   │   ├── start.ps1
│   │   └── .env.example
│   ├── src/main/java/com/openjiuwen/finance/l1agent/
│   │   └── L1MoaAgentApplication.java
│   └── src/main/resources/
│       └── application.yml
└── l2-moa-agent-wealth-purchase/     # 与 L1 同构，仅配置不同
    ├── pom.xml
    ├── assets/{config,skills}/
    ├── shell/
    └── src/main/...
```

### 4.1 framework/pom.xml（公共父 POM + BOM）

由 framework 统一承担，业务工程不再重复声明：

1. `parent` 指向 `com.openjiuwen:agent-solution-parent:0.1.3`，用 `<relativePath/>` 断开本地路径继承（基座版本属性的唯一来源）；
2. `<scm>` 中通过**源码连接**声明社区仓库与 `v0.1.3` 标签，便于追溯依赖产出源码；
3. 通过三个 BOM 统一版本：`agent-runtime-java`、`agent-core-java`、`spring-boot-dependencies`；
4. 直管 `protobuf` 与 `agent-service-*`（避免 `spring-boot-starter-webmvc` 等模块版本缺失报错）；
5. `<dependencies>` 声明 L1/L2 共用的 `moa-agent` 与 `spring-boot-starter-webmvc`，子工程继承即得；
6. `<pluginManagement>` 集中 `maven-compiler-plugin`（`<release>${java.version}</release>`，否则可能落到 1.8）与 `spring-boot-maven-plugin`（预绑定 `repackage`）。

```xml
<parent>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-solution-parent</artifactId>
    <version>0.1.3</version>
    <relativePath/>
</parent>

<groupId>com.openjiuwen.finance</groupId>
<artifactId>finance-moa-framework</artifactId>
<version>0.1.0</version>
<packaging>pom</packaging>

<scm>
    <connection>scm:git:https://gitcode.com/openJiuwen/agent-solution.git</connection>
    <developerConnection>scm:git:https://gitcode.com/openJiuwen/agent-solution.git</developerConnection>
    <url>https://gitcode.com/openJiuwen/agent-solution/tags/v0.1.3</url>
    <tag>v0.1.3</tag>
</scm>

<properties>
    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
    <moa-agent.version>0.1.3</moa-agent.version>
</properties>

<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>com.openjiuwen</groupId>
            <artifactId>agent-runtime-java</artifactId>
            <version>${agent-runtime-java.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
        <dependency>
            <groupId>com.openjiuwen</groupId>
            <artifactId>agent-core-java</artifactId>
            <version>${agent-core-java.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-dependencies</artifactId>
            <version>${spring-boot.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
        <dependency>
            <groupId>com.google.protobuf</groupId>
            <artifactId>protobuf-java</artifactId>
            <version>${protobuf.version}</version>
        </dependency>
        <dependency>
            <groupId>com.google.protobuf</groupId>
            <artifactId>protobuf-java-util</artifactId>
            <version>${protobuf.version}</version>
        </dependency>
        <dependency>
            <groupId>com.openjiuwen</groupId>
            <artifactId>agent-service-app</artifactId>
            <version>${agent-runtime-java.version}</version>
        </dependency>
        <dependency>
            <groupId>com.openjiuwen</groupId>
            <artifactId>agent-service-adapters-agentcore</artifactId>
            <version>${agent-runtime-java.version}</version>
        </dependency>
        <dependency>
            <groupId>com.openjiuwen</groupId>
            <artifactId>agent-service-adapters-agentcore-ext</artifactId>
            <version>${moa-agent.version}</version>
        </dependency>
        <dependency>
            <groupId>com.openjiuwen</groupId>
            <artifactId>agent-service-app-custom-rest</artifactId>
            <version>${moa-agent.version}</version>
        </dependency>
    </dependencies>
</dependencyManagement>

<!-- 各业务 Agent 共用的依赖，子工程继承后无需重复声明 -->
<dependencies>
    <dependency>
        <groupId>com.openjiuwen</groupId>
        <artifactId>moa-agent</artifactId>
        <version>${moa-agent.version}</version>
    </dependency>
    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-webmvc</artifactId>
    </dependency>
</dependencies>

<build>
    <pluginManagement>
        <plugins>
            <plugin>
                <groupId>org.apache.maven.plugins</groupId>
                <artifactId>maven-compiler-plugin</artifactId>
                <version>${maven-compiler-plugin.version}</version>
                <configuration>
                    <release>${java.version}</release>
                    <parameters>true</parameters>
                </configuration>
            </plugin>
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
                <version>${spring-boot.version}</version>
                <executions>
                    <execution>
                        <id>repackage</id>
                        <goals>
                            <goal>repackage</goal>
                        </goals>
                    </execution>
                </executions>
            </plugin>
        </plugins>
    </pluginManagement>
</build>
```

### 4.2 业务工程 pom.xml（薄 POM）

L1/L2 的 `pom.xml` 只保留坐标与自身 `mainClass`，依赖、版本、插件配置全部继承：

```xml
<parent>
    <groupId>com.openjiuwen.finance</groupId>
    <artifactId>finance-moa-framework</artifactId>
    <version>0.1.0</version>
    <relativePath>../framework/pom.xml</relativePath>
</parent>

<groupId>com.openjiuwen.finance</groupId>
<artifactId>l1-moa-agent</artifactId>
<version>0.1.0</version>
<packaging>jar</packaging>

<build>
    <plugins>
        <plugin>
            <groupId>org.apache.maven.plugins</groupId>
            <artifactId>maven-compiler-plugin</artifactId>
        </plugin>
        <plugin>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-maven-plugin</artifactId>
            <configuration>
                <mainClass>com.openjiuwen.finance.l1agent.L1MoaAgentApplication</mainClass>
            </configuration>
        </plugin>
    </plugins>
</build>
```

- `<relativePath>` 让本机多工程开发时直接读取 `../framework/pom.xml`；独立检出时可删除该行（或指向实际路径），改从本地仓库解析 `finance-moa-framework:0.1.0`；
- L2 只需替换 `artifactId`、`description` 与 `mainClass`（`...wealthpurchase.L2MoaWealthPurchaseApplication`）；
- 新增业务 Agent 时同理：继承 framework、声明 `mainClass` 即可，新增公共依赖时只改 framework。

### 4.3 启动类

```java
package com.openjiuwen.finance.l1agent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class L1MoaAgentApplication {
    public static void main(String[] args) {
        SpringApplication.run(L1MoaAgentApplication.class, args);
    }
}
```

---

## 5. 配置体系

配置分三层，后者覆盖前者：

```text
moa-agent 基座 application.yml（classpath 默认值）
   └─ 本工程 src/main/resources/application.yml（端口、模型、沙箱、编排预算）
        └─ spring.config.import 的外部文件（候选包、remote-agents、Skill 操作）
```

注意事项：

- `spring.config.import: file:./assets/config/xxx.yml` 是**相对进程工作目录**的，必须从工程根目录启动；缺失会启动失败（这是刻意设计，避免静默跑空配置）。
- 业务配置覆盖基座默认值即可，**不要修改基座内任何文件**；如有冲突，在本工程里追加同名配置项。

### 5.1 L1：只做意图判断与分发

L1 只需要两份业务配置：

**`assets/config/remote-agents.yml`（下游地址 + 候选包）**

```yaml
openjiuwen:
  service:
    a2a:
      remote-agents:
        - name: l2-moa-agent-wealth-purchase
          url: ${L2_WEALTH_PURCHASE_URL:http://127.0.0.1:18091}
          streaming: true
          timeout-seconds: ${L2_WEALTH_PURCHASE_TIMEOUT_SECONDS:300}

moa:
  orchestration:
    candidate-pack: ${MOA_CANDIDATE_PACK:./assets/config/pack.yaml}
```

**`assets/config/pack.yaml`（意图 → 子智能体）**

```yaml
candidates:
  - id: cap.agent.wealth.purchase
    name: 理财购买
    description: 理财产品推荐与购买全流程（推荐、换一批、选品、资金筹划、购买），由理财购买子智能体办理
    utterances: [我要买理财, 我要购买理财, 买理财, 购买理财, 推荐理财产品, 理财产品推荐, 帮我选个理财]
    keywords: [理财, 基金, 财富, 买理财, 购买理财, 理财购买, 选理财]
    risk: LOW
    kind: AGENT
    versatile: { adapter: l2-moa-agent-wealth-purchase, intent: 理财组合办理 }
```

L1 的 `application.yml` 关键项：

```yaml
server:
  port: ${MOA_AGENT_PORT:18092}

spring:
  application:
    name: l1-moa-agent
  config:
    import: file:./assets/config/remote-agents.yml

openjiuwen:
  service:
    agent-id: ${MOA_AGENT_ID:l1-moa-agent}
    llm:
      provider: ${LLM_PROVIDER:__YOUR_LLM_PROVIDER__}
      api-key: ${LLM_API_KEY:}
      api-base: ${LLM_API_BASE:}
      ssl-verify: ${LLM_SSL_VERIFY:true}
      model-name: ${LLM_MODEL:}
      temperature: 0.0
      top-p: 0.8
      timeout: 60s
    a2a:
      streaming: true
      default-input-modes: ["text"]
      default-output-modes: ["text"]
    custom-rest:
      query-path: /v1/{project_id}/agents/{agent_id}/conversations/{conversation_id}

moa:
  skill-agent:
    enabled: false          # L1 不承载本地 Skill
  orchestration:
    workspace: ${MOA_WORKSPACE:./target/workspaces/${spring.application.name}/main}
```

### 5.2 L2：本地 Skill 引擎 + A2A 下游

L2 的 `application.yml` 增加沙箱配置，Skill 开关与 operation 放到 `assets/config/skill-local.yml`：

```yaml
spring:
  config:
    import: file:./assets/config/skill-local.yml

openjiuwen:
  service:
    external:
      sandbox:
        enabled: true
        timeout-ms: 30000
        servers:
          - server-id: default
            service-url: ${OPENJIUWEN_SANDBOX_SERVICE_URL:http://127.0.0.1:8321}
            sandbox-type: jiuwenbox
            launcher-type: pre_deploy
            on-stop: delete
            root-path: .
            container-scope: SESSION

moa:
  skill-agent:
    workspace: ./target/workspaces/${spring.application.name}/skill
```

`skill-local.yml` 需要声明：

- `openjiuwen.service.agent-id`（A2A AgentCard 标识，例如 `finance-moa-agent`）；
- `openjiuwen.service.a2a.remote-agents`：每个下游业务 Agent 的 `name` 与地址；
- `moa.orchestration.candidate-pack`：候选包路径；
- `moa.skill-agent.enabled/root/entry/operations`：Skill 资产目录、入口与每个 operation 的类型（A2A / SCRIPT）。

示例（节选）：

```yaml
moa:
  skill-agent:
    enabled: true
    root: ${SKILL_ASSET_ROOT:./assets/skills}
    entry: ${SKILL_ENTRY:entry}
    operations:
      recommend:
        type: A2A
        adapter: versatile-wealth
        intent: 理财选品购买
        query-template: 请推荐理财产品
        before-script: product_recommend_skill/scripts/normalize_recommend.py
        result-script: product_recommend_skill/scripts/normalize_recommend.py
        terminal: false
        max-calls: 5
        fixed-arguments:
          action: recommend
        contract-file: contracts/recommend.yml

      refine:
        type: SCRIPT
        result-script: interact_finance_rec_skill/scripts/call_mcp.py
        script-environment:
          result-script:
            EDP_MCP_SSE_URL: {ref: MCP_MASTER_URL}
            EDP_MCP_ACCESS_TOKEN: {ref: MCP_ACCESS_TOKEN}
            EDP_MCP_APP_NAME: {ref: MCP_APP_NAME}
        max-calls: 10
        next-operation: refine_bind
        metadata-bindings:
          clientIP: /body/custom_data/inputs/clientIP
          userAgent: /body/custom_data/inputs/userAgent
          mainClusterSessionID: /body/custom_data/inputs/wap_sessionId
          wapbCookieList: /body/custom_data/inputs/wapbCookieList
        contract-file: contracts/refine.yml

      purchase:
        type: A2A
        adapter: versatile-wealth
        intent: 理财选品购买
        query-template: '购买理财产品：产品名称：{product_name}，产品代码：{product_id}，金额：{amount}元'
        confirmation-required: true
        terminal: true
        max-calls: 1
        fixed-arguments:
          action: purchase
        contract-file: contracts/purchase.yml
```

Skill 资产目录约定：

```text
assets/skills/
├── entry/SKILL.md                  # 入口 Markdown，驱动多 Skill 执行
├── contracts/*.yml                 # 每个 operation 的入参/出参 Schema
└── <xxx>_skill/
    ├── SKILL.md
    └── scripts/*.py                # before-script / result-script
```

### 5.3 配置契约（最容易踩坑）

| 契约 | 规则 |
|---|---|
| `kind: AGENT` 候选 | `versatile.adapter` 必须等于 `openjiuwen.service.a2a.remote-agents[].name` |
| `kind: SKILL` 候选 | `versatile.adapter` 必须等于 `moa.skill-agent.agent-id`（默认 `skill-agent`，注意它与 `openjiuwen.service.agent-id` 是两个配置项） |
| 候选唯一性 | `id` 不得重复；`(adapter, intent)` 不得重复 |
| `kind` | 缺省为 `AGENT`；`risk` 只允许 `LOW` / `HIGH` |
| L1→L2 意图透传 | L1 候选的 `intent` 与 L2 入口候选 `intent` 保持一致（示例均为 `理财组合办理`），下游直接命中，避免二次仲裁 |
| 候选冲突 | 同一诉求只保留一个候选；理财入口若同时存在 AGENT 与 SKILL 候选，会被仲裁或抢路由 |
| 高风险 | `risk: HIGH` 或 operation `confirmation-required: true` 会先出确认卡，确认后才真正执行 |

执行判定（基座 `ExecutionEngine`）：

- `kind = SKILL`：需要本地 delegate，且 adapter 在本地 skill agent 集合中；
- 其它 `kind`（含 `AGENT`）：需要注册对应类型执行器，`AGENT` 走 A2A，`agentName = candidate.adapter`。

---

## 6. 模型信息脱敏

配置文件中只允许出现占位符：

```yaml
openjiuwen:
  service:
    llm:
      api-key: ${LLM_API_KEY:}
      api-base: ${LLM_API_BASE:}
      model-name: ${LLM_MODEL:}
```

真实值通过环境变量或本地 `shell/.env.local.ps1` 注入（该文件必须加入 `.gitignore`）：

| 环境变量 | 必填 | 说明 |
|---|---|---|
| `LLM_PROVIDER` | 否 | 默认 `__YOUR_LLM_PROVIDER__`（按实际模型提供方填写） |
| `LLM_API_KEY` | 是 | 模型密钥，不写配置文件 |
| `LLM_API_BASE` | 是 | OpenAI 兼容网关地址（以 `/v1` 结尾） |
| `LLM_MODEL` | 是 | 模型名称 |
| `LLM_SSL_VERIFY` | 否 | 默认 `true` |
| `LLM_HEADER_USERID` / `LLM_HEADER_TOKEN` | 否 | 网关要求 `userId` / `token` header 时使用，空值不发送 |
| `MOA_AGENT_PORT` | 否 | 覆盖 `server.port` |
| `MOA_AGENT_ID` | 否 | A2A AgentCard 标识 |
| `MOA_CANDIDATE_PACK` | 否 | 覆盖候选包路径 |

`shell/.env.example` 模板：

```powershell
$env:LLM_PROVIDER   = "__YOUR_LLM_PROVIDER__"
$env:LLM_API_KEY    = "__YOUR_API_KEY__"
$env:LLM_API_BASE   = "__YOUR_BASE_URL__"
$env:LLM_MODEL      = "__YOUR_MODEL_ID__"
$env:LLM_SSL_VERIFY = "true"
# $env:L2_WEALTH_PURCHASE_URL = "http://127.0.0.1:18091"
```

> 基座在装配期会强制校验 `openjiuwen.service.llm.api-key`，未设置 `LLM_API_KEY` 时**启动即失败**，这是预期行为。

---

## 7. 构建与启动

### 7.1 构建

framework 未安装或修改过公共依赖时，先安装一次（多工程共享）：

```bash
mvn -s <path-to-settings.xml> -f framework/pom.xml clean install -DskipTests
```

随后在各业务工程根目录打包：

```bash
mvn -s <path-to-settings.xml> clean package -DskipTests
```

产物：`target/l1-moa-agent-0.1.0.jar`（L2 为 `target/l2-moa-agent-wealth-purchase-0.1.0.jar`）。

> 只改 framework 的依赖/插件版本时，`install` 后需重新 `package` L1/L2，jar 内的嵌套依赖才会更新。

### 7.2 启动脚本（PowerShell）

`shell/start.ps1` 需完成四件事：

1. 加载可选 `shell/.env.local.ps1`；
2. 校验 `LLM_API_KEY / LLM_API_BASE / LLM_MODEL`，缺失直接 `throw`；
3. 可选执行 Maven 构建（`-SkipBuild` 跳过）；
4. `Set-Location` 到工程根目录后 `java -jar`（保证 `./assets/...` 相对路径正确）。

```powershell
param(
    [int]$Port = 18092,
    [switch]$SkipBuild
)
$ErrorActionPreference = "Stop"

$ScriptDir  = Split-Path -Parent $MyInvocation.MyCommand.Path
$ProjectDir = Split-Path -Parent $ScriptDir
$Jar        = Join-Path $ProjectDir "target\l1-moa-agent-0.1.0.jar"

# Maven：优先使用 PATH 中的 mvn；否则要求 MAVEN_HOME 指向 Maven 安装目录
$Mvn = if (Get-Command mvn -ErrorAction SilentlyContinue) { "mvn" } else {
    if (-not $env:MAVEN_HOME) { throw "未找到 mvn，请将 Maven 加入 PATH 或设置 MAVEN_HOME" }
    Join-Path $env:MAVEN_HOME "bin\mvn.cmd"
}
$MavenArgs = @()
if ($env:MAVEN_SETTINGS) { $MavenArgs += @("-s", $env:MAVEN_SETTINGS) }

$EnvLocal = Join-Path $ScriptDir ".env.local.ps1"
if (Test-Path $EnvLocal) { . $EnvLocal }

if (-not $env:LLM_PROVIDER)   { $env:LLM_PROVIDER   = "__YOUR_LLM_PROVIDER__" }
if (-not $env:LLM_API_KEY)    { throw "请先设置环境变量 LLM_API_KEY（密钥不写入配置文件）" }
if (-not $env:LLM_API_BASE)   { throw "请先设置环境变量 LLM_API_BASE（模型网关地址）" }
if (-not $env:LLM_MODEL)      { throw "请先设置环境变量 LLM_MODEL（模型名称）" }
if (-not $env:LLM_SSL_VERIFY) { $env:LLM_SSL_VERIFY = "true" }
$env:MOA_AGENT_PORT = "$Port"

if (-not $SkipBuild -or -not (Test-Path $Jar)) {
    & $Mvn @MavenArgs -f (Join-Path $ProjectDir "pom.xml") clean package -DskipTests
    if ($LASTEXITCODE -ne 0) { throw "Maven 构建失败" }
}

Set-Location $ProjectDir
& java -jar $Jar
```

### 7.3 端口规划（示例）

以下端口仅为示例，可按实际环境调整，只需保证配置文件中引用的地址一致。

| 端口 | 进程 |
|---|---|
| 18091 | L2 MOA Agent（理财购买） |
| 18092 | L1 MOA Agent（入口/分发） |
| 18093–18097 | versatile-general/account/transfer/wealth/creditcard Mock |
| 8321 | jiuwenbox 沙箱网关 |
| 8322 | 沙箱容器内 MCP Mock |

启动顺序：**Mock / 沙箱 → L2 → L1**。

```powershell
# 1) 下游业务 Mock（无需模型）
python .\mock\mock_versatile_server.py

# 2) L2
$env:VERSATILE_ACCOUNT_URL="http://127.0.0.1:18094"
$env:VERSATILE_TRANSFER_URL="http://127.0.0.1:18095"
$env:VERSATILE_WEALTH_URL="http://127.0.0.1:18096"
$env:MCP_MASTER_URL="http://__YOUR_IP_ADDRESS__:__YOUR_PORT__/sse"
$env:MCP_ACCESS_TOKEN="__YOUR_TOKEN__"
$env:MCP_APP_NAME="test_app"
powershell -ExecutionPolicy Bypass -File .\shell\start.ps1 -Port 18091 -SkipBuild

# 3) L1
$env:L2_WEALTH_PURCHASE_URL="http://127.0.0.1:18091"
powershell -ExecutionPolicy Bypass -File .\shell\start.ps1 -Port 18092 -SkipBuild
```

---

## 8. 端到端验收

### 8.1 custom-rest 入口

L1 暴露（路径由 `openjiuwen.service.custom-rest.query-path` 决定）：

```text
POST http://127.0.0.1:18092/v1/{project_id}/agents/{agent_id}/conversations/{conversation_id}?type=controller&workspace_id=demo_workspace_1
Accept: text/event-stream
```

请求体示例：

```json
{
  "role_name": "user",
  "input": { "query": "我要买理财" },
  "agent_id": "l1-moa-agent",
  "role_id": "user",
  "stream": true,
  "conversation_id": "conv-l1-001",
  "timeout": "180",
  "custom_data": {
    "inputs": {
      "query": "我要买理财",
      "intent": "LATEST",
      "clientIP": "127.0.0.1",
      "userAgent": "XXMobilePhone",
      "wap_sessionId": "COEWRAND",
      "wapbCookieList": "XXWAPB_BETA_VER=betea",
      "wap_grayFlag": "XXGRAY",
      "wap_userName": "test"
    }
  }
}
```

> Windows PowerShell 直接 `-d '中文 JSON'` 会乱码导致 `The request body is not valid JSON`。请把 JSON 写入 UTF-8（无 BOM）临时文件后用 `--data-binary @file`：

```powershell
$body = '{"input":{"query":"我要买理财"},"agent_id":"l1-moa-agent","stream":true,"conversation_id":"conv-l1-001"}'
$p = Join-Path $env:TEMP 'l1-round1.json'
[System.IO.File]::WriteAllText($p, $body, (New-Object System.Text.UTF8Encoding($false)))
curl.exe -sS -N -X POST "http://127.0.0.1:18092/v1/mock_project_id/agents/l1-moa-agent/conversations/conv-l1-001?type=controller&workspace_id=demo_workspace_1" `
  -H "Content-Type: application/json" --data-binary "@$p"
```

### 8.2 四轮验收（理财购买链路）

同一 `conversation_id` 连续发送，后续轮次只需替换 `query`：

| 轮次 | 输入 | 预期 |
|---|---|---|
| 1 | 我要买理财 | L1 命中 `cap.agent.wealth.purchase` → A2A 委派 L2 → 推荐产品列表 + 选择卡 |
| 2 | 换一批 | L2 `refine`（SCRIPT/MCP）→ `refine_bind`（A2A）→ 新一批产品 + 选择卡 |
| 3 | 就买理财产品3，按最低起购金额买 | `select`（SCRIPT）→ `wealth_balance`（A2A）→ 确认卡 |
| 4 | 确认 | `purchase`（risk HIGH）执行 → 购买回执 → `TASK_STATE_COMPLETED` |

### 8.3 关键日志

L1 只应看到匹配与路由，不应出现本地 Skill 执行：

```text
[MOA-MATCH] candidateCount=1 matches=[{id=cap.agent.wealth.purchase,adapter=l2-moa-agent-wealth-purchase,intent=理财组合办理,kind=AGENT,risk=LOW}]
[MOA-ROUTE] path=FAST reason=SINGLE
[MOA-EXEC] action=prepare candidate=cap.agent.wealth.purchase ...
```

L2 应看到候选绑定与 Skill/A2A 执行：

```text
[MOA-MATCH] matches=[{id=cap.skill.finance.purchase,adapter=skill-agent,intent=理财组合办理,kind=SKILL,risk=LOW}]
[MOA-BIND]  outcome=BOUND selected={id=cap.skill.finance.purchase,...}
[SKILL-ACTION] operation=recommend action=start type=A2A → adapter=versatile-wealth
```

SSE 关注事件：`think_chunk / think_end`、`todolist_start → todolist_item → todolist_end`、`todo_start / todo_end`、`interrupt_start`（候选选择/风险确认）、`final_answer_chunk`、`task_completed`；等待用户输入时状态为 `TASK_STATE_INPUT_REQUIRED`，成功终态为 `TASK_STATE_COMPLETED`。

---

## 9. 常见问题排查

| 现象 | 原因与处理 |
|---|---|
| 启动报 `openjiuwen.service.llm.api-key is required` | 未注入 `LLM_API_KEY/LLM_API_BASE/LLM_MODEL`；看异常链尾 `Factory method 'moaAgentHandler'` |
| 启动报找不到 `./assets/config/...` | 未在工程根目录启动，或 `spring.config.import` 指向的文件不存在 |
| `No candidates` / 路由落空 | 候选包路径错误、`pack.yaml` 内容未生效，或 utterances/keywords 与输入差异过大 |
| L1 命中了但下游无人应答 | `remote-agents[].name` 与候选 `adapter` 不一致，或 L2 未启动/地址不可达；先验证 `<url>/.well-known/agent-card.json` |
| 多候选被仲裁/被别的候选抢走 | 同一诉求只保留一个候选；L1 与 L2 的 `intent` 保持一致 |
| SCRIPT 执行 `JsonParseException` | 沙箱把脚本 **stdout 整体当 JSON** 解析；日志必须写 stderr，stdout 只 `print(json.dumps(result))` |
| 改了 Skill 资产不生效 | 资产在启动时复制到 `target/workspaces/<app>/skill`；删除 `target/workspaces` 后重启 |
| 端口被旧进程占用 | `Get-NetTCPConnection -LocalPort <port>` 找到 PID 后处理后重新启动；L1/L2 使用不同端口 |
| 远端委派中断后无法续跑 | 直连模式确认 L2 可访问；走网关时需 `A2A_GATEWAY_ENABLED=true` + `base-url` + `token`，且网关支持 SSE |
| 编译目标变成 1.8 | framework 的 `pluginManagement` 未生效（业务工程漏声明插件，或未继承 framework） |
| `spring-boot-starter-webmvc` 缺 version | framework 未 import `spring-boot-dependencies`，或未在 `dependencyManagement` 直管相关模块 |
| 构建报找不到 `com.openjiuwen.finance:finance-moa-framework:0.1.0` | framework 未 `install`，或 `relativePath` 指向错误；先执行第 3.1 节命令 |
| 改了 framework 版本但业务 jar 未变 | 只 `install` 了 framework，未重新 `package` L1/L2 |

调试建议：

```yaml
logging:
  level:
    com.moaagent.agent: DEBUG
```

常用日志标记：`[MOA-INTENT]`、`[MOA-ARBITRATE]`、`[MOA-MATCH]`、`[MOA-ROUTE]`、`[MOA-BIND]`、`[MOA-PLAN]`、`[MOA-EXEC]`、`[MOA-SWITCH] / [MOA-SUSPEND]`、`[SKILL-ACTION]`。

---

## 10. 最小交付清单

新增一个 MOA Agent 工程时，只需：

1. （首次）建好 `framework` 并 `install`：parent 继承 `agent-solution-parent:0.1.3`，集中 BOM/公共依赖/插件版本；
2. 新建业务工程 `pom.xml`（约 37 行）：parent 指向 `finance-moa-framework:0.1.0`，只改 `artifactId`、`description` 与 `mainClass`；
3. 增加一个 `@SpringBootApplication` 启动类；
4. 编写 `application.yml`（端口、模型占位、A2A、custom-rest、编排预算）；
5. 编写外部配置：
   - 纯分发角色（L1）：`remote-agents.yml` + `pack.yaml`，`moa.skill-agent.enabled: false`；
   - 本地编排角色（L2）：`skill-local.yml`（remote-agents + candidate-pack + operations）+ `assets/skills` 资产 + 沙箱配置；
6. 编写 `shell/start.ps1` + `.env.example` + `.gitignore`（忽略 `target/`、`flattened-pom.xml`、`.env.local.ps1`）；
7. 构建顺序 `framework install → 业务 package`，启动 → 用 custom-rest SSE 完成多轮验收。

整个过程中，社区基座源码与配置**只读**，所有业务差异均沉淀在业务工程的 `assets/` 与 `application.yml` 中，便于随基座版本升级直接替换依赖版本。
