# deploy - 一键部署脚本

本目录提供 DryRun 环境（前端 nginx + 后端 FastAPI）在 Linux 服务器上的一键部署能力，自动识别 x86 / arm64 架构，通过 `.env` 集中管理所有部署变量。

## 目录结构

```
deploy/
├── .env.example          # 环境变量模板（用户复制为 .env 编辑）
├── deploy.sh             # 一键部署脚本（build / start / stop / restart / status / logs）
└── README.md             # 本文件
```

## 前置条件

服务器已安装：
- `bash` 4+
- `docker` 20+（建议 24+）
- `git`（用于 clone 仓库）

架构支持：
- `x86_64`
- `aarch64` / `arm64`

## 快速开始

```bash
# 1. 克隆仓库到服务器
git clone <repo-url> mobilebank
cd mobilebank/dryrun/deploy

# 2. 复制环境变量模板，编辑填入实际值
cp .env.example .env
vi .env

# 3. 一键构建 + 启动
./deploy.sh all

# 4. 查看状态
./deploy.sh status
```

启动后访问：
- 前端：`http://<SERVER_IP>:<FRONTEND_PORT>`
- 后端健康检查：`http://<SERVER_IP>:<BACKEND_PORT>/health`

## 环境变量说明

编辑 `.env` 填入以下变量（`.env.example` 已有详细注释）：

### 服务器标识
| 变量 | 说明 | 示例 |
|---|---|---|
| `SERVER_IP` | 部署服务器的 IP（前端 nginx server_name、浏览器访问用） | `<SERVER_IP>` |

### 前端配置
| 变量 | 说明 | 示例 |
|---|---|---|
| `FRONTEND_PORT` | 前端容器对外端口（HTTP） | `8001` |
| `FRONTEND_HTML_HOST_PATH` | 宿主机前端 html 目录绝对路径 | `/path/to/project/community/finance/scenario/mobile-bank/dryrun/frontend/html` |
| `FRONTEND_IMAGE_NAME` | 前端镜像名（按当前架构构建） | `mobilebank_frontend` |
| `FRONTEND_IMAGE_TAG` | 前端镜像 tag | `v1` |
| `FRONTEND_CONTAINER_NAME` | 前端容器名（按当前架构构建） | `mobilebank_frontend` |

### 后端配置
| 变量 | 说明 | 示例 |
|---|---|---|
| `BACKEND_PORT` | 后端容器对外端口（同时是容器内监听端口） | `8000` |
| `BACKEND_IMAGE_NAME` | 后端镜像名（按当前架构构建） | `mobilebank_backend` |
| `BACKEND_IMAGE_TAG` | 后端镜像 tag | `v1` |
| `BACKEND_CONTAINER_NAME` | 后端容器名（按当前架构构建） | `mobilebank_backend` |

### Agent Studio 配置
| 变量 | 说明 | 示例 |
|---|---|---|
| `AGENT_BASE_URL` | Agent Studio 服务地址（后端转发目标） | `https://<AGENT_HOST>:<AGENT_PORT>/v1/0/agents/<agent_id>/conversations/` |
| `AGENT_TOKEN` | Agent Studio 调用 Token（从内部文档获取） | `__YOUR_API_KEY__...` |

### 前后端联调
| 变量 | 说明 | 示例 |
|---|---|---|
| `BACKEND_HOST` | 前端 nginx 反向代理指向的后端地址（前端容器从此地址访问后端容器）。**留空则 deploy.sh 自动探测 docker0 网桥网关** | 留空（自动探测）或 `<DOCKER_BRIDGE_GW>` 或 `SERVER_IP`（仅 `--network host` 模式） |

> **默认 docker bridge 网络下，`BACKEND_HOST` 必须是 docker0 网桥网关 IP（以本机 `ip -4 addr show docker0` 为准，自定义 `--bip` 或 bridge 网段时会变），不是 `SERVER_IP`**。原因：容器内回访宿主机公网 IP 通常因 hairpin NAT 未配置而超时（504 Gateway Time-out）。
>
> 留空时 `deploy.sh` 通过 `ip -4 addr show docker0` 自动探测网关 IP，跨环境通用。只有前端容器用 `--network host` 模式时才能用 `SERVER_IP`，此时需在 `.env` 显式填入。
>
> `BACKEND_PORT` 必须与后端实际暴露端口一致。

### 示例语音识别配置（可选）
| 变量 | 说明 | 示例 |
|---|---|---|
| `VOICE_APP_ID` | 示例语音识别应用 ID（从示例语音识别服务平台获取） | `abcdef12` |
| `VOICE_ACCESS_KEY_ID` | 示例语音识别 AccessKey ID | `xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx` |
| `VOICE_ACCESS_KEY_SECRET` | 示例语音识别 AccessKey Secret | `xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx` |
| `VOICE_HOST` | 示例语音识别 WebSocket 服务主机（不含 `wss://` 前缀和路径） | `example.internal` |

> **可选**：4 个变量全部非空时，`deploy.sh` 启动前端容器前会用 `sed` 把 `bank-frontend.js` 里的占位符替换为真实值，生成 `bank-frontend.js.generated` 单文件挂载覆盖到容器内（源文件不修改）。任一变量为空则跳过替换，前端语音识别功能不可用但其他功能正常。真实值勿提交到代码仓。

### 前端 Mock 数据覆盖（可选）
| 变量 | 说明 | 示例 |
|---|---|---|
| `LOCAL_DATA_HOST_PATH` | 仓库外的真实 `local-data.js` 文件绝对路径 | `__YOUR_CONFIG_PATH__/local-data.js` |

> **可选**：仓库里的 `frontend/html/local-data.js` 是示例数据（卡号 `1111...` / `示例银行A` / `客户A` 等）。若需用真实测试数据，按以下步骤操作：
>
> 1. 复制仓库里的 `dryrun/frontend/html/local-data.js` 到仓库外路径（如 `__YOUR_CONFIG_PATH__/local-data.js`）
> 2. 编辑该副本，把示例值替换为真实测试数据（卡号 / 银行名 / 客户姓名 / 手机号等）
> 3. 在 `.env` 里设置 `LOCAL_DATA_HOST_PATH=__YOUR_CONFIG_PATH__/local-data.js`
> 4. `./deploy.sh restart` 重启前端容器
>
> `deploy.sh` 启动时会单文件挂载覆盖容器内的 `local-data.js`，源文件不修改。留空则用仓库示例数据。**真实数据文件勿放入仓库**（仓库 `.gitignore` 默认不排除仓库外文件，但请确保复制出去的副本不在 git 跟踪目录内）。

## 脚本命令

```bash
./deploy.sh all        # 构建 + 启动（首次部署用）
./deploy.sh build      # 仅构建镜像
./deploy.sh start      # 仅启动容器（需先 build）
./deploy.sh stop       # 停止并删除容器
./deploy.sh restart    # 重启容器（不重新构建）
./deploy.sh rebuild    # 重新构建镜像并启动（改代码后用）
./deploy.sh status     # 查看容器状态
./deploy.sh logs       # 查看前后端日志
./deploy.sh logs f     # 仅前端日志（-f 跟随）
./deploy.sh logs b     # 仅后端日志（-f 跟随）
```

## 工作原理

### 架构识别

脚本通过 `uname -m` 自动识别架构并打印提示：
- `x86_64` → 按当前架构构建
- `aarch64` / `arm64` → 按当前架构构建

镜像名和容器名**不加架构后缀**，直接使用 `.env` 中配置的名称（如 `mobilebank_frontend:v1`）。如需在同一台机器上部署多架构版本，请自行在 `.env` 里区分镜像名。

### nginx 配置渲染

`dryrun/frontend/default.conf` 含占位符 `${SERVER_IP}` / `${BACKEND_HOST}` / `${BACKEND_PORT}`。启动前 `deploy.sh` 用 `.env` 的值 `sed` 替换生成 `deploy/default.conf.generated`，运行时挂载到容器 `/etc/nginx/conf.d/default.conf:ro`。改 IP/端口无需重打镜像。

### 前端 HTML 挂载

前端静态资源**运行时挂载**，不打进镜像：

```bash
docker run -v $FRONTEND_HTML_HOST_PATH:/usr/share/nginx/html:ro ...
```

修改 `dryrun/frontend/html/` 下文件后，无需重建镜像，`docker restart <frontend_container>` 即可生效。

### 后端环境变量注入

后端容器的 `AGENT_BASE_URL` / `AGENT_TOKEN` / `SERVICE_PORT` 通过 `docker run -e` 注入，与 `dryrun/backend/.env` 解耦。改 Agent 凭证只需改 `deploy/.env` 后 `./deploy.sh restart`。

## 常见问题

### 1. 前端访问 502 Bad Gateway

后端容器未启动或 `BACKEND_HOST` / `BACKEND_PORT` 配置错误。检查：
```bash
./deploy.sh status
curl http://$BACKEND_HOST:$BACKEND_PORT/health
```

### 2. 前端页面空白

`FRONTEND_HTML_HOST_PATH` 路径错误或目录为空。检查：
```bash
ls $FRONTEND_HTML_HOST_PATH/index.html
```

### 3. 后端容器启动后立即退出

查看日志：
```bash
./deploy.sh logs b
```

常见原因：`AGENT_BASE_URL` 格式错误（必须以 `/` 结尾）或 `BACKEND_PORT` 被占用。

### 4. 架构不匹配

若服务器是 arm64 但之前在 x86 机器上构建过镜像，需在目标服务器重新执行 `./deploy.sh build`。脚本按当前机器架构打标签，不会覆盖其他架构的镜像。

### 5. 后端镜像构建失败：`can't start new thread` / `getaddrinfo() thread failed to start`

Docker 18.09 等老版本默认 seccomp 拦截了新 glibc 的 `clone3` 系统调用，导致 pip 的 rich 进度条 / Python `getaddrinfo` 起线程失败。

- pip install 失败：Dockerfile 已加 `ENV PIP_PROGRESS_BAR=off` 禁用 rich 进度条，无需额外处理。
- 若运行时 `requests` 调用仍报 `getaddrinfo() thread failed to start`，给后端容器加 `--security-opt seccomp=unconfined`（需手动改 `deploy.sh` 的 `start_backend` 函数）。

### 6. 前端 `/api/*` 返回 504 Gateway Time-out

容器内回访宿主机公网 IP 不通（hairpin NAT 未配置）。`.env` 里 `BACKEND_HOST` 留空让 `deploy.sh` 自动探测 docker0 网桥网关，或显式填入网关 IP（可用 `ip -4 addr show docker0` 查询）。改后 `./deploy.sh restart`。

### 7. 后端 `/query` 返回 502 `{"detail":"Agent 服务调用失败"}`

`backend/main.py` 已修复 except 顺序 bug（`json.JSONDecodeError` 优先于 `RequestException`）。若仍 502，从后端容器内 curl Agent URL 看实际响应：
```bash
docker exec mobilebank_backend_arm64 curl -sSi -X POST \
  -H "Authorization: Bearer $AGENT_TOKEN" -H "stream: false" \
  -H "Content-Type: application/json" \
  "$AGENT_BASE_URL test-conv-001?version=latest&type=controller" \
  -d '{"inputs":{"query":"你好"}}'
```
常见原因：Agent URL/token 错误、agent_id 不存在、app_id 路径段错误（部分实例是 `/v1/V1/` 而非 `/v1/0/`）。

## 清理卸载

```bash
./deploy.sh stop                  # 停止并删除容器
docker rmi mobilebank_frontend:v1 mobilebank_backend:v1   # 删除镜像
rm -f .env default.conf.generated  # 删除本地配置
```
