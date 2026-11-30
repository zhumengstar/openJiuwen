# 差旅多 Agent Demo：静态、动态与混合发现

三个 Runtime 进程通过 A2A HTTP 直连协作。主规划直接调用行程和酒店；酒店进程托管两个独立 Agent。

```text
用户 → mainplan :18091
         ├─ travel-trip → trip :18092（单 Agent，行程建议）
         └─ travel-hotel → hotel :18093/a2a/agents/travel-hotel（酒店库存查询）
                           同进程还托管 /a2a/agents/travel-hotel-alt

动态目录：Runtime → RDC :8092 → Nacos
业务调用：Runtime → Runtime（不经过 RDC）
```

Mainplan 对完整差旅需求依次调用 trip、hotel，然后汇总；这里的双下游协作不表示并发执行。
Trip 不再委派酒店。两个酒店实例各自创建 ReActAgent、handler、工具作用域和任务状态，
共用进程端口及同一份 mock 酒店数据。它们是不同 agentId，不是同一逻辑 Agent 的负载均衡副本。
Mainplan 的业务目标固定为 `travel-trip`、`travel-hotel`；第二个酒店实例用于展示 hosted 独立寻址和隔离。

## 发现模式

三个进程使用**同一个** Spring profile；不指定时默认 `static`，启动脚本也默认该模式。
一次只选择下表中的一个发现 profile；额外业务 profile 需与选定发现 profile 一起显式启用。

| Profile | Mainplan 静态目录 | Mainplan 动态发现 | Trip 注册 | Hotel 两实例注册 |
|---|---|---|---|---|
| `static` | trip、hotel | 关闭 | 关闭 | 关闭 |
| `dynamic` | 空 | 开启 | 开启 | 开启 |
| `mixed-trip-static` | trip | 开启 | 关闭 | 开启 |
| `mixed-hotel-static` | hotel | 开启 | 开启 | 关闭 |

基础配置放在每个模块的 `application.yml`；每种模式使用 `application-<profile>.yml`。
动态发现与注册是独立开关：mainplan 只发现、不注册自身；trip/hotel 只按模式注册，不发现其他 Agent。
所有进程引入 `agent-service-app-direct-registry`，静态模式下也使用它的静态目录实现，不请求 RDC。
本 demo 不引入 Bus consumer/event-bus SDK，不需要运行 Bus、gateway 或数据库。

- 静态配置键是 `openjiuwen.service.a2a.remote-agents`；hosted 目标必须写到实例路径。
- 动态调用采用 `registry.discovery.call-address-policy=resolve`，目录刷新默认 5000ms。
- 动态模式默认 tenant 为 `travel-demo-<profile>`。混合模式使用独立 tenant/namespace，
  避免之前注册的卡面遮蔽本次静态目标；可以统一用 `RDC_TENANT_ID` 覆盖。
- 同一 agentId 动态有效值优先于静态值；卡仍存在但候选为空时不回退静态。
  仅关闭注册或注销实例并不等于删除注册中心卡面，切换模式时应使用对应独立 namespace。
- Hosted 注册会发布两张卡及两个 endpoint。主流程只调用主酒店实例，动态目录中可见备用实例时，
  mainplan 提示词仍限制只调用既定的两个业务目标。

## 构建

所需本地构件：Core `0.1.17`、Runtime `0.1.4`、runtime-ext/direct-registry `0.1.3`。
Hotel 的扩展版本由父 POM 统一管理，不再锁定旧版 `0.1.2`。
使用 JDK 17 或 21 构建（目标字节码 Java 17）；本次实测使用 JDK 21。

在本 demo 根目录执行：

```powershell
mvn clean package
```

构建包含四个发现 profile 的配置装配测试：实际加载三个模块的 Spring 配置，检查目录列表、
发现/注册开关、注册地址、独立 tenant 和 hosted 卡面定义。该检查不访问 LLM 或 RDC。

产物仍为三个 Spring Boot 应用：

```text
agent-mainplan/target/travel-demo-mainplan-0.1.2.jar
agent-trip/target/travel-demo-trip-0.1.2.jar
agent-hotel/target/travel-demo-hotel-0.1.2.jar
```

## 启动纯静态模式

在当前 PowerShell 会话设置模型变量。API Key 仅从环境读取，不放入配置文件或脚本。

```powershell
$env:LLM_API_KEY = '<your-key>'
$env:LLM_API_BASE = 'https://api.deepseek.com/v1'
$env:LLM_MODEL = 'deepseek-v4-pro'
$env:LLM_PROVIDER = 'OpenAI'
$env:LLM_SSL_VERIFY = 'false'

.\scripts\start-demo.ps1 -Mode static
```

`LLM_SSL_VERIFY` 的应用默认值为 `true`；上述 `false` 仅为本次验证配置。
脚本检查端口与模型配置，先启动 hotel、trip，等待卡面可读后再启动 mainplan。
所有进程隐藏运行，日志和进程记录在 `target/runs/<profile>/`，不依赖 Nacos/RDC。

| 环境变量 | 默认值 / 用途 |
|---|---|
| `TRAVEL_MAINPLAN_PORT` | `18091` |
| `TRAVEL_TRIP_PORT` | `18092` |
| `TRAVEL_HOTEL_PORT` | `18093` |
| `TRAVEL_TRIP_A2A_URL` | `http://127.0.0.1:${TRAVEL_TRIP_PORT:18092}`，静态拉卡基础地址 |
| `TRAVEL_HOTEL_A2A_URL` | `http://127.0.0.1:${TRAVEL_HOTEL_PORT:18093}/a2a/agents/travel-hotel` |
| `TRAVEL_<ROLE>_PUBLIC_URL` | 对外声明的进程基础地址，默认 `http://127.0.0.1:<该进程端口>` |
| `TRAVEL_<ROLE>_REGISTER_ADDRESS` | 动态注册地址，默认 `127.0.0.1` |
| `TRAVEL_<ROLE>_REGISTER_PORT` | 动态注册端口，默认对应进程端口 |
| `REMOTE_CATALOG_TTL_MS` | `5000` |
| `RDC_BASE_URL` | `http://127.0.0.1:8092` |
| `RDC_TOKEN` | RDC API token，静态模式可留空 |
| `RDC_TENANT_ID` | 默认按所选 profile 隔离 |

`<ROLE>` 分别是 `MAINPLAN`、`TRIP`、`HOTEL`。跨主机部署需将声明地址和注册地址设置为调用方可达地址。
启动脚本用于 Windows 本机三进程；跨主机可分别执行 `java -jar ... --spring.profiles.active=<profile>`。

## 静态验证

启动后，在另一个终端运行以下脚本（Python 3.10+，只用标准库，无需 API Key）：

```powershell
python scripts/verify_static.py
```

脚本通过已启动的 Agent 调用真实模型，覆盖：

- 四张 Agent Card，以及 hosted 目录中的两个实例路径。
- 完整请求的非流式调用、`GetTask`，核对两个下游都成功完成且叶子没有继续委派。
- 完整请求的 SSE 流式响应，检查同一 mainplan 任务发出的两个直接委派事件及完成状态。
- 同一 contextId 调用两个酒店实例，检查各自响应和跨实例 `GetTask` 隔离。
- 缺信息时 `INPUT_REQUIRED`，补齐信息后沿同一 taskId/contextId 恢复并完成两个下游调用。

原始请求、响应、SSE、关联日志和 `summary.json` 存入 `target/static-verification/<时间>/`。
非流式任务只保留最终 artifact，因此通过 `parentTaskId` 关联 mainplan 日志验证调用拓扑；
流式场景直接检查协议里的 `agentEvent`。最终酒店名还必须能匹配 mock 库存。

可以使用 `--case cards|sync|stream|hosted|hitl` 单独执行；`--mainplan`、`--trip`、`--hotel` 指定基础地址，
`--logs` 指定含三个进程日志的目录，`--output` 指定证据目录。同一输出目录的验证应串行执行。

停止本轮进程：

```powershell
.\scripts\stop-demo.ps1 -Mode static
```

停止脚本按 PID 和启动时间核对身份，只停止启动脚本记录的进程。Windows `Stop-Process` 属于硬停止；
用于动态模式时依赖 RDC 心跳超时摘除，不作为优雅注销验证。

## 准备动态和混合模式

纯静态验证不需要这一节。动态运行时需准备支持 Agent Registry AI 能力的 Nacos（代码基线 3.2.4），
启用 `nacos.extension.ai.enabled=true`，确保 RDC 可以连接 HTTP 8848 和 gRPC 9848 端口。
Nacos 的 namespace **ID** 应与 `RDC_TENANT_ID` 一致；按使用的 profile 预建对应 namespace。

本地已使用 WSL `Ubuntu-24.04` 中的 `travel-demo-nacos` 容器（Nacos `3.2.4`），
单机、开启 AI 扩展、仅回环映射 `8848` 和 `9848`；控制台容器端口 `8080` 映射为 `18848`。
控制台地址为 <http://127.0.0.1:18848>。这是关闭 Nacos 鉴权的本机验证环境，数据和日志保存在
`travel-demo-nacos-data`、`travel-demo-nacos-logs` 两个 Docker volume。
若容器已停止，可运行 `wsl -d Ubuntu-24.04 -- docker start travel-demo-nacos`。

三个测试 namespace ID 分别是 `travel-demo-dynamic`、`travel-demo-mixed-trip-static`、
`travel-demo-mixed-hotel-static`，已在本地 Nacos 创建。更换 Nacos 环境需重新创建。

RDC 与三个 runtime 均在 Windows 运行；只有 Nacos 在 WSL 容器中。
启动 RDC（在 demo 根目录，与随后启动 demo 使用同一个 PowerShell 会话）：

```powershell
$env:RDC_TOKEN = [Guid]::NewGuid().ToString('N') + [Guid]::NewGuid().ToString('N')
.\scripts\start-rdc.ps1 -NacosAddress '127.0.0.1:8848'
```

脚本将 `RDC_TOKEN` 映射到 RDC 的 `RDC_REGISTRY_API_TOKEN`，默认临时生成 route handle 签名 secret，
通过带 tenant/token 的 `/v2/agents` 检查 RDC 和 Nacos 就绪；不使用不存在的 `/health`。
使用其他 tenant 时给脚本传 `-TenantId '<namespace-id>'`。进程记录和日志位于 `target/runs/rdc/`。
最新 RDC 已条件化 self 后端数据库组件；脚本指定 Nacos 后端并排除 JDBC 自动配置，
不需要 PostgreSQL、Bus 或 gateway。RDC jar 缺失时先构建 `common/agent-bus/registry-discovery-center` 模块。

设置前文模型环境变量后，用同一个 profile 启动三个进程：

```powershell
.\scripts\start-demo.ps1 -Mode dynamic
# 或 mixed-trip-static / mixed-hotel-static；先停止上一组进程并重启 RDC。
```

注册开启而 RDC 不可用时，runtime 会启动失败；public-url、注册地址与端口都已提供默认值。

本次联调发现：同一 RDC 同时订阅多个 namespace 的同名 agent 时会出现候选串扰，
D1 返回无法通过 D4 解析的实例 ID。当前请逐场景运行，切换场景时先停止上一组 demo，
再停止并重启 RDC，给 `start-rdc.ps1 -TenantId` 传入下一场景的 namespace ID。
该问题和动态下游流式限制详见 [DYNAMIC_VALIDATION.md](DYNAMIC_VALIDATION.md)。

先验证注册、静态来源与直连地址，再复用业务验证脚本（`verify_static.py` 可用于四种模式）：

```powershell
$mode = 'dynamic' # 或 mixed-trip-static / mixed-hotel-static
$evidence = "target/$mode-verification/$(Get-Date -Format yyyyMMdd-HHmmss)"
python scripts/verify_registry.py --mode $mode --output $evidence
if ($LASTEXITCODE -ne 0) { throw 'Registry verification failed.' }
python scripts/verify_static.py --mode $mode --logs "target/runs/$mode" --output $evidence
```

`verify_registry.py` 需要当前会话的 `RDC_TOKEN`，可用 `--tenant`、`--rdc`、`--logs` 覆盖默认位置；
跨主机验证可用 `--trip-endpoint`、`--hotel-base` 指定期望直连地址。
它检查 D3 的精确 agent 集合、D1 ONLINE 候选、D2 卡面、D4 直连地址，以及各 runtime 的注册和静态发现日志。
两种混合模式分别只允许 hotel 两个身份或 trip 出现在动态目录中，避免把全动态误当成混合验证通过。

当前 direct-registry 的动态目录将下游 `streaming` 设为 `false`；主入口仍支持 SSE，
但动态下游不会产生远端委派投影事件。业务脚本按 `--mode` 核对静态下游的 SSE 投影，
并用父任务关联日志确认动态下游完成。该检查不代表已支持动态下游端到端流式投影。

结束后运行 `.\scripts\stop-demo.ps1 -Mode $mode` 和 `.\scripts\stop-rdc.ps1`。
Nacos 容器可保留，或通过 `wsl -d Ubuntu-24.04 -- docker stop travel-demo-nacos` 停止。

## 保留的接口

主入口为 `http://127.0.0.1:18091/a2a`，使用 SDK 1.0 的 `SendMessage`、`SendStreamingMessage`、`GetTask`。
用户消息包含 `role: ROLE_USER`、`messageId`、`contextId`、`parts: [{"text":"..."}]`；
HITL 续传在 `message.taskId` 中填写原任务 ID。`GetTask` 参数为 `{"id":"<task-id>"}`。
Hotel 根入口 `/a2a` 和根 Card 保留为 `travel-hotel` 的别名；Mainplan 显式使用 hosted 路径。
已有可选响应 Hook 的说明见 [REMOTE_RESPONSE.md](REMOTE_RESPONSE.md)。
