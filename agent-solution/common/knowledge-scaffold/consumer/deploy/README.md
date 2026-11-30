# Consumer 构建与部署指南

本文说明如何从源码构建 Consumer 离线发布包，并使用发布包内置的 `opsctl` 完成预检、部署和验收。

发布包包含 Backend、MCP、Frontend、auth-server、JiuwenBox 和 `opsctl-runtime`。MCP 复用 Backend 镜像运行。Modeling 不在本发布包内；Solver 为可选的独立部署单元，不随默认安装启动。

服务镜像只安装生产依赖。源码测试的依赖安装和运行命令见仓库根 README。

## 1. 流程概览

```text
源码构建机
  └─ build.sh：构建镜像、生成 manifest 和 checksums、打包
       └─ onto-agent-<version>-linux-<arch>.tar.gz
            └─ 目标机解压并配置 backend/.env
                 └─ install.sh
                      ├─ 01-preflight：环境、架构、端口、配置和校验和
                      ├─ 02-deploy：导入镜像、迁移、启动服务
                      └─ 03-verify：容器和 HTTP 健康检查
```

首次安装成功后，日常状态查看、复验、日志导出和升级均通过安装目录中的 `deploy/opsctl` 执行。

## 2. 前置依赖和版本要求

### 2.1 构建机

构建机应满足：

| 项目 | 要求 |
| --- | --- |
| 操作系统 | Linux，或能够构建目标 Linux 镜像的环境 |
| Docker Engine | 20.10 及以上，Docker daemon 可用 |
| Docker Buildx | 推荐；跨架构构建时必须正确配置。缺失时脚本回退到 `docker build` |
| Docker Compose | Compose v2 可执行文件；构建时会复制到发布包中 |
| Bash | 3.2 及以上 |
| Git | 必需，用于获取运行时契约锁定的 JiuwenSwarm 提交 |
| Python | Python 3，构建 JiuwenBox 运行时校验值时使用 |
| 其他命令 | `curl`、`sha256sum`、`flock`、`tar`、`gzip`、`sed`、`find`、`xargs` |
| 网络 | 能访问源码依赖和容器镜像源；JiuwenSwarm 按固定 commit 获取 |
| 源码 | 仓库中的 `LICENSE`、`NOTICE`、`auth-server/` 必须存在且有效 |

构建目标必须与部署主机匹配：

| 构建参数 | 输出架构 | 适用场景 |
| --- | --- | --- |
| `--arch amd --cpu-level v2` | `amd64-v2` | 默认；CPU 需支持 `cx16`、`lahf_lm`、`popcnt`、`pni`、`ssse3`、`sse4_1`、`sse4_2` |
| `--arch amd --cpu-level v1` | `amd64-v1` | 较老的 x86_64 CPU，兼容性更高 |
| `--arch arm` | `arm64` | ARMv8-A / aarch64 主机；`--cpu-level` 不改变输出档位 |

### 2.2 部署目标机

| 项目 | 最低要求 |
| --- | --- |
| 操作系统 | Linux |
| Bash | 3.2 |
| Docker Engine | 20.10，Docker daemon 正常且当前用户有权限访问 |
| CPU | 与发布包的 `release_arch`、`cpu_profile` 匹配 |
| 必需命令 | `curl`、`sha256sum`、`flock`、`tar`、`gzip` |
| 空闲端口 | Backend、MCP、Frontend 三个宿主端口不得重复或被其他进程占用 |
| 容器能力 | 必须允许 JiuwenBox 使用发布 Compose 中声明的 cgroup、capability 和 security 配置 |

目标机不需要安装 Python，也不需要预装 Docker Compose；发布包内含构建时打包的 Compose 可执行文件和运维运行时镜像。

脚本不强制固定 CPU 核数、内存或磁盘下限。容量应根据并发量、模型上下文、知识包大小和数据保留周期评估；生产环境应预留镜像、运行数据、日志、升级备份和回滚材料所需空间。

## 3. 从源码构建发布包

以下命令从 Consumer 目录执行。请将占位符替换为实际路径和版本号：

```bash
cd "<agent-solution-repo>/common/knowledge-scaffold/consumer"

bash ./build.sh \
  --version <version> \
  --arch amd \
  --cpu-level v2
```

参数说明：

| 参数 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `--version <version>` | 是 | 无 | 发布版本，同时用于镜像标签和包名 |
| `--arch amd\|arm` | 否 | 按构建机架构推断 | `amd` 生成 amd64 包，`arm` 生成 arm64 包 |
| `--cpu-level v1\|v2` | 否 | `v2` | 仅影响 amd64 包；旧 CPU 选择 `v1` |

构建产物位于 `consumer/dist/`：

```text
amd64: onto-agent-<version>-linux-amd64-v1.tar.gz
       onto-agent-<version>-linux-amd64-v2.tar.gz
arm64: onto-agent-<version>-linux-arm64.tar.gz
```

构建脚本完成以下工作：

- 构建并导出 Backend、Frontend、auth-server、JiuwenBox 和 `opsctl-runtime` 镜像；
- 固化随包 Compose、部署脚本和配置模板；
- 生成 `deploy/manifest.json`、`VERSION` 和 `checksums.txt`；
- 将 `LICENSE`、`NOTICE` 一并打入发布包；
- 在任一必需文件、镜像构建或打包步骤失败时立即终止。

构建完成后，可在传输前检查包结构：

```bash
tar -tzf "dist/onto-agent-<version>-linux-<arch>.tar.gz" | head
```

不要修改发布包内的镜像归档、manifest 或 checksums；目标机预检会验证完整性。

## 4. 配置说明

### 4.1 创建配置文件

在解压后的 `onto-agent/` 目录中执行：

```bash
cp backend/.env.example backend/.env
chmod 600 backend/.env
```

编辑 `backend/.env`。不要把真实密码、Token、API Key 或内部地址提交到 Git，也不要在工单或日志中粘贴其明文。

### 4.2 安装必需配置

| 配置项 | 必填 | 默认值 | 规则与用途 |
| --- | --- | --- | --- |
| `AUTH_SERVER_URL` | 是，模板已提供 | `http://auth-server:5056` | Backend 访问随包 auth-server 的容器内地址；默认部署通常无需修改 |
| `AUTH_BOOTSTRAP_ADMIN_PASSWORD` | 首次安装必填 | 空 | 首次创建管理员 `admin` 时使用；已有 `.onto-auth/users.json` 后可清空。长度 8～128，不能包含用户名或首尾空白，且至少包含小写、大写、数字、特殊字符中的 3 类 |
| `AUTH_SERVER_ADMIN_TOKEN` | 无需手工填写 | 空，安装时自动生成 | auth-server 管理令牌；手工配置时至少 16 个字符，并与管理员密码、MCP 密钥相互独立 |
| `MCP_TOKEN_SECRET` | 无需手工填写 | 空，安装时自动生成 | MCP Token 签名密钥；手工配置时至少 32 个字符，并与其他密钥相互独立 |

安装脚本会将自动生成的密钥写回 `backend/.env`，不会在终端打印明文。若已填写但长度不足或与其他密钥复用，预检会阻止部署。

### 4.3 端口和存储

| 配置项 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `BACKEND_PORT` | 否 | `5055` | Backend 宿主端口 |
| `MCP_SERVER_PORT` | 否 | `7488` | MCP 宿主端口；容器内端口固定为 7488 |
| `FRONTEND_PORT` | 否 | `8888` | Frontend 宿主端口 |
| `FRONTEND_TLS_ENABLED` | 否 | `false` | 是否启用 Frontend HTTPS；启用后按 `FRONTEND_HTTPS_PORT` 发布 HTTPS 端口 |
| `FRONTEND_HTTPS_PORT` | 否 | `443` | Frontend HTTPS 宿主端口 |
| `FRONTEND_TLS_CERT_FILE` | 否 | `server.crt` | `deploy/tls/` 中的证书文件名 |
| `FRONTEND_TLS_KEY_FILE` | 否 | `server.key` | `deploy/tls/` 中的私钥文件名 |
| `FRONTEND_HTTP_REDIRECT_TO_HTTPS` | 否 | `false` | 启用 HTTPS 后是否将 HTTP 308 重定向到 HTTPS |
| `FRONTEND_X_FRAME_OPTIONS_ENABLED` / `_VALUE` | 否 | `false` / `DENY` | 设置 `X-Frame-Options`；值支持 `DENY`、`SAMEORIGIN` |
| `FRONTEND_X_XSS_PROTECTION_ENABLED` / `_VALUE` | 否 | `false` / `1; mode=block` | 设置 `X-XSS-Protection`；值支持 `0`、`1; mode=block` |
| `FRONTEND_HSTS_ENABLED` / `FRONTEND_HSTS_MAX_AGE` | 否 | `false` / `16070400` | 设置 HTTPS 专用的 `Strict-Transport-Security`；仅允许在 HTTPS 模式开启 |
| `STORAGE_MODE` | 否 | `bind` | 业务数据存储模式：`bind` 用安装目录下的绑定挂载，`volume` 用 Docker 命名卷 |

端口既可提前写入 `backend/.env`，也可在首次安装命令前通过环境变量指定。`install.sh` 会把命令环境中的端口持久化到 `backend/.env`。

### 4.3.1 Frontend HTTPS 与安全响应头

默认部署只提供 HTTP，配置保持 `FRONTEND_TLS_ENABLED=false` 即可沿用现有访问方式。启用 HTTPS 时，先在安装目录创建并放置证书。首次安装时，安装目录就是解压后的发布包根目录：

```text
onto-agent/
└── deploy/
    └── tls/
        ├── server.crt
        └── server.key
```

然后在 `backend/.env` 设置 `FRONTEND_TLS_ENABLED=true`，按需修改 `FRONTEND_HTTPS_PORT`、证书文件名，并执行预检和安装。已有部署使用新发布包升级时，先把证书放到**现有安装目录**的 `deploy/tls/`，再修改现有 `backend/.env`，最后从现有安装目录执行 `./deploy/opsctl upgrade --package <新发布包>`；升级预检会读取现有配置和证书。仅在已安装的新版本中修改配置时，执行 `bash deploy/restart.sh`。证书和私钥不写入源码、镜像或发布包。替换证书时覆盖安装目录 `deploy/tls/` 中的对应文件，设置私钥权限为 `600`，再执行重启。

`FRONTEND_HTTP_REDIRECT_TO_HTTPS=true` 时，HTTP 请求返回 308 并跳转到 HTTPS；保持 `false` 时 HTTP 和 HTTPS 可同时访问。`FRONTEND_HSTS_ENABLED=true` 只能与 HTTPS 同时使用，预检会拒绝 HTTP 模式下的 HSTS 配置。

三个安全响应头分别独立控制，默认关闭。`X-Frame-Options: DENY` 禁止页面被任何 iframe 嵌入；需要同源 iframe 时使用 `SAMEORIGIN`。当前不提供跨域来源白名单。`X-XSS-Protection` 支持 `0` 和 `1; mode=block`。HSTS 的 `FRONTEND_HSTS_MAX_AGE` 为正整数秒数，并且只在 HTTPS 响应中返回。

存储模式只在首次部署时选择，随后被持久化：

```bash
STORAGE_MODE=volume ./deploy/deploy.sh
```

安装之后不要再改这个变量。部署会比对持久化的模式，不一致时直接阻止；切换模式必须走 6.5 的 `migrate_storage.sh`。

### 4.4 常用可选配置

| 配置项 | 必填 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `AUTH_ENABLE_REGISTRATION` | 否 | `true` | 是否允许用户自助注册；关闭时设为 `false` |
| `AUTH_USER_MAX_COUNT` | 否 | `0` | 0 不限制用户总数；正整数限制管理员建号和自助注册；负数或非法值使预检失败 |
| `AUTH_SERVER_AUDIENCE` | 否 | `knowledge-scaffold` | JWT audience |
| `AUTH_SERVER_ISSUER` | 否 | 空，回退到 `AUTH_SERVER_URL` | 自定义 issuer 时必须是合法 HTTP(S) URL，并与 auth-server 一致 |
| `MCP_PUBLIC_BASE_URL` | 否 | 安装时自动生成 | 对外展示的 MCP 基础地址；缺失时按宿主机 IPv4 和 `MCP_SERVER_PORT` 生成 HTTPS 地址。该值用于界面展示，手工配置后不会被覆盖 |
| `LLM_BASE_URL` | 基础部署否，问答能力需要 | 空 | 主模型服务地址，也可在部署后通过系统设置配置 |
| `LLM_MODEL` | 基础部署否，问答能力需要 | 空 | 主模型名称，也可在系统设置配置 |
| `LLM_API_KEY` | 取决于模型服务 | 空 | 模型服务凭据；优先通过受控配置入口保存 |
| `LLM_TIMEOUT` | 否 | `600` 秒 | 单次模型调用超时 |
| `LLM_MAX_TOKENS` | 否 | `32768` | 主模型最大输出预算；应同时受模型真实能力约束 |
| `LLM_TEMPERATURE` | 否 | `0.7` | 主模型温度 |
| `AGENT_MAIN_LOOP_MAX_ITERATIONS` | 否 | `50` | 主 Agent 最大循环次数 |
| `AGENT_SUB_AGENT_MAX_ITERATIONS` | 否 | `20` | 子 Agent 最大循环次数 |
| `AGENT_PARALLEL_DEFAULT_MAX_WORKERS` | 否 | `10` | 默认并行工作线程数；资源紧张时可调低 |
| `LOG_LEVEL` | 否 | `INFO` | 日志级别 |

Task LLM 未设置时，其地址、模型和密钥回退到主 LLM。Graph、业务数据源、Web Search 等业务集成建议在部署成功后通过系统设置或对应管理界面配置，不属于基础安装前置条件。

## 5. 首次部署

### 5.1 解压发布包

```bash
mkdir -p "<install-parent>"
tar -xzf "<release-package>.tar.gz" -C "<install-parent>"
cd "<install-parent>/onto-agent"
```

发布包固定解压出 `onto-agent/` 目录。不要直接在源码目录执行发布安装。

### 5.2 配置并预检

```bash
cp backend/.env.example backend/.env
chmod 600 backend/.env
# 首次安装只需要配置 AUTH_BOOTSTRAP_ADMIN_PASSWORD Admin登录密码即可

bash deploy/install.sh --preflight-only
```

预检包含：

- 发布包 manifest 和 checksums；
- Linux、Bash、Docker 版本与 daemon 状态；
- 主机架构和 amd64 CPU 指令集；
- 随包 Compose 和 `opsctl-runtime` 镜像；
- Backend、MCP、Frontend 端口合法性、唯一性和占用情况；
- auth、MCP、存储和已有数据源配置。

`AUTH_USER_MAX_COUNT` 未配置或为 `0` 时预检报告上限为 0；正整数报告实际值，负数及非法值会阻止部署。管理员用户管理页面默认每页 20 条，可选 10、20 或 50 条，并显示总数。

预检报告写入：

```text
.onto-runtime/opsctl/reports/<operation-id>/01-preflight/
```

### 5.3 执行安装和自动验收

使用默认端口和 bind 存储：

```bash
bash deploy/install.sh
```

使用自定义端口和 Docker volume：

```bash
BACKEND_PORT=<backend-port> \
MCP_SERVER_PORT=<mcp-port> \
FRONTEND_PORT=<frontend-port> \
bash deploy/install.sh
```

可选安装全局命令：

```bash
bash deploy/install.sh --install-global-opsctl
```

创建 `/usr/local/bin/opsctl` 需要 root 或 `sudo`。全局链接失败默认只产生警告；如希望失败时返回非零，追加 `--strict-optional`。不安装全局命令不影响部署，后续使用 `./deploy/opsctl` 即可。

`install.sh` 自动依次执行：

1. `01-preflight`：部署前检查；
2. `02-deploy`：导入镜像、准备数据、迁移并启动 5 个服务容器；
3. `03-verify`：检查容器状态以及 Backend `/health`、Backend `/ready`、MCP `/health` 和 Frontend 首页。

### 5.4 判断部署结果

```bash
./deploy/opsctl status
./deploy/opsctl verify
```

受管容器包括：

```text
onto-agent-auth-server
onto-agent-jiuwenbox
onto-agent-backend
onto-agent-mcp
onto-agent-frontend
```

`opsctl` 退出码：

| 退出码 | 状态 | 含义 |
| --- | --- | --- |
| `0` | PASS | 全部检查通过 |
| `10` | WARN | 操作完成，但存在需要确认的警告 |
| `20` | BLOCK | 前置条件或验收不通过，操作被阻断 |
| `30` | ERROR | 参数错误或工具执行异常 |

每次操作的报告位于：

```text
.onto-runtime/opsctl/reports/<operation-id>/
```

优先查看各阶段的 `summary.txt`、`result.json` 和 `logs/`，不要只根据容器是否存在判断部署成功。

基础部署通过后，通过 Frontend 登录管理员账号并配置 LLM、Workspace、知识包和业务数据源。业务配置完成后可执行合成问答验收：

```bash
./deploy/opsctl synthetic-chat
# 需要交互输入时：
./deploy/opsctl synthetic-chat --interactive
```

未配置业务模型时，合成问答可能返回 BLOCK，但不改变此前基础部署验收结论。

## 6. 升级和日常运维

### 6.1 升级

在当前安装目录执行，无需手工解压新包：

```bash
./deploy/opsctl upgrade --package "<new-release-package>.tar.gz"
```

升级流程会自动完成临时解压、预检、保护备份、文件覆盖、数据迁移、容器重建和升级后验收。升级报告仍写入当前安装目录的 `.onto-runtime/opsctl/reports/`。

#### 产品旧名退役带来的身份取值迁移

产品旧名 `meta-wise` 已退役。登录 JWT 的 audience 和 MCP token 的 issuer、audience 都由产品名构成，旧部署可能把旧值固化在持久化配置里，而 auth-server 只读环境变量，两端一旦不一致所有登录都会失败。因此迁移会自动改写下面两处：

| 位置 | 迁移内容 |
| --- | --- |
| `.onto-runtime/config/system_config.json` | `auth.auth_server_audience` 仍为 `meta-wise` 时改为 `knowledge-scaffold` |
| `backend/.env` | `AUTH_SERVER_AUDIENCE`、`MCP_TOKEN_ISSUER` 仍为 `meta-wise`，或 `MCP_TOKEN_AUDIENCE` 仍为 `meta-wise-mcp` 时，改为对应新值 |

只有仍等于旧默认值的取值会被改写。运维自定义的值和注释行一律不动，重复执行不产生额外变更。迁移在停止旧容器、完成保护备份之后、新容器读取配置之前执行，改写结果记录在系统配置迁移报告的 `system_config.audience_migrated` 和 `backend_env.identity_renamed` 字段中。

MCP token 的 issuer 和 audience 变更会使存量 MCP token 全部失效（默认有效期 30 天）。升级后需要在界面重新生成 MCP token，并同步更新外部客户端配置。MCP 的对外访问路径不变。

### 6.2 状态、复验和日志

```bash
./deploy/opsctl status
./deploy/opsctl status --format json
./deploy/opsctl verify
./deploy/opsctl logs export --since 2h
```

日志导出生成权限为 `0600` 的 ZIP，路径会打印到终端。日志可能包含运行上下文，分享前必须按安全流程检查和脱敏。

### 6.3 重启

修改需要重建容器才能生效的配置后执行：

```bash
./deploy/restart.sh
./deploy/opsctl verify
```

### 6.4 备份、恢复和回滚

备份前必须确认业务已停止写入：

```bash
./deploy/backup.sh --confirm-writes-stopped
```

备份目录下有三个产物，恢复和校验要求它们齐全：

| 文件 | 内容 |
| --- | --- |
| `storage-data.tar.gz` | `.onto-runtime` 与 `.onto-auth` 的数据归档 |
| `storage-manifest.json` | 归档清单：存储模式、逐文件摘要和目录树摘要 |
| `storage-checksums.sha256` | 上面两个文件的 SHA256；校验时要求恰好这两条 |

恢复会先校验备份并写入临时目标，验证通过后才切换：

```bash
./deploy/restore.sh <backup-dir> --target-mode bind
# 或
./deploy/restore.sh <backup-dir> --target-mode volume
```

回退上一成功版本：

```bash
./deploy/rollback.sh
```

`rollback.sh` 是 code-only 回滚：只回退代码和镜像，不自动恢复业务数据；数据恢复必须显式执行 `restore.sh`。

### 6.5 切换存储模式

先 dry-run，再正式迁移：

```bash
./deploy/migrate_storage.sh --to volume --dry-run
./deploy/migrate_storage.sh --to volume
```

反向迁移时把 `volume` 改为 `bind`。不要通过直接修改 `STORAGE_MODE` 绕过迁移。

## 7. 故障排查与 FAQ

先按现象定位，再查看对应阶段报告。通用采集命令：

```bash
./deploy/opsctl status
./deploy/opsctl verify
./deploy/opsctl logs export --since 2h
```

### 7.1 部署失败

| 现象 | 常见原因 | 处理方法 |
| --- | --- | --- |
| `01-preflight` 返回 BLOCK | 架构或 CPU 档位不匹配、Docker 版本过低、daemon 不可用、checksums 失败、端口占用、配置不合法 | 查看 `01-preflight/summary.txt` 和对应 `logs/`；按检查 ID 修复后重新运行 `bash deploy/install.sh --preflight-only` |
| 提示发布架构不匹配 | amd64/arm64 包选错 | 在目标机运行 `uname -m`，重新选择匹配的发布包 |
| amd64-v2 缺少 CPU flag，或容器出现 `Illegal instruction` | 目标 CPU 不支持 v2 指令集 | 使用 `--arch amd --cpu-level v1` 重新构建并部署 |
| 端口无效、重复或已占用 | 三个端口重复，或被其他进程/旧容器占用 | 选择 1～65535 范围内互不重复的空闲端口；确认旧容器归属后再处理，随后重跑预检 |
| auth/MCP 配置预检失败 | 管理令牌过短、MCP 密钥过短、密钥复用、管理员密码不符合策略 | 留空两个内部密钥让安装脚本生成；为管理员设置独立强密码；不要复制真实历史凭据作为测试值 |
| checksum 校验失败 | 包传输损坏或内容被修改 | 停止部署，从可信构建产物重新传输；不要手工修改包内文件后绕过校验 |
| `02-deploy` 失败或容器反复重启 | 镜像导入失败、数据迁移阻断、Docker 权限/cgroup/capability 不满足、配置错误 | 查看 `02-deploy/logs/DEPLOY-CORE.log`，再导出容器日志；修复根因后重试，升级失败且需恢复服务时按报告和备份执行回滚 |
| `03-verify` 返回 BLOCK | 容器未健康、Backend 未 ready、宿主端口不可达 | 运行 `opsctl status`，查看具体失败的 `VERIFY-*` 检查项，并按下方连通性部分继续定位 |

### 7.2 连通性问题

| 现象 | 检查 | 处理方法 |
| --- | --- | --- |
| Frontend 页面打不开 | `opsctl status` 中 Frontend 是否 healthy/running；`opsctl verify` 的 `VERIFY-FRONTEND`；宿主防火墙和反向代理 | 确认访问的是 `FRONTEND_PORT`；修复端口放行或代理转发；导出 Frontend 日志 |
| Frontend 可打开但接口报错 | `VERIFY-BACKEND`、`VERIFY-READY`，Backend 和 auth-server 健康状态 | 优先修复 Backend `/ready` 报告的依赖；检查 auth-server、JiuwenBox 和 Backend 日志 |
| MCP 本机健康检查失败 | `VERIFY-MCP`、MCP 容器端口映射、`MCP_SERVER_PORT` | 确认宿主端口映射到容器固定端口 7488；修改端口后执行 `restart.sh` 和 `opsctl verify` |
| 外部 MCP 客户端无法连接 | 本机 MCP 健康但公网 URL、TLS、网关或防火墙错误 | 设置经过批准且客户端可达的 `MCP_PUBLIC_BASE_URL`；公网必须使用 HTTPS；检查网关是否保留 MCP 路径和流式连接 |
| 无法登录管理员 | auth-server 容器状态、管理员账号是否已初始化、密码是否为当前密码 | `AUTH_BOOTSTRAP_ADMIN_PASSWORD` 只用于首次创建用户库；已有用户库时修改该变量不会重置密码。按账号安全或受控恢复流程处理 |
| 新增用户返回“用户数量已达上限: N” | `AUTH_USER_MAX_COUNT` 设置了正整数且当前用户数已满 | 按实际容量调整配置或删除不再需要的用户；错误中的 `N` 是当前配置上限 |
| 容器间可用但宿主不可达 | 宿主监听端口、防火墙、反向代理配置 | 先用 `opsctl verify` 验证本机回环地址，再逐层检查宿主防火墙和外部代理，避免直接暴露内部 auth-server 端口 |

### 7.3 性能和容量问题

| 现象 | 常见原因 | 处理方法 |
| --- | --- | --- |
| 问答响应慢或模型调用超时 | 模型服务延迟、上下文过大、输出预算过高、工具链迭代较多 | 检查模型服务延迟和 Backend 日志；按模型能力调整 `LLM_TIMEOUT`、`LLM_MAX_TOKENS` 和 Agent 迭代上限；避免无依据地持续增大超时 |
| 高并发时 CPU/内存持续偏高 | 并行 worker 过多、模型输出或工具结果过大 | 使用 `docker stats` 确认热点容器；适当降低 `AGENT_PARALLEL_DEFAULT_MAX_WORKERS` 和输出预算，或增加受控资源容量 |
| 容器被系统终止或频繁重启 | 内存压力、磁盘不足、Docker/cgroup 限制 | 检查 `docker inspect`、宿主系统事件、磁盘使用量和日志；释放非活动构建缓存或扩容。不要删除 active runtime/auth 数据目录或 volume |
| 磁盘增长过快 | 运行数据、日志、升级备份和镜像同时累积 | 分别检查 `.onto-runtime`、`.onto-auth`、`deploy/backups`、Frontend/Backend 日志和 Docker 镜像；按保留策略清理已确认不再需要的旧材料，清理前先验证备份 |
| volume 模式小文件 I/O 慢 | Docker 存储驱动或宿主磁盘性能不足 | 对比 bind/volume 性能并检查宿主磁盘；需要切换时使用 `migrate_storage.sh`，不得直接改配置指向新位置 |

### 7.4 FAQ

**目标机需要安装 Python 或 Docker Compose 吗？**

不需要。发布包自带构建时打包的 Compose v2 可执行文件和 `opsctl-runtime`。目标机仍必须安装并运行符合版本要求的 Docker Engine。

**不配置 LLM 能否完成安装？**

可以完成基础部署和健康验收，但不能完成实际问答。部署后通过系统设置配置模型，再运行 `synthetic-chat` 验收业务链路。

**必须安装全局 `opsctl` 吗？**

不必须。推荐始终可以从安装目录运行 `./deploy/opsctl`；全局链接只是便利入口。

**如何选择 amd64-v1 和 amd64-v2？**

现代 x86_64 CPU 优先选择默认的 v2；不确定或预检提示缺少指令集时选择 v1。预检不会允许不匹配的 v2 包继续部署。

**安装后可以直接修改 `STORAGE_MODE` 吗？**

不可以。存储模式和 active pointer 会持久化，必须使用 `migrate_storage.sh` 完成只读源备份、目标校验和切换。

**为什么 `synthetic-chat` 失败但基础部署显示成功？**

基础验收只验证服务和接口健康；合成问答还依赖 LLM、Workspace 和业务配置。先完成业务配置，再单独执行该命令。

**报告和日志在哪里？**

操作报告位于 `.onto-runtime/opsctl/reports/<operation-id>/`；日志导出包位于 `.onto-runtime/opsctl/log-bundles/`。分享前必须检查其中是否含敏感运行信息。

## CCE 部署入口

CCE 使用独立发布包和 Helm Chart。`build_cce_release.sh` 一键完成镜像构建、归档导出、元数据生成、组包校验及压缩，也支持复用已有镜像归档组包。使用方式见 [CCE 离线发布包构建指导](cce/docs/offline-package-build.md)，镜像上传见 [镜像上传与配置](cce/docs/import-images.md)。

包内 `deploy/install-cce.sh` 提供 `plan/preflight/install/upgrade/status/verify`，参数、已有 PVC/Secret 和升级快照配置要求见 [CCE 安装说明](cce/docs/install.md) 与 [升级和恢复](cce/docs/upgrade-and-recovery.md)。参数、结果及自动化调用约定见 [命令接口](cce/docs/command-interface.md)。CCE 部署实现的自动化测试位于 `cce/tests/`。
