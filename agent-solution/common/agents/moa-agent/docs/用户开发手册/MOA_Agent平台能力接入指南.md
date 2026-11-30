# moa-agent 平台能力接入指南

本文介绍 `moa-agent` 使用 Redis、敏感词护栏、Skill 沙箱、MCP 和 A2A 网关的接入方式。联调前可先按 [moa-agent 开发与接入指南](MOA_Agent开发方式指南.md)跑通基本请求。示例中的地址、凭证和业务名称须替换为实际值。

| 能力 | 在当前 moa-agent 中怎样使用 |
|---|---|
| Redis / 自研 Redis 服务 | Runtime 保存会话和 A2A 任务；普通 Redis 用配置，自研 Redis 服务用 SPI 适配 |
| 敏感词护栏 | 当前未内置检测；统一入口、下游出口和 moa Rail 按覆盖范围接入 |
| Skill 沙箱 | Skill 中的 Python 脚本通过独立沙箱服务执行，与 `moa-agent` 进程隔离 |
| MCP | 在 Skill 中登记固定的 `SCRIPT` 操作，由沙箱里的 Python 脚本调用 MCP Server |
| A2A 网关 | 打开网关开关后，Runtime 使用网关调用器发送 A2A 请求；网关再把请求代理到业务 Agent 或 Versatile 代理服务 |

## 1. Redis 会话状态与自研 Redis 服务

本章以 **NOS** 作为自研 Redis 服务的示例名称。接入方式是实现 Runtime 开放的 Redis 客户端接口。

### 1.1 为什么要接入 Redis

用户说“我要转账”后，L1 可能正在等待下游收款账号，也可能正在执行“先查余额再转账”的计划。`moa-agent` 把计划等信息放在会话状态中；Runtime 的 **Checkpointer** 负责保存 Agent 执行状态，**A2A TaskStore** 负责保存 A2A 任务。启用 Redis 后，这两处使用同一个 `RuntimeRedisClient` 接口。默认实现连接普通 Redis；注册自定义实现后，可以改由 NOS 提供读写能力，`moa-agent` 的业务分流代码不用修改。

| 部署环境 | 开发者要做什么 |
|---|---|
| 普通 Redis | 配置 Redis 地址，使用 Runtime 默认客户端 |
| 自研 Redis 服务（NOS 示例） | 配置 Redis 状态缓存，提供一个实现 `RuntimeRedisClient` 的 Spring Bean，将接口操作转给自研服务的 SDK |

### 1.2 接普通 Redis：只需配置

在 `moa-agent` 的 `application.yml` 中加入以下内容，并替换实际地址。示例中的状态保存 7 天：

```yaml
openjiuwen:
  service:
    middleware:
      checkpointer:
        type: redis
        redis-ref: default
        ttl-seconds: 604800
      redis:
        default:
          type: standalone
          host: 127.0.0.1
          port: 6379
          database: 0
          timeout-ms: 3000
          encrypted-password: ""
```

`redis-ref: default` 指向下方的 `redis.default`。原生 Redis 集群可把 `type` 改成 `cluster`，填写 `nodes` 列表；集群不使用 `database`。密码或密文由部署环境提供，不写进代码仓。如果密码字段存放的是**密文**，还要提供能解密它的 `CredentialDecryptor` Bean；当前 Runtime 默认的解密器只是原样返回。

### 1.3 接自研 Redis 服务：实现开放的 Redis SPI

**第一步：准备依赖。**准备自研 Redis 服务的 SDK 或 JAR。若在 `moa-agent` 内编写适配代码，在 `pom.xml` 中显式加入与现有 Runtime 相同版本的 `agent-service-spec`（含接口）和 `agent-service-adapters-common`（含配置辅助类），再加入该服务的 SDK。当前 `moa-agent` 使用的 `${agent-runtime.version}` 是 `0.1.2`。

```xml
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-service-spec</artifactId>
    <version>${agent-runtime.version}</version>
</dependency>
<dependency>
    <groupId>com.openjiuwen</groupId>
    <artifactId>agent-service-adapters-common</artifactId>
    <version>${agent-runtime.version}</version>
</dependency>
```

**第二步：编写 NOS 适配类。**实现 [`RuntimeRedisClient`](https://atomgit.com/openJiuwen/agent-runtime-java/blob/0.1.2/service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/spi/RuntimeRedisClient.java) 的全部抽象方法，把读写、过期、删除和扫描等操作转为自研服务 SDK 的等价调用。旧特性设计稿中的接口包名已过时，当前包名是 `com.openjiuwen.service.spec.spi`。重点检查以下语义：

- 文本和 `byte[]` 两种 key/value 都要正确处理，不能让二进制状态经错误的字符编码损坏。
- `setex` 必须真正设置过期时间；`setnx` 必须是原子性的“仅不存在时写入”。
- `mget` 按输入顺序返回结果，缺失的 key 在对应位置返回 `null`；`scanIter` 返回匹配的 key。
- Spring Bean 会被并发请求共用，适配类须线程安全；持有连接池时实现 `close()` 释放资源。

自研服务 SDK 的方法名和鉴权方式以实际实现为准，Runtime 仓库里没有现成的 `NosRuntimeRedisClient` 类。适配类不能只实现示例中用到的一两种操作，否则多轮恢复或 A2A 任务查询时可能失败。

**第三步：把适配类注册为 Spring Bean。**下例展示当前 Runtime 的实际接线方式。在 `moa-agent` 模块下新建 `src/main/java/com/moaagent/runtime/NosRedisConfiguration.java`。`CustomNosRedisClient` 是开发者要编写的类，构造方法只是示意。

```java
package com.moaagent.runtime;

import com.openjiuwen.service.adapters.common.credential.CredentialDecryptor;
import com.openjiuwen.service.adapters.common.credential.CredentialSceneType;
import com.openjiuwen.service.adapters.common.middleware.MiddlewareProperties;
import com.openjiuwen.service.adapters.common.middleware.redis.RedisConnectionAssembler;
import com.openjiuwen.service.adapters.common.middleware.redis.ResolvedRedisEndpoint;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class NosRedisConfiguration {
    @Bean
    @ConditionalOnProperty(
        prefix = "openjiuwen.service.middleware.checkpointer",
        name = "type", havingValue = "redis")
    RuntimeRedisClient nosRedisClient(MiddlewareProperties properties,
                                      CredentialDecryptor decryptor) {
        String ref = properties.getCheckpointer().getRedisRef();
        ResolvedRedisEndpoint endpoint = RedisConnectionAssembler.resolve(properties, ref);
        String password = decryptor.decrypt(
            endpoint.getEncryptedPassword(), CredentialSceneType.REDIS_PASSWORD);
        return new CustomNosRedisClient(endpoint, password);
    }
}
```

当前 `MoaApplication` 会扫描 `com.moaagent` 下的配置类。自定义 Bean 出现时，Runtime 的默认 Jedis Bean 会让位；无需修改 Runtime 源码。

**第四步：配置 NOS 连接。**继续使用 Runtime 的 `checkpointer` 和命名 Redis 端点配置。下面假设 NOS 提供单入口地址；若自研服务连接的是 Redis 集群，则使用 `type: cluster` 和 `nodes`。`type` 只写 `standalone` 或 `cluster`，不要写 `nos`。

```yaml
openjiuwen:
  service:
    middleware:
      checkpointer:
        type: redis
        redis-ref: nos
        ttl-seconds: 604800
      redis:
        nos:
          type: standalone
          host: ${NOS_HOST}
          port: ${NOS_PORT:6379}
          database: 0
          timeout-ms: 3000
          encrypted-password: ${NOS_REDIS_PASSWORD:}
```

当前 Runtime 即使使用自定义 Bean，仍会校验 `redis-ref` 指向的端点，并从该端点组装 Checkpointer 配置，因此端点的 `host`（单入口）或 `nodes`（集群）不能省略。自研服务有额外鉴权参数时，由适配类读取对应配置，不要把它们伪装成 Runtime 已支持的字段。部署到普通 Redis 环境时，不加载这份 NOS Bean 配置，Runtime 就会创建默认客户端。

### 1.4 验证是否真正接通

1. 启动时查看 `Runtime Redis datasource selected` 日志：确认 `redis-ref=nos`，且 `RuntimeRedisClient=` 后面是自定义适配类，而不是 `JedisPooledRuntimeRedisClient`。日志不应出现密码或密文。
2. 用同一个 `conversation_id` 发起多轮任务，确认补充信息后能继续办理；再重启 `moa-agent`，验证会话状态和 A2A Task 仍可读取。
3. 检查状态是否按 `ttl-seconds` 过期，并测试二进制读写、`mget`、`scanIter`、NOS 短暂不可用等情况。NOS 不可用时应看到明确失败，不能假定 Runtime 会自动切回内存。

如果 `moa-agent` 恢复了、下游 L2 却从头提问，还要检查 **L2 自己的状态持久化**；L1 接入 NOS 不会替下游保存业务等待状态。当前 Runtime 的 A2A TaskStore 对 Jedis 异常有专门转换，对自研服务 SDK 的异常没有通用转换；适配类需避免把凭据和敏感连接信息放进异常消息。

代码依据：[`RuntimeRedisClient`](https://atomgit.com/openJiuwen/agent-runtime-java/blob/0.1.2/service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/spi/RuntimeRedisClient.java)、[`RedisMiddlewareAutoConfiguration`](https://atomgit.com/openJiuwen/agent-runtime-java/blob/0.1.2/service/agent-service-adapters/agent-service-adapters-common/src/main/java/com/openjiuwen/service/adapters/common/middleware/redis/RedisMiddlewareAutoConfiguration.java)、[`AgentCoreCheckpointerConfigAssembler`](https://atomgit.com/openJiuwen/agent-runtime-java/blob/0.1.2/service/agent-service-adapters/agent-service-adapters-agentcore/src/main/java/com/openjiuwen/service/adapters/agentcore/middleware/AgentCoreCheckpointerConfigAssembler.java) 和 [`A2AAutoConfiguration`](https://atomgit.com/openJiuwen/agent-runtime-java/blob/0.1.2/service/agent-service-app/src/main/java/com/openjiuwen/service/app/autoconfigure/A2AAutoConfiguration.java)。

## 2. 敏感词安全护栏

### 2.1 它要解决什么问题

安全护栏是在请求进入业务流程前，或结果返回用户前，检查文本是否符合安全规则。例如用户输入命中禁止词时，停止本轮办理并返回统一提示。

当前 `moa-agent` 有快慢路径分流、候选绑定和高风险业务确认，但**没有接入敏感词检测服务**。能力卡里的 `risk: HIGH` 表示业务执行前需要确认，不等于敏感词护栏。

### 2.2 先确定检测范围

在写代码前，与安全平台确认三件事：

1. 检查哪些内容：用户输入、下游 L2 返回内容，还是两者都检查；
2. 命中后怎么处理：直接拒绝、替换敏感内容，还是交给人工审核；
3. 检测服务超时或不可用时怎么办，并约定统一提示语。

以“我要转账”为例：这句话可能走快路径，不经过 LLM。因此**只在模型调用前检查，会漏掉快路径**。用户补充账号时，请求还可能被 Runtime 直接交给正在等待的 L2；只在 moa 的 Rail 中检查，也不能保证覆盖这类输入。要保护整条链路，应在统一入口和 L2 回答出口设置平台护栏，再把 moa 的 Rail 作为它实际执行部分的补充检查。

### 2.3 在 moa 内增加检查钩子

平台的 `AgentRail` 是执行过程中的钩子。开发者需要编写一个调用企业敏感词服务的 Rail，并把它放到 `L1RuntimeConfiguration` 创建 DeepAgent 的 `rails` 列表中、`IntentRoutingRail` 之前。该扩展属于 **Maven 集成**，当前没有“打开一个 YAML 开关就完成检测”的功能。

下面是接线示意；`SensitiveWordChecker` 是业务方需要提供的检测服务客户端，并非 moa 已有的类：

```java
interface SensitiveWordChecker {
    boolean blocked(String text);
}

final class SensitiveInputRail extends AgentRail {
    private final SensitiveWordChecker checker;

    SensitiveInputRail(SensitiveWordChecker checker) {
        this.checker = checker;
        setPriority(3000); // 先于当前优先级 2000 的 IntentRoutingRail
    }

    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof InvokeInputs inputs)) {
            return;
        }
        String query = inputs.getQuery();
        if (query != null && checker.blocked(query)) {
            ctx.requestForceFinish(Map.of(
                    "result_type", "answer",
                    "output", "该内容暂无法处理，请调整表述。"));
        }
    }
}
```

接着修改 [`L1RuntimeConfiguration`](../../src/main/java/com/moaagent/runtime/L1RuntimeConfiguration.java) 中创建 DeepAgent 的 `moaL1Handler` 方法。先把开发者实现的 `SensitiveWordChecker` 注册为 Spring Bean，再让 Spring 将它注入该方法。下面保留了原方法的工具、模型、路由、规划和事件 Rail，只增加了 `SensitiveInputRail` 的创建与注册：

```java
@Bean
AgentHandler moaL1Handler(LlmConfigResolver resolver, MoaProperties moa, L1Properties properties,
        IntentRouter router, CapabilityDiscovery discovery, StagePlanningRail planning,
        ExecutionEngine engine, SensitiveWordChecker checker) {
    var resolved = MoaModelFactory.resolveLlmConfig(resolver, moa);
    var model = MoaModelFactory.buildModel(resolved, moa.effectiveLlmHeaders());
    List<Object> tools = new ArrayList<>(StagePlanningRail.tools());
    tools.add(IntentRoutingRail.fastTool());
    tools.add(FastCandidateSelection.tool());

    var routing = new IntentRoutingRail(router, discovery, planning, engine,
            new ServiceCarryout(properties.carryoutThreshold(), properties.carryoutQueries()));
    var sensitiveRail = new SensitiveInputRail(checker); // 新增：创建检测 Rail

    DeepAgentConfig config = DeepAgentConfig.builder().systemPrompt(PROMPT)
            .maxIterations(properties.maxIterations()).language("zh-CN")
            .workspacePath(properties.workspace())
            .tools(tools)
            .rails(List.of(sensitiveRail, routing, planning, new RequestCapabilityRail(),
                    new ThinkingEventRail(), new InterruptEventRail())) // 新增：注册到现有列表
            .model(model).restrictToWorkDir(true).enableTaskPlanning(false).enableTaskLoop(true)
            .maxParallelToolCalls(1).addGeneralPurposeAgent(false).build();
    AgentCard card = AgentCard.builder().id("moa-agent").name("moa-agent")
            .description("L1 MOA：并发意图分流、逐阶段规划、A2A执行、任务接续、会话服务带出").build();
    Workspace workspace = Workspace.builder().rootPath(properties.workspace())
            .language("zh-CN").links(Map.of()).build();
    return new MoaL1Handler(HarnessFactory.createDeepAgent(card, config, workspace));
}
```

这里的 `SensitiveWordChecker` Bean 由开发者实现并连接检测服务；只定义接口而没有 Bean，应用启动时就无法注入。`sensitiveRail` 的优先级设为 3000，高于 `routing` 的 2000，因此会先检查输入，再由原路由 Rail 处理。检测服务的地址、凭证和超时由实际部署环境提供，凭证从环境读取，不写进源码。

如果还要检查 L2 返回内容或每一帧 SSE，需在统一响应出口另接平台护栏。上面的 `beforeInvoke` 示例只检查进入 moa 执行链的输入，不承诺覆盖 Runtime 直接续传给 L2 的消息。

### 2.4 如何验收

用相同规则测试五类请求：

| 请求 | 预期 |
|---|---|
| 正常“查余额” | 继续办理 |
| 含测试敏感词的单任务 | 不调用意图工作流或 L2，返回统一提示 |
| 含测试敏感词的多任务 | 不进入任务规划 |
| L2 等待期间的下一轮输入 | 统一入口或 L2 护栏仍能检测 |
| L2 返回含测试敏感词 | 响应出口按约定拦截或处理 |

再模拟检测服务超时，核对处理方式是否符合第 2 节的约定。排障日志只记录检测状态和请求 ID，不记录完整敏感文本。

依据：平台资料 `rails.md`；moa 的 `L1RuntimeConfiguration`、`IntentRoutingRail` 和 `MoaL1Handler`。

## 3. 沙箱接入

### 3.1 沙箱在调用链中的位置

`moa-agent` 中已经配置好的业务操作需要运行脚本时，会把脚本交给独立沙箱服务执行。沙箱负责提供隔离的运行环境，执行结果再返回 `moa-agent`。

```text
用户请求
  → moa-agent 执行业务操作
  → 沙箱服务运行该操作已经绑定的脚本
  → moa-agent 校验脚本结果
  → 继续业务流程
```

沙箱服务需要单独部署。`moa-agent` 只连接沙箱网关，不在 Java 进程内直接执行这些脚本。

### 3.2 部署前准备

部署人员需要准备：

1. 业务方交付的完整 Skill 资产包和配套 `skill-local.yml`；
2. 沙箱网关和 `jiuwenbox` 等沙箱运行环境；
3. 已安装业务脚本依赖的沙箱镜像；
4. `moa-agent` 到沙箱网关、沙箱到业务服务的网络连接。

业务资产包中已经包含入口说明、操作配置和脚本。部署人员只填写实际路径、沙箱地址和业务连接参数。

### 3.3 配置沙箱连接

确认业务方交付的 `skill-local.yml` 中包含以下公共配置，并将地址和目录替换为实际值：

```yaml
moa:
  skill-agent:
    enabled: true
    agent-id: skill-agent
    root: /opt/moa/assets/skills
    entry: entry
    script-timeout-seconds: 30
    sandbox:
      gateway-url: http://sandbox-gateway.example.com:8321
      timeout-seconds: 30
      launcher-config:
        launcher-type: pre_deploy
        sandbox-type: jiuwenbox
        gateway-url: ${moa.skill-agent.sandbox.gateway-url}
        idle-ttl-seconds: 300
      isolation:
        container-scope: SESSION
```

- `root` 指向业务方交付的 Skill 资产根目录；
- `entry` 使用业务包约定的入口名称；
- `gateway-url` 填写已部署的沙箱网关地址；
- `script-timeout-seconds` 是单次脚本执行时间上限；
- `container-scope` 保持为 `SESSION`。

启动时加载完整的业务配置文件：

```bash
java -jar target/moa-agent-0.1.3-exec.jar \
  --spring.config.additional-location=file:/opt/moa/config/skill-local.yml
```

### 3.4 验证沙箱

使用业务包提供的测试请求访问 `moa-agent`，检查：

1. `moa-agent` 启动时成功加载业务资产和操作配置；
2. 日志出现 `[SKILL-SANDBOX]`；
3. `gatewayCode=0`、`exitCode=0`；
4. 用户能够收到业务结果或下一步补充信息。

| 现象 | 先检查什么 |
|---|---|
| 启动时提示入口加载失败 | `root` 是否指向正确的业务资产根目录 |
| 启动时提示脚本校验失败 | 业务资产包和 `skill-local.yml` 是否为同一版本 |
| 沙箱连接失败 | 沙箱网关地址、服务状态和网络是否正常 |
| 沙箱执行超时 | 沙箱依赖是否齐全，超时时间是否符合业务需要 |

## 4. MCP 接入

### 4.1 使用 MCP 的前提

`moa-agent` 通过已经交付的业务 Skill 调用 MCP。业务包中已经包含 MCP 操作配置和调用脚本；部署人员负责部署 MCP Server、填写连接参数、启动沙箱和 `moa-agent`。

执行时，`moa-agent` 把业务参数交给沙箱，沙箱运行业务包中已有的脚本，由该脚本调用 MCP Server：

```text
moa-agent 已配置的 MCP 操作
  → 沙箱运行已交付的业务脚本
  → 业务脚本调用 MCP Server
  → 脚本返回统一 JSON
  → moa-agent 校验并继续处理
```

MCP Server 地址和凭证由部署环境提供。MCP 工具名称、请求参数和返回格式由业务包中的操作配置和脚本确定。

### 4.2 看懂业务包中的 MCP 配置

业务方交付的 `skill-local.yml` 会包含一个 `type: SCRIPT` 的操作。下面是配置中与 MCP 连接有关的部分：

```yaml
moa:
  skill-agent:
    operations:
      refine:
        type: SCRIPT
        result-script: interact_finance_rec_skill/scripts/call_mcp.py
        script-environment:
          result-script:
            EDP_MCP_SSE_URL: {ref: MCP_MASTER_URL}
            EDP_MCP_ACCESS_TOKEN: {ref: MCP_ACCESS_TOKEN}
            EDP_MCP_APP_NAME: {ref: MCP_APP_NAME}
```

这段配置表示：

1. `refine` 是业务包已经登记的 MCP 操作；
2. `result-script` 是业务包中已经交付的调用脚本；
3. `MCP_MASTER_URL` 等右侧名称是部署环境提供的配置；
4. `EDP_MCP_SSE_URL` 等左侧名称是沙箱脚本实际读取的环境变量。

部署时保留业务包中的完整操作配置，只替换实际连接参数。

### 4.3 配置 MCP 连接信息

向 MCP 平台获取：

- MCP Server 地址；
- MCP 访问凭证；
- 应用名称等业务必填参数；
- 从沙箱网络访问 MCP Server 所需的域名、端口和证书。

当前业务包使用下面三个配置项时，在启动 `moa-agent` 前设置实际值：

```bash
export MCP_MASTER_URL='http://mcp.example.com:8080/sse'
export MCP_ACCESS_TOKEN='由 MCP 平台提供的访问凭证'
export MCP_APP_NAME='moa-agent'
```

业务配置通过 `script-environment` 把这些值映射成脚本需要的环境变量。凭证只从部署环境或配置中心读取，不写入业务脚本。

### 4.4 准备沙箱镜像

使用业务包给出的依赖清单制作沙箱镜像，至少确认：

1. Python 版本符合业务脚本要求；
2. MCP SDK 和其他依赖已安装；
3. 沙箱能够解析并访问 MCP Server 地址；
4. MCP Server 使用 HTTPS 时，沙箱中已安装对应证书。

准备完成后，确认沙箱可以访问 `MCP_MASTER_URL`。

### 4.5 启动并调用 MCP

下面以业务方交付的理财 MCP 业务包为例。先设置资产目录、沙箱地址和 MCP 连接参数：

```bash
export SKILL_AGENT_ENABLED=true
export SKILL_ASSET_ROOT='/opt/moa/assets/edp/skills'
export SKILL_ENTRY='entry'
export MOA_SANDBOX_GATEWAY_URL='http://sandbox-gateway.example.com:8321'
export MCP_MASTER_URL='http://mcp.example.com:8080/sse'
export MCP_ACCESS_TOKEN='由 MCP 平台提供的访问凭证'
export MCP_APP_NAME='moa-agent'
```

加载业务包中的完整配置并启动 `moa-agent`：

```bash
java -jar target/moa-agent-0.1.3-exec.jar \
  --spring.config.additional-location=file:/opt/moa/assets/edp/config/skill-local.example.yml
```

通过 `moa-agent` 的正常入口发送业务请求。例如业务包已提供“理财推荐”能力时，可以这样验证：

```bash
curl -N -X POST \
  'http://127.0.0.1:18098/v1/mock_project_id/agents/moa-agent/conversations/mcp-demo?type=controller&workspace_id=12' \
  -H 'Content-Type: application/json' \
  -H 'Accept: text/event-stream' \
  -d '{"input":{"query":"帮我推荐一款稳健的理财产品"},"agent_id":"moa-agent","stream":true,"conversation_id":"mcp-demo"}'
```

本次请求的实际调用过程是：

```text
用户请求
  → moa-agent 进入业务包中已有的理财能力
  → 已配置的 MCP 操作调用沙箱
  → 沙箱脚本连接 MCP_MASTER_URL
  → MCP Server 执行业务工具
  → 结果返回 moa-agent
```

### 4.6 验证调用结果

按顺序检查：

1. `moa-agent` 进入业务包中已有的理财能力；
2. 日志出现 `[SKILL-SANDBOX]`，沙箱执行成功；
3. MCP Server 收到预期工具调用；
4. MCP Server 返回成功结果；
5. `moa-agent` 向用户返回业务结果或下一步提示。

| 现象 | 先检查什么 |
|---|---|
| 提示缺少脚本环境变量 | MCP 地址、凭证和应用名称是否已提供 |
| 沙箱中找不到 MCP SDK | 使用的沙箱镜像是否包含业务包要求的依赖 |
| MCP 返回未授权 | 访问凭证、应用名称和鉴权 Header 是否正确 |
| MCP 已成功返回，但 moa 拒绝结果 | 业务脚本输出是否符合业务包约定的结果格式 |

代码依据：[`NativeSkillConfiguration`](../../src/main/java/com/moaagent/runtime/NativeSkillConfiguration.java)、[`SandboxScriptRunner`](../../src/main/java/com/moaagent/agent/skill/SandboxScriptRunner.java)、[`SkillActionRail`](../../src/main/java/com/moaagent/agent/skill/SkillActionRail.java)、[`application.yml`](../../src/main/resources/application.yml) 和 [原生 Skill 配置示例](../examples/native-skill/skill-local.yml)。

## 5. A2A 网关

### 5.1 当前采用的代理调用方式

`moa-agent` 选定业务后，只生成一条包含目标 `adapter` 的 `a2a_delegate` 委派请求。Runtime 接管这条请求并负责真正的远程调用。

默认情况下，Runtime 根据 `openjiuwen.service.a2a.remote-agents` 中的地址直连下游。打开 `a2a-gateway` 开关后，Spring 会把默认远程调用器换成 `A2AGatewayRemoteAgentCaller`，所有远程委派统一发给 A2A 网关：

```text
用户
  → moa-agent 选定业务并产生 a2a_delegate
  → Runtime 调用 A2AGatewayRemoteAgentCaller
  → A2A 网关
  → 目标业务服务
```

`A2AGatewayRemoteAgentCaller` 使用标准 A2A JSON-RPC 的流式 `SendStreamingMessage` 请求。请求地址为 `base-url + json-rpc-path`，请求 Header 携带网关服务凭证 `token`，还可以携带入口请求中的 `userid`。网关返回的业务内容、任务状态和 `INPUT_REQUIRED` 补充信息会交回 Runtime，由 Runtime 继续当前会话。

这项开关只改变 `moa-agent` 发往下游的路径。用户访问 `moa-agent` 的入口、意图识别工作流和大模型调用方式保持原样。网关开关对当前应用的远程 A2A 委派统一生效。

### 5.2 A2A 网关和 Versatile 代理分别做什么

这里有两层代理，它们承担的工作不同：

| 组件 | 负责什么 | 怎样部署 |
|---|---|---|
| `moa-agent` | 识别任务、选定候选能力，产生 `a2a_delegate` | 部署一个 L1 服务 |
| Runtime 网关调用器 | 把委派转换成标准 A2A JSON-RPC/SSE 请求 | 已由 `moa-agent` 的 Maven 依赖和配置开关接入 |
| A2A 网关 | 统一鉴权，根据 URL 中的目标名称代理转发请求 | 作为独立平台服务部署 |
| 原生 A2A 业务 Agent | 直接接收并处理 A2A 请求 | 作为网关的下游服务部署 |
| `versatile-agent-java` | 把 A2A 请求转换成 Versatile 工作流 HTTP/SSE 请求，再把结果转换回 A2A | 调用 Versatile 工作流时独立部署 |

如果下游本身支持 A2A，调用链是：

```text
moa-agent → A2A 网关 → 原生 A2A 业务 Agent
```

如果下游是 Versatile 意图工作流，调用链是：

```text
moa-agent
  → A2A 网关
  → versatile-agent-java
  → Versatile 意图工作流
```

因此，A2A 网关负责统一路由和转发，`versatile-agent-java` 负责 A2A 与 Versatile 报文之间的转换。两者都是独立服务；`moa-agent` 负责发送 A2A 请求，不在自身进程中启动网关或 Versatile 代理。

使用 Versatile 工作流时，先部署 `versatile-agent-java`，给它配置实际的 `VERSATILE_URL`。账户、转账、理财等领域可以分别部署代理实例，再在 A2A 网关中为每个实例登记对应的目标名称。

### 5.3 在网关中登记业务名称

`moa-agent` 使用候选能力卡里的 `adapter` 作为网关目标名称。以余额查询为例，候选卡可以写成：

```yaml
- id: cap.account.balance.query
  name: 查询账户余额
  description: 查询本人账户余额
  risk: LOW
  versatile: {adapter: versatile-account, intent: 查询账户余额}
```

网关中需要登记名为 `versatile-account` 的路由，并把它指向账户领域的 A2A 服务。若账户业务由 Versatile 工作流提供，该路由就指向账户领域的 `versatile-agent-java` 实例。

当网关地址是 `http://gateway.example.com:8080` 时，`moa-agent` 实际请求：

```text
POST http://gateway.example.com:8080/a2a/versatile-account
```

这里的路径来自 `base-url + json-rpc-path`，`{agentCard}` 会被候选卡的 `adapter` 替换。新增业务时需要对齐三个名称：

1. 候选能力卡的 `adapter`；
2. A2A 网关中的目标名称；
3. 网关路由到的业务 Agent 或 Versatile 代理实例。

现有 `remote-agents` 可以保留，用于关闭网关后的直连方式。网关开启时，业务请求发送到网关地址。

网关需要接收 A2A JSON-RPC，并支持 `SendStreamingMessage` 的 SSE 流式响应，包括下游要求补充信息的状态。当前网关调用器不向网关拉取真实 AgentCard，而是按当前 A2A 协议版本构造临时卡；因此要与网关确认目标协议兼容。

### 5.4 配置网关地址和请求头

`moa-agent` 的 `application.yml` 已有以下配置，通常只需设置三个环境变量；`json-rpc-path` 等字段在网关协议不同或超时预算变化时再调整：

```yaml
openjiuwen:
  service:
    a2a-gateway:
      enabled: ${A2A_GATEWAY_ENABLED:false}
      base-url: ${A2A_GATEWAY_BASE_URL:}
      token: ${A2A_GATEWAY_TOKEN:}
      json-rpc-path: /a2a/{agentCard}
      userid-source-header: userid
      call-timeout-seconds: 300
```

```bash
export A2A_GATEWAY_ENABLED=true
export A2A_GATEWAY_BASE_URL='http://gateway.example.com:8080'
export A2A_GATEWAY_TOKEN='由网关提供的服务凭证'
```

`A2A_GATEWAY_TOKEN` 是 **moa 调网关**使用的服务凭证，与意图工作流的 `MOA_INTENT_WF_TOKEN`、模型的 `LLM_API_KEY` 分开。它会以 `token` Header 发往网关；启用网关却未配置该值时，调用会直接失败。

`call-timeout-seconds` 是单次下游调用的等待上限，示例为 300 秒；部署时应按整条请求链路的超时预算调整。

用户标识来自访问 moa 时的入站 Header。当前自定义 REST 入口会把请求 Header 放进 A2A 元数据；网关调用器按 `userid-source-header` 查找，并以小写 `userid` Header 发出。默认读取入站 `userid`；若入口实际使用其他名称，例如 `x-user-id`，就把 `userid-source-header` 改为该名称。缺少或留空时不会发送 `userid`，也不会从请求体里的用户 ID 自动补齐。

### 5.5 按完整代理链路验证

按下面顺序启动服务：

1. 启动真实 Versatile 工作流或原生 A2A 业务 Agent；
2. 使用 Versatile 工作流时，启动对应的 `versatile-agent-java`；
3. 启动 A2A 网关，并登记 `versatile-account` 等目标路由；
4. 设置网关环境变量并启动 `moa-agent`；
5. 通过 `moa-agent` 的流式入口发起请求。

下面的请求应被发送到网关的 `/a2a/versatile-account`。第二轮补充信息时继续使用相同的 `conversation_id`：

```bash
curl -N -X POST \
  'http://127.0.0.1:18098/v1/mock_project_id/agents/moa-agent/conversations/gateway-demo?type=controller&workspace_id=12' \
  -H 'Content-Type: application/json' \
  -H 'Accept: text/event-stream' \
  -H 'userid: user-001' \
  -d '{"input":{"query":"查余额"},"agent_id":"moa-agent","stream":true,"conversation_id":"gateway-demo"}'
```

依次检查每一跳：

1. `moa-agent` 选中的候选卡 `adapter` 是否为 `versatile-account`；
2. 网关是否收到 `/a2a/versatile-account` 请求以及 `token`、`userid` Header；
3. 网关是否把请求转给正确的业务 Agent 或 `versatile-agent-java`；
4. 使用 Versatile 代理时，代理是否请求了配置的 `VERSATILE_URL`；
5. 业务结果或补充信息是否经过 SSE 原路返回 `moa-agent`。

再测试一个不同领域，确认它使用自己的 `adapter` 路由。将 `A2A_GATEWAY_ENABLED` 设为 `false` 并重启，可以验证 `remote-agents` 直连路径。

| 现象 | 先检查什么 |
|---|---|
| 调用前就失败 | `A2A_GATEWAY_TOKEN` 是否为空，`base-url` 是否已配置 |
| 网关返回未授权 | 服务 `token`、入站 `userid` Header，以及网关要求的 Header 名称 |
| 网关找不到目标 | 能力卡 `adapter`、网关注册名和 `json-rpc-path` 是否一致 |
| 网关已转发，但 Versatile 没收到请求 | `versatile-agent-java` 的地址和 `VERSATILE_URL` 是否正确 |
| 请求发出但收不到结果 | 网关是否返回 A2A SSE 流，以及目标是否兼容当前协议版本 |

如果自建网关的路径、鉴权或 A2A 协议无法通过这些配置适配，需要通过 Maven 集成替换 `RemoteAgentCardResolver`、`RemoteAgentCaller`；这已经超出当前 moa 示例的配置接入范围。

代码依据：[moa README](../../README.md)、[`ExecutionEngine`](../../src/main/java/com/moaagent/agent/execution/ExecutionEngine.java)、[`application.yml`](../../src/main/resources/application.yml)、[`A2AGatewaySwitchTest`](../../src/test/java/com/moaagent/runtime/A2AGatewaySwitchTest.java)、[`A2AGatewayAutoConfiguration`](../../../../agent-runtime-ext-java/agent-service-adapters/agent-service-adapters-versatile-controller-handoff/src/main/java/com/openjiuwen/service/adapters/versatile/controller/handoff/autoconfigure/A2AGatewayAutoConfiguration.java)、[`A2AGatewayRemoteAgentCaller`](../../../../agent-runtime-ext-java/agent-service-adapters/agent-service-adapters-versatile-controller-handoff/src/main/java/com/openjiuwen/service/adapters/versatile/controller/handoff/gateway/A2AGatewayRemoteAgentCaller.java) 和 [`VersatileAgentApplication`](../../../versatile-agent-java/src/main/java/com/openjiuwen/versatile/VersatileAgentApplication.java)。
