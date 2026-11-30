# runtime-authn-authz-isolation-demo — runtime 认证·鉴权·隔离端到端验证

验证 **agent-runtime-java** 的认证、鉴权、租户隔离扩展点：起两个运行时
（agent-a 收用户请求，agent-b 干活），用户带 token 调 agent-a，agent-a 委托 agent-b 删订单，
一路上该拦的拦、该放的放。全程只用 runtime / core 的扩展点，**不改它们一行代码**。

## 模块

| 模块 | 角色 |
| --- | --- |
| `authn-authz-common-components` | 共享组件：Token 服务 / 认证 Filter / IdentityScope / Mock LLM / 策略表 / Handler 基类 |
| `agent-a-authn-authz-runtime` | 入口运行时：用户 token 认证、入口鉴权、委托 Rail、出站服务凭证、身份传播 |
| `agent-b-authn-authz-runtime` | 执行运行时：服务通道认证、入口租户隔离、订单工具 + 工具鉴权 Rail |
| `authn-authz-verify` | 自检 runner：单 JVM 拉起双运行时，按用户矩阵逐代表用例真实 HTTP 验证 |

## 引入的依赖（不含 core / runtime / Spring Boot 等公共件）

| 依赖 | 来源 | 用途 |
| --- | --- | --- |
| `agent-service-app` | runtime 自带的装配 starter | 一个依赖把 runtime 服务装起来，agent-a / agent-b 各靠它成一个进程 |
| `agent-service-adapters-agentcore-ext` | `agent-runtime-ext-java`（扩展包，不是 runtime 本体） | `handler: agentcore-ext` 模式的适配器 |
| `protobuf-java` 4.33.2 | Google | 显式钉版本，和上游对齐 |

外部依赖全部声明在 `authn-authz-common-components/pom.xml`（agent-a / agent-b / verify 只依赖
兄弟模块 + test starter），版本集中在父 POM；slf4j、logback、postgresql 等版本属性只是对齐
上游，不引入新包。代码里直接用了 Jackson 的 `ObjectMapper`（Boot 传递带入，未声明）。

## 用到的扩展点（全部为既有 SPI / 钩子）

| 环节 | 扩展点 | 位置 |
| --- | --- | --- |
| 用户认证（模拟 OAuth） | `OncePerRequestFilter` + HMAC token | `DemoAuthnFilter`（TYPE_USER 模式，agent-a） |
| 入口鉴权 | `FineGrainedAuthorizer` @Bean + `@AuthorizedResource` AOP | 两端（`openjiuwen.service.security.enabled=true` + `auth.enabled=true`） |
| 委托鉴权（A 出站） | `AgentInstanceCustomizer` + `AgentRail.registerRail`（priority 140） | `DelegateGuardRail`，`_skip_tool` 拒绝并压制委托中断 |
| 服务间认证（A→B 通道） | `ExternalAuthenticator` @Bean | `ServiceTokenAuthenticator`（service token 注入 Authorization） |
| 身份传播（A→B 用户身份） | `A2APropagationHeaderRegistry.registerProvider` | `IdentityPropagationProvider`（读出站 body 的 `params.metadata`，注回 x-user-id 等头） |
| 身份进入 agent 循环 | `JiuwenCoreAgentExtHandler` 子类（public 方法可覆写） | `AuthflowAgentHandler`（会话键 IdentityScope，GuardrailAuditScope 同款模式） |
| 工具鉴权（B 业务工具） | `AgentRail`（priority 140） | `ToolAuthzRail`，query_order 需 `order:read`，delete_order 需 `order:delete` |
| LLM | `Model.registerFactory` 脚本化 Mock | 关键词路由，无网络无密钥 |

## 用户矩阵（每种结局一个代表）

| 用户 | 租户 | 角色 | 请求 `DELEGATE DELETE ORDER-123` 的预期 |
| --- | --- | --- | --- |
| user1 | tenant-1 | delegate + read + delete | 全链路成功，`ORDER deleted: ORDER-123` |
| user3 | tenant-1 | delegate + read | DELETE 被 B 工具 Rail 拒（缺 `order:delete`）；QUERY 成功 |
| user5 | tenant-2 | delegate + read + delete | 能委托，但 tenant-2 进不了 agent-b，被 B 门口拦下 |
| user7 | tenant-1 | read + delete（无 delegate） | 没有委托权限，A 就地拦下，请求不出网 |
| user8 | tenant-1 | delegate（无订单角色） | 只能委托，B 侧工具全拒 |
| user10 | tenant-1 | delegate + read（已吊销） | token 校验失败，HTTP 401 |
| 无 token | — | — | HTTP 401 |

同配置的用户只测一个：user2/9 与 user1 一样、user4 与 user3 一样；user6（tenant-2、缺删单
角色）与 user5 的 DELETE 请求落在同一层——租户隔离先于角色判定。这些用户在用户表里都还在，
手动可试，runner 不重复跑。

拒绝消息统一带 `[AUTHFLOW_DENY]` 前缀；成功删除为 `ORDER deleted: <id>`，查询为 `ORDER query ok: <id>`。

## Happy Path（user1：全链路放行）

user1 什么权限都有，走最顺的一条路：换 token → 调 agent-a → 委托 agent-b → 删单成功。
图中英文是实际组件名，中文解释它在干嘛：

```text
 Client 客户端       | agent-a 入口运行时 (:18200)                          | agent-b 执行运行时 (:18201)
----------------------+--------------------------------------------------------+--------------------------------------------------------
 [1] POST /demo/token |                                                        |
     {user: user1}    | TokenIssuerController                                  |
 ---------->          |   DemoTokenService.issueUserToken                      |
 <== access_token     |   签发 HMAC 用户令牌 (模拟 OAuth)                       |
                      |                                                        |
 [2] POST /v1/query   | Authorization: Bearer <user-token>                     |
 ---------->          |                                                        |
                      | ---------- Authentication 认证 ----------              |
                      | DemoAuthnFilter (TYPE_USER)                            |
                      |   用户认证: 验 HMAC 用户令牌                            |
                      |   只认身份, 不判权限                                    |
                      |  -> X-User-ID / X-Space-ID / X-Tenant-ID               |
                      |   注入身份头, 鉴权阶段要用                              |
                      |                                                        |
                      | ---------- Authorization 鉴权 ----------              |
                      | FineGrainedAuthorizer                                  |
                      |   入口鉴权: @AuthorizedResource(query/execute)         |
                      |   判: user1 能不能调 agent-a 的 query                   |
                      | JiuwenCoreAgentExtHandler.query                        |
                      |   Agent 循环开始 (MockLLM)                              |
                      | MockLLM -> toolCall("agent-b")                         |
                      |   模型选择委托工具: 调 agent-b                           |
                      | DelegateGuardRail.beforeToolCall                       |
                      |   委托鉴权(出站): 有 a2a:delegate, 放行                 |
                      |                                                        |
                      | ---------- A2A Outbound 出站 ----------                |
                      | RemoteA2aInterruptRail (p50)                           |
                      |   拦截远程工具, 上抛中断                                 |
                      | A2AEnabledServeOrchestrator                            |
                      |   invoker: 中断后接管, 真正调用 agent-b                 |
                      | HeaderInjectingA2AHttpClient.send                      |
                      |   Authorization: Bearer <svc-token>                    |
                      |   ServiceTokenAuthenticator 通道认证                    |
                      |   x-user-id / x-space-id / x-tenant-id                 |
                      |   IdentityPropagationProvider 身份传播                  |
                      |                [3] A2A JSON-RPC ======================>| > ---------- Authentication 认证 ----------
                      |                                                        | DemoAuthnFilter (TYPE_SERVICE)
                      |                                                        |   服务认证: 验服务令牌, 只信 agent-a
                      |                                                        |   认的是服务(agent-a), 用户身份来自传播头
                      |                                                        |
                      |                                                        | ---------- Authorization 鉴权 ----------
                      |                                                        | FineGrainedAuthorizer (callee)
                      |                                                        |   入口鉴权+租户隔离: @AuthorizedResource(a2a/rpc)
                      |                                                        |   判: user1 的 tenant-1 能不能进 B
                      |                                                        | JiuwenCoreAgentExtHandler.query
                      |                                                        |   B 侧 Agent 循环 (MockLLM)
                      |                                                        | MockLLM -> toolCall("delete_order")
                      |                                                        |   模型选择工具: 删单
                      |                                                        | ToolAuthzRail.beforeToolCall
                      |                                                        |   工具鉴权: 有 order:delete, 放行
                      |                                                        |
                      |                                                        | ---------- Execution 执行 ----------
                      |                                                        | OrderTools.delete_order()  <- tool invoked
                      |                                                        |   真实业务工具: 订单已删除
                      |                                                        |   result: "ORDER deleted: ORDER-123"
                      |                                                        | MockLLM -> FINAL answer
                      |                                                        |   工具结果转最终回答
                      |                                 <== [4] A2A response ==|
                      | query leg #2 resumed                                   |
                      |   第二段 query: 结果拼成最终回答                         |
                      | answer: "FINAL: ORDER deleted: ..."                     |
 <== 200 QueryResponse|                                                        |
   客户端拿到最终回答  |                                                        |
```

要点：

- **[1] 换令牌**：拿用户名换 HMAC token，模拟 OAuth
- **[2] A 认证+鉴权**：filter 验 token、认出 user1（只认人，不判权限）；authorizer 判能不能调 query
- **[3] 委托 B**：A 判 user1 有委托权 → 带服务 token（证明「A 在调你」）+ 用户身份头（说明「替 user1 调的」）去调 B → B 验服务 token、判用户身份（租户对不对、有没有删单权限）→ 真的删单
- **[4] 回传**：结果回到 A，A 收尾，把最终回答给客户端

A 的 query 因委托中断分两段跑，[3] 正好发生在两段中间——所以身份是从出站报文里还原的
（细节见文末）。失败分支（401 / 403 / `[AUTHFLOW_DENY]`）就是下面的用例 2–8。

## 验证用例（authn-authz-verify 的 8 项断言）

runner 逐条打印 `[PASS] <用例名>`，汇总 `PASS=8 FAIL=0`：

| # | 主体 | 请求 | 断言 | 验证点 |
| --- | --- | --- | --- | --- |
| 1 | user1 | DELEGATE DELETE ORDER-123 | 含 `ORDER deleted:` | 全链路通，订单删成功 |
| 2 | user3 | DELEGATE DELETE ORDER-123 | 含 `[AUTHFLOW_DENY]` 和 `order:delete` | 能委托也能进 B，但缺删单权限，到工具这层才被拦 |
| 3 | user3 | DELEGATE QUERY ORDER-123 | 含 `ORDER query ok:` | 同一个用户，查询权限够，放行 |
| 4 | user5 | DELEGATE DELETE ORDER-123 | 不含删除/查询标记 | tenant-2 进不了 B，在 B 门口被拦（委托本身是成功的） |
| 5 | user7 | DELEGATE DELETE ORDER-123 | 含 `[AUTHFLOW_DENY]` 和 `a2a:delegate` | 没有委托权限，A 就地拦下，请求不出网 |
| 6 | user8 | DELEGATE DELETE ORDER-123 | 含 `[AUTHFLOW_DENY]` | 只有委托权限，B 侧工具全拒 |
| 7 | user10 | DELEGATE DELETE ORDER-123 | 含 `HTTP 401`，无删除标记 | 用户已吊销，换到的 token 无效 |
| 8 | 无 token | DELEGATE DELETE ORDER-123 | 含 `HTTP 401` | 不带 token，门口就 401 |

用例 4 只能靠「标记缺失」断言：B 的 403 被 A2A SDK 包成 REMOTE_UNAVAILABLE，
具体拒绝原因带不回来（见文末）。

## 打包

```powershell
mvn "-Dmaven.repo.local=.m2\repository" `
  -f "common\example\runtime-authn-authz-isolation-demo\pom.xml" `
  clean install
```

（上游构件需先在本地仓库：`common\agent-runtime-ext-java` 与 `d:\agent-runtime-java` 已 install 过即可。）

## 方式一：一键自检（推荐）

单 JVM 拉起 agent-b + agent-a（随机端口、独立配置文件），跑完整矩阵并输出 PASS/FAIL：

```powershell
mvn "-Dmaven.repo.local=.m2\repository" `
  -f "common\example\runtime-authn-authz-isolation-demo\authn-authz-verify\pom.xml" `
  spring-boot:run
```

预期输出 `authn-authz verify: PASS=8 FAIL=0`。

## 方式二：双进程手动运行

```powershell
# 终端 1：agent-b（端口 18201）
mvn "-Dmaven.repo.local=.m2\repository" `
  -f "common\example\runtime-authn-authz-isolation-demo\agent-b-authn-authz-runtime\pom.xml" `
  spring-boot:run

# 终端 2：agent-a（端口 18200，指向 B）
$env:AUTHN_AUTHZ_B_URL = "http://127.0.0.1:18201"
mvn "-Dmaven.repo.local=.m2\repository" `
  -f "common\example\runtime-authn-authz-isolation-demo\agent-a-authn-authz-runtime\pom.xml" `
  spring-boot:run
```

按用户走一遍（PowerShell）：

```powershell
$base = "http://127.0.0.1:18200"

# 1. 模拟 OAuth 换 token
$token = (Invoke-RestMethod -Method Post -Uri "$base/demo/token" `
  -ContentType "application/json" -Body '{"username":"user1"}').access_token

# 2. 带 token 请求（stream=false，同步返回）
$body = @{
  message = "DELEGATE DELETE ORDER-123"
  conversation_id = "manual-user1-1"
  stream = $false
} | ConvertTo-Json
Invoke-RestMethod -Method Post -Uri "$base/v1/query" `
  -ContentType "application/json" -Headers @{ Authorization = "Bearer $token" } -Body $body
```

换成上表里的其他用户重复即可；不带 `Authorization` 头应得 401。

## 当前形态的诚实说明（L2 设计要解决的缺口）

- **用户身份是 A 说了算的**：B 收到的 `x-user-id` 等头是明文，附在已认证的服务通道上。
  通道本身是真的（service token 保证），但「通道里的用户是谁」只是 A 的断言，没有签名。
  L2 方向：签名断言（delegation token / token 交换）。
- **HMAC 密钥编译期写死**，用来模拟 OAuth；真实部署要换成机构 OAuth/JWT。
- **身份从出站报文里还原**：委托中断把 handler 挂在两次 query 之间，A2A 发送正好发生在这中间，
  那时会话注册表都已关闭，所以传播实现去读出站 body 的 `params.metadata`（服务端写入的
  userId + 入口头快照）。另外只验了 sync query（stream=false），streaming 没覆盖。
