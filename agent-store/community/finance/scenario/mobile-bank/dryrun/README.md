# dryrun - DryRun 演示环境

| 中文名称 | 手机银行可运行样板     |
| ---- | ----------------- |
| 英文名称 | mobile-bank-dryrun |

本目录是 openJiuwen 智能体平台手机银行场景的 **DryRun 演示环境**，包含可导入的多智能体资产、后端代理服务与前端静态页面，用于端到端联调与功能验证。

## 基本功能

- 可导入的 mobile-bank v1.0/v2.0 多智能体 `.jsonl` 资产
- FastAPI 后端代理 `/query` 转发至 agent-studio；nginx 静态前端（登录/聊天/转账等）
- Docker 一键部署（`deploy/deploy.sh`），支持 Mock 业务报文与可选示例语音识别

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 手机银行 Agent 研发/测试人员 |
| 典型触发 | 部署 DryRun 后访问前端发起对话，或导入 `agent/` 资产到 agent-studio |
| 金融子域 | 手机银行（[`../`](../) `mobile-bank`） |
| 输入 | 用户 query、conversation_id、Agent Studio 凭证 |
| 输出 | Agent 对话响应、联调日志 |


## 架构概览

```
前端 / CLI  →  后端 / Agent  →  Skill / MCP / 外部服务
```


## 快速开始

```bash
# 进入本目录后按 .env.example / 脚本说明配置并启动
```

## 目录说明
```
dryrun/
├── agent/                 # DryRun 版本的多智能体资产（.jsonl）
│   ├── mobile-bank-1.0/   # v1.0 DryRun 资产
│   └── mobile-bank-2.0/   # v2.0 DryRun 资产
├── backend/               # FastAPI 后端，代理转发 /query 到 agent-studio
│   ├── main.py            # 后端入口（/health、/query）
│   ├── .env.example       # 后端本地调试环境变量模板
│   ├── requirements.txt   # Python 依赖
│   ├── agent-response.js  # Agent 响应处理脚本
│   ├── Dockerfile         # 后端容器镜像构建
│   └── frontend/          # 后端内嵌的备用前端（与顶层 frontend/ 同源）
├── frontend/              # nginx 静态前端
│   ├── html/              # 前端静态资源（index.html、config.js、local-data.js 等）
│   ├── default.conf       # nginx 配置模板（含 ${VAR} 占位符，部署时由 deploy.sh 替换）
│   ├── default.conf.v2    # nginx 备用配置（旧版本，未变量化）
│   └── Dockerfile         # 前端容器镜像构建
├── deploy/                # 一键部署脚本（Linux 服务器）
│   ├── .env.example       # 部署环境变量模板（服务器 IP、端口、Agent 凭证等）
│   ├── deploy.sh          # 部署脚本（build/start/stop/restart/status/logs）
│   └── README.md          # 部署使用说明
├── scan-report.md         # 4.2 手动 grep 扫描报告（敏感信息分类判定）
├── .gitignore             # 代码仓忽略规则
└── README.md
```

## 子模块说明

### agent/ - DryRun 智能体资产

存放 DryRun 版本的 `.jsonl` 资产

| 子目录 | 包含资产 |
|---|---|
| `mobile-bank-1.0/` | `Multi-agent_手机银行-Agent-智能助理管家_DryRun版本.jsonl`（24 资源）<br>`workflow_手机银行转账汇款-主流_DryRun版本.jsonl`（16 资源） |
| `mobile-bank-2.0/` | `Multi-agent_手机银行-Agent-智能助理管家_意图2_0版本_DryRun版本.jsonl`（26 资源） |

### backend/ - 后端代理服务

FastAPI 实现的轻量代理，将前端 `/query` 请求转发到 agent-studio 的 Agent 对话接口。

- **接口**：
  - `GET /health` — 健康检查，返回服务状态与配置（不泄漏 Token）
  - `POST /query` — 接收 `{query, conversation_id}`，转发到 agent-studio，返回 Agent 响应的 `messages[0].content`
- **配置**：通过环境变量注入 `AGENT_BASE_URL` / `AGENT_TOKEN` / `SERVICE_PORT`（见 `.env.example`）
- **依赖**：FastAPI、uvicorn、requests、pydantic（见 `requirements.txt`）

### frontend/ - 前端静态页面

基于 nginx 的静态前端，提供手机银行智能助手 UI。

- **核心文件**：
  - `html/index.html` — 登录页 + 聊天主界面
  - `html/config.js` — Agent 连接配置、Mock 开关
  - `html/local-data.js` — 业务报文 mock 数据（银行卡列表、收款人列表等，见下方说明）
  - `html/src/bank-frontend.js` — 前端主逻辑
  - `html/src/bank-backend.js` — 前端后端交互层
  - `html/src/style.css` — 样式
- **nginx 配置**：`default.conf`（HTTPS + 反向代理 `/api/` 到后端）、`default.conf.v2`（HTTP 备用）

#### `local-data.js` Mock 数据说明

`frontend/html/local-data.js` 与 `backend/frontend/html/local-data.js` 中的业务报文数据均为**示例数据**，已对以下字段脱敏：

| 字段 | 原始格式 | 示例数据格式 |
|---|---|---|
| 银行卡号（19 位） | 真实 BIN + 流水号 | `0000 **** **** 0000` + 3 位流水号 |
| 银行卡号（18 位） | 真实 BIN + 流水号 | `0000 **** **** 000` + 3 位流水号 |
| 银行名 | 真实银行 | `示例银行A` / `示例银行B` ... |
| 银行代码（bankCode / recBankNo / recSerialNum，12 位） | 真实 CNAPS 联行号 | `000000000001` ~ `000000000025` |
| 客户姓名 |真实姓名 | 保留经典占位 `客户A` / `客户B`，其余改为 `客户A` ~ `客户N` |
| 手机号 | 11 位虚构演示号（已打码） | `138****0001` ~ `138****0003` |

文件顶部已加注释提示。**运行真实联调时**，可将上述示例值替换为内部测试环境的真实数据。

##### 如何替换为真实数据

仓库里的 `local-data.js` 是示例数据，**不要直接编辑源文件**（会污染仓库、`git pull` 冲突、易误提交真实数据）。推荐用部署脚本的单文件覆盖挂载：

1. 复制仓库里的 `dryrun/frontend/html/local-data.js` 到**仓库外**路径（如 `__YOUR_CONFIG_PATH__/local-data.js`）
2. 编辑该副本，把示例值（卡号 / 银行名 / 客户姓名 / 手机号等）替换为真实测试数据
3. 在 `deploy/.env` 里设置 `LOCAL_DATA_HOST_PATH=__YOUR_CONFIG_PATH__/local-data.js`
4. 执行 `./deploy.sh restart` 重启前端容器

`deploy.sh` 启动时会单文件挂载覆盖容器内的 `local-data.js`，源文件保持示例值不修改。详见 [`deploy/README.md`](./deploy/README.md#前端-mock-数据覆盖可选)。

> **真实数据文件勿放入仓库**：确保复制出去的副本不在 git 跟踪目录内，且不要 `git add` 该副本。

#### 语音识别服务说明（示例，非强制）

前端 `html/src/bank-frontend.js` 中集成了**示例语音识别**（WebSocket 实时转写）作为**示例实现**，用于演示语音输入功能。**示例语音识别仅为参考，不是强制依赖**：

- 代码里 `VOICE_CONFIG` 块（`appId` / `accessKeyId` / `accessKeySecret` / `baseWsUrl`）已替换为占位符 `__YOUR_*__`，不含真实凭证
- 部署时若要启用示例语音，通过 `deploy/.env` 的 `VOICE_*` 变量注入凭证，`deploy.sh` 会自动替换占位符（见 [`deploy/README.md`](./deploy/README.md#示例语音识别配置可选)）
- **如需改用其他语音识别服务**（云端厂商或自研等），直接修改 `frontend/html/src/bank-frontend.js`：
  1. 替换 `VOICE_CONFIG` 为目标服务的配置块
  2. 替换 WebSocket 握手 / 鉴权 / 消息解析逻辑（搜索 `VOICE_CONFIG` / `示例语音识别 WebSocket` 关键字定位）
  3. 保留 `generateConversationId` / `log.recordLog` 等通用逻辑
  4. 若新服务也通过环境变量注入凭证，参考 `deploy.sh` 的 `render_bank_frontend_js` 函数扩展替换规则

> 语音识别是可选功能：不配置 `VOICE_*` 或不改用其他服务时，前端语音按钮不可用，但聊天、转账等其他功能不受影响。


## 服务器一键部署（Linux）

前后端通过 Docker 镜像在服务器上运行，部署脚本位于 [`deploy/`](./deploy/)，自动识别 x86 / arm64 架构。

### 前置条件

部署前请确认服务器满足以下条件，否则 `deploy.sh all` 会因拉取镜像失败或端口占用而中断。

#### 1. 操作系统与架构

- **操作系统**：Linux（CentOS 7+ / Ubuntu 18.04+ / 麒麟 / 统信 UOS 等主流发行版）
- **CPU 架构**：`x86_64` 或 `aarch64`（脚本通过 `uname -m` 自动识别，其他架构会报错退出）

```bash
uname -m          # 应输出 x86_64 或 aarch64
cat /etc/os-release
```

#### 2. Docker 已安装并运行

- **版本要求**：Docker Engine 20+（建议 24+）
- **daemon 运行**：`docker info` 能正常输出信息

```bash
docker --version           # 验证版本
systemctl status docker    # 确认 active (running)
docker info | head -20     # 验证 daemon 可达
```

未安装时按官方文档安装：
- CentOS：`yum install -y docker-ce`
- Ubuntu：`apt-get install -y docker.io`

#### 3. Docker 镜像源配置（关键）

构建前端镜像需拉取 `nginx:alpine`，构建后端镜像需拉取 `python:3.10`。**国内服务器若未配置镜像加速器，拉取 Docker Hub 镜像会超时失败**。

确认 `/etc/docker/daemon.json` 已配置镜像源：

```bash
cat /etc/docker/daemon.json
```

若文件不存在或为空，请自行添加可访问的镜像源到 `registry-mirrors` 字段，模板如下：

```json
{
  "registry-mirrors": [
    "<你的镜像源地址 1>",
    "<你的镜像源地址 2>"
  ]
}
```

> 镜像源地址请自行搜索可用的 Docker 镜像加速器，本仓库不提供具体地址。

配置后重启 Docker：

```bash
systemctl daemon-reload
systemctl restart docker
docker info | grep -A 5 "Registry Mirrors"   # 验证配置生效
```

验证镜像可拉取（部署前自检）：

```bash
docker pull nginx:alpine       # 前端基础镜像
docker pull python:3.10        # 后端基础镜像
```

#### 4. Python 3.10+ 与 pip（仅构建后端镜像时需要）

后端 Dockerfile 用 `pip install -r requirements.txt` 安装依赖，构建过程在容器内完成，宿主机**不强制**装 Python。但若需在宿主机直接跑 `main.py` 调试，需 Python 3.10+。

#### 5. 网络可达性

| 出站 | 用途 |
|---|---|
| 服务器 → Docker Hub / 镜像源 | 拉取 `nginx:alpine` / `python:3.10` 基础镜像 |
| 服务器 → PyPI（容器内）| 后端构建时 `pip install` fastapi/uvicorn/requests/pydantic |
| 服务器 → Agent Studio 服务地址 | 后端容器运行时转发 `/query` 请求到 `AGENT_BASE_URL` |

若服务器访问 PyPI 较慢，Dockerfile 已配置清华 PyPI 源（`-i https://pypi.tuna.tsinghua.edu.cn/simple`），无需额外处理。

#### 6. 端口可用性

部署端口（默认值见 `.env.example`）需未被占用且防火墙放行：

| 端口 | 默认值 | 用途 |
|---|---|---|
| `FRONTEND_PORT` | 8001 | 前端 nginx HTTP |
| `BACKEND_PORT` | 8000 | 后端 FastAPI |

自检：

```bash
ss -tlnp | grep -E ':8001|:8000'   # 应无输出
firewall-cmd --list-ports           # CentOS 确认放行
# 或 ufw status                     # Ubuntu
```

#### 7. 文件路径与权限

- 仓库克隆路径无特殊要求，但建议放在有写权限的普通用户目录下（如 `__YOUR_REPO_PATH__` 或 `/home/<user>/<repo>`）
- `FRONTEND_HTML_HOST_PATH` 指向的宿主机目录必须存在且可读（即仓库中 `dryrun/frontend/html/` 的绝对路径）
- `deploy.sh` 执行用户需在 `docker` 用户组内，或直接用 root

```bash
groups                       # 确认在 docker 组内，否则 sudo usermod -aG docker $USER
ls -d <仓库路径>/dryrun/frontend/html    # 确认 html 目录存在
```

#### 8. 前置自检脚本（一键验证）

将以下命令保存为 `preflight.sh` 或直接粘贴执行，可一次性验证上述 1-6 项：

```bash
echo "=== 架构 ===" && uname -m && \
echo "=== Docker ===" && docker --version && systemctl is-active docker && \
echo "=== 镜像源 ===" && docker info 2>/dev/null | grep -A 3 "Registry Mirrors" && \
echo "=== 端口 8001/8000 ===" && (ss -tlnp 2>/dev/null || netstat -tlnp) | grep -E ':8001|:8000' || echo "端口空闲" && \
echo "=== Docker 组 ===" && groups | grep -o docker || echo "需加 docker 组"
```

### 快速部署

支持两种方式将代码送达 Linux 服务器，任选其一。**方式一**适合服务器能直连 git 仓库；**方式二**适合服务器无外网、需通过 Windows 中转上传的场景。

#### 方式一：Linux 服务器直接 git clone（推荐）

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

#### 方式二：Windows 下载源码打包上传到 Linux

适合服务器无法直连 git 仓库、或需在 Windows 本地预览代码后再上传的场景。**注意换行符与权限问题**，按下方步骤处理。

**步骤 1：在 Windows 获取源码**

任选一种：
- `git clone <repo-url>` 到本地（需本机装 git）
- 从代码仓网页下载 zip 压缩包并解压

**步骤 2：在 Windows 打包成 tar**

推荐用 **PowerShell 自带 tar**（Windows 10 1803+ 内置），换行符保持原样：

```powershell
# 进入仓库父目录
cd D:\tmp
# 打包整个 mobilebank 目录（含 dryrun / testcase 等）
tar -cf mobilebank.tar mobilebank
```

> 也可用 7-Zip / WinRAR 打包成 `.zip`，Linux 端用 `unzip` 解压。但 **避免用 Windows 资源管理器右键"压缩到 zip"**，部分情况下会破坏中文文件名。

**步骤 3：上传到 Linux 服务器**

任选一种工具：
- `scp`（PowerShell 自带）：`scp mobilebank.tar user@<server-ip>:__YOUR_HOME_PATH__/`
- Xftp / FileZilla / WinSCP 等图形化 SFTP 工具
- `rz`（若服务器装了 lrzsz）：SSH 终端里直接 `rz -be` 上传

**步骤 4：在 Linux 解压**

```bash
# 登录服务器
ssh user@<server-ip>
cd /root                      # 或其他目标目录
tar -xf mobilebank.tar
cd mobilebank/dryrun/deploy
```

**步骤 5：处理换行符（关键）**

Windows 编辑过的文本文件（`.sh` / `.env` / `.conf` / `.py` 等）换行符可能是 CRLF（`\r\n`），Linux 执行 `.sh` 脚本会报 `bad interpreter: No such file or directory` 或 `\r` 错误。**必须转换**：

```bash
# 安装 dos2unix（CentOS / Ubuntu 都有）
yum install -y dos2unix      # CentOS
apt-get install -y dos2unix  # Ubuntu

# 转换 deploy 目录及前后端脚本
find __YOUR_REPO_PATH__/mobilebank/dryrun -type f \( -name '*.sh' -o -name '*.env*' -o -name '*.conf' \
    -o -name '*.py' -o -name '*.js' -o -name '*.html' -o -name '*.css' -o -name '*.yml' \) \
    -exec dos2unix {} \;
```

> 若不想装 dos2unix，可用 `sed -i 's/\r$//' <file>` 逐个替换，但文件多时繁琐。

**步骤 6：赋予脚本可执行权限**

Windows 文件系统不保留 Linux 可执行位，解压后 `.sh` 脚本可能无执行权限：

```bash
chmod +x __YOUR_REPO_PATH__/mobilebank/dryrun/deploy/deploy.sh
```

**步骤 7：配置环境变量并部署**

```bash
cp .env.example .env
vi .env                       # 填入 SERVER_IP / AGENT_BASE_URL / AGENT_TOKEN 等
./deploy.sh all
./deploy.sh status
```

**方式二常见问题**

| 症状 | 原因 | 修复 |
|---|---|---|
| `./deploy.sh: line 1: $'\r': command not found` | `.sh` 是 CRLF 换行 | 步骤 5 的 `dos2unix` |
| `bash: ./deploy.sh: Permission denied` | 脚本无执行权限 | 步骤 6 的 `chmod +x` |
| `docker: Cannot connect to the Docker daemon` | docker 服务未启动或当前用户不在 docker 组 | 前置条件第 2、7 节 |
| 中文文件名乱码 | 用了非 UTF-8 的压缩工具 | 改用 PowerShell `tar` 或 7-Zip |
| `tar: This does not look like a tar archive` | 上传过程被二次压缩或截断 | 重新上传，确认文件大小一致 |

### 必填环境变量

| 变量 | 说明 |
|---|---|
| `SERVER_IP` | 部署服务器 IP |
| `FRONTEND_PORT` | 前端对外端口（HTTP） |
| `FRONTEND_HTML_HOST_PATH` | 宿主机前端 html 目录绝对路径 |
| `BACKEND_PORT` | 后端对外端口 |
| `AGENT_BASE_URL` | Agent Studio 服务地址 |
| `AGENT_TOKEN` | Agent Studio 调用 Token |
| `BACKEND_HOST` | 前端反向代理指向的后端地址（通常等于 `SERVER_IP`） |

完整变量说明见 [`deploy/README.md`](./deploy/README.md)。

### 脚本命令

```bash
./deploy.sh all        # 构建 + 启动（首次部署用）
./deploy.sh rebuild    # 重新构建镜像并启动（改代码后用）
./deploy.sh restart    # 重启容器（不重新构建）
./deploy.sh stop       # 停止并删除容器
./deploy.sh status     # 查看容器状态
./deploy.sh logs [f|b] # 查看日志（f=前端，b=后端）
```

### 联调验证

前端 `/api/query` 由 nginx 反向代理到后端 `/query`，后端再转发到 agent-studio。验证步骤：

1. 访问前端 `http://<SERVER_IP>:<FRONTEND_PORT>`，确认登录页可达
2. 调用后端健康检查 `http://<SERVER_IP>:<BACKEND_PORT>/health`，确认 `status=healthy`
3. 在前端发起对话，观察 `./deploy.sh logs b` 是否成功转发到 agent-studio

### 前端登录凭证（示例 Mock）

前端登录页的账号密码为**示例 mock 数据**，仅用于 DryRun 演示，**非真实凭证**：

| 字段 | 值 |
|---|---|
| 用户名 | `__YOUR_USERNAME__`（或 `138****0001` / `138****0002` / `138****0003`，对应 `local-data.js` 里 user01/02/03 的 phoneNum） |
| 密码 | `__YOUR_PASSWORD__` |

> **⚠️ 部署前必读**：仓库中的 `__YOUR_USERNAME__` / `__YOUR_PASSWORD__` 是**脱敏占位符**，前端登录与交易密码校验逻辑直接读取这两个字面量字符串。**部署前必须**编辑 `frontend/html/config.js`，把 `demoUser` 和 `demoPassword` 的默认值替换为实际测试值（或通过 `LOCAL_DATA_HOST_PATH` 单文件覆盖挂载）。未替换时登录会失败。

- 登录校验逻辑在 `frontend/html/src/bank-app.js` 的 `login()` 函数：用户名为 `BankConfig.demoUser`（默认 `__YOUR_USERNAME__`）或匹配 `localData.user01/02/03.phoneNum`，且密码等于 `BankConfig.demoPassword`（默认 `__YOUR_PASSWORD__`）即通过。
- 转账时弹出的交易密码同样读取 `BankConfig.demoPassword`（`frontend/html/src/bank-frontend.js` 的 `createPasswordModal`）。
- 真实联调时如需替换为真实测试账号，编辑 `frontend/html/local-data.js` 或通过 `LOCAL_DATA_HOST_PATH` 单文件覆盖挂载（见上文「前端 Mock 数据覆盖」）。

### 已知环境兼容点（Docker 18.09 / 老内核服务器）

在 openEuler 22.03 + Docker 18.09 + aarch64 环境上验证发现以下兼容点，已在源代码中处理：

1. **后端镜像 pip install 失败**：`can't start new thread`（Docker 18.09 默认 seccomp 拦截新 glibc `clone3`，pip rich 进度条起刷新线程失败）。`backend/Dockerfile` 已加 `ENV PIP_PROGRESS_BAR=off` 规避。
2. **前端 nginx 反代后端 504**：默认 docker bridge 网络下，容器内回访宿主机公网 IP 不通（hairpin NAT 未配置）。`BACKEND_HOST` 应为 docker0 网桥网关 IP（以本机 `ip -4 addr show docker0` 查询结果为准，自定义 `--bip` 或 bridge 网段时会变）。`.env` 里 `BACKEND_HOST` 留空时，`deploy.sh` 自动探测该网关，跨环境通用。
3. **`/query` 502 `Agent 服务调用失败`**：`backend/main.py` 的 `except` 顺序已修正（`json.JSONDecodeError` 优先于 `RequestException`），避免 Agent 返回非 JSON 时被 `RequestException` 吞掉真实错误。

详细排查步骤见 [`deploy/README.md` 的常见问题](./deploy/README.md#常见问题)。

## 测试用例

端到端测试与单元测试位于 [`../testcase/`](../testcase/)，覆盖健康检查、`/query` 代理、边界场景、CORS 等，执行方式参考该目录的 `README.md`。

## 导入后需配置的字段

资产导入 agent-studio 后需配置以下字段：

- `workspace_id` / `project_id` — 重新关联到目标工作空间
- `service_key` 中的 `integration_id` — 重新绑定模型集成
- `system_prompt` / 业务 `template_content` — 参照项目内示例或联系系统管理员获取
- `model_deployment_id` — 若目标环境无对应模型部署，需手动重选

## 配置与安全

- 禁止提交 API Key；仅使用 `.env.example` 说明变量名
- 演示语料须脱敏，禁止真实客户 PII / 生产地址入库

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | `../README.md` |
| Agent | `../agent/` |
| workshop | `../../../workshop/…` |
