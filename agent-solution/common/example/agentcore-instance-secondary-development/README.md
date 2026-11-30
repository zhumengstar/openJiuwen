# 基于 Agent Library JAR 二开：增加 Rail、Tool 和 Skill

本例展示同一个业务 Agent 在不修改 lib JAR 的情况下，由客户 Spring Boot 应用增加能力。
请求入口使用 Runtime 的 A2A；模型调用使用真实 DeepSeek，不使用模拟模型。

## 1. 两个工程与交付物

| 工程 | 内容 | 产物 |
| --- | --- | --- |
| `deepagent-a-library` | DeepAgent A、原有 `lookup_price` Tool、`BasePriceAuditRail`、Handler Bean 和任务实例工厂 | 普通 Agent Library JAR，没有 Spring Boot 启动类，不单独启动 |
| `customer-agent-runtime` | 引用上述 lib JAR，增加 `CustomerAuditRail`、`apply_customer_discount` Tool、`customer-quote` Skill，以及客户自己的启动类 | 含业务库、扩展和 Runtime 的 Spring Boot 可执行 JAR |

```text
agentcore-instance-secondary-development/
├── pom.xml
├── deepagent-a-library/
│   └── src/main/java/.../library/
│       ├── AgentAConfiguration.java
│       ├── AgentAFactory.java
│       └── BasePriceAuditRail.java
├── customer-agent-runtime/
│   └── src/main/
│       ├── java/.../customer/
│       │   ├── CustomerRuntimeApplication.java
│       │   ├── CustomerExtensions.java
│       │   └── CustomerAuditRail.java
│       └── resources/
│           ├── application.yml
│           ├── logback-spring.xml
│           └── skills/customer-quote/SKILL.md
├── request.json
└── verify.py
```

这里使用 per-task 实例：业务库提供 `AgentInstanceManager` 与 `AgentFactory`，
每个任务创建独立 DeepAgent。两个任务的业务 ID 都是 `agent-a`，但实际对象、
Core card ID、Rail、工作目录和私有 Tool 资源 ID 都不同。

## 2. 二开代码如何生效

客户启动类通过 `@Import(AgentAConfiguration.class)` 导入业务库配置，
自己的 `CustomerExtensions` 则被 Spring 扫描。业务库已经提供
`JiuwenCoreAgentExtHandler` Bean，客户不需要再写一个 Handler。

客户只需定义一个普通 Spring Bean：

```java
@Bean
AgentInstanceCustomizer customerCapabilities() {
    return (agentId, actualAgent) -> {
        if (!AgentAConfiguration.BUSINESS_ID.equals(agentId)) {
            return;
        }
        DeepAgent deepAgent = (DeepAgent) actualAgent;
        // 回调收到的 DeepAgent 已初始化，每个实际实例执行一次。
        Path skillsRoot = materializeSkill(deepAgent);
        deepAgent.getAgent().registerRail(new CustomerAuditRail(deepAgent, skillsRoot));
        deepAgent.registerHarnessTool(discountTool(deepAgent.getCard().getId()));
    };
}
```

完整代码见 `CustomerExtensions.java`。这里复用 Core 的 Rail、Tool 和 Skill 能力：

- Rail：`deepAgent.getAgent().registerRail(...)`。本例的客户 Rail 继承 Core 的
  `SkillUseRail`（它也是 `AgentRail`），保留其技能目录注入回调，并增加
  `beforeInvoke`、`afterModelCall`、
  `beforeToolCall`、`afterToolCall` 和 `init/uninit`。
- Tool：`deepAgent.registerHarnessTool(...)`。模型可见名称是
  `apply_customer_discount`，资源 ID 包含实例 ID，避免不同任务共享私有实现。
- Skill：把客户 JAR 中的 `SKILL.md` 复制到当前实例的工作目录，再由
  `SkillUseRail` 加载目录并提供 Core 的 `skill_tool` 读取工具。
  本例只启用技能读取，不启用该 Rail 的 code/bash/read_file 后备工具。

Core 的 `SkillUseRail.init/uninit` 需要外层 DeepAgent，而内层 `registerRail`
传入的是 BaseAgent。因此客户子类持有当前实例的 DeepAgent，在这两个方法中
转交给 `super.init(owner)/super.uninit(owner)`；注册入口仍只调用一次。
这部分适配位于客户示例，不增加框架管理组件，也不接入 task-loop 专用生命周期。
直接使用内层 `registerSkill` 还需要配置 SysOperation，本例采用现成的 SkillUseRail。

`CustomerAuditRail` 在工具 callback 内比较 `ToolCallInputs.getToolName()`，
因此能够观察原 lib JAR 里的 `lookup_price`，也能观察新工具。
通过 `toolCall.getId()` 对应同一次工具调用的 before/after，不能仅用工具名关联并发调用。

无需 Provider JAR、`META-INF/services`、插件目录或新的 Runtime 配置开关。
客户扩展可以直接写在客户工程中；若单独打成普通依赖 JAR，导入它的 Spring 配置即可。
更新扩展后重新打包客户应用，业务 lib JAR 可以保持不变。

## 3. 构建

需要 JDK 17 或 21、Maven 3.9+；验证脚本需要 Python 3.9+，无需额外 Python 依赖。
本例按 Core `930` 分支、Runtime `0.1.3` 分支构建，Maven 版本分别为
`agent-core-java:0.1.16`、`agent-runtime-java:0.1.3`；
Solution / Runtime-ext 为 `0.1.2`。

业务库在 `AgentAFactory` 中设置 `enableTaskLoop(true)`，使 DeepAgent 执行模型与工具循环。
在本例使用的 Core 版本中，关闭该选项只返回输入元信息，不能用来验证模型、Tool 或 Rail 执行。

本机必须先安装包含本次扩展点的 Runtime-ext。Maven 版本相同不代表本地 JAR 内容相同；
如果本机缓存的是旧版 `0.1.16`，先从指定 Core 分支重建，避免缺少 Tool 所有权释放逻辑。
所有构建使用同一个 Maven 本地仓库。

从各仓库根目录依次执行：

```shell
# agent-core-java，930 分支；仅重建依赖，不修改 Core 源码
mvn -f core/pom.xml clean install -Dmaven.test.skip=true

# agent-runtime-java，0.1.3 分支
mvn -pl :agent-service-app,:agent-service-adapters-agentcore -am install -Dmaven.test.skip=true

# agent-solution，本 PR 分支；执行模块及其同仓依赖的测试
mvn -pl :agent-service-adapters-agentcore-ext -am install
```

然后进入本例根目录。下面特意先交付 lib JAR，再单独构建客户工程：

```shell
# 安装示例 parent POM 和业务 lib JAR
mvn -N install
mvn -pl deepagent-a-library install

# 客户仅依赖已安装的业务 lib JAR，不重新编译业务库
mvn -f customer-agent-runtime/pom.xml package
```

得到：

```text
deepagent-a-library/target/deepagent-a-library-0.1.2.jar
customer-agent-runtime/target/customer-agent-runtime-exec.jar
```

普通 lib JAR 的类位于常规包目录；可执行 JAR 的依赖位于 `BOOT-INF/lib`。
`verify.py` 会逐字节比较嵌入的 lib JAR 与上面的业务产物，并记录两者及框架依赖的 SHA-256。

## 4. 配置和启动

配置文件位于 `customer-agent-runtime/src/main/resources/application.yml`。
默认 A2A 服务端口是 `18180`，业务 ID 是 `agent-a`。
端口可通过 `CUSTOMER_AGENT_PORT` 覆盖。

| 环境变量 | 默认值 / 要求 |
| --- | --- |
| `DEEPSEEK_API_KEY` | 必填，通过环境注入，不写入配置文件 |
| `DEEPSEEK_BASE_URL` | `https://api.deepseek.com` |
| `DEEPSEEK_MODEL` | `deepseek-chat` |
| `AGENT_A_WORKSPACE` | `target/agent-workspaces`，每个实例创建独立子目录 |

从**本例根目录**启动，确保日志位置与验证脚本一致。

PowerShell 7：

```powershell
$env:DEEPSEEK_API_KEY = Read-Host "DeepSeek API key" -MaskInput
$env:DEEPSEEK_BASE_URL = "https://api.deepseek.com"
$env:DEEPSEEK_MODEL = "deepseek-chat"
java -jar customer-agent-runtime/target/customer-agent-runtime-exec.jar 2>&1 |
    Tee-Object -FilePath customer-agent-runtime/target/runtime.log
```

Bash：

```bash
read -rsp "DeepSeek API key: " DEEPSEEK_API_KEY
export DEEPSEEK_API_KEY
export DEEPSEEK_BASE_URL=https://api.deepseek.com
export DEEPSEEK_MODEL=deepseek-chat
java -jar customer-agent-runtime/target/customer-agent-runtime-exec.jar 2>&1 |
  tee customer-agent-runtime/target/runtime.log
```

如需部署到其他目录，复制可执行 JAR 即可；Skill 已在客户应用 JAR 内。
实例工作目录必须可写。不要把 Key 放进启动命令参数、提交到仓库或粘贴到验证报告。

## 5. 从 A2A 验证

另开终端，在本例根目录执行。入口：

```text
POST http://localhost:18180/a2a/
Content-Type: application/json
Accept: text/event-stream
```

`request.json` 使用 A2A SDK 1.0 的 `SendStreamingMessage`、
`ROLE_USER` 和 text part。单次人工调用：

```shell
curl -N -H "Content-Type: application/json" -H "Accept: text/event-stream" --data-binary @request.json http://localhost:18180/a2a/
```

每次独立验证使用新的 `id`、`messageId` 和 `contextId`；
自动脚本会生成这些值。

自动验证默认并行发起两个真实模型请求：

```shell
python verify.py
```

也可以指定端口、日志文件或只验证一个任务：

```shell
python verify.py --base-url http://localhost:18180 --log customer-agent-runtime/target/runtime.log --parallel 1
```

预期每个请求都遵循：

1. Core 向模型展示注册的技能目录，模型调用 `skill_tool` 读取 `customer-quote/SKILL.md`。
2. 模型调用业务库原有的 `lookup_price(sku="DEMO-001")`，返回原价 `120`；
   原有 Rail 与客户 Rail 都收到对应工具 callback。
3. 模型根据 Skill 正文读取到的 `20%` 折扣和 `LIBEXT-SKILL-7C` 规则代码，
   调用客户增加的 `apply_customer_discount`，返回 `96`。
4. A2A 流返回报价，并以 `TASK_STATE_COMPLETED` 完成。
5. 原有工厂销毁本任务实例，两条 Rail 各执行一次 `uninit`。

最终回答应包含：

```text
QUOTE_OK sku=DEMO-001 list_price=120 discount_percent=20 final_price=96 rule_code=LIBEXT-SKILL-7C
```

原价、报价也可能显示为 `120.0` 和 `96.0`。
Skill 的折扣规则和输出格式不在请求正文中；脚本同时检查实际读文件的结果、
真实工具执行日志和最终模型输出，不能只靠“回答中出现技能名”判定 Skill 生效。

## 6. 验证证据与生命周期

每次验证保存到 `target/verification-时间戳/`：

- `request-*.json`、`response-*.sse`：实际 A2A 请求与响应。
- `events.json`：本次请求产生的示例审计事件。
- `report.json`：产物 SHA-256、A2A 完成状态、回答及逐实例验收结果。

成功时脚本输出 `"result": "PASS"`。它检查两个任务使用不同实例，
每个实例只执行一次自定义器、两条 Rail 各初始化/释放一次，
并按 tool call ID 检查工具 callback 没有重复。

| 日志事件 | 证明的行为 |
| --- | --- |
| `customized`、`invoked` | 业务 ID、实际实例和 conversation 的对应关系 |
| `base-tool`、`base-rail` | 业务库原有能力实际执行 |
| `customer-tool`、`customer-rail` | 客户新增能力实际执行，并能筛选原工具 |
| `skill-registered`、`skill-read` | Skill 登记成功，模型实际读到正文规则 |
| `model-response` | 模型回调完成；本例没有替换或模拟模型 |
| `base-rail-uninit`、`customer-rail-uninit`、`instance-destroyed` | 任务结束后原工厂释放本实例 |

Agent 的销毁仍由原有所有者负责。本例的任务实例由 `AgentInstanceManager.release`
调用业务库的 `AgentFactory.destroy`，再调用 `DeepAgent.destroy()`，清理 Rails 和 Harness Tool 所有权。

本例将传给 Handler 的初始 DeepAgent 定义为普通 `@Bean`。
应用上下文关闭时，Spring 调用 `DeepAgent.close()`，由它调用 `destroy()` 完成清理。

工作目录与验证文件保留供检查，不代表 Agent 仍在运行；不再需要时可清理本例的 `target` 目录。

若验证失败，脚本以非零退出码结束，先检查对应 SSE 文件与运行日志。
模型 Key、网络或配额错误需要修正运行环境；不要改成模拟模型来替代本例的真实模型验收。

## 7. 历史验证记录

2026-09-29 在 Windows / JDK 21.0.12 上按以上步骤完成验证。
模型为 `deepseek-chat`，服务地址为 `https://api.deepseek.com`；
通过 `http://localhost:18180/a2a/` 并行发送两个独立请求，`python verify.py` 返回 `PASS`。
每次执行 `verify.py` 后，完整的任务 ID、模型最终回答和产物 SHA-256 保存在本次生成的 `target/verification-时间戳/report.json` 中。

| 验证项 | 实测结果 |
| --- | --- |
| Core 源码 | `930`，`308d7bbfc2b2f8365e4dd47d8694c8c34fb18c31` |
| Runtime 源码 | `0.1.3`，`84491bbfc93af95ddb7f8b18eace0602cf619d1b` |
| Solution 基线 | `common`，`7f174d8ff`，叠加本 PR 实现 |
| A2A 请求 | 2 / 2 为 `TASK_STATE_COMPLETED`，均返回 `QUOTE_OK ... final_price=96 ...` |
| 原有工具 | 每个实例执行 `lookup_price` 1 次，返回 120 |
| 原有 Rail | 每个实例收到原工具的 before/after 各 1 次 |
| 新增工具 | 每个实例执行 `apply_customer_discount` 1 次，返回 96 |
| 新增 Rail | 每个实例观察 `skill_tool`、原工具、新工具，共 3 组 before/after |
| 新增 Skill | 每个实例实际调用 `skill_tool` 读取正文 1 次，随后使用其中的折扣和规则代码 |
| 真实模型调用 | 每个实例触发 `afterModelCall` 4 次，未使用模拟模型 |
| 多实例 | 两个不同实例，各自自定义器执行 1 次，两条 Rail 的 init/uninit 各 1 次 |
| 业务 JAR 不变 | 客户工程单独构建，内嵌业务 JAR 与先前独立构建的 lib JAR 字节一致 |
| 框架依赖 | 可执行 JAR 内 Core、Runtime、Runtime-ext 的 SHA-256 与本次源码构建产物一致 |

框架验证命令 `mvn -pl :agent-service-adapters-agentcore-ext -am install` 成功：
adapter 模块 460 项（455 通过、5 跳过），Guardrail 模块 49 项通过，Intent 模块 84 项通过。
5 个既有跳过项分别是未配置 Redis executable 的测试 1 项、未启用 SkillHub E2E 的测试 3 项，
以及标注已知 CancelTask 路由缺陷的测试 1 项。客户工程另有 1 项本地 Core 集成测试通过；
上表的模型验收来自实际运行中的 A2A 请求。
