# MOA 旅游 Demo

一个 Java 工程、一个可运行 JAR，使用三个进程演示 MOA 默认路由、本地 Skill、远端 MOA、补问、业务确认和服务带出。景点、酒店和预订均为虚构数据。

## 部署示意图

```mermaid
graph TD
    UI["前端 HTML：frontend/index.html"]
    L1["一级旅行 MOA：l1，18219，/a2a"]
    TRAVEL["一级进程内的旅行 Skill：travel-entry"]
    L2["二级酒店 MOA：l2，18229，/a2a"]
    HOTEL["二级进程内的酒店 Skill：hotel-entry"]
    MOCK["共享 Mock Agent：mock，3001，/a2a/mock"]
    UI -->|A2A| L1
    L1 -->|普通景点查询 A2A| MOCK
    L1 -->|进程内委派| TRAVEL
    TRAVEL -->|景点与行程 A2A| MOCK
    L1 -->|酒店业务委派 A2A| L2
    L2 -->|进程内委派| HOTEL
    HOTEL -->|酒店查询、报价、预订 A2A| MOCK
```

箭头表示请求方向，进度、补问和结果沿调用链返回。

三个后端进程运行同一个 JAR，由 Profile 加载各自配置。两个 Skill 分别在所属 MOA 进程内执行，不是额外服务。图中只有一个 Mock Agent 进程，同一个 A2A 入口承接不同业务操作；业务操作通过请求中的 intent 区分。

前端只连接一级 MOA，不直接连接二级 MOA 或 Mock。二级 MOA 的进度、补问、确认和结果经一级 MOA 返回前端；用户仍向一级 MOA 回答，由 Runtime 维护下游续轮关联。L1/L2 另需连接配置的模型服务，Mock 不需要模型。

## 构建

需要 JDK 17 或以上、Maven 和可访问的模型服务。从本目录执行：

```cmd
mvn clean package
```

Demo 继承仓库根 POM 和版本，当前产物是 `target/moa-agent-demo-0.1.3.jar`。它不加入根目录的聚合模块，须单独构建。

依赖根 POM 指定的 MOA lib JAR、Core 和 Runtime。若使用本地源码依赖，先安装对应版本；同版本旧 JAR 不会自动包含后来合入的修复。真实流式中断验证使用 Core develop `3fc1c275`、Runtime develop `2fbcdf5e` 的本地构建。旧 Core 若缺少 TaskLoop 中断修复，可能一直停在远端委派处。

## 启动

以下每段分别在一个 Windows CMD 执行，**均先进入本 Demo 目录**。三个进程各选一个 Profile，按 Mock → L2 → L1 的顺序启动。

Mock（3001，不需要模型）：

```cmd
java -jar target/moa-agent-demo-0.1.3.jar --spring.profiles.active=mock
```

L2 酒店 MOA（18229）：

```cmd
set LLM_PROVIDER=OpenAI
set LLM_API_KEY=你的密钥
set LLM_API_BASE=xxx
set LLM_MODEL=xxxx
java -jar target/moa-agent-demo-0.1.3.jar --spring.profiles.active=l2
```

L1 旅行 MOA（18219，另一个 CMD 中同样设置模型变量）：

```cmd
set LLM_PROVIDER=OpenAI
set LLM_API_KEY=你的密钥
set LLM_API_BASE=xxx
set LLM_MODEL=xxx
java -jar target/moa-agent-demo-0.1.3.jar --spring.profiles.active=l1
```

模型变量无默认值；密钥不写入仓库。运行工作目录位于 `target/workspaces/`，`mvn clean` 会清除本地工作目录。Skill 资产默认从当前目录的 `assets/tourism/skills` 加载。从其他目录运行时，设置 `MOA_DEMO_ASSET_ROOT` 为该路径的绝对路径。停止各进程使用 Ctrl+C。

不需要 Python、Node.js、沙箱、数据库或额外网关。

## 页面与消息

直接双击 `frontend/index.html`。页面向 `http://127.0.0.1:18219/a2a` 发送标准 A2A `SendStreamingMessage` JSON-RPC 并读取 SSE，没有 REST 转换服务。L1 仅监听本机，允许 `file://` 页面的 `Origin: null` 跨域请求。

- 刷新或点击“新会话”生成随机 contextId。
- INPUT_REQUIRED 后的回答携带原 L1 taskId；完成后下一业务复用 contextId、新建 task。
- 上方展示任务清单、业务对话、补问、确认和最终结果；流式回答更新同一张卡片，输入区不随消息增加而下移。
- 下方“A2A 详细报文”默认折叠，按收发顺序保留全部请求和响应，包括上方已展示的消息、思考片段、工具输出、状态及执行快照；单条展开查看完整 JSON，仅保存在当前页面内存中。
- 顶部状态以 L1 为准。下游状态只进入详细报文；语义补问与 L1 INPUT_REQUIRED 对应同一次交互，上方展示一个补问表单，远端任务标识不替换 L1 taskId。
- 四个场景快捷按钮直接发送预置需求；也可以在输入框自由提问。
- 常见补问按问题标题识别为选择表单：城市为杭州/北京，出发/入住/退房日期使用日历，成人数 1–10、行程 1–14 天、房间数 1–5；同一轮每种字段只出现一次，选择后统一提交一条 A2A 回复。未识别的问题按返回选项展示或自由填写，也始终可以从下方输入框回答。
- “确认 / 拒绝”只发送用户选择，不自动批准业务。已提交的表单停用，避免重复操作。
- 酒店服务带出在旅行完成后可选：接受发起新酒店查询；“暂不查询”仅关闭建议，不发送请求。建议五分钟失效。

Mock 的标准间最多住 2 人、家庭房最多住 3 人；查询条件必须满足“成人数 ≤ 房间数 × 3”，例如 4 人需至少 2 间。日期使用当前或未来日期，酒店最多入住 14 晚。表单校验同轮入住/退房日期顺序与晚数，后台仍校验所有业务约束。

同一 Skill 的补问使用原任务续轮；业务失败后再发起查询属于新执行，不保证自动继承上次的城市、日期等条件。重新查询时建议给齐条件，或按新补问补齐。

## 业务场景与执行路径

示例日期须换成未来日期。补问和最终措辞由模型生成，验证以实际工具调用和结果为准。

| 场景 | 输入与交互 | 预期执行链路 |
|---|---|---|
| ① 景点查询 | `查询杭州有哪些演示景点` | L1 快路径 → Mock 普通 A2A → 完成；不调用 Skill/L2 |
| ② 本地旅行 Skill | `给我安排杭州3天的旅行。`；补充 `2026年11月10日出发，2位成人。` | L1 本地 Skill → attractions → plan → 三天行程 → 酒店服务带出 |
| ③ 远端 MOA | `模拟预订杭州最便宜的一间双人房，2026年11月10日入住，11月12日退房，2位成人，1间房。` | L1 → L2 Skill → search → quote → 原生确认；确认才 book，拒绝直接结束 |
| ④ 多任务 | `先查询杭州有哪些演示景点，再查询杭州的演示酒店。2026年11月10日入住，11月12日退房，2位成人，1间房。只查询，不预订` | L1 慢路径 → 两项规划 → 景点 Mock → L2 search → 汇总；不 quote/book |

场景②可以一次给齐条件：`给我安排杭州3天的旅行，2026年11月10日出发，2位成人，只生成简单景点安排。`。接受酒店建议后，L2 会收集城市、入住/退房日期、人数和间数；例如回答 `杭州，2026年11月10日入住，11月12日退房，2位成人，1间房，只查询，不预订。`。此分支只 search，不报价、不预订、不再次带出。接受和暂不查询应分别新开会话验证。

场景③的查询、报价、确认属于酒店服务内部步骤。若将输入改成“先查询，再预订”，默认任务数模型也可能判为慢路径；这是路由分析结果，不影响原生业务确认。Mock 选最低价的可容纳房型，报价按晚数、间数计算；预订核验完整报价确认文本并复用同一报价的模拟回执。

## 实现位置

```text
moa-agent-demo/
├─ pom.xml                         # 根父 POM、依赖、可运行包
├─ frontend/index.html             # 独立 A2A/SSE 页面
├─ assets/tourism/skills/
│  ├─ travel-entry/SKILL.md         # 旅行执行说明
│  ├─ hotel-entry/SKILL.md          # 查询、报价、确认、预订说明
│  └─ contracts/*.yml              # 五个操作的参数/结果 Schema
└─ src/
   ├─ main/java/com/moaagent/demo/
   │  ├─ MoaAgentDemoApplication.java
   │  ├─ config/                   # A2A Skill 与本地页面跨域配置
   │  └─ mock/                     # 单一 A2A 入口、虚构业务数据
   ├─ main/resources/
   │  ├─ application.yml           # 公共配置与模型环境变量
   │  ├─ application-{l1,l2,mock}.yml
   │  ├─ candidates/{l1,l2}.yaml    # 角色能力目录
   │  └─ prompts/demo-orchestration.md # 默认编排提示词加远端确认汇总说明
   └─ test/java/                   # 默认 Bean 装配、SDK 互通、业务契约验证
```

L1/L2 使用默认意图召回、任务数分析、路由和服务带出规则。差异由 Profile 的能力目录、Skill 入口和操作配置决定，不覆盖 AgentHandler/Rail。L1 通过标准 prompts 配置在默认编排提示词后补充远端确认的汇总约束，避免将已发生的续轮确认误报为未确认。所有操作使用 A2A；技术标识通过 input-bindings 由后台绑定，不要求用户填写。

Mock 使用 `/a2a/mock/.well-known/agent-card.json` 和 `/a2a/mock`，只支持 `SendStreamingMessage`；状态和业务结果按 SDK 类型序列化，直接通过 SSE 返回，不保存 A2A 任务供 GetTask 查询。消息 TextPart 内是统一的业务信封：

```json
{"query":"city=杭州","intent":"attractions.search"}
```

普通景点 Agent 的 query 可以是“查询杭州有哪些演示景点”；Skill 操作的 query 使用配置生成的 key=value 文本。Mock 不接受脱离业务信封的裸文本入口。用于跨操作绑定的选择结果、报价及模拟预订回执保存在 Mock 进程内存中，重启清空。

## 验证

`mvn clean package` 运行默认装配、真实 Runtime SDK 调用 Mock、业务 Schema、日期、金额、确认绑定和预订去重测试，并生成可运行包。自动测试使用假模型配置，不调用模型。

四条链路此前通过真实模型验证；本次精简运行 Java 测试和前端 SSE 回放，未重新调用真实模型。
