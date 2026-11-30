# deepanalyze-java 部署手册

> 本目录面向用户的版本部署。开发者与测试团队的三仓开发分支源码部署请使用独立的 `deploy-dev/` 手册，两套部署口径不要混用。

## 构建

```bash
# 1. 在仓根用反应堆构建（引擎依赖同仓 core-ext、runtime-ext 的类，单独构建引擎模块会缺类）
mvn -B -pl common/agents/deepanalyze-java/engine -am package -DskipTests
# 2. 构建镜像（以本项目目录为构建上下文；镜像内带 pandas、openpyxl，pip 慢时用 PIP_INDEX_URL 换源）
cd common/agents/deepanalyze-java
docker build --build-arg PIP_INDEX_URL=https://repo.huaweicloud.com/repository/pypi/simple \
  -t deepanalyze-java:latest -f deploy/Dockerfile .
```

## 与 DA 前端（remote 模式）、平台仓一起部署

三方都跑在容器里，用同目录的 `docker-compose.yml` 起引擎。它已经接好了两件最容易漏的事：

- **接平台**：接入内部网络 `da-platform-shared`，`DA_TOOL_PLATFORM_URL=http://tool-platform-main:8080`、
  `DA_KNOWLEDGE_SERVICE_URL=http://tool-platform-knowledge:8082`。漏了的话引擎照样能起，但模型少了 kb_search、
  web_search、cron_* 等 22 个服务化工具。
- **同一份数据**：挂前端建的数据卷（缺省 `da-data`）到 `/app/data`，`DA_DATA_DIR=/app/data`（= 前端后端的 `DATA_DIR`），
  `DA_WORKSPACE_ROOT=/app/data/sessions`（= 前端后端的 `DATA_DIR/sessions`）。平台用 `--backend` 对接前端后端时挂的也是这个卷。
  对不上时 push_file 的下载链接、对话附件都找不到文件。

部署顺序：

1. 前端：deep-analyze 仓 `community/DeepAnalyze/docker-compose.remote.yml`（建库、数据卷、网络）；
2. 平台：DeepAnalyze 仓 `bash deploy/platform.sh --backend da-backend`（库、数据卷、时区从前端后端容器取）；
3. 引擎：先按上文第 1 步打好 jar，再在仓根执行

```bash
export PG_PASSWORD=<与前端同一个库口令> LLM_API_KEY=<模型接入密钥>     # 口令与 Key 只经命令行环境传入
export DA_MODEL_BASE_URL=https://<模型端点>/v1 DA_MODEL_NAME=<模型名>
docker compose -f common/agents/deepanalyze-java/deploy/docker-compose.yml up -d --build
curl -s http://127.0.0.1:8192/ready
```

`/ready` 里 `toolServices` 的 `tool-platform`、`knowledge-service` 都是 `up`，`dataDir` 是 `up`，就接好了（含义见下文“验证”）。

**前端后端用前端仓根目录的 `docker-compose.yml` 起的**（不是 `docker-compose.remote.yml`）：它的数据卷、库容器、时区和上面的缺省不同，
起引擎前另外设三项：

```bash
export DA_DATA_VOLUME=deepanalyze_deepanalyze-data                  # 根目录 compose 建的数据卷（compose 项目名 deepanalyze）
export DA_PG_JDBC_URL=jdbc:postgresql://postgres:5432/deepanalyze  # 它的库服务叫 postgres
export TZ=UTC                                                       # 它没设 TZ，前端后端与平台都是 UTC，引擎写同一个值
```

前端后端那边按平台仓部署指导书第四节第 6 步放 `docker-compose.override.yml`，另加引擎地址，并把库也接入共享网络
（`platform.sh` 只在部署时把库接进去，库容器重建后就断了）：

```yaml
services:
  backend:
    environment:
      - AGENT_ENGINE_URL=http://da-engine:8192
      - KNOWLEDGE_SERVICE_URL=http://tool-platform-knowledge:8082
      - TOOL_PLATFORM_URL=http://tool-platform-main:8080
    networks: [default, da-platform-shared]
  postgres:
    networks: [default, da-platform-shared]
networks:
  da-platform-shared:
    external: true
```

放好后在前端后端目录执行 `docker compose up -d postgres backend`。不要照 `deploy-dev/` 手册另建 `deepanalyze-data` 卷：
它和 `deepanalyze_deepanalyze-data` 名字像，但不是同一个卷，`/ready` 的 `dataDir` 照样是 `up`（它只看目录关系），要到对话附件
找不到时才有 WARN。

compose 里的其他取舍：以 root 运行（会话目录由前端后端以 root 建，镜像缺省的 `da` 用户写不进去）；不部署 Redis、jiuwenbox 沙箱
（`checkpointer.type=in_memory`、`external.sandbox.enabled=false`）；引擎端口只发布到 `127.0.0.1`，没开服务间认证；
对话模型只认上面的环境变量，前端页面上改模型不影响引擎。

## 运行（单独起引擎）

```bash
docker run -d --name deepanalyze-agent \
  -p 8192:8192 \
  -e LLM_API_KEY=<模型接入密钥> \
  -e DA_MODEL_PROVIDER=openai \
  -e DA_MODEL_BASE_URL=https://<模型端点> \
  -e DA_MODEL_NAME=<模型名> \
  -e REDIS_HOST=<redis 主机> \
  -e REDIS_PASSWORD=<redis 密文> \
  -e DA_SKILLS_LOCAL_DIR=/app/data/skills/local \
  -v <数据卷>:/app/data \
  deepanalyze-java:latest
```

### 时长与并发

- `DA_RUN_TIMEOUT_SECONDS`：单轮运行时长上限，缺省 1920（32 分钟 = sleep 单次上限 1800 秒 + 模型收尾 120 秒）。到点后这一轮报失败（done `status=failed`，错误码 ENGINE_TIMEOUT，带可读原因），不再报 completed 空回答。引擎启动时会把 core 的帧间隔上限（`openjiuwen.timeout.blocking-queue-ms`）设成单轮上限加 60 秒；部署已用 `-D` 显式给了这个属性的，以部署值为准。
- `DA_SSE_REQUEST_TIMEOUT`：SSE 长连接上限，缺省 33m，不能短于单轮上限加 60 秒（短了启动时告警），否则超时的失败结果推不出去。前端后端的空闲超时 `AGENT_ENGINE_TIMEOUT` 要小于它。
- `DA_SSE_MAX_STREAMS`：同时推送的 SSE 条数上限（Spring 异步线程数），缺省 128。Spring Boot 缺省只有 8，多路并发时后来的会话收不到 start 事件。

### 内置技能与本地目录

- 引擎随包携带 DA 原版 22 个内置技能，启动时安装到 `DA_SKILLS_LOCAL_DIR`；空库、未启用 PG 且不启动 TS 时也能通过 `list_skills` 发现和通过 `skill_invoke` 调用。
- 该目录必须可写并持久化。普通安装阶段的目标目录读写失败时，引擎记录 WARN 并降级启动（内置技能可能不完整，日志中的已安装计数不是 22 件全量承诺）；随包清单或资源损坏仍会 fail-fast。数据库同名行接管时的旧内置目录清理失败也必须 fail-fast，不能降级后让残留技能绕过 DB 停用状态重新注册。带 `.da-builtin` 的目录归随包安装器管理；带 `.da-materialized` 的目录继续归共享 DB 物化器管理；没有这些标记的用户目录不会被覆盖。数据库已有同名行（含停用行）时保留其生命周期状态，不由随包资产复活；Hub 下载目录使用别名时也按标记内容保护。
- 内置技能的 `preFinishVerification` 只保留在 `builtin-skills/catalog.json` 元数据中，当前不表示 Java 已有完成前审计硬门；`youtube_transcript` 等未交付外部工具也不随内容资产补齐。技能可调用不等于所有业务产物已经过质量验收。

### 插件（启动加载）

- `deepanalyze.plugins.root`：插件根目录，缺省 `./plugins`。每个直接子目录以 `plugin.json` 为清单；目录不存在时不加载插件。容器中建议设置为 `/app/data/plugins`，随数据卷持久化。
- 引擎启动时扫描一次，将插件技能安装到 `DA_SKILLS_LOCAL_DIR`，并在 `deepanalyze.subagents.enabled=true` 时注册子 Agent。新增、删除或修改插件后必须重启引擎才生效，运行期不监听目录变化。
- 数据库已有同名技能（含停用行）时由数据库生命周期接管，插件文件不会使停用技能复活；插件目录不会覆盖内置、数据库物化或未标记的用户技能目录。
- 清单中的 `tools: [{file: "tools/my-tool.js"}]` 会启动受控 JS 工具宿主。模块以 default 或命名 `tool` 导出名称、描述、可选输入 schema 和 `execute(input)`；有效工具注册到主 Agent 与 per-Task Agent，单个模块导入或执行失败只降级该工具。
- `deepanalyze.plugins.runtime-executable`：Node/Bun 命令或可信可执行文件路径，缺省 `node`；`startup-timeout-seconds` 控制启动和发现上限，`tool-timeout-seconds` 控制单次调用上限，缺省 120 秒。两版镜像均已携带 Node 22，不在启动时安装 npm 或插件依赖。
- 只执行清单明确声明的 JS 模块，不执行附带的 shell 文件，也不做热加载。JS 模块与宿主进程同用户运行，只能部署可信插件；TS 模块需要显式配置支持 TS 的运行时。

### 技能中心（skill_hub_search / skill_hub_install）

- 缺省连 openJiuwen 官方技能中心 `https://agentichub.openjiuwen.com`，公开技能匿名可用，不需要令牌；引擎要能出网访问
  `agentichub.openjiuwen.com:443` 和技能包所在的 `openjiuwen-market.obs.ap-southeast-1.myhuaweicloud.com:443`。
  Java 不读 `HTTPS_PROXY`，需要代理时用 `JAVA_TOOL_OPTIONS=-Dhttps.proxyHost=... -Dhttps.proxyPort=...`。
- `SKILLHUB_ENDPOINT`：换自建技能中心时填它的地址（如 `http://<主机>:8100`）。
- `SKILLHUB_TOKEN`：可选，**填明文令牌**（默认解密器原样直通），只经环境变量传入；访问非公开技能时用 GitCode 访问令牌，
  自建技能中心用它的系统令牌，并把 `SKILLHUB_AUTH_TYPE` 设为 `system-token`（缺省 `bearer`）。
- `SKILLHUB_RUNTIME_ACCESS_ENABLED=false`：不能出网的环境关闭技能中心，两件工具会报“未配置”。
- `DA_SKILLS_LOCAL_DIR`：装好的技能放这里，**要放在持久化的数据卷上**（如 `/app/data/skills/local`），否则重建容器后已装的技能会丢、也不会自动重新下载。
- 对接别的技能中心：实现 runtime 的 `SkillHubRuntimeProvider` SPI 并声明一个访问组件 Bean，ext 的自动装配会让位，引擎不用改。

服务入口为标准 A2A：`POST /a2a`；Agent Card：`GET /.well-known/agent-card.json`（健康检查同端点）。

## 部署必读（三条风险指引）

- **运行用户与共享卷**：镜像以非 root 用户 `da` 运行。与前端后端共享数据卷（会话工作区、技能目录）时，如果卷里的文件属主是 root，
  `da` 用户写不进去；这种部署要么在编排里用 `user: "0:0"`，要么事先把卷目录属主改成 `da`。

0. **DA 兼容端点网络、认证与属主绑定**：`/api/agents/**` 为 DA 后端专用适配端点
   （流式/重连/取消/回答/注入/同步执行/状态查询/技能读面/provider 探测），
   部署面应以网络策略只放行 DA 后端网段，并启用服务间认证
   （`deepanalyze.auth.enabled=true` + `DA_ENGINE_SECRET` 环境变量注入共享密钥，
   启用而密钥缺失即启动失败；未启用时启动期有告警日志）。重放属主绑定默认强制
   （`deepanalyze.compat.require-session-binding=true`）：DA 后端转发重连请求时必须携带
   任务创建时的 sessionId（`X-Da-Session-Id` header），缺失或失配一律 404；
   置 false 为宽松过渡模式（缺失放行），启动期有告警日志，仅限转发链未就位的过渡期使用。
   共享 PG 数据面（`deepanalyze.data.pg.*`）为共库直读直写接线：宿主自写
   session_memory 会话记忆（执行引擎压缩摘要 upsert，受理时现读不缓存）、
   执行记录与报告落账；技能读面切 agent 账号直读；会话受理不做存在性校验
   （载荷即信任）。媒体元数据走共享卷（`deepanalyze.data.media-dir`）。
   数据面未配置时技能读面返回 503、记录落账降级不阻断；provider 探测不读 PG，
   改由宿主 `deepanalyze.providers` 清单提供，未命中 id 返回 404。


1. **conversationId 跨租户碰撞**：runtime 的 Runner session 直接以 conversationId 构造
   （不做租户隔离）。多租户共用一个 deepanalyze-java 实例时，调用方必须保证
   conversationId 全局唯一（建议携带租户前缀，如 `<tenantId>:<uuid>`），
   否则不同租户可能串会话、读到彼此的上下文与记忆。
2. **Redis keyspace 隔离**：runtime 的 A2A TaskStore 键前缀为硬编码 `a2a:task:`，
   多实例共用同一 Redis 库即共享键空间。多实例部署时必须按
   `openjiuwen.service.middleware.redis.default.database` 分库（或部署独立 Redis），
   DA 侧 Todolist KV 通路的 database 选择已随连接池客户端配置生效。

## 配置面

完整配置示例与默认值见 `engine/src/main/resources/application.yml` 与 L2 设计文档
§6（technical-af-docs/develop/03-architecture/L2-Low-Level-Design/deepanalyze/）。
关键开关：

- `deepanalyze.prompt-assembly.compression.enabled`：压缩提示词装配线（默认关闭，
  关闭态走 core 原生 preset 链路，逐字节红线）。
- `deepanalyze.prompt-assembly.system-prompt.enabled`：系统提示词装配线（默认关闭）。
- `deepanalyze.workflow.enabled`：编排六件总开关，默认开启，对齐原版 DA 的默认可用行为；
  主 Agent 可调用 `workflow_run`、`delegate_task` 等工具。需要关闭编排能力时，在引擎启动参数中
  添加 `--deepanalyze.workflow.enabled=false`，六件工具将不再挂载。
- `openjiuwen.service.middleware.skillhub.runtime-access.enabled`：Skill Hub 运行期
  访问（搜索/按标识下载），不触发启动期整批拉取。
- `openjiuwen.service.middleware.checkpointer.type=redis`：Todolist 与 A2A TaskStore
  Redis 化。
- `deepanalyze.mcps`：MCP/OpenAPI 外部工具服务清单（绑定 core `DeepAgentConfig.mcps`）。
  注意两点：配置即启动期 eager 连接（服务不可达则启动失败）；新工具名须列入
  `governance/actrule.yaml` 白名单（默认 fail-closed ask）。OpenAPI 形态
  建议走 `client-type=openapi-da`（宿主 Header 感知客户端，弥补 core openapi
  客户端的 authHeaders/header 参数缺口，见 L2 §4.7 边界）。

### 共享 PG 与工作区（按需）

```dotenv
DEEPANALYZE_DATA_PG_ENABLED=true
DA_PG_JDBC_URL=jdbc:postgresql://<主机>:<端口>/<库名>
DA_PG_USER=<用户名>
DA_PG_PASSWORD=<密码>
DA_DATA_DIR=/app/data
DA_WORKSPACE_ROOT=/app/data/sessions
```

启用 PG 时 JDBC URL、用户名和密码必须完整，否则启动失败。与 DA 前后端共用数据卷时：

- `DA_DATA_DIR` 就是前端后端的 `DATA_DIR`（引擎按 `{DA_DATA_DIR}/sessions/{会话}/media/{附件}/meta.json` 读对话附件），
  不要写成它下面的子目录；
- `DA_WORKSPACE_ROOT` 就是前端后端的 `DATA_DIR/sessions`（push_file 写在这里，前端后端从这里提供下载）；
- 文件属主要一致（见上文“运行用户与共享卷”）。

两项缺一个、或工作区不是 `DA_DATA_DIR/sessions` 时，引擎启动时打 WARN（`deployment check dataDir=...`），`/ready` 的 `dataDir` 不是 `up`。

### 会话记忆运维纠错

人工纠正某会话的记忆时，使用 DA 账号执行以下 SQL，**必须同时更新 `content` 与 `updated_at`**：

```sql
UPDATE session_memory
SET content = '<纠错后的摘要>',
    updated_at = now()
WHERE session_id = '<sessionId>';
```

不允许只 `SET content`，也不要把 `updated_at` 回写成旧时间。单调时间戳守卫只允许不早于当前记录时间的写入生效；只改正文而保留旧时间戳时，纠错内容可能被稍晚到达的旧摘要覆盖。更新完成后，同会话下一次任务应读到纠错后的记忆。

### 服务化工具与执行沙箱（按需）

- `DA_TOOL_PLATFORM_URL`：工具平台地址；`DA_KNOWLEDGE_SERVICE_URL`：知识服务地址。为空时对应服务化工具不挂载，
  启动时打 WARN 并列出少了哪些工具（`tool service ... not mounted`）；与 DA 前端、平台一起部署时两项都要配。
- 远程 Sandbox 默认关闭，bash、Python/pandas 等在引擎所在机器或容器中执行；运行环境必须提供相应解释器和依赖，本地模式没有
  Jiuwenbox 的隔离边界。需要远程隔离时设 `OPENJIUWEN_SERVICE_EXTERNAL_SANDBOX_ENABLED=true` 并配置 `JIUWENBOX_URL`
  （jiuwenbox 地址，引擎容器里能连通的）。
- 文件与命令类工具（read_file、write_file、edit_file、list_files、glob、grep、notebook_read、bash、powershell、
  tool_create、push_file、带文件路径的 push_content）的执行去处由沙箱开关和 `JIUWENBOX_URL` 一起决定：

  | 沙箱开关（`OPENJIUWEN_SERVICE_EXTERNAL_SANDBOX_ENABLED`） | `JIUWENBOX_URL` | 这些工具 | `/ready` 的 `sandbox` |
  |---|---|---|---|
  | `false`（缺省） | 不看 | 在引擎所在机器或容器的会话工作区执行 | `local` |
  | `true` | 已设 | 全部经沙箱执行，会话文件只在沙箱里一份 | `sandbox` |
  | `true` | 没设 | 不执行，回复“沙箱未配置”的提示，启动时打 WARN | `not_configured` |

  经沙箱执行时，对话附件等放进会话目录的文件在工具执行前同步进沙箱，push_file 从沙箱取文件、暂存进本地 `output/`
  供前端后端下载；技能目录仍在引擎本地读。
- `deepanalyze.providers`：provider 探测的宿主配置清单，原 settings 表读取已退役。`POST /api/agents/providers/{id}/test` 按 id 选择清单项，未命中返回 404。

## 验证

```bash
curl -fsS http://127.0.0.1:8192/.well-known/agent-card.json
curl -fsS http://127.0.0.1:8192/ready
```

Agent Card 用于确认服务已启动；`/ready` 返回各组件就绪明细，任一启用组件未就绪时返回 503。

`/ready` 另带两项部署接线明细，只做提示、不影响就绪判定（引擎启动完成时也会把不对的项打成 WARN `deployment check ...`）：

| 项 | 取值 |
|---|---|
| `toolServices` | 每个服务化工具服务一项：`up`（`GET {地址}/healthz` 通）、`unreachable`（配了地址但探不通：服务没起，或引擎没接入它的网络）、`not_configured`（没配地址，工具没挂）、`probing`（引擎刚启动、还没探完）。探活在单独的线程里做，结果缓存 30 秒，`/ready` 请求本身不发网络请求 |
| `dataDir` | `up`（工作区是 `DA_DATA_DIR/sessions` 且数据目录存在）、`mismatch`（工作区不是 `DA_DATA_DIR/sessions`）、`missing`（数据目录不存在）、`not_configured`（两项缺一个） |
