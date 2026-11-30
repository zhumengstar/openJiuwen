# moa-agent 开发与接入指南

> 本文以 `moa_agent/agent-solution/common/agents/moa-agent` 代码为基准，介绍在 `moa-agent` 中已经落地的完整运行链路的能力。

## 1. 先了解 moa-agent

`moa-agent` 负责理解用户请求，并把请求分发给合适的下游智能体或工作流。

```text
用户请求
  → 判断是单任务还是多任务
  → 识别可办理的业务
  ├─ 单任务且业务唯一：直接调用下游服务
  └─ 多任务或业务不明确：由大模型拆分任务、逐项确认并依次调用下游服务
  → 下游需要补充信息时，等待用户继续输入
  → 下游发现用户改变意图时，重新分流
  → 返回执行进度和最终结果
```

### 1.1 各方负责什么

| 参与方 | 负责内容 |
|---|---|
| `moa-agent` | 快慢路径分流、任务拆分、候选绑定、风险确认、任务顺序、A2A 委派、本地 Skill 执行和会话内状态 |
| 下游 L2 智能体或工作流 | 账户、转账、理财等具体业务，以及业务内部的参数收集和校验 |
| 意图识别服务 | 根据用户输入返回候选意图 |
| 任务数判断服务 | 判断请求是单任务还是多任务；也可以改用 `moa-agent` 的大模型判断 |
| Runtime | A2A 通信、中断恢复、Session 和 Checkpointer |
| A2A 网关与 Runtime Proxy | 路由 A2A 请求，并在需要时完成 A2A 与 Versatile 报文转换 |
| 业务开发者 | 配置模型、业务目录、外部服务地址和鉴权信息，并提供可调用的下游服务 |



### 1.2 当前代码基线

| 项目 | 当前基线 |
|---|---|
| `moa-agent` 代码仓 | [openJiuwen/agent-solution](https://atomgit.com/openJiuwen/agent-solution) |
| `moa-agent` 分支 | `0.1.1` |
| `moa-agent` 模块目录 | `common/agents/moa-agent` |
| `agent-core-java` 代码仓 | [openJiuwen/agent-core-java](https://atomgit.com/openJiuwen/agent-core-java) |
| `agent-core-java` 分支 | `830` |
| `agent-runtime-java` 代码仓 | [openJiuwen/agent-runtime-java](https://atomgit.com/openJiuwen/agent-runtime-java) |
| Java | 17 |
| Spring Boot | 4.0.6 |
| 应用版本 | `com.moaagent:moa-agent:0.1.0` |
| Runtime 主要依赖 | `agent-runtime 0.1.2` |
| 扩展及适配器依赖 | `0.1.1` |
| 启动类 | `com.moaagent.runtime.MoaApplication` |
| 打包产物 | 普通库 `target/moa-agent-0.1.3.jar`；可执行应用 `target/moa-agent-0.1.3-exec.jar` |

业务项目应使用表中列出的代码仓、分支和依赖版本，不要从不同基线单独复制类文件。`moa-agent` 当前是独立 Spring Boot 应用。

## 2. 快速启动

### 2.1 启动前准备

准备 JDK 17 和 Maven，推荐使用 Maven 3.9.x。还需要准备以下外部服务：

1. 可用的大模型服务；
2. 一级意图识别工作流；
3. 至少一个可通过 A2A 调用的下游 L2 智能体或工作流；
4. 如果任务数使用 HTTP 判断，还要准备任务数判断服务；
5. 如果统一经过网关，还要准备 A2A 网关及其鉴权信息。

开发 Skill 时还要准备可用的沙箱服务。Skill 中的脚本在沙箱内运行；只有脚本需要调用 MCP 时，才需要同时准备 MCP 服务、SDK 和凭证。

### 2.2 打包

进入应用模块：

```bash
cd /path/to/moa_agent/agent-solution/common/agents/moa-agent
mvn -DskipTests clean package
```

成功后会生成：

```text
target/moa-agent-0.1.3.jar
target/moa-agent-0.1.3-exec.jar
```

普通库用于 Maven 依赖；以下启动命令使用 `-exec.jar`。

### 2.3 配置最小运行环境

下面使用大模型判断任务数，因此不需要单独启动任务数判断服务：

```bash
export LLM_PROVIDER=OpenAI
export LLM_API_KEY='your-api-key'
export LLM_API_BASE='https://your-llm-endpoint/v1'
export LLM_MODEL='your-model-name'

export MOA_INTENT_WF_URL='http://your-intent-service/intent'
export MOA_INTENT_WF_TOKEN='your-intent-token'
export MOA_CARDINALITY_SOURCE=MODEL

export VERSATILE_ACCOUNT_URL='http://your-account-agent'
export VERSATILE_TRANSFER_URL='http://your-transfer-agent'
export VERSATILE_WEALTH_URL='http://your-wealth-agent'
export VERSATILE_CREDITCARD_URL='http://your-creditcard-agent'
export VERSATILE_GENERAL_URL='http://your-general-agent'
```

只接入部分业务时，应同时从候选能力包和远端 Agent 配置中移除未接入项。候选能力卡引用的每一个 `adapter` 都必须有可调用的下游目标。

如果任务数由外部服务判断，改为：

```bash
export MOA_CARDINALITY_SOURCE=HTTP
export MOA_CARDINALITY_URL='http://your-cardinality-service/cardinality'
```

### 2.4 启动应用

```bash
java -jar target/moa-agent-0.1.3-exec.jar \
  --openjiuwen.service.a2a.push-notifications=true
```

默认端口是 `18098`，可通过 `MOA_AGENT_PORT` 修改。

### 2.5 验证启动结果

先检查 AgentCard：

```bash
curl http://127.0.0.1:18098/.well-known/agent-card.json
```

再发送业务请求：

```bash
curl -N -X POST \
  'http://127.0.0.1:18098/v1/mock_project_id/agents/moa-agent/conversations/demo-001?type=controller&workspace_id=12' \
  -H 'Content-Type: application/json' \
  -H 'Accept: text/event-stream' \
  -d '{
    "input":{"query":"查余额"},
    "agent_id":"moa-agent",
    "stream":true,
    "conversation_id":"demo-001"
  }'
```

下游要求补充信息时，下一轮继续使用同一个 `conversation_id`。更换该 ID 会创建新会话，无法恢复原来的等待任务。

## 3. 如何开发

### 3.1 如何选择开发方式

`moa-agent` 提供配置驱动和 Maven 集成两种方式。

| 你的需求 | 选择 |
|---|---|
| 修改模型、服务地址、凭证、超时或日志 | 配置驱动 |
| 新增一个已有领域的业务，并继续使用现有识别和执行流程 | 配置驱动 |
| 修改候选描述、相似问、关键词、风险等级或结果字段 | 配置驱动 |
| 新增一个需要独立下游的全新业务领域 | Maven 集成，并配置新下游 |
| 把 A2A 调用从直连改为统一网关 | 配置驱动 |
| 接入新的意图召回逻辑、任务数判断逻辑或候选目录 | Maven 集成 |
| 修改候选仲裁、执行方式、网关协议或前端 SSE 报文 | Maven 集成 |
| 开发包含多步业务、用户补充信息、脚本校验和交易确认的 Skill | 配置与 Maven 集成 |

可以通过 YAML 或环境变量完成的需求，优先使用配置驱动。只有现有流程无法满足时才编写 Java 扩展。

### 3.2 配置驱动：新增一个业务能力

以“查询账户余额”为例。

**第一步：添加候选能力卡**

修改：

```text
src/main/resources/candidates/l1-pack.yaml
```

```yaml
candidates:
  - id: cap.account.balance.query
    name: 查询账户余额
    description: 查询本人名下账户余额
    utterances: [查一下余额, 我的余额是多少]
    keywords: [余额, 存款]
    risk: LOW
    kind: AGENT
    versatile:
      adapter: versatile-account
      intent: 查询账户余额
```

主要字段说明：

| 字段 | 怎么填写 |
|---|---|
| `id` | 能力唯一标识，不能重复 |
| `name`、`description` | 给用户和大模型看的业务名称及说明 |
| `utterances`、`keywords` | 用于慢路径的候选召回 |
| `risk` | `LOW` 或 `HIGH` |
| `kind` | 远端业务使用 `AGENT` 或 `WORKFLOW`；本地 Skill 使用 `SKILL` |
| `adapter` | 远端业务填写下游名称或网关 AgentCard 标识；Skill 填写本地 Skill Agent ID |
| `intent` | 发送给下游的业务意图 |

**第二步：让意图识别服务返回该意图**

意图工作流应返回 `code=0`，并在 `result.outParams.intents` 中返回候选。返回的 `intent_name` 要与能力卡的 `intent` 完全一致；具体修改方法见 3.3 节。

默认代码只维护了现有领域的 `predomain → adapter` 映射。新增全新领域时，仅修改 YAML 不够，见 3.3 节的“新增领域”说明。

**第三步：注册下游地址**

直连模式下，在 `application.yml` 中添加：

```yaml
openjiuwen:
  service:
    a2a:
      remote-agents:
        - name: versatile-account
          url: http://127.0.0.1:18094
          streaming: true
          timeout-seconds: 60
```

这里的 `name` 必须与能力卡中的 `adapter` 一致。

**第四步：重新打包并验证**

```bash
mvn -DskipTests clean package
java -jar target/moa-agent-0.1.3-exec.jar \
  --openjiuwen.service.a2a.push-notifications=true
```

依次验证单任务、多任务、下游补充信息和失败场景。

#### 可选：声明结构化结果

如果后续任务要根据前一个任务的结果决定是否执行，需要为前序能力声明 `outputs`：

```yaml
outputs:
  available_balance:
    path: /bankCardBalanceList/*/currencyBalanceList/*/balance
    type: DECIMAL
    unit: CNY
    checks:
      /queryStatus: 成功
```

字段缺失、类型不符、单位不符、校验失败或结果不唯一时，后续条件不会被猜测执行，而是进入阻断状态。

### 3.3 如何修改或新增意图

先记住三个位置：**意图识别工作流**负责认出用户要办什么；**候选能力包**告诉 `moa-agent` 这个业务叫什么、交给谁；**下游 L2**真正办理业务。新增意图时，三处要对上。候选能力包位于 `src/main/resources/candidates/l1-pack.yaml`，意图识别工作流和 L2 由各自的服务维护，不在这份 YAML 中。

**修改现有意图：以“查询账户余额”为例**

如果只是想让“账户还有多少可用资金”也能查询余额：

1. 在意图识别工作流中增加这句话的识别规则或示例，让它仍返回 `intent_name: 查询账户余额`、`predomain: 账户管理`。
2. 在 `l1-pack.yaml` 中找到 `id: cap.account.balance.query`，把这句话加入 `utterances`，并按需补充 `keywords`。例如：

   ```yaml
   utterances: [查一下余额, 我的余额是多少, 账户还有多少可用资金]
   keywords: [余额, 存款, 账户, 可用资金]
   versatile: { adapter: versatile-account, intent: 查询账户余额 }
   ```

这里保持 `intent` 不变，因为下游仍办理原来的“查询账户余额”业务。`utterances`、`keywords` 帮助慢路径从本地目录找到业务；它们不会自动修改外部意图识别工作流。若要把业务意图本身改名，还必须同步修改工作流返回的 `intent_name`、能力卡的 `versatile.intent` 和 L2 接收的意图名称。

**新增意图：以“查询交易明细”为例**

这个业务仍属于“账户管理”，可继续使用已有的 `versatile-account` 下游。

1. 先让下游 L2 支持“查询交易明细”，确认它收到这个意图后能办理该业务。
2. 在意图识别工作流中配置新意图，确认用户说“查最近交易记录”时，返回的候选包含：

   ```json
   {
     "code": 0,
     "result": {
       "outParams": {
         "intents": [{
           "predomain": "账户管理",
           "intent_name": "查询交易明细",
           "intent_desc": "查询本人账户的交易记录"
         }]
       }
     }
   }
   ```

3. 在 `l1-pack.yaml` 的 `candidates` 列表中增加一张卡：

   ```yaml
   - id: cap.account.transactions.query
     name: 查询交易明细
     description: 查询本人账户的交易记录
     utterances: [查最近交易记录, 看看交易明细]
     keywords: [交易记录, 交易明细]
     risk: LOW
     versatile: { adapter: versatile-account, intent: 查询交易明细 }
   ```

这里的 `predomain: 账户管理` 会映射到 `versatile-account`；工作流的 `intent_name` 必须与能力卡的 `versatile.intent` 完全一致。`id` 不能与已有卡重复，同一个 `adapter` 和 `intent` 组合也不能重复。因为复用现有下游，不必新增 A2A 地址。

**如果新增的是全新领域**，例如“保险服务”，除了上述三处，还要修改两项路由配置：

1. 在 `src/main/java/com/moaagent/agent/routing/recall/FindIntentByWf.java` 的 `DOMAIN_ADAPTERS` 中增加“保险服务”到新 `adapter` 的映射。
2. 直连模式下，在 `src/main/resources/application.yml` 的 `openjiuwen.service.a2a.remote-agents` 中配置新下游地址；使用 A2A 网关时，在网关注册对应的 AgentCard。能力卡中的 `adapter` 要与下游名称一致。

未配置领域映射时，默认会落到 `versatile-general`，不要把它当成新领域已经接入成功。

**让修改生效并验证：**

1. 外部工作流更新后，`moa-agent` 的后续请求会重新调用它。只改工作流不会更新本地能力包，不能代替添加或修改能力卡。
2. 修改本地能力包、`application.yml` 或 Java 代码后，要重启 `moa-agent`。修改 JAR 内的文件或 Java 代码，还要先重新打包；使用 `MOA_CANDIDATE_PACK` 指向外部 YAML 时，改完文件也要重启，目前没有热加载。
3. 按 2.5 节的请求方式，使用新的 `conversation_id` 分别测试“账户还有多少可用资金”“查最近交易记录”和“先查交易明细再转账”，检查是否找到正确候选、调用正确 L2，并得到业务结果。

高风险业务即使标记 `risk: HIGH`，快路径的业务授权仍需由 L2 负责。

### 3.4 Maven 集成：替换现有逻辑

当前 demo 把扩展类放在独立业务包中，通过 Spring Boot 自动配置清单加载，不依赖 `com.moaagent` 包扫描。业务代码可以作为覆盖层合入底座，也可以制作成单独的 starter。

可替换的主要接口如下：

| 接口 | 适用场景 |
|---|---|
| `CandidatePack` | 从数据库或配置中心加载能力目录 |
| `IntentRecall` | 接入新的意图服务，或支持新的领域映射 |
| `TaskCardinalityAnalysis` | 接入企业任务数判断服务 |
| `IntentArbitration` | 自定义单任务多候选选择逻辑 |
| `CapabilityDiscovery` | 自定义慢路径候选召回 |
| `IntentCandidateResolver` | 把外部意图识别结果映射为本地候选卡 |
| `TaskCandidateSelector` | 在慢路径中为已经拆分的子任务筛选候选 |
| `RemoteAgentCaller`、`RemoteAgentCardResolver` | 对接不同的 A2A 网关协议和寻址方式 |
| `CustomRestProtocolAdapter` | 对接不同的前端请求或 SSE 报文 |

默认实现使用 `@ConditionalOnMissingBean`。注册同类型 Bean 后，默认实现会自动退出。

下面以接入企业任务数判断服务为例。

**第一步：新建扩展配置类**

文件位置：

```text
src/main/java/com/example/moa/EnterpriseRoutingConfiguration.java
```

```java
package com.example.moa;

import com.moaagent.agent.routing.cardinality.TaskCardinality;
import com.moaagent.agent.routing.cardinality.TaskCardinalityAnalysis;
import com.moaagent.runtime.orchestration.MoaRuntimeAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

@AutoConfiguration(before = MoaRuntimeAutoConfiguration.class)
public class EnterpriseRoutingConfiguration {

    @Bean
    @ConditionalOnMissingBean(TaskCardinalityAnalysis.class)
    TaskCardinalityAnalysis enterpriseTaskCardinality(TaskCountClient client) {
        return query -> {
            Integer count = client.count(query);
            if (count == null || count < 1) {
                return TaskCardinality.UNKNOWN;
            }
            return count == 1
                    ? TaskCardinality.SINGLE
                    : TaskCardinality.MULTIPLE;
        };
    }
}
```

示例中的 `TaskCountClient` 代表业务方已有的 HTTP 或 RPC 客户端，需要由业务工程自行实现并注册为 Spring Bean。还要在下面的文件中增加一行：

```text
src/main/resources/META-INF/spring/
org.springframework.boot.autoconfigure.AutoConfiguration.imports
```

```text
com.example.moa.EnterpriseRoutingConfiguration
```

**第二步：保证异常结果可回退**

外部服务超时、报文错误或无法判断时返回 `UNKNOWN`，让请求进入慢路径。不要在无法判断时默认返回 `SINGLE`。

**第三步：打包和验证**

```bash
mvn -DskipTests clean package
```

启动后分别发送单任务和多任务请求，确认自定义 Bean 已生效，并确认外部服务不可用时请求仍能进入慢路径。

实现其他接口时也遵循相同步骤：实现接口、注册 Bean、重新打包、验证正常与异常分支。扩展代码需要继续遵守候选 ID 唯一、A2A 委派幂等、单任务串行执行和中断回调匹配等约束。主 `AgentHandler` 和 `ExecutionEngine` 由底座负责装配，不作为业务接管接口。

### 3.5 配置与 Maven 集成：开发一个 Skill

Skill 适合处理一个由多步业务组成的完整事项。例如当前 demo 中的“理财组合服务”会依次完成推荐、重新筛选、选择产品、查询余额、必要时转账和购买。流程中可以多次询问用户，也可以在交易前要求确认。

Skill 不是单独部署的服务。`moa-agent` 选中 `kind: SKILL` 的候选后，会在当前进程中创建一个本地 DeepAgent，并加载外置的 Markdown 和 Python 资产。只有其中的 A2A 操作会访问下游 L2；Python 脚本统一交给沙箱执行。

简单地调用一次 L2 就能完成的业务，继续使用普通 `AGENT` 或 `WORKFLOW` 候选。需要组织多步业务、保存中间结果、反复收集信息或执行本地校验时，再开发 Skill。

本节说明业务开发者怎样编写 Skill。沙箱服务、MCP 服务和凭证的部署方式见《MOA_Agent平台能力接入指南》；这里仅说明 Skill 如何引用这些平台能力。

#### 第一步：准备底座和业务 demo

当前交付分为两部分：

| 内容 | 作用 |
|---|---|
| `phoenix` 底座 | 提供本地 Skill DeepAgent、工具、沙箱执行、确认、中断恢复和结果校验 |
| `demo` 业务覆盖层 | 提供理财业务候选、意图映射、Skill Markdown、Python 脚本和八个操作配置 |

`demo` 是业务覆盖层，不要直接用 Git 把整个分支合并到底座。使用 demo 中的脚本导出并合入需要的内容：

```bash
cd /path/to/moa_demo
python3 scripts/export_package.py com.moaagent --output ../moa-demo-overlay

# 先预览，不修改底座
python3 ../moa-demo-overlay/scripts/merge_overlay.py \
  --target ../moa_agent

# 检查预览结果后再执行
python3 ../moa-demo-overlay/scripts/merge_overlay.py \
  --target ../moa_agent --apply
```

脚本会合入业务 Java 代码、`application-demo.yml`、Spring 自动配置清单和 `assets/edp`，不会覆盖底座的 `pom.xml` 和主 `application.yml`。如果开发的是自己的业务，可以先导出 demo，再替换包名、候选、资产和操作配置。

#### 第二步：建立 Skill 资产目录

当前理财 demo 使用下面的目录：

```text
assets/edp/
├── config/
│   └── skill-local.example.yml
├── skills/
│   ├── entry/SKILL.md
│   ├── product_recommend_skill/
│   │   ├── SKILL.md
│   │   └── scripts/normalize_recommend.py
│   ├── interact_finance_rec_skill/
│   │   ├── SKILL.md
│   │   └── scripts/
│   ├── product_select_skill/
│   │   ├── SKILL.md
│   │   └── scripts/validate_selection.py
│   └── fund_planning_skill/
│       ├── SKILL.md
│       └── scripts/fund_planning.py
└── tests/
```

`assets/edp/skills` 是运行时加载根目录。`tests` 只用于离线验证，不会被 Skill 加载。整个 `assets/edp` 不会打进 JAR，发布应用时必须把它作为独立目录一起交付。

当前 Java 实现只加载 `.md` 和 `.py` 文件。入口固定为配置中的 `<entry>/SKILL.md`，例如 `entry/SKILL.md`。

#### 第三步：编写入口和子 Skill

每个 `SKILL.md` 都要以 frontmatter 开头：

```markdown
---
name: entry
description: 理财组合服务入口，组织推荐、筛选、选品、资金筹划和购买
---

# 理财组合服务

1. 读取 product_recommend_skill/SKILL.md，获取首次推荐。
2. 缩小范围或换一批时，读取 interact_finance_rec_skill/SKILL.md。
3. 用户选定产品后，读取 product_select_skill/SKILL.md。
4. 读取 fund_planning_skill/SKILL.md，核实余额并完成购买。
5. purchase 成功后调用 skill_complete(operation="purchase")。
```

入口 Skill 说明完整顺序，子 Skill 只说明自己的业务规则和要调用的操作。编写时遵守下面几条规则：

1. 缺少用户输入时调用 `ask_user`，不要猜测产品、金额或账号；
2. 跨步骤读取业务结果时调用 `skill_results`，使用其中的 `results` 和 `versions`，不要从聊天文本拼接旧结果；
3. 需要授权的交易先调用 `confirm_action`，确认通过后再用完全相同的参数调用业务操作；
4. 只有配置为 `terminal: true` 的操作成功后，才能调用 `skill_complete`；
5. 用户明确取消时调用 `cancel_skill`；
6. `adapter`、`intent`、请求模板和凭证都由部署配置提供，不写在 Markdown 中让模型决定。

当前 Skill 可使用的业务工具是 `call_versatile` 和 `call_mcp`。前者执行 A2A 操作；后者执行 `SCRIPT` 操作。demo 中 `refine` 脚本会访问 MCP，`select` 也是 `SCRIPT`，但只做本地业务校验，不访问 MCP。

#### 第四步：编写业务脚本

Python 脚本从环境变量 `SKILL_INPUT` 读取一个 JSON 对象，其中包含：

- `arguments`：模型提交且已经过输入 Schema 校验的参数；
- `results`、`versions`：当前 Skill 已通过校验的历史结果及版本；
- `result`：本次 A2A 返回的数据；
- `metadata`：操作明确声明允许读取的请求字段；
- `execution_id`、`revision`：当前执行和结果版本。

最小脚本可以这样写：

```python
import json
import os

def run(params):
    arguments = params["arguments"]
    if arguments.get("action") != "select":
        raise ValueError("UNSUPPORTED_ACTION")
    return {
        "success": True,
        "data": {"product_id": arguments["product_id"]},
        "message": "已记录选择"
    }

if __name__ == "__main__":
    try:
        output = run(json.loads(os.environ["SKILL_INPUT"]))
    except Exception:
        output = {"success": False, "allow": False, "error": "INVALID_BUSINESS_RESULT"}
    print(json.dumps(output, ensure_ascii=False))
```

脚本只能向标准输出写一个 JSON 对象。结果处理脚本成功时返回 `success: true` 和 `data`，`data` 必须符合操作的 `output-schema`；`message` 可用于向用户展示简短结果。前置脚本成功时返回 `allow: true`。当前 demo 的部分脚本同时承担前置校验和结果处理：当 `result` 为空时返回 `allow`，收到下游结果后返回 `success/data`。

脚本不能在宿主机本地执行。运行环境必须是 `SESSION` 隔离的沙箱，所需 Python 包也要安装在沙箱环境中。

#### 第五步：配置本地 Skill 和操作白名单

复制并修改 demo 的 `assets/edp/config/skill-local.example.yml`。最外层配置如下：

```yaml
moa:
  skill-agent:
    enabled: true
    agent-id: ${SKILL_AGENT_ID:skill-agent}
    root: ${SKILL_ASSET_ROOT}
    entry: entry
    max-iterations: 100
    script-timeout-seconds: 30
    sandbox:
      gateway-url: ${MOA_SANDBOX_GATEWAY_URL:http://127.0.0.1:8321}
      launcher-config:
        launcher-type: ${MOA_SANDBOX_LAUNCHER_TYPE:pre_deploy}
        sandbox-type: ${MOA_SANDBOX_TYPE:jiuwenbox}
        gateway-url: ${moa.skill-agent.sandbox.gateway-url}
        idle-ttl-seconds: 300
      isolation:
        container-scope: SESSION
```

`agent-id` 必须与主智能体的 `openjiuwen.service.agent-id` 不同，也不能填写 `moa-agent`。当前理财 demo 使用八个操作：

| 操作 | 类型 | 用途 | 需要确认 | 终结操作 |
|---|---|---|---|---|
| `recommend` | A2A | 首次推荐 | 否 | 否 |
| `refine` | SCRIPT | 调用 MCP 重新筛选 | 否 | 否 |
| `refine_bind` | A2A | 核实筛选结果和办理卡 | 否 | 否 |
| `select` | SCRIPT | 校验产品和金额 | 否 | 否 |
| `wealth_balance` | A2A | 查询理财卡余额 | 否 | 否 |
| `default_balance` | A2A | 查询默认卡余额 | 否 | 否 |
| `transfer` | A2A | 补足理财卡资金 | 是 | 否 |
| `purchase` | A2A | 购买产品 | 是 | 是 |

下面是 demo 中首次推荐操作的简化配置；这段内容放在 `moa.skill-agent` 下：

```yaml
operations:
  recommend:
    type: A2A
    title: 推荐理财产品
    adapter: versatile-wealth
    intent: 理财选品购买
    query-template: 请推荐理财产品
    before-script: product_recommend_skill/scripts/normalize_recommend.py
    result-script: product_recommend_skill/scripts/normalize_recommend.py
    confirmation-required: false
    terminal: false
    max-calls: 5
    input-schema:
      type: object
      properties:
        action: {type: string, enum: [recommend]}
      required: [action]
      additionalProperties: false
    output-schema:
      type: object
      properties:
        products:
          type: array
          maxItems: 20
          items:
            type: object
            properties:
              product_id: {type: string, maxLength: 64}
              name: {type: string, maxLength: 200}
              min_amount: {type: string, maxLength: 32}
            required: [product_id, name, min_amount]
            additionalProperties: false
        bank_card: {type: string, maxLength: 32}
        source_version: {type: integer, minimum: 0}
      required: [products, bank_card, source_version]
      additionalProperties: false
```

每个操作都必须配置 `type`、`title`、`result-script`、输入输出 Schema 和 `max-calls`。A2A 操作还必须配置固定的 `adapter`、`intent` 和 `query-template`。整个 Skill 至少要有一个 `terminal: true` 的操作。

脚本需要服务地址或凭证时，只把允许的配置项注入指定脚本。例如 demo 的 MCP 筛选操作使用：

```yaml
script-environment:
  result-script:
    EDP_MCP_SSE_URL: {ref: MCP_MASTER_URL}
    EDP_MCP_ACCESS_TOKEN: {ref: MCP_ACCESS_TOKEN}
    EDP_MCP_APP_NAME: {ref: MCP_APP_NAME}
```

`ref` 填写 Spring 配置键，不填写真实密钥，也不填写 `${...}`。默认情况下这些值必填，缺失时会在进入沙箱前拒绝执行。需要读取入口请求中的受信任字段时，用 `metadata-bindings` 显式列出 JSON Pointer；没有声明的字段不会进入脚本。

#### 第六步：注册 Skill 候选

当前 demo 通过 `FinanceSkillCandidateResolver` 增加下面这张候选卡：

```text
id      = cap.skill.finance.purchase
kind    = SKILL
adapter = skill-agent
intent  = 理财组合办理
risk    = LOW
```

其中 `adapter` 必须等于 `moa.skill-agent.agent-id`，否则本地执行器会拒绝该候选。demo 在 `FinanceDemoConfiguration` 中使用 `CandidatePack` Bean 把候选加入原目录，并注册 `IntentCandidateResolver`。下面省略了启动校验参数，只保留核心关系：

```java
@Bean
@ConditionalOnMissingBean(CandidatePack.class)
CandidatePack financeCandidatePack(MoaOrchestrationProperties properties,
        NativeSkillProperties skill) {
    return FinanceSkillCandidateResolver.withDemoCandidate(
            CandidatePack.loadLocation(properties.candidatePack()),
            skill.agentId());
}

@Bean
@ConditionalOnMissingBean(IntentCandidateResolver.class)
IntentCandidateResolver financeIntentCandidateResolver() {
    return new FinanceSkillCandidateResolver();
}
```

自己的业务可以复制这个模式：更换候选 ID、名称、描述、相似问、关键词和意图映射，保留 `kind: SKILL`，并让 `adapter` 跟随配置中的本地 Skill Agent ID。

#### 第七步：把意图识别结果映射到 Skill

当前理财 demo 在 `FinanceSkillCandidateResolver.resolve(...)` 中，把下面的意图识别结果映射到 `cap.skill.finance.purchase`：

```text
predomain   = 理财服务
intent_name = 理财选品购买、购买理财或买理财
```

因此新增 Skill 时，要让一级意图识别工作流返回约定的领域和意图名称，再在自定义 `IntentCandidateResolver` 中返回对应的 Skill 候选。这个映射只负责选中 Skill，不负责执行 Skill 内部步骤。

慢路径仍从候选目录为拆分后的子任务匹配能力。demo 还提供了两个默认关闭的示例 SPI：

```bash
export FINANCE_CAPABILITY_DISCOVERY_ENABLED=true
export FINANCE_TASK_CANDIDATE_SELECTOR_ENABLED=true
```

前者可以为完整多任务请求补充理财 Skill，后者可以为已经拆分出的“理财组合办理”子任务筛选该候选。只有业务确实需要这两个规则时才开启；它们不会替代一级意图识别。

#### 第八步：注册业务自动配置

demo 使用：

```java
@AutoConfiguration(before = {
        IntentCandidateConfiguration.class,
        MoaRuntimeAutoConfiguration.class
})
public class FinanceDemoConfiguration {
    // CandidatePack、IntentCandidateResolver 等业务 Bean
}
```

并在下面的文件中登记配置类：

```text
src/main/resources/META-INF/spring/
org.springframework.boot.autoconfigure.AutoConfiguration.imports
```

```text
com.customer.finance.moaagent.FinanceDemoConfiguration
```

这样业务 SPI 会先于底座默认实现装配。业务 Bean 使用 `@ConditionalOnMissingBean` 时，宿主应用还可以提供自己的实现。

#### 第九步：启动和交付

从合入后的 `moa_agent` 根目录执行：

```bash
export SKILL_ASSET_ROOT="$(pwd)/assets/edp/skills"
export SKILL_AGENT_ID=skill-agent
export MOA_SANDBOX_GATEWAY_URL='http://your-sandbox-gateway:8321'

# 只有 refine 脚本调用 MCP 时需要
export MCP_MASTER_URL='http://your-mcp-service/sse'
export MCP_ACCESS_TOKEN='your-token'
export MCP_APP_NAME='your-app-name'

mvn clean package
java -jar target/moa-agent-0.1.3-exec.jar \
  --spring.profiles.active=demo \
  --spring.config.additional-location=file:./assets/edp/config/skill-local.example.yml
```

同一个进程只启动一个 `moa-agent` 服务，本地 Skill 不监听第二个端口，也不注册远端 AgentCard。交付物至少包括：

1. `moa-agent` JAR；
2. `assets/edp/skills` 和操作配置文件；
3. 可访问的沙箱及脚本依赖；
4. Skill 实际使用的 L2、MCP 地址和凭证配置。

修改 Markdown、Python 脚本或操作 YAML 后要重启应用，因为资产会在启动时读取为快照。

#### 第十步：验证 Skill

先执行不访问真实服务的资产测试：

```bash
python assets/edp/tests/test_assets.py -v
mvn test
```

再使用真实模型、沙箱和测试环境下游，至少验证：

| 场景 | 预期结果 |
|---|---|
| 输入“买理财” | 命中 `cap.skill.finance.purchase` 并启动本地 Skill |
| 推荐后补充产品或金额 | 使用同一个 `conversation_id` 恢复当前 Skill |
| 用户要求换一批 | 执行 `refine`，再由 `refine_bind` 核实新结果 |
| 选择不存在的产品或错误金额 | 脚本拒绝，不进入交易 |
| 余额不足需要转账 | 展示精确转账参数，确认前不调用 L2 |
| 转账后继续购买 | 重新查询余额，再单独确认购买 |
| 购买成功 | `purchase` 结果校验通过后调用 `skill_complete` |
| 用户取消 | 确认取消后结束 Skill，已完成业务不自动回滚 |
| 脚本返回非 JSON 或不符合 Schema | 当前操作失败，不把结果保存为成功 |
| L2 在 Skill 中返回意图跳转信号 | 当前 Skill 结束为 `blocked`，不在 Skill 内执行新意图 |

多轮验证必须始终使用同一个 `conversation_id`。离线脚本测试通过只能证明资产契约正确，真实 L2、MCP、沙箱和模型仍要分别联调。

## 4. 十项能力如何使用

### 4.1 快慢意图分流

普通请求会同时执行意图召回和任务数判断：

- 单任务且只有一个候选：进入快路径；
- 单任务但有多个候选：由模型仲裁，保留一个时进入快路径，保留 2～3 个时先让用户选择；
- 多任务、无法判断、没有候选或仲裁失败：进入慢路径。

配置项：

```yaml
moa:
  orchestration:
    cardinality-source: MODEL # 或 HTTP
    cardinality-url: http://127.0.0.1:18099/cardinality
    analysis-timeout: 5s
    arbitration-timeout: 30s
    arbitration-max-tokens: 1024
```

任务数使用 `MODEL` 时复用 L1 模型；使用 `HTTP` 时只调用 `cardinality-url`，两种方式不会自动互相兜底。

### 4.2 快意图识别与执行

快路径调用一级意图识别工作流，取得候选后通过 A2A 调用下游 L2。意图历史最多保存最近五轮成功结果，用于后续识别。

```yaml
moa:
  intent-workflow:
    url: http://127.0.0.1:18099/intent
    token: ${MOA_INTENT_WF_TOKEN:}
    ssl-verify: true
    connect-timeout: 5s
    request-timeout: 30s
    cls-cur-value: "1001"
```

只有显式意图唯一命中，或 HTTP 任务数判断得到单任务且只有一个候选时，L1 才能做到不调用模型直接委派。若使用模型判断任务数或模型仲裁，路由阶段仍会调用模型。

### 4.3 上下文与会话管理

同一个 `conversation_id` 使用同一会话。会话中保存计划、待恢复调用、意图历史、候选选择、执行账本和挂起任务。

业务接入时要做到：

1. 同一段多轮对话始终使用相同的 `conversation_id`；
2. 开启 A2A push notification；
3. 多实例或跨进程恢复时，为 Runtime 配置持久化 Session/Checkpointer。

Redis、会话超时和按多种 ID 检索由 Runtime 与部署环境提供，`moa-agent` 本身没有 Redis 配置。

### 4.4 慢意图拆分与执行

慢路径由大模型把完整请求拆成有顺序的子任务，再按以下步骤执行：

1. 登记全部任务；
2. 为每项任务召回并绑定候选；
3. 候选不唯一时请用户选择；
4. 存在高风险任务时展示完整计划并请求确认；
5. 冻结计划；
6. 按顺序和条件逐项调用 L2；
7. 汇总真实执行结果。

候选为空时会明确标记无法办理，不会编造能力。高风险任务在慢路径中必须经过整单确认；快路径中的业务授权由对应 L2 负责。

### 4.5 意图跳转

当前意图跳转发生在 L2 正等待用户补充信息时。新输入先交给当前 L2；L2 判断无法继续原业务后，返回控制信封：

```json
{"type":"versatile_handoff_not_in_scope","query":"我要办理其他业务"}
```

或：

```json
{"type":"versatile_handoff_in_scope_intent_change","intent":"新意图","query":"用户最新输入"}
```

处理结果：

- 不在范围：挂起旧计划，使用最新输入重新执行完整快慢分流；
- 领域内意图变化：挂起旧计划，沿用原 L2 的 `adapter`，携带新意图直接进入快路径。

旧计划不会继续，也不会向原 L2 发送远端取消命令。当前没有恢复旧计划的入口。本地候选选择或高风险确认阶段不支持通过上述信号跳出计划。

### 4.6 通过 A2A 调用下游

直连模式使用 `openjiuwen.service.a2a.remote-agents`。能力卡的 `adapter` 必须与 `remote-agents.name` 一致。

需要统一经过 A2A 网关时，配置：

```yaml
openjiuwen:
  service:
    a2a-gateway:
      enabled: true
      base-url: http://gateway.example.com:8080
      token: ${A2A_GATEWAY_TOKEN}
      json-rpc-path: /a2a/{agentCard}
      userid-source-header: userid
      call-timeout-seconds: 300
```

入站请求要携带 `userid-source-header` 指定的用户标识 Header，网关要支持 SSE。开启网关后，全部远端 A2A 调用都由网关接管，不能只为个别候选开启。

### 4.7 显式意图直达

可信前端已经确定用户选择的业务时，可以同时传入 `query` 和 `intent`：

```json
{
  "input": {
    "query": "我要转账",
    "intent": "快速转账"
  },
  "agent_id": "moa-agent",
  "stream": true,
  "conversation_id": "demo-002"
}
```

`intent` 唯一命中能力卡的 `id` 或 `intent` 后，会跳过意图召回、任务数判断和候选仲裁，直接调用下游。显式意图只应用于可信的单任务请求。

### 4.8 服务带出

`moa-agent` 会在当前会话中记录成功完成的业务。同一业务达到配置次数后，可展示一次服务带出信息；用户也可以通过固定问法查询。

```yaml
moa:
  orchestration:
    carryout-threshold: 3
    carryout-queries: [常用业务, 推荐服务, 我常办什么业务]
```

只有 `SUCCEEDED` 任务参与统计，账本最多保留 200 条。当前统计范围是单个会话。

### 4.9 日志与前端事件

日志可通过以下标记定位：

| 标记 | 内容 |
|---|---|
| `[MOA-INTENT]`、`[MOA-ARBITRATE]`、`[MOA-ROUTE]` | 意图、候选仲裁和分流 |
| `[MOA-BIND]`、`[MOA-PLAN]`、`[MOA-CONDITION]` | 候选绑定、计划和条件判断 |
| `[MOA-EXEC]` | 下游委派和执行状态 |
| `[MOA-SWITCH]`、`[MOA-SUSPEND]` | 意图跳转和旧任务挂起 |
| `[MOA-CALLBACK]` | 过期或重复回调 |

排障时可开启：

```yaml
logging:
  level:
    com.moaagent.agent: DEBUG
```

意图工作流原始请求和响应日志由 `log-request`、`log-response` 单独控制，其中可能包含业务数据，只在排障时开启。

前端可接收 `think_chunk`、`todolist_item`、`todo_start`、`todo_end`、`todo_skipped`、`todo_blocked`、`interrupt_start` 和 `final_answer_chunk` 等 SSE 事件。前端协议不同于当前格式时，通过 Maven 实现 `CustomRestProtocolAdapter`。

### 4.10 通过网关调用 Runtime Proxy

`moa-agent` 把 Runtime Proxy 当作标准 A2A 下游：

```text
候选能力 adapter
  → A2A 网关 /a2a/{agentCard}
  → Runtime Proxy
  → Versatile 子智能体或工作流
```

接入时完成三项配置：

1. 把 Proxy 注册到 A2A 网关，并取得 AgentCard 标识；
2. 将候选能力卡的 `adapter` 配置为该 AgentCard 标识；
3. 开启 4.6 节的 `a2a-gateway` 配置。

Proxy 的部署数量、Versatile 地址、领域列表和报文转换规则由 Proxy 部署方维护。`moa-agent` 只负责标准 A2A 调用。企业网关协议不兼容默认实现时，通过 Maven 替换 `RemoteAgentCardResolver` 和 `RemoteAgentCaller`。

## 5. 验证和排错

### 5.1 上线前至少验证这些场景

| 场景 | 预期结果 |
|---|---|
| 单任务唯一候选 | 直接调用对应 L2 |
| 单任务多候选 | 模型仲裁，或让用户从 2～3 个候选中选择 |
| 多任务请求 | 拆分为多项任务并串行执行 |
| 高风险慢路径任务 | 用户确认前不调用 L2 |
| L2 多轮补充信息 | 相同会话恢复原 L2 任务 |
| 不在范围跳转 | 旧计划挂起，新请求重新分流 |
| 领域内意图变化 | 原 `adapter` 携带新意图直接委派 |
| 显式意图直达 | 跳过识别和任务数判断，直接委派 |
| 下游失败 | 当前计划失败，后续任务停止 |
| 不同会话 | 计划和账本互不影响 |
| Runtime Proxy | AgentCard、token、userid、目标路径和 SSE 返回正确 |
| Skill 首次进入 | 命中 `SKILL` 候选并启动进程内 Skill，不产生第二个服务端口 |
| Skill 多轮交互 | 相同 `conversation_id` 能恢复提问、A2A 等待和确认状态 |
| Skill 交易操作 | 精确参数确认通过后才调用下游，参数变化后重新确认 |
| Skill 终结 | 只有当前版本的终结操作成功后才完成父任务 |
| Skill 脚本异常 | 非 JSON、Schema 不符和业务校验失败都不会保存为成功结果 |

自动化测试使用确定性模型和 Stub L2 验证框架机制；真实 LLM、真实意图工作流和真实 L2 用于最终联调。修改 Java 代码后运行相关测试，交付前再运行：

```bash
mvn test
```

### 5.2 常见问题

| 问题 | 检查内容 |
|---|---|
| 应用启动失败 | `LLM_API_KEY`、`LLM_API_BASE`、`LLM_MODEL` 是否完整 |
| 找不到业务候选 | 意图工作流返回值、能力卡 `id`/`intent`、领域映射是否一致 |
| 找到候选但调用失败 | `adapter` 是否与远端 Agent 名称或网关 AgentCard 一致 |
| 第二轮没有恢复原任务 | 是否继续使用同一个 `conversation_id`，是否开启 push notification |
| 多任务被当成单任务 | `MOA_CARDINALITY_SOURCE` 和对应模型或 HTTP 服务是否正常 |
| 网关返回未授权 | `A2A_GATEWAY_TOKEN` 和入站 `userid` Header 是否正确 |
| 自定义 Bean 没生效 | 配置类是否登记在 `AutoConfiguration.imports`，装配顺序是否早于底座默认实现，Bean 类型是否正确 |
| 条件任务被阻断 | 前序能力是否声明 `outputs`，实际结果是否符合路径、类型、单位和校验项 |
| Skill 启动失败 | `SKILL_ASSET_ROOT`、入口目录、脚本路径、终结操作、本地主从 Agent ID 和 SESSION 沙箱是否正确 |
| 请求没有进入 Skill | 意图工作流返回值、`IntentCandidateResolver`、候选 `kind` 和 `adapter` 是否一致 |
| Skill 脚本失败 | 沙箱是否可用、依赖是否已安装、环境绑定是否齐全、标准输出是否为单个 JSON 对象、结果是否符合 Schema |

## 6. 当前边界和源码索引

### 6.1 当前边界

- 默认能力目录是本地 YAML，默认慢路径召回使用确定性规则；
- 远端能力使用 `AGENT` 和 `WORKFLOW`，本地多步骤能力使用 `SKILL`；Skill 脚本只在 SESSION 隔离沙箱中运行；
- 慢路径依赖真实规划模型；
- 条件执行只引用当前计划中前序任务的结构化结果，不执行脚本，也不动态拼接后续参数；
- 意图跳转依赖等待中的 L2 返回控制信封；
- 跳转后旧计划只挂起，不远程取消，也不提供恢复入口；
- 服务带出只统计当前会话中的成功任务；
- 日志是 `moa-agent` 本地链路日志，跨平台日志汇聚和统一可视化由部署平台提供；
- 跨进程会话恢复取决于 Runtime 的 Session/Checkpointer；
- Maven 扩展点尚未发布为独立稳定 API 模块。

### 6.2 主要源码

- `src/main/java/com/moaagent/runtime/orchestration/MoaRuntimeAutoConfiguration.java`：L1 与 Runtime 装配入口；
- `src/main/java/com/moaagent/agent/routing/IntentRouter.java`：快慢路径判断；
- `src/main/java/com/moaagent/agent/routing/IntentRoutingRail.java`：分流和意图跳转；
- `src/main/java/com/moaagent/agent/planning/StagePlanningRail.java`：慢路径计划与执行；
- `src/main/java/com/moaagent/agent/discovery/CapabilityDiscovery.java`：候选能力召回扩展点；
- `src/main/java/com/moaagent/agent/execution/ExecutionEngine.java`：远端能力和本地 Skill 的执行调度；
- `src/main/java/com/moaagent/runtime/skill/NativeSkillConfiguration.java`：本地 Skill、沙箱和委派组件装配；
- `src/main/java/com/moaagent/agent/skill/NativeSkillAgent.java`：本地 Skill DeepAgent 与工具列表；
- `src/main/java/com/moaagent/agent/skill/SkillActionRail.java`：操作授权、确认、结果校验和终结控制；
- `src/main/java/com/moaagent/agent/skill/LocalSkillDelegate.java`：Skill 子会话、中断和恢复；
- `src/main/java/com/moaagent/runtime/customrest/MoaCustomRestAdapter.java`：REST 和 SSE 适配；
- `src/main/resources/application.yml`：运行配置；
- `src/main/resources/candidates/l1-pack.yaml`：候选能力包；
- `assets/edp/config/skill-local.example.yml`：demo 的 Skill 操作、沙箱和脚本环境配置；
- `assets/edp/skills/`：demo 的入口 Skill、子 Skill 和 Python 脚本；
- `FinanceDemoConfiguration.java`、`FinanceSkillCandidateResolver.java`：demo 的业务自动配置、Skill 候选和意图映射；
- `pom.xml`：依赖版本和打包配置。

阅读顺序建议为：先运行第 2 章示例，再按第 3 章接入一个业务，最后只在配置无法满足时阅读相关源码并使用 Maven 扩展点。
