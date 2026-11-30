# 交付环境初始化指引（INIT）

> 交付物 = 本目录（编排 + 镜像构建上下文 + 配置包）。业务镜像在本机 `docker compose build` 打出
> （`fin-lead-agent` / `fin-mcp-server`，tag 见 `FIN_IMAGE_TAG` 默认 `0.2.0`）。
> ⚠️ 仓内本目录是**模板**：`images/` 下只有 `Dockerfile`，`app.jar` / `static/` 等构建产物不入 git。
> 交付包 = 本目录 + 在能构建的机器上跑 `tools/deploy/build-delivery-package.sh` 注入产物后的
> 整体目录（有 JDK17 + Maven + Node 或 Docker 的环境可在本仓直接跑该脚本自组装）。
> 客户侧只需要 **Docker ≥ 20.10 + compose v2 插件**；无需 JDK / Maven / Node，无需登录任何镜像仓。
> 离线环境（无公网，连基础镜像也拉不到）见部署指南第七节的离线包导入方式。

## 目录结构

```
delivery/
├── docker-compose.yml        # 编排图（bridge 网络，密钥 :? 必填闸）
├── .env.example              # 填空卷 → 复制为 .env
├── schema.sql                # 表结构（mysql 首启自动执行）
├── images/                   # 镜像构建上下文（docker compose build 用；仓内只有 Dockerfile）
│   ├── lead-agent/           #   app.jar + static/ + mvp-config.yaml + seed/ —— 由
│   │                         #   build-delivery-package.sh 注入（构建产物不入 git）。
│   │                         #   static/ 层级是硬约定：管理面 dist 在根、用户面 dist 在 static/user/
│   └── fin-mcp-server/       #   app.jar —— 由同脚本注入
├── config/                   # 外置配置四件（漏挂=静默回落 jar 内置骨架）
│   ├── mvp-config.yaml       #   写作引擎开关/写手工具白名单
│   ├── prompt-config.yaml    #   写作规则/精修铁律（写手热更旋钮）
│   ├── deepagent-prompt.md   #   DeepAgent 基础 prompt（新会话生效）
│   └── edd-bank-mapping.yaml #   EDD 银行取数映射（mtime 侦测，改后免重启）
└── seed/                     # 预置数据（见 §3：技能包自动灌入，SQL/模型/MCP 手动）
    ├── user-rows.sql         #   3 个种子账号（演示信贷/演示投研/admin）
    └── skills/
        ├── skill-rows.sql    #   2 个技能包注册信息
        └── zips/             #   2 个技能能力包（skill-seed 服务自动灌 → MinIO skills 桶）
```

## 1. 机器要求

x86_64 Linux ≥2核4G（建议 4核8G）、磁盘 ≥20G、Docker ≥20.10 + compose v2、
网络可达公网基础镜像源与 LLM 服务（无公网环境见部署指南第七节）。
Windows 10/11 + Docker Desktop（WSL2 后端，内存 ≥4G）亦可，
部署脚本用 tools/deploy/deploy-compose.ps1（见部署指南 3.1 Windows 小节）。

## 2. 前置：构建期网络

业务镜像在本机构建，构建期需拉取基础镜像 `eclipse-temurin:17-jre`；运行时另需
`mysql:8.0` / `redis:7-alpine` / `minio/minio` / `minio/mc`。
无公网环境改走离线包导入（部署指南第七节），目标机只需 `docker load`，无需构建。

## 3. 部署

将交付目录整体拷入目标机（保持结构），按目录内 `.env.example` 完成必填项配置，
随后按随交付提供的《部署指引》完成镜像构建与服务编排启动。

> 完整命令、必填项清单与凭据获取方式随交付单独提供，本公开文档不保留可执行步骤。

mysql 容器首启自动执行 `schema.sql` 建库表——**个别 MariaDB 方言段（ADD COLUMN IF NOT EXISTS）
报错中断属预期**，该段之后的表由应用启动时 JPA 自动补建，无需处理。

技能包（2 个 zip → MinIO skills 桶）**随 compose up 自动灌入**
（`skill-seed` 一次性服务，幂等 mirror；验证：`docker compose logs skill-seed` 应见
"技能包 2 个已就绪"）。

## 4. 启动后配置（三步，按序）

### 4.1 灌两条种子 SQL（等 lead 启动完成后）

⚠️ 相关表（skill/sys_user）由应用 JPA 自动建表，**必须等 lead 启动后执行**；
⚠️ 连接须使用 utf8mb4 字符集，否则**中文将存为乱码**（不可逆，只能清表重灌）；
⚠️ 非 root 执行时注意文件重定向的权限归属，避免命令被权限拦截。

> 灌库命令与校验 SQL 随交付单独提供；本公开文档不保留可复现命令。

两条 SQL 均幂等（INSERT IGNORE / ON DUPLICATE KEY），重复执行安全。
**种子账号密码固定为预置值**（user-rows.sql 预置 BCrypt，重复执行会重置回该密码）
——与 .env 的 `JWT_DEFAULT_PASSWORD` 无关，**首次登录后立即改密**。

### 4.2 配置模型（LLM）

两种方式二选一：

- **env 自动种子化（推荐）**：.env 里填 `API_KEY` / `API_BASE` / `MODEL_NAME` 后
  `docker compose up -d lead-agent` 重启——启动时自动写入默认模型配置；
- **管理面手配**：管理面「模型配置」新增（OpenAI 兼容 base_url + key + 模型名，设为默认）。

验证：管理面模型配置列表可见且 active；或日志见 `ModelConfigSeeder`。

### 4.3 检索源绑定（联网检索需要，可选）

fin-mcp-server 容器已随 compose 启动（上游检索服务凭证在 .env 的 `*_SEARCH_*`，
填入对应 API Key 即可）。预置检索源已随 lead 启动**自动注册**进
mcp_service 表（幂等预置，不覆盖已有配置；管理面「MCP 服务」页可见）。
验证：lead 日志应见 `McpServiceRegistry: loaded N services from DB`。

> 种子 URL 由 lead 的 `MCP_SEARCH_BASE_URL` 决定（compose 已注入同一网络的 fin-mcp-server 端点；
> 宿主裸进程/混合形态在 `.env` 填实际可达地址）。
> **全新库首启即写入可达地址，无需再手工改 DB、无需 postfix。** 注意它与上游检索服务
> 基址不是一回事——后者是 fin-mcp-server 往外检索用的上游地址，两者是
> 「lead ──MCP──> fin-mcp-server ──HTTPS──> 外部检索服务」两跳链路的两端。
> 存量库（已有 mcp_service 行）不被覆盖，若其 URL 仍是旧占位符，需在管理面手改一次。

剩一步手工：**创建智能体时在 MCP 勾选已注册的 web-search 服务**——勾选后才下发给写手。
不勾选：写作不断链，仅联网检索降级（缺料小节会如实标注）。

## 5. 验收（能起 ≠ 能用，逐条过）

1. `curl http://localhost:8080/` → 200（admin 管理面在根路径，用户面 `/user/`）
2. 种子账号登录（`admin` / `演示信贷` / `演示投研` 三个种子账号，初始密码均为 `Admin@123`——
   与 seed/user-rows.sql 固定哈希一致；**首登后立即改密**）→ 用户面可见四类资源
3. **跑一次真报告**（任一已发布智能体，先完成 §4.2/4.3）：MySQL 落库、Redis 检查点、
   MinIO 技能下载、SSE 章节流式、报告完成；检索素材应带真实来源链接
4. 报告导出三格式（docx / pdf / md）
5. 勾了知识库的智能体验证 KB 检索（需在管理面配置 rag_connection，见 §6）
6. 评分链路（`/api/rating` 评分后可发起点评改写）

## 6. 配置四件套说明（config/）

| 文件 | 管什么 | 改后生效 |
|---|---|---|
| mvp-config.yaml | 写作引擎开关/写手工具白名单 | 重启 |
| prompt-config.yaml | 写作规则/精修铁律 | 新章节生效 |
| deepagent-prompt.md | DeepAgent 基础 prompt | 新会话生效 |
| edd-bank-mapping.yaml | EDD 银行取数映射 | mtime 侦测免重启 |

**安全说明**：交付包内所有密钥均为空占位；上游检索源凭证在 .env 的对应 `*_SEARCH_*`
（种子端点基址另由 `MCP_SEARCH_BASE_URL` 决定，见 §4.3）。

## 7. 可选组件

| 组件 | 启用方式 | 不启用后果 |
|---|---|---|
| fin-mcp-server 检索源 | .env 配对应 `*_SEARCH_*`（见 §4.3；种子端点 `MCP_SEARCH_BASE_URL`） | 联网检索降级，写作不断链 |
| 知识库（FastGPT/RAGFlow） | 管理面配 rag_connection | 仅勾选 KB 的智能体受影响 |
| memory/traceability MCP | .env 配 `MCP_MEMORY_ENDPOINT` 等 | 缺位仅启动告警 |

EDD 溯源/质检/评分面板依赖 `EDD_DB_*`——本包缺省复用主库连接（compose 已固化），
若拆库漏配 = 面板**静默空白**且无报错。

## 8. 常见坑（预演实测）

1. **quay.io 镜像国内拉不到** → 本包 compose 已用 docker.io 源（minio/minio、minio/mc），
   走 daemon.json 的 registry-mirrors 加速；勿改回 quay.io
2. **种子密码取自 seed/user-rows.sql 预置值**（不是 JWT_DEFAULT_PASSWORD），首登必改；重跑 user-rows.sql 会重置密码
3. **SQL 必带 `--default-character-set=utf8mb4`** → 否则中文乱码只能清表重灌
4. **非 root 跑 SQL** → 命令整体放进 `sudo sh -c "..."`，否则 `< 文件` 被 sudo 当密码输入
5. **表是 JPA 建的** → skill/sys_user 相关 SQL 必须等 lead 启动后再灌
6. **外置配置四件必须挂载** → 漏挂静默回落 jar 内置骨架，行为差异难察觉
7. **默认密钥必改** → compose 已对 `JWT_SECRET`/`REGISTRY_SERVICE_TOKEN`/`CRYPTO_AES_KEY`
   设 :? 必填闸强制配置
8. **PDF 中文字体**已打入镜像，无需处理
9. **技能包未就绪排查** → `docker compose logs skill-seed`（离线环境先 `docker load` mc 镜像，
   .env 的 `SEED_MC_IMAGE` 指向本地 tag）
10. **发布向导重名拦截** → 若曾发布失败/中途退出，向导预热的草稿会占住名称（页面上不可见），
    重发同名会被拦——换名发布或清理 `agent_definitions` 中 status=draft 的行
    （已知缺陷待修：向导预热草稿复用与重名检查范围）
11. **写作速度预期** → 全量报告正常 20~40 分钟（8 章并行、逐节生成，瓶颈在模型网关出字速度
    与并发配额；8 并行写手对同一网关 key 可能被限流排队）。部署前向模型网关确认并发配额
