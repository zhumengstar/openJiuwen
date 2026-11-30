# deepagent-agent-risk-review

基于 openjiuwen **DeepAgent** 的**银行对公客户经营流水复核助手**。服务通过 A2A 协议对外暴露一个
`CashflowReviewAgent`，内部由 Skill（`fund_cashflow_review_skill_java`）驱动：当一期 COT/结论出现
「经营流水下滑 / 负现金流 / 收入持续下降 / 长期无收入」等风险信号时，由模型调用确定性 Java 工具
`cashflow_review`，从本地 CSV 样例数据中取回该客户最新批次的示例经营性流水，并**仅基于事实数据**撰写复核意见。

## 核心特性

- **Skill 触发式复核**：SKILL.md 定义触发条件与调用协议，模型按技能指引决定何时调用工具，而非硬编码分支
- **确定性 Java 工具**：`cashflow_review` 直接读取本地 CSV（不依赖外部数据库 / MCP 服务），结果可复现
- **只陈述事实、不做判断**：返回「收入金额 / 收入笔数 / 支出金额 / 支出笔数」等事实字段与事实摘要，
  是否判定为下滑交由主复核环节
- **全链路工具留痕**：`SkillResultPrintRail` 在 `beforeToolCall` / `afterToolCall` 记录工具名、参数与返回结果
  （超 2000 字符截断），写入本地日志便于回溯
- **A2A 流式输出**：JSON-RPC 2.0，方法 `SendStreamingMessage`，端点 `POST /a2a/`，SSE 返回
- **模型可插拔**：provider / api-key / api-base / model 全部通过环境变量注入，代码无需改动

## 目录结构

```
deepagent-agent-risk-review/
├── pom.xml                                  # 模块 POM（父 POM 位于 ../pom.xml）
├── README.md
├── src/main/java/com/openjiuwen/example/intentbank/deepagent/
│   ├── DeepAgentApplication.java            # 入口：装配 DeepAgent + AgentHandler，解包资源
│   ├── rails/
│   │   └── SkillResultPrintRail.java        # 工具调用 / 结果落盘 Rail
│   └── tools/
│       ├── CashflowReviewTool.java          # 工具 cashflow_review（ToolCard + invoke）
│       └── FlowCsvClient.java               # 本地 CSV 读取（按 CUST_ID 取最新 DATA_DT）
├── src/main/resources/
│   ├── application.yml                      # 端口、A2A 元信息、模型参数
│   ├── data/
│   │   └── demo_flow_analysis.csv           # 演示用样例经营流水数据（18 列）
│   └── skills/
│       └── fund_cashflow_review_skill_java/
│           └── SKILL.md                     # Skill 定义：触发条件、入参、逻辑、返回字段
└── target/                                  # 构建与运行产物（不纳入版本库）
    ├── intent-bank-deepagent-agent-runtime-0.1.1.jar
    └── deepagent-agent-workspace/           # 启动时解包出的 skills / data 真实文件路径
```

父级 `bank-agents` 目录为 Maven 聚合工程，本模块依赖其中的公共模块 `bank-common`（`bank-demo-common`，
提供 `BankDemoProperties` 等共享模型配置）：

```
bank-agents/
├── pom.xml                     # 聚合 POM：bank-common + workflow-agent-finance-v1
├── bank-common/                # 公共模型配置（BankDemoProperties 等）
├── workflow-agent-finance-v1/
└── deepagent-agent-risk-review/
```

> 注意：当前父 POM 的 `<modules>` 尚未包含 `deepagent-agent-risk-review`，因此需要单独构建（见下节）。

## 技术栈

| 组件 | 版本 / 说明 |
| --- | --- |
| JDK | 17+（`maven.compiler.release=17`） |
| Spring Boot | 4.0.7（`spring-boot-starter-webmvc`） |
| openjiuwen agent-runtime | `agent-runtime-java` 0.1.2（BOM import） |
| openjiuwen agent-core | `agent-core-java` 0.1.15 |
| 构建 | Maven 3.9.x |
| 传输 | HTTP + SSE（Server-Sent Events） |

## 运行链路

```
HTTP / A2A (POST /a2a/)
   └── JiuwenCoreAgentHandler
         └── DeepAgent（systemPrompt + skill + rails）
               ├── 加载 SKILL.md：fund_cashflow_review_skill_java
               ├── 判定风险信号命中 → 调用工具 cashflow_review(party_id, company_id?)
               │      └── FlowCsvClient → 读取 target/deepagent-agent-workspace/data/demo_flow_analysis.csv
               │             ├── 按 CUST_ID = party_id 过滤
               │             └── 按 DATA_DT 字符串降序取最新一行
               └── SkillResultPrintRail：落盘工具名 / 参数 / 结果
```

装配要点（见 [DeepAgentApplication.java](./src/main/java/com/openjiuwen/example/intentbank/deepagent/DeepAgentApplication.java)）：

- 启动时校验模型必填项（`provider` / `api-key` / `api-base` / `model-name`），缺失直接抛异常
- 把 classpath 下的 `skills/**/SKILL.md` 与 `data/demo_flow_analysis.csv` 解包到
  `target/deepagent-agent-workspace/`，因为 Skill 扫描器需要真实文件系统路径
- `DeepAgentConfig`：`enableTaskLoop=true`、`enableTaskPlanning=false`、`enableTenantIsolation=false`、
  `language=cn`、`skillMode=all`、`maxIterations` 来自配置（默认 12）
- 模型参数额外注入 `max_tokens=4096`、`enable_thinking=false`，降低复核场景的随机性

## 工具与数据

### 工具 `cashflow_review`

| 项 | 说明 |
| --- | --- |
| 入参 | `party_id`（必填，客户号，对应 CSV 的 `CUST_ID`）、`company_id`（可选，原样透传到返回结果） |
| 数据来源 | 本地 CSV `data/demo_flow_analysis.csv`（演示用样例数据） |
| 返回结构 | `success` / `total` / `company_id` / `operating_cashflow` / `assessment_summary` / `history_info` / `history_params` |
| 异常返回 | `{"success": false, "total": 0, "mcp_error": "..."}`（如 `party_id required`、`FLOW_CSV_READ_FAILED`） |

`operating_cashflow` 为最新批次的 6 个字段原样字符串：`CUST_ID`、`DATA_DT`、`INCOME_AMT`、
`INCOME_TXN_CNT`、`EXPENSE_AMT`、`EXPENSE_TXN_CNT`；无匹配数据时该字段为 `null`，
`assessment_summary` 返回「未取到示例经营流水分析数据」。

`assessment_summary` 有数据时的文案形如：

```
已取到示例经营性流水分析（批量日 20260630）：收入金额=280000.00，收入笔数=90，支出金额=540000.00，支出笔数=140
```

### 样例数据 `demo_flow_analysis.csv`

UTF-8、首行表头、共 18 列（总体收支、同非经营、跨行非经营、经营性四字段、批量日期等）。
当前样例仅含 `P002`、`P004` 两个客户，各两个批次（`20260531`、`20260630`）：

```
CUST_ID,...,INCOME_AMT,INCOME_TXN_CNT,EXPENSE_AMT,EXPENSE_TXN_CNT,DATA_DT
P002,...,280000.00,90,540000.00,140,20260630
```

CSV 解析支持双引号包裹与 `""` 转义（RFC 4180 语义）。

## 配置

### 环境变量

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `DEEPAGENT_AGENT_PORT` | `18206` | 服务监听端口 |
| `LLM_PROVIDER` | `__YOUR_LLM_PROVIDER__` | 模型供应商标识 |
| `LLM_API_KEY` | `__YOUR_API_KEY__` | 模型 API Key（必填） |
| `LLM_API_BASE` | `__YOUR_BASE_URL__` | 模型 OpenAI 兼容接口地址（必填） |
| `LLM_MODEL` | `__YOUR_MODEL_ID__` | 模型 ID（必填） |
| `LLM_SSL_VERIFY` | `true` | 是否校验模型服务端 SSL 证书 |

`provider` / `api-key` / `api-base` / `model-name` 四项为**必填**，任一为空启动即失败。

### 其余参数（`application.yml` 静态配置）

| 键 | 默认值 | 说明 |
| --- | --- | --- |
| `server.port` | `${DEEPAGENT_AGENT_PORT:18206}` | 监听端口 |
| `openjiuwen.service.agent-id` | `deepagent-agent` | 服务内 Agent ID |
| `openjiuwen.service.a2a.agent-name` | `CashflowReviewAgent` | A2A 对外 Agent 名称 |
| `openjiuwen.service.a2a.streaming` | `true` | 启用流式输出 |
| `bank.demo.llm.temperature` | `0.0` | 采样温度 |
| `bank.demo.llm.top-p` | `0.8` | 采样 top-p |
| `bank.demo.llm.timeout` | `120s` | 单次模型请求超时 |
| `bank.demo.llm.completion-timeout` | `600s` | 整轮任务完成超时 |
| `bank.demo.llm.max-iterations` | `12` | Agent 最大迭代轮数 |

`application.yml` 还会以 `optional:` 方式加载工作目录下的 `application-intent_local.yml`（存在即生效，
可用于本地覆盖）。

## 构建与运行

本模块未列入父 POM 的 `<modules>`，因此不能直接用聚合构建（需先 `cd bank-common && mvn install`，
或把本模块加入 `<modules>`）。单独构建方式：

```bash
# 1) 安装公共模块（首次或 bank-common 变更后）
mvn -f ../pom.xml -pl bank-common -am install -DskipTests

# 2) 构建本模块
mvn -f pom.xml clean package

# 3) 启动（示例：通过环境变量注入模型配置）
export LLM_PROVIDER="__YOUR_LLM_PROVIDER__"
export LLM_API_KEY="__YOUR_API_KEY__"
export LLM_API_BASE="__YOUR_BASE_URL__"
export LLM_MODEL="__YOUR_MODEL_ID__"
java -jar target/intent-bank-deepagent-agent-runtime-0.1.1.jar
```

Windows PowerShell：

```powershell
$env:LLM_PROVIDER="__YOUR_LLM_PROVIDER__"
$env:LLM_API_KEY="__YOUR_API_KEY__"
$env:LLM_API_BASE="__YOUR_BASE_URL__"
$env:LLM_MODEL="__YOUR_MODEL_ID__"
java -jar target/intent-bank-deepagent-agent-runtime-0.1.1.jar
```

启动成功后监听 `http://localhost:18206`，运行期会在工作目录生成：

- `target/deepagent-agent-workspace/skills/fund_cashflow_review_skill_java/SKILL.md`
- `target/deepagent-agent-workspace/data/demo_flow_analysis.csv`
- `deepagent-agent-runtime/logs/rail-tool-calls.log`（工具调用审计日志）

## A2A 调用示例

```bash
curl -N http://localhost:18206/a2a/ \
  -H 'Content-Type: application/json' \
  -H 'Accept: text/event-stream' \
  -d '{
    "jsonrpc": "2.0",
    "id": "1",
    "method": "SendStreamingMessage",
    "params": {
      "message": {
        "role": "user",
        "parts": [{"kind": "text", "text": "客户 P002 近期经营流水持续下滑，请复核其经营性现金流情况。"}]
      }
    }
  }'
```

预期行为：模型命中 `fund_cashflow_review_skill_java` 触发条件 → 调用 `cashflow_review`（`party_id=P002`）
→ 取回 `DATA_DT=20260630` 批次数据 → 基于事实字段输出复核意见（不做下滑判定）。

## 日志与排障

| 产物 | 位置 | 用途 |
| --- | --- | --- |
| 工具调用审计 | `deepagent-agent-runtime/logs/rail-tool-calls.log` | 每行含毫秒级时间戳，前缀 `[rail][skill]`，记录工具名、参数、返回结果 |
| Spring Boot 运行日志 | 控制台 / `logs/` | 启动校验失败（如缺少 `bank.demo.llm.*`）会直接抛异常 |

常见问题：

- **启动报 `bank.demo.llm.xxx is required`**：必填环境变量未注入，检查 `LLM_PROVIDER` / `LLM_API_KEY` /
  `LLM_API_BASE` / `LLM_MODEL`
- **工具返回 `未取到示例经营流水分析数据`**：`party_id` 在 CSV 中无匹配行，样例数据仅含 `P002` / `P004`
- **模型未调用工具**：确认输入文案包含触发关键词（经营流水下滑 / 负现金流 / 收入持续下降 / 长期无收入）

## 数据与隐私说明

仓库内的 `demo_flow_analysis.csv` 及示例中出现的客户号均为**演示用虚构数据**，不包含真实客户信息、
真实银行卡号、真实姓名或内网地址。接入真实环境时请通过外部数据源替换本地 CSV，并遵循所在机构的
数据分级与脱敏要求。
