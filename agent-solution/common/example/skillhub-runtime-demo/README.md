# SkillHub Runtime Demo

基于 `agent-runtime-java` 的 SkillHub 中间件端到端示例：在 Agent 启动阶段从 [TeamSkillsHub](https://swarmskills.openjiuwen.com) 下载、校验并注册 skill，再让 ReActAgent 在回答用户问题时实际引用这些 skill。

本 demo 验证 FEAT-005 SkillHub 中间件的完整链路：

```text
SkillHubManager.start()
  -> OpenJiuwenSkillHubProvider.start() (连接 swarmskills.openjiuwen.com)
  -> download()  拉取全部 skill zip 并解压到本地目录
  -> verify()   对每个 skill 目录做完整性校验（SHA-256 / 常规检查）
  -> 校验通过路径进入 verifiedSkillPaths 池

JiuwenCoreAgentExtHandler.query() / streamQuery()
  -> SkillHubManager.register(agent)
  -> SkillHubInstaller.install(agent, verifiedSkillPaths)
  -> BaseAgent.registerSkill(dir)  把 SKILL.md 注入 Agent 的 SkillManager
  -> ReActAgent.updateSkillPromptBuilderSection 把 skill 描述拼进 system prompt
  -> LLM 看到并引用已注册 skill 名称
```

## 能力矩阵

| 能力 | 本 demo 是否覆盖 | 说明 |
| --- | --- | --- |
| SkillHub 中间件自动装配 | ✅ | `SkillHubMiddlewareAutoConfiguration` 在 `enabled=true` 时激活，创建 `SkillHubProvider` / `SkillHubInstaller` / `SkillHubManager` |
| 启动期下载 + 请求期注册 | ✅ | `Handler.start()` 触发 `SkillHubManager.start()`（download + verify）；`Handler.query()` 触发 `register(agent)` |
| 凭据加密解密 | ✅ | `encrypted-token` 经 runtime `CredentialDecryptor.decrypt` 解密后传入 Provider；日志只记录 `credential=provided/absent` |
| required 下载/校验失败降级 + 后台重试 | ✅ | 失败时 Agent 仍 ready，skill 不可用；后台线程定时重试 download，成功后校验并加入路径池 |
| required 配置/认证/查找失败 fail fast | ✅ | `SkillHubException` 的 fatal 类别直接 rethrow，阻断 Agent ready |
| LLM 引用真实 skill 名称 | ✅ | `SkillHubAgentLifecycleRealLlmTest` 断言响应包含至少一个从 `SkillHubManager` 已注册列表解析的 skill name |
| 无 Provider / 未启用时正常启动 | ✅ | 未配置时 `JiuwenCoreAgentExtHandler` 仍可独立运行（本 demo 默认启用以演示链路） |

## 模块布局

```text
skillhub-runtime-demo/
├── pom.xml                                      依赖 agent-service-app + agentcore-ext（含 SkillHub 中间件）
└── src/
    ├── main/
    │   ├── java/com/openjiuwen/example/skillhub/
    │   │   └── SkillHubRuntimeDemoApplication.java   Spring Boot 入口 + AgentHandler Bean
    │   └── resources/
    │       └── application.yml                      SkillHub + LLM 配置
    └── test/
        ├── java/com/openjiuwen/example/skillhub/
        │   ├── ReActAgentSkillSmokeTest.java         本地 skill 注册 + LLM 引用断言
        │   └── SkillHubAgentLifecycleRealLlmTest.java 端到端 HTTP 调用 + 真实 SkillHub + DeepSeek
        └── resources/
            └── application-skillhub-remote.yml      测试 profile：抑制 tool/llm INFO 日志泄漏 skill 内容
```

## 前置条件

- JDK 17+
- Maven（示例使用仓库本地 `.m2\repository` 缓存依赖）
- 可选：DeepSeek API Key（仅在运行 LLM 相关测试时需要）
- 可选：SkillHub 访问 token（默认匿名访问 `swarmskills.openjiuwen.com`，token 仅用于需要鉴权的 skill）

## 构建

在仓库根目录下先安装 agentcore-ext（包含 SkillHub 中间件实现），再构建本 demo：

```powershell
mvn "-Dmaven.repo.local=.m2\repository" `
  -f "common\agent-runtime-ext-java\pom.xml" `
  -pl agent-service-adapters/agent-service-adapters-agentcore-ext -am clean install

mvn "-Dmaven.repo.local=.m2\repository" `
  -f "common\example\skillhub-runtime-demo\pom.xml" `
  clean package
```

## 启动应用

`application.yml` 已默认启用 SkillHub 中间件并指向官方 endpoint。LLM 通过环境变量配置，不要把 API Key 写入仓库文件。

```powershell
Set-Location <repo-root>
chcp.com 65001 > $null
$utf8 = [System.Text.UTF8Encoding]::new($false)
[Console]::InputEncoding = $utf8
[Console]::OutputEncoding = $utf8
$OutputEncoding = $utf8
$env:JAVA_TOOL_OPTIONS = "-Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8"
$env:MAVEN_OPTS = "-Dfile.encoding=UTF-8"

# LLM（仅当需要让 Agent 真正回答用户时配置）
$env:LLM_API_KEY = "<deepseek-api-key>"
$env:LLM_API_BASE = "https://api.deepseek.com"
$env:LLM_MODEL = "deepseek-chat"

# SkillHub（可选覆盖；默认值见 application.yml）
$env:SKILLHUB_ENDPOINT = "https://swarmskills.openjiuwen.com"
$env:SKILLHUB_AUTH_TYPE = "bearer"        # bearer | system-token
$env:SKILLHUB_TOKEN = "<encrypted-token>" # 经 CredentialDecryptor 解密；空串=匿名
$env:SKILLHUB_LOCAL_DIR = "./target/skillhub-skills"

mvn "-Dmaven.repo.local=.m2\repository" `
  -f "common\example\skillhub-runtime-demo\pom.xml" `
  spring-boot:run
```

应用启动后：

- `SkillHubMiddlewareAutoConfiguration` 装配 `SkillHubProvider` / `SkillHubInstaller` / `SkillHubManager`
- `SkillHubManager.start()` 调用 `provider.start()` + 首次 download + verify，校验通过的 skill 路径进入 `verifiedSkillPaths` 池
- 仅当配置了 `LLM_API_KEY` 时才会装配 `AgentHandler` Bean（`@ConditionalOnProperty(name = "openjiuwen.service.llm.api-key")`），否则应用只验证 SkillHub 装配链路而不创建 Agent

## 调用示例

应用启动且 Agent ready 后，向 `/v1/query` 发送非流式请求：

```powershell
$restUrl = "http://127.0.0.1:8080/v1/query?workspace_id=11&type=controller"
$body = @{
    conversation_id = "skillhub-demo-1"
    user_id = "demo-user"
    message = "你有哪些可用的 skill 或技能？请列出名称。"
    stream = $false
} | ConvertTo-Json -Depth 100

Invoke-WebRequest -UseBasicParsing -Uri $restUrl -Method Post `
  -ContentType "application/json; charset=utf-8" `
  -Body ([System.Text.Encoding]::UTF8.GetBytes($body))
```

预期：Agent 在首次请求时由 `JiuwenCoreAgentExtHandler.installBeforeRun()` 触发 `skillHubManager.register(agent)`，把已校验的 skill 目录注册到该 Agent 的 `SkillManager`；LLM 的 system prompt 会包含各 skill 的 `SKILL.md` 描述，响应中应出现真实 skill 名称。

## 运行测试

测试受 `deepseek.api.key` 系统属性门控，仅在显式提供时执行，避免 CI 误跑需要真实 LLM 的集成测试。

### 本地 skill 注册冒烟测试

只验证 Agent 自身的 skill 注册链路，不依赖远程 SkillHub 服务——测试在临时目录构造一个含唯一标记的 SKILL.md，断言 LLM 响应包含该标记：

```powershell
mvn "-Dmaven.repo.local=.m2\repository" `
  -f "common\example\skillhub-runtime-demo\pom.xml" `
  test -Dtest=ReActAgentSkillSmokeTest "-Ddeepseek.api.key=sk-xxx"
```

### 端到端生命周期测试

启动真实 Spring Boot context，连接真实 `swarmskills.openjiuwen.com` + DeepSeek，通过 HTTP `/v1/query` 完整走通下载→校验→注册→LLM 引用，并断言响应包含至少一个从 `SkillHubManager` 已注册列表解析的真实 skill 名称：

```powershell
mvn "-Dmaven.repo.local=.m2\repository" `
  -f "common\example\skillhub-runtime-demo\pom.xml" `
  test -Dtest=SkillHubAgentLifecycleRealLlmTest "-Ddeepseek.api.key=sk-xxx"
```

可选：通过系统属性覆盖 SkillHub endpoint / 鉴权方式 / token 以验证不同认证分支：

```powershell
mvn ... `
  "-Dskillhub.endpoint=https://swarmskills.openjiuwen.com" `
  "-Dskillhub.auth-type=bearer" `
  "-Dskillhub.encrypted-token=<encrypted-token>"
```

## 配置字段速查

配置前缀 `openjiuwen.service.middleware.skillhub`（绑定到 `SkillHubMiddlewareProperties`，继承 `SkillHubConfig`）：

| 字段 | 类型 | 默认值 | 必填 | 功能 |
| --- | --- | --- | --- | --- |
| `enabled` | boolean | `false` | 是 | 是否启用 SkillHub 中间件链路 |
| `endpoint` | String | — | 是（启用时） | SkillHub 服务地址，空值在装配阶段 fail fast |
| `auth-type` | String | `bearer` | 否 | `bearer` 或 `system-token`，决定 `OpenJiuwenSkillHubProvider` 使用哪种鉴权头 |
| `encrypted-token` | String | 空 | 否 | 加密 token，经 runtime `CredentialDecryptor.decrypt` 解密；空串表示匿名访问 |
| `local-dir` | String | 空 | 否 | skill zip 解压后的本地根目录 |
| `identity-check-url` | String | 空 | 否 | 每轮同步前先校验出站凭据；适合配置一个匿名/失效凭据返回 401 的身份端点，避免 Hub 公共目录回退被误判为 private skill 已删除。配置后 `encrypted-token` 为空会直接失败 |

LLM 配置前缀 `openjiuwen.service.llm`（本 demo 自有配置，不属于 SkillHub 中间件公共配置）：

| 字段 | 环境变量 | 默认值 | 功能 |
| --- | --- | --- | --- |
| `api-key` | `LLM_API_KEY` | 空 | 配置后才装配 `AgentHandler` Bean |
| `api-base` | `LLM_API_BASE` | `https://api.deepseek.com` | OpenAI 兼容接口地址 |
| `model-name` | `LLM_MODEL` | `deepseek-chat` | 模型名 |
| `provider` | `LLM_PROVIDER` | `OpenAI` | LLM provider |

> **注意**：`api-base` 只填基础 URL（如 `https://api.deepseek.com`），**不要**带 `/v1/chat/completions` 后缀——框架（`OpenAiCompatibleModelClient`）会自动拼接 `/chat/completions`，带了会导致路径重复报错 `No static resource .../chat/completions/chat/completions`。

## 日志脱敏

测试 profile `application-skillhub-remote.yml` 把 agent-core 的 `tool` 和 `llm` 日志降到 WARN，避免 skill 内容（`readFile` 结果、完整 messages JSON）泄漏到日志；SkillHub Provider / Manager 自身的 INFO 诊断（`credential=provided/absent`、download、verify、retry、register）保持可见。运行期可通过 `--spring.profiles.active=skillhub-remote` 激活。

## 失败语义

SkillHub 中间件按 PR #415 实现分层失败语义：

- required skill 的 **配置 / 认证 (`AUTH_FAILED`) / 访问拒绝 (`ACCESS_DENIED`) / 查找 (`NOT_FOUND`) / 移交** 失败 → **fail fast**，Agent 不 ready
- required skill 的 **下载 (`DOWNLOAD_FAILED`) / 完整性校验 (`CHECKSUM_MISMATCH`)** 失败 → Agent 降级为 ready，skill 不可用，后台线程定时重试
- optional skill 任何失败 → 降级跳过
- 被跳过或未校验通过的 skill 不会注册为可用

详细设计见 [Feat-Func-005-agent-middleware-request-proxy.md](https://github.com/chaosxingxc-orion/spring-ai-ascend/blob/experimental/architecture/L2-Low-Level-Design/agent-runtime/Feat-Func-005-agent-middleware-request-proxy.md)。

---

# FEAT-072 受管同步与热加载端到端（2026-10-26 起）

本 demo 已从 FEAT-005 的"启动批量下载 → 注册 → LLM 引用"升级为 FEAT-072 的**受管发布**形态：目录对账、staging 准备、原子提交、管理接口、就绪检查、精确 pin 与热加载全部走生产装配，并用真实 jiuwenskillhub 与真实模型跑通。

## 依赖版本

`agent-runtime-java` 0.1.4、`agent-core-java` 0.1.17、`agent-service-adapters-agentcore-ext` 0.1.3。demo 不在生产 reactor 内（根 POM 明确 example 使用独立聚合），运行前需先把当前源码安装到本地仓库：

```powershell
mvn '-Pmechanism,business' -pl ':agent-service-spec-ext,:agent-service-adapters-agentcore-ext' -am '-DskipTests' install
```

## 关键接线说明

- `SkillHubRuntimeDemoApplication` 现在暴露两个 bean：`demoSkillHubAgent`（ReActAgent）与 `agentHandler`。拆开是为了让测试能对真实 core `SkillManager` 做确定性断言（名称、描述、目录、updateAt 与已发布 manifest 逐项一致）。
- demo 按"宿主提供通道"的方式，在 `Runner.resourceMgr()` 注册了一个 id 与 agent `sysOperationId` 相同的 LOCAL `SysOperation`。FEAT-072 的 `LocalSysOpFallback` 契约是：**配了通道 id 就必须真实注册**，否则失败关闭（`Configured host sysop channel is not registered`）；没配才由兜底注册 `solution_skill_metadata_local`。真实服务由自身生命周期注册（EDP 在 `SandboxInitHook` 注册 SANDBOX 通道）。
- `SkillHubManager`、`SkillInvocationGuard`、`LocalSysOpFallback`、业务 `SkillInvocationResource` 都由各自的 `@Autowired` setter 注入，与部署形态一致。
- 凭据只经 `-D` 系统属性或环境变量传入。`encrypted-token` 由 runtime 默认装配的 `PassthroughCredentialDecryptor` 处理，因此本地联调可直接放明文 bearer；生产环境应替换为真实解密器与密文。

## 运行

```powershell
mvn -f common/example/skillhub-runtime-demo/pom.xml -Pexample-acceptance test `
  '-Dtest=SkillHubSyncE2ERealLlmTest,SkillHubColdStartReadinessTest,SkillHubPollingHotReloadTest' `
  '-Dllm.api.key=<key>' '-Dllm.api.base=https://api.deepseek.com' '-Dllm.model.name=<model>' `
  '-Dskillhub.token=<hub-bearer>'
```

`SkillHubSyncE2ERealLlmTest`（7 项，真实 Hub + 真实模型 + 真实 HTTP）按序验证：

| 顺序 | 验证内容 |
| --- | --- |
| 1 | 启动轮次只发布 `visible-skills-file` 选中的 10 个技能，`SUCCESS`、generation=1、阶段耗时齐备、manifest 磁盘重载与内存快照一致、每条记录 mtime 与磁盘一致 |
| 2 | `GET /manage/skillhub/report`：无令牌 401、错误令牌 401、正确令牌 200；报告不回显管理令牌与 Hub 令牌 |
| 3 | 真实模型查询：core 注册表 10 项与 manifest 逐项一致（描述/目录/updateAt），且模型答案**逐个列出这 10 个真实技能名** |
| 4 | `POST /manage/skillhub/sync` 返回 202 + syncId + instanceId；并发触发 409；无变化轮次 `unchanged=10`、generation 不变 |
| 5 | 写版本规则文件把 `technical-blog-generator` pin 到 1.0.0 → 真实替换（3.0.0→1.0.0，digest 变化，generation 1→2，mtime 前进），下一次请求时运行中的 Agent 热加载到回旧内容 |
| 6 | 长请求在途时触发同步：发布要么等待在途请求后提交、要么 `DRAIN_TIMEOUT` 保旧，两种结果都要求 manifest 重载一致、无撕裂状态 |
| 7 | 从可见清单移除一个技能 → 真实删除（generation 4、installed 9、目录消失），下一次请求 core 注册表与模型答案都只剩 9 个 |

`SkillHubPollingHotReloadTest`（3 项，真实 Hub + 真实模型 + 真实定时器）把 `poll-enabled=true`、`poll-interval=4s`、`poll-initial-delay=3s`、`poll-jitter=0` 交给生产调度器，全程不发任何手动触发：启动轮 `STARTUP` 发布 2 个技能后，观察到至少 2 个不同的自动 `POLL` 轮次（`SUCCESS`、`unchanged=2`、generation 不变）；随后只修改版本规则文件把技能 pin 到 1.0.0，由**定时轮次**自动发布（`triggerSource=POLL`、generation 1→2、`replaced` 命中、3.0.0→1.0.0），下一次请求时运行中的 Agent 热加载到回旧内容（注册表 `updateAt` 与 manifest mtime 相同）；之后 6 个稳定轮次保持 `unchanged=2`、generation 不变，证明轮询不重复发布、不堆积任务。

`SkillHubColdStartReadinessTest`（1 项，无外网依赖）验证 Hub 不可达且无本地快照时：服务仍能启动，轮次 `FAILED/CONNECT_FAILED`，`availability=NOT_READY`、`skillsAvailable=false`、0 条记录；`/v1/query` 被拒（不会带空技能执行），就绪边界抛出 `SKILLS_NOT_READY` 且 `retryable=true`。

## 测试分组

| 测试类 | 触发条件 | 说明 |
| --- | --- | --- |
| `SkillHubSyncE2ERealLlmTest` | `-Dllm.api.key` + `-Dskillhub.token` | FEAT-072 主链路：启动发布、管理接口鉴权与单飞、模型可见性、pin 回旧热加载、在途排空、删除收敛 |
| `SkillHubPollingHotReloadTest` | `-Dllm.api.key` + `-Dskillhub.token` | 纯定时器触发的发布与热加载（`poll-interval=4s`、`poll-jitter=0`），不发任何手动请求 |
| `SkillHubColdStartReadinessTest` | 无（不需要外网与模型） | Hub 不可达且无快照时的 `NOT_READY` 与请求拒绝 |
| `SkillHubAgentLifecycleRealLlmTest` | `-Ddeepseek.api.key=sk-...` | FEAT-005 时期的旧场景，默认端点 `swarmskills.openjiuwen.com`（与 `agentichub` 同一 Hub）。已限制为 3 个技能并使用临时目录，避免在 FEAT-072 语义下把全量目录下载进 `target/` |
| `ReActAgentSkillSmokeTest` | `-Ddeepseek.api.key=sk-...` | 纯 core 冒烟：本地技能注册后模型能否引用，不经过 SkillHub 中间件 |

## 已知边界

- `/v1/query` 的 MVC 异常处理由 runtime 拥有，会把 Agent 失败统一收敛成 `AGENT_EXECUTION_FAILED` + 500，不透出内部的 `SKILLS_NOT_READY`。A2A、Custom REST 与 Deepanalyze 兼容入口按设计映射为 503 并携带该类型码；冷启动测试因此在就绪边界断言类型码，同时断言 `/v1/query` 非 2xx。
- 本 demo 的 ReActAgent 没有挂载文件读取/执行工具，模型对技能文件的 `read_file` 调用会以工具调用文本形式返回而不被执行。要在沙箱内真实执行技能脚本，需要 EDP 形态（`deep-agent.sandbox.enabled=true` + JiuwenBox）并挂载对应工具。
- 每次运行使用独立临时 `local-dir`，generation 从 1 开始；运行结束请用 `mvn -f ... clean` 清理 `target`（Surefire 报告含系统属性，可能包含传入的密钥）。
