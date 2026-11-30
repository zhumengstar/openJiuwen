# Hub 分发与协作配置

## 概述

本文档描述 DeepAnalyze Hub 的分发、认证、Worker 管理与部署相关的配置。
所有配置通过环境变量传入，源代码定义于 [`src/core/config.ts`](src/core/config.ts)，
少数变量（`HUB_DATA_KEY`、`HUB_EXTERNAL_URL`）由使用方模块直接从 `process.env` 读取。

> 基础变量（`PORT`、`PG_*`、`JWT_SECRET`、`JWT_EXPIRY`、`WORKER_TOKEN_EXPIRY`）参见 [`.env.example`](.env.example)。
> 本文档仅覆盖 Phase A–F 引入的分发相关变量。

---

## 必需环境变量

### JWT / RS256 签名（Phase A）

Hub 默认签发 RS256 JWT。公钥用于 JWKS `/api/v1/auth/jwks.json`，私钥用于签名。

| 变量 | 说明 | 默认值 | 示例 |
|------|------|--------|------|
| `HUB_JWT_PUBLIC_KEY_PATH` | RS256 公钥 PEM 文件路径。未设置则 RS256 禁用。 | `""` | `/etc/hub/keys/pub.pem` |
| `HUB_JWT_PRIVATE_KEY_PATH` | RS256 私钥 PEM 文件路径。未设置则 RS256 禁用。 | `""` | `/etc/hub/keys/priv.pem` |
| `HUB_JWT_KEY_ID` | JWT `kid` header / JWKS 中的 key id | `hub-rs256-v1` | `hub-rs256-v1` |
| `HUB_HS256_TRANSITION_UNTIL` | HS256 验证回退截止时间（ISO 日期）。空则禁用回退。 | `""` | `2026-08-15T00:00:00Z` |

### Worker 加入令牌（Phase B）

通过 `/api/v1/workers/join-tokens` 签发一次性 join_token，新 Worker 凭此注册。

| 变量 | 说明 | 默认值 | 示例 |
|------|------|--------|------|
| `HUB_JOIN_TOKEN_EXPIRY` | join_token 有效期（_duration string_） | `24h` | `48h` |
| `HUB_JOIN_TOKEN_MAX` | 同时有效的 join_token 上限 | `100` | `200` |

### SSH 部署参数（Phase B / F）

Hub 通过 SSH 推送镜像、启动/停止/重启 Worker 容器。以下为连接默认值。

| 变量 | 说明 | 默认值 | 示例 |
|------|------|--------|------|
| `HUB_SSH_DEFAULT_PORT` | SSH 默认端口（未在 DB 指定时使用） | `22` | `2222` |
| `HUB_SSH_TIMEOUT` | SSH 单次连接超时（毫秒） | `60000` | `30000` |

### 模型仓库（Phase D）

`/api/v1/models/*` 端点的内部模型存储。

| 变量 | 说明 | 默认值 | 示例 |
|------|------|--------|------|
| `HUB_MODEL_REPO_DIR` | 模型文件存储目录 | `./data/model-repo` | `/data/model-repo` |
| `HUB_MODEL_MAX_SIZE` | 单个模型文件大小上限（字节） | `5368709120` (5 GiB) | `10737418240` |

### Bundle / 镜像（Phase E）

`/api/v1/bundle/*` 与 `/api/v1/images/*` 端点的离线 bundle 与镜像 tar 存储。

| 变量 | 说明 | 默认值 | 示例 |
|------|------|--------|------|
| `HUB_BUNDLE_IMAGES_DIR` | 镜像 tar 文件存储目录 | `./data/bundle/images` | `/data/bundle/images` |
| `HUB_BUNDLE_DIR` | 离线 bundle 元数据/manifests 根目录 | `./data/bundle` | `/data/bundle` |

### 部署 / 加密（Phase F）

| 变量 | 说明 | 默认值 | 示例 |
|------|------|--------|------|
| `HUB_EXTERNAL_URL` | DA Worker 反向访问 Hub 的基础 URL（用于 `curl` 拉取镜像） | `http://localhost:22000` | `https://hub.corp.com:22000` |
| `HUB_DATA_KEY` | SSH 私钥 AES-256-GCM 加密主密钥（≥32 字符）。未设置则回退到 `JWT_SECRET`。 | _回退到 `JWT_SECRET`_ | `<random-32-char-string>` |

> **安全提示**：生产环境必须显式设置 `HUB_DATA_KEY` 为独立的高熵随机字符串，
> 不要复用 `JWT_SECRET`。参见 [`src/core/crypto.ts`](src/core/crypto.ts)。

---

## 生成 RSA Keypair

```bash
# 生成 2048 位 RSA 私钥
openssl genpkey -algorithm RSA -out priv.pem -pkeyopt rsa_keygen_bits:2048

# 导出对应公钥
openssl rsa -pubout -in priv.pem -out pub.pem
```

将 `priv.pem` 与 `pub.pem` 路径分别配置到 `HUB_JWT_PRIVATE_KEY_PATH` 与 `HUB_JWT_PUBLIC_KEY_PATH`。
生产环境妥善保管 `priv.pem`（文件权限 `600`，避免入库）。

---

## HS256 → RS256 过渡

升级后 Hub 默认签发 RS256 token。**已经存在的 HS256 token** 在 `HUB_HS256_TRANSITION_UNTIL`
指定的时间之前仍可被验证（向后兼容窗口）。

- 推荐过渡期 **30 天**（在升级当日加 30 天作为截止）。
- 截止时间到达后，HS256 验证分支自动失效，仅 RS256 被接受。
- 过渡期结束后，可将 `HUB_HS256_TRANSITION_UNTIL` 置空并删除遗留 HS256 配置。

示例：

```bash
# 升级日（今天）+ 30 天
HUB_HS256_TRANSITION_UNTIL=2026-08-02T00:00:00Z
```

---

## SSH 部署流程

Worker 的部署/升级/停止/重启/回滚由 Hub 通过 SSH 远程执行。
端点定义于 [`src/server/routes/workers.ts`](src/server/routes/workers.ts)，
核心编排逻辑在 [`src/domain/worker-deployment.ts`](src/domain/worker-deployment.ts)。

1. **上传镜像**：管理员通过 `/api/v1/models/upload` 上传，或直接将 tar 文件放入 `HUB_BUNDLE_IMAGES_DIR`。
2. **发起部署**：调用 `/api/v1/workers/:id/deploy`（可先 `dry_run: true` 预览命令）。
3. **Hub 远程执行**：Hub SSH 到目标机，依次执行
   - `curl <HUB_EXTERNAL_URL>/api/v1/images/:tag/stream | docker load`
   - `docker run -d --name da-<workerId> -p <port>:21000 ...`
4. **健康检查**：容器启动后 Hub 轮询 `http://<host>:<port>/healthz`，通过后标记部署成功。
5. **失败回滚**：任意步骤失败时自动回滚到 `previous_image_tag`，并在 `deploy_jobs` 表记录详细日志。
6. **状态查询**：通过 `/api/v1/workers/:id/deploy/status` 查看部署日志与结果。

SSH 私钥在 Hub 数据库中以 **AES-256-GCM 密文** 存储（`ssh_key_encrypted` 列），
加密主密钥来自 `HUB_DATA_KEY`（或回退到 `JWT_SECRET`）。

---

## Hub 镜像构建

Hub 通过 [`Dockerfile.prod`](Dockerfile.prod) 构建生产镜像，产物 tag 为 `deepanalyze/hub:<version>`。
该镜像是 da-packer `--includeHub` 流程的前置依赖 —— da-packer 的 `docker pull deepanalyze/hub:<tag>`
需要镜像真实存在。

### 镜像特性

- **3 阶段构建**（frontend-builder → backend-builder → runtime），与 DA 的 Dockerfile.prod 对称
- **运行镜像不含 TypeScript 源码**：后端走 `tsc` 编译到 `dist/`，前端走 `vite build` 到 `frontend/dist/`
- **多架构**：linux/amd64 + linux/arm64（bcrypt 是唯一原生模块，buildx 自动按架构重编）
- **仅 curl 作为系统依赖**：Hub 是纯 JS 服务，无 Python / docling / whisper / playwright

### 本地构建验证

```bash
# 标准构建
docker build -f Dockerfile.prod -t deepanalyze/hub:dev .

# 验证：启动 + 健康检查
docker run --rm -p 22000:22000 \
  -e JWT_SECRET=$(openssl rand -hex 32) \
  -e JWT_REFRESH_SECRET=$(openssl rand -hex 32) \
  -e PG_HOST=postgres -e PG_PASSWORD=... \
  deepanalyze/hub:dev
curl -sf http://localhost:22000/api/health   # {"status":"ok",...}

# 验证：源码未泄露
docker run --rm --entrypoint ls deepanalyze/hub:dev /app
# 应看到 dist/、frontend/dist/、node_modules/、package.json —— 但无 src/
```

### 中国镜像 / 企业代理环境构建

`Dockerfile.prod` 支持与 DA 相同的 build args（已裁掉 Python/HF 相关）：

```bash
docker build \
  --build-arg NPM_REGISTRY=https://repo.huaweicloud.com/repository/npm/ \
  --build-arg APT_MIRROR=mirrors.tuna.tsinghua.edu.cn \
  --build-arg NODE_TLS_REJECT_UNAUTHORIZED=0 \
  -f Dockerfile.prod -t deepanalyze/hub:dev .
```

### 多架构手动推送

需要 Docker Hub 写权限 + buildx：

```bash
docker login
docker buildx build \
  --platform linux/amd64,linux/arm64 \
  -t deepanalyze/hub:v0.9.9 \
  -t deepanalyze/hub:latest \
  -f Dockerfile.prod --push .
```

### CI 自动构建（推荐）

[`.github/workflows/release.yml`](.github/workflows/release.yml) 在以下触发条件下构建：

- **推 `v*` tag**：自动构建多架构镜像，按 tag 命名
- **`workflow_dispatch`**：手动触发，用于发布前验证 Dockerfile

推送由两个条件**同时**满足才开启：

1. 仓库 variable `ENABLE_DOCKER_PUSH=true`（opt-in，避免 fork 误推）
2. secrets `DOCKERHUB_USERNAME` / `DOCKERHUB_TOKEN` 已配置（`docker/login-action`
   使用 `continue-on-error`，未配置时 login 失败但 build 仍以 `push:false` 验证
   Dockerfile 可用 —— fork 与未配置的仓库 CI 不会变红）

**官方 deepanalyze 仓库**：在仓库设置里配置一次 `ENABLE_DOCKER_PUSH=true` 与
`DOCKERHUB_USERNAME` / `DOCKERHUB_TOKEN` secret，之后每次发版打 tag 自动发布。

### 与 da-packer 的关系

| 场景 | 镜像来源 |
|------|----------|
| 在线企业部署 | `docker pull deepanalyze/hub:<tag>` ← Docker Hub（CI 自动推送） |
| 离线 bundle | da-packer 在外网开发机执行 `docker pull` 后 `docker save` 打入 bundle |
| 内网无外出口 | 先在内网构建 `docker build -f Dockerfile.prod -t deepanalyze/hub:<tag> .`，再 `da-packer build --skip-images` 或手工打包 |

da-packer 代码本身零改动 —— 它假设镜像可拉取，本仓库的 Dockerfile + release.yml
让该假设成立。

---

## da-packer — 离线部署打包工具

[`scripts/da-packer/`](scripts/da-packer/) 是独立 CLI，用于构建 DeepAnalyze 离线一体化部署包。
不依赖 Hub/DA 后端运行，可在外网开发机独立使用（仅打包阶段需要 Docker 拉取镜像）。

### 使用

```bash
cd scripts/da-packer
bun install

# 构建完整 bundle（DA + Hub + 模型 + Skill）
DA_REPO_PATH=/path/to/DeepAnalyze \
bun run bin/da-packer.ts build \
  --da-version v0.9.0 \
  --hub-version v0.9.0 \
  --models bge-m3,whisper-tiny,whisper-base,docling \
  --skills enterprise-essentials \
  --output da-bundle-v0.9.0.tar.gz \
  --source hf_mirror \
  --platform linux/amd64,linux/arm64

# 查看已构建的包
bun run bin/da-packer.ts list

# 验证 bundle 完整性（对比 sidecar `.sha256` 文件）
bun run bin/da-packer.ts verify da-bundle-v0.9.0.tar.gz

# 查看内容
bun run bin/da-packer.ts info da-bundle-v0.9.0.tar.gz
```

### Bundle 结构

```
da-bundle-v0.9.0/
├── bundle-manifest.json   # 内容清单（checksumSha256 字段为空，以 sidecar 为准）
├── README.md              # 中文部署文档
├── install-hub.sh         # 一键安装脚本
├── docker-compose.yml     # Hub 部署 compose
├── images/                # 所有 Docker 镜像 tar
├── models/                # 模型权重
├── skills/                # Skill 包
├── config/                # 默认配置
└── scripts/               # health-check / backup / restore
```

Bundle 同目录下还会生成 `da-bundle-v0.9.0.tar.gz.sha256`（sidecar 文件，`sha256sum` 格式），
用于离线完整性校验。`install-hub.sh` 在目标机执行 `sha256sum -c` 完成自检。

### 部署到企业内网

```bash
# 1. 拷贝 bundle + sidecar 到目标机器
scp da-bundle-v0.9.0.tar.gz da-bundle-v0.9.0.tar.gz.sha256 target-host:/opt/

# 2. 解压 + 安装
ssh target-host
cd /opt/
sha256sum -c da-bundle-v0.9.0.tar.gz.sha256   # 校验完整性
tar xzf da-bundle-v0.9.0.tar.gz
cd da-bundle-v0.9.0/
sudo ./install-hub.sh \
  --data-dir /opt/hub/data \
  --port 22000 \
  --external-url https://hub.corp.internal:22000

# 3. 浏览器访问 https://hub.corp.internal:22000/setup
```

---

## 完整环境变量示例

参见 [`.env.example`](.env.example) —— 该文件按 Phase 分组列出了所有变量与默认值，
可直接复制为 `.env` 进行修改。

---

## License

Apache License 2.0 — see [LICENSE](LICENSE) and [NOTICE](NOTICE) for details.

## Contributors

- **唐承文 (leotangcw)** <tangchengwen@163.com> — Project creator & maintainer
- **Claude Code** — AI-assisted development (Anthropic Claude Opus 4.6)
