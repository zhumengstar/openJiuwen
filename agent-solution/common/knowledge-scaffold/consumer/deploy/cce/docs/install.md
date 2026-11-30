# 知识消费服务 CCE 安装指导

本文说明如何在 CCE Standard 上准备配置、安装知识消费服务并验证运行结果。部署人员准备两份文件：`consumer-values.yaml` 填写环境配置，`consumer-images.yaml` 填写上传后的镜像地址和摘要。

## 1. 部署机与目录

选择能够连接 CCE API 的 Linux 机器作为部署机，准备 Bash、tar、sha256sum、Python 3.10+、PyYAML、Helm 3、kubectl 和从目标集群下载的 kubeconfig。

以下使用 `$HOME/cce-deploy` 作为部署目录，包名以 `0.1.0-amd64` 为例，实际使用时替换版本和架构。配置文件及操作记录保存在包外，升级时继续使用。

```text
cce-deploy/
├── consumer-cce-0.1.0-amd64.tar.gz
├── consumer-cce-0.1.0-amd64/
│   ├── deploy/
│   ├── docs/
│   ├── images/
│   ├── release.yaml
│   └── checksums.sha256
├── consumer-values.yaml
├── consumer-images.yaml
└── consumer-state/                 # 命令运行时创建，保存操作和备份记录
```

以下步骤在同一个 Bash 终端中执行。

### 1.1 准备目录并解压

创建部署目录：

```bash
mkdir -p "$HOME/cce-deploy"
cd "$HOME/cce-deploy"
```

将发布包放入此目录，再执行解压和校验：

```bash
tar -xzf consumer-cce-0.1.0-amd64.tar.gz
export CONSUMER_PACKAGE="$PWD/consumer-cce-0.1.0-amd64"
(cd "$CONSUMER_PACKAGE" && sha256sum -c checksums.sha256)
```

校验项应全部显示 `OK`。后续命令通过 `CONSUMER_PACKAGE` 定位解压目录。

### 1.2 连接集群

使用已配置的 kubeconfig；未设置 `KUBECONFIG` 时，默认读取 `~/.kube/config`。需要使用其他文件时，先执行 `export KUBECONFIG=/path/to/kubeconfig`，将路径替换为实际文件位置。查看集群连接名称：

```bash
kubectl config get-contexts
```

从输出的 `NAME` 列选择目标连接，替换示例中的 `external`，再检查连接：

```bash
export CONSUMER_CONTEXT=external
kubectl --context "$CONSUMER_CONTEXT" get nodes
```

能正常列出目标集群节点后继续。

### 1.3 设置安装名称和命名空间

`CONSUMER_NAMESPACE` 填应用部署的命名空间；`CONSUMER_RELEASE` 是这次安装的名称，可保留 `consumer`，后续升级沿用。

```bash
export CONSUMER_NAMESPACE=onto-consumer
export CONSUMER_RELEASE=consumer
```

### 1.4 检查部署工具

```bash
python3 --version
python3 -c 'import yaml; print("PyYAML 可用")'
helm version --short
```

确认 Python 为3.10及以上、PyYAML可导入、Helm为3.x；缺少工具时先安装，再继续准备资源。

## 2. 准备集群资源

在目标集群准备以下资源。PVC 和 Secret 均放在 `CONSUMER_NAMESPACE` 对应的命名空间；表中的名称与配置模板一致，已有资源名称不同时修改 values 中的引用。密钥在 CCE 控制台进入集群后的“密钥”页面创建。

| 资源 | 示例名称 | 准备要求 |
| --- | --- | --- |
| 命名空间 | `onto-consumer` | 在集群中创建，或使用已有的应用命名空间。 |
| runtime 数据卷 | `consumer-runtime` | 已绑定的 EVS PVC，访问模式 `ReadWriteOnce`，卷模式 `Filesystem`，用于保存 SQLite/WAL 等运行数据；容量按数据量配置。 |
| auth 数据卷 | `consumer-auth` | 与 runtime 独立的 EVS PVC，要求同上。 |
| 镜像拉取密钥 | `default-secret` | 确认可拉取目标 SWR 中的镜像；已有有效密钥直接复用。 |
| 服务调用密钥 | `integration-credentials` | Opaque 类型，添加 `service-token`，值为服务调用令牌。 |
| MCP 令牌密钥 | `mcp-credentials` | Opaque 类型，添加 `token-secret`，值为随机密钥；backend 用它签发 MCP 访问令牌，MCP 服务用它校验令牌。 |
| 认证密钥 | `auth-credentials` | Opaque 类型，添加 `admin-token`（认证管理接口令牌）和 `bootstrap-password`（管理员初始登录密码）。 |
| 网页证书 | `web-tls` | 网页使用 HTTPS 时准备，类型为 `kubernetes.io/tls`，包含 `tls.crt` 和 `tls.key`；证书须覆盖网页访问域名或 IP。 |
| MCP 证书 | `mcp-tls` | 开放 MCP HTTPS 入口时准备，类型和字段同网页证书；证书须覆盖 MCP 访问域名或 IP。 |
| ELB | 已有实例 | 准备与集群网络连通的 ELB，记录实例 ID、类型和访问地址，预留网页及 MCP 监听端口；安装时自动创建 Service、Ingress 并由 CCE 配置转发。 |

### 2.1 填写密钥的值

`service-token`、`token-secret`、`admin-token` 分别填写足够长、难以猜测的随机密钥。可使用已有的安全随机密钥，也可使用密码生成工具；以下命令是其中一种生成方式，每次输出可填入一个密钥的 value：

```bash
openssl rand -hex 32
```

`bootstrap-password` 填自行设置的管理员初始登录密码。已有密钥和后续升级均沿用原值。

### 2.2 检查可用节点

在部署机执行，查看节点状态、CPU 架构和可用区：

```bash
kubectl --context "$CONSUMER_CONTEXT" get nodes \
  -L kubernetes.io/arch,topology.kubernetes.io/zone
```

检查输出：

- 节点状态为 `Ready`，CPU 架构与发布包一致，例如 `amd64`。
- 如果配置了 `nodeSelector`，指定的节点也应满足上述要求。

后续 `preflight` 会进一步检查节点调度、数据卷挂载条件和部署资源是否符合集群策略。


## 3. 填写环境配置

仅首次准备配置时，在部署目录执行：

```bash
cp "$CONSUMER_PACKAGE/deploy/values.example.yaml" ./consumer-values.yaml
cp "$CONSUMER_PACKAGE/deploy/resolved-images.example.yaml" ./consumer-images.yaml
```

编辑 `consumer-values.yaml`，按模板逐项注释确认以下内容：

| 配置 | 填写方式 |
| --- | --- |
| `global.clusterFlavor` | 保留 `standard`。 |
| `global.imageDelivery.pullSecretNames` | 填已有镜像拉取密钥名称。 |
| `global.auth.issuer` | 填认证服务标识。例如 release 为 `consumer` 时使用 `http://consumer-auth:5056`；后续升级保持原值。使用认证发现接口时需确保该地址对调用方可达。 |
| `global.auth.audience` | 保留 `knowledge-scaffold`，后续升级保持原值。 |
| `global.integration.serviceTokenSecret` | 填服务调用密钥的名称和 key。 |
| `consumer.mcp.tokenSecret` | 填 MCP 令牌密钥的名称和 key，内部 MCP 同样使用它。 |
| `sharedAuth.adminTokenSecret`、`bootstrapPasswordSecret` | 对应认证密钥中的两个 key。 |
| `consumer.persistence.existingClaim`、`sharedAuth.persistence.existingClaim` | 分别填 runtime 和 auth 的 PVC 名称。 |
| `global.access.elb.id`、`consumer.ingress.elbClass` | 填 ELB 实例 ID、类型；`performance` 为独享型，`union` 为共享型。 |
| `global.access.protocol`、`listenerPort`、`tlsSecretName` | 填网页协议、端口和证书名称，详见下面示例。 |
| `sharedAuth.enableRegistration` | 是否允许用户注册，默认 `true`。 |
| `sharedAuth.userMaxCount` | 用户总数上限，默认 `0` 表示不限；管理员账号也计入上限。 |
| `sharedAuth.accessTtlSeconds` | 登录访问令牌有效期，单位秒，默认 `900`，最大 `3600`。 |
| `sharedAuth.refreshTtlSeconds` | 刷新令牌有效期，单位秒，默认 `259200`（72小时）。 |
| 三个 `nodeSelector` | 默认 `{}`，由集群选择节点；需固定节点时填写 `{kubernetes.io/hostname: worker-01}`，标签值以实际节点为准。 |
| `consumer.environmentSecretName` | 需要为 backend、MCP 补充环境变量时填写 Secret 名称，通常留空。 |
| `upgradeBackup` | 首次升级前填写 runtime、auth 的快照类；启用求解器时还需填写 solver 快照类。首次安装可留空，详见升级指导。 |

### 3.1 网页访问

网页支持 HTTP 和 HTTPS，按部署环境选择。以下以 HTTP、端口 `8080` 为例，在 `consumer-values.yaml` 的 `global.access` 下设置以下字段，其余 ELB 和 routes 配置保留：

```yaml
# global.access 下的字段
protocol: HTTP
listenerPort: 8080
tlsSecretName: ''
```

配置后通过 `http://<ELB访问地址>:8080/` 访问网页。端口按实际监听配置填写。

需要 HTTPS 时，将上述字段改为 `protocol: HTTPS`、`listenerPort: 443`、`tlsSecretName: web-tls`，并准备对应的 TLS 证书密钥；使用私有 CA 证书时，浏览器须信任该 CA。包内配置模板使用 HTTPS 示例，采用 HTTP 时请按上方配置修改。

`routes` 中的 `host: ''` 表示不限定域名；按域名访问并限制匹配时填写实际域名。路径 `/`、匹配方式 `Prefix` 和目标 `frontend` 通常保留。

### 3.2 MCP 外部访问

需要外部客户端连接 MCP 时，编辑已有配置中的以下字段，勿重复添加同名顶层键：

```yaml
global:
  access:
    mcp:
      enabled: true
      listenerPort: 8443
      tlsSecretName: mcp-tls
      routes:
        - id: mcp
          host: ''
          path: /
          pathType: Prefix
consumer:
  mcp:
    publicBaseUrl: https://mcp.example.com:8443
```

将示例域名替换为实际域名或 IP，地址端口与 MCP 监听端口一致，证书覆盖该地址。网页与 MCP 可以共用 ELB，但监听端口必须不同。Chart 创建独立 MCP HTTPS 入口，转发到 MCP 服务。保留 `enabled: false` 时仅关闭这个外部入口。

### 3.3 A2A、ACP 访问

默认不开放 A2A、ACP 外部入口。需要时，在已有的 `global.access` 下修改：

```yaml
protocols:
  enabled: true
  forwardedAllowIps: '' # HTTPS 入口需填写可信代理 IP/CIDR，多个值以逗号分隔。
```

接口复用网页的协议、地址、端口和证书，无需单独创建 ELB 监听。

| 入口路径 | 用途 |
| --- | --- |
| `/.well-known/agent-card.json` | A2A 服务发现 |
| `/.well-known/a2a/agent-card.json` | 兼容的 A2A 服务发现地址 |
| `/a2a` | A2A 调用 |
| `/acp` | ACP 调用 |

- **HTTP**：沿用第 3.1 节配置，`forwardedAllowIps` 可留空。
- **HTTPS**：填写实际连接 backend 的可信代理 IP/CIDR，逗号分隔，不可填 `*`；入口须保留外部 Host 并传递 `X-Forwarded-Proto`。
- **安装后检查**：Agent Card 返回的协议、主机和端口应与外部入口一致；业务调用使用有效登录令牌和已授权的 `X-Workspace-Id`。仅能获取 Agent Card 不代表业务调用通过。
- **长任务**：A2A 优先使用异步提交和任务轮询；使用流式调用时，确认 ELB 不缓冲事件且超时配置满足任务时长。

### 3.4 独立求解器

启用前，在应用命名空间准备求解器专用的 EVS 文件系统 PVC，以及保存求解器调用令牌的 Opaque 密钥。backend 和求解器使用同一份令牌。

在 `consumer-values.yaml` 顶层填写：

```yaml
solver:
  enabled: true
  tokenSecret:
    name: solver-credentials
    key: service-token
  persistence:
    existingClaim: consumer-solver
  nodeSelector: {} # 指定节点示例：{kubernetes.io/hostname: worker-01}
```

首次升级前，在 `upgradeBackup.solverSnapshotClass` 填写匹配求解器数据卷驱动的快照类；启用求解器后，升级会将该卷与 runtime、auth 一起备份。 后续升级须保留 `solver.enabled: true` 和原 PVC 名称；关闭或更换求解器数据卷会被部署身份校验拦截。

密钥名称、key 和 PVC 名称替换为已创建资源的实际值。`nodeSelector` 留空时由集群选择节点；指定节点须满足求解器镜像架构和 PVC 挂载条件。

求解器镜像按 [构建指导](offline-package-build.md#7-独立求解器镜像) 独立构建、上传，在 `consumer-images.yaml` 的 `global.resolvedImages` 中增加 `ortools-solver` 的完整摘要引用。Chart 自动配置 backend 的连接地址和令牌文件，默认不设置求解器 CPU、内存 requests/limits；命名空间的资源策略仍然生效。

`solver.defaultBindingEnabled` 控制是否自动配置工作空间默认绑定，默认关闭。`solver.bindingRevisionId` 默认按工作空间选择绑定；需要固定使用已登记的绑定版本时填写对应值，并保持自动默认绑定关闭。

## 4. 填写镜像映射

按 [镜像导入与映射](import-images.md) 将包中五个镜像上传到 SWR，填写 `consumer-images.yaml` 中每个镜像的完整 `repository@sha256:...` 引用。MCP 使用 backend 镜像。启用独立求解器时，还需填写 `ortools-solver` 镜像。两份配置填写完成后再执行下面的部署命令。

## 5. 部署命令

沿用第1节设置的集群、命名空间和安装名称，进入解压目录，按顺序执行以下命令；每一步返回 `status: succeeded` 后继续。

```bash
cd "$CONSUMER_PACKAGE"
```

### 5.1 规划

```bash
bash deploy/install-cce.sh plan \
  --context "$CONSUMER_CONTEXT" \
  --namespace "$CONSUMER_NAMESPACE" \
  --release "$CONSUMER_RELEASE" \
  --values ../consumer-values.yaml \
  --resolved-images ../consumer-images.yaml \
  --state-dir ../consumer-state \
  --operation-id "consumer-plan-$(date +%Y%m%d-%H%M%S)" \
  --timeout-seconds 900
```

`plan` 校验配置并生成部署 YAML。成功时返回 `phase: planned`，打开 `artifacts` 指向的 `rendered.yaml`，核对镜像、数据卷和入口。

### 5.2 预检

```bash
bash deploy/install-cce.sh preflight \
  --context "$CONSUMER_CONTEXT" \
  --namespace "$CONSUMER_NAMESPACE" \
  --release "$CONSUMER_RELEASE" \
  --values ../consumer-values.yaml \
  --resolved-images ../consumer-images.yaml \
  --state-dir ../consumer-state \
  --operation-id "consumer-preflight-$(date +%Y%m%d-%H%M%S)" \
  --timeout-seconds 900
```

`preflight` 检查权限、节点、PVC、密钥和入口配置，并运行临时镜像检查任务。成功时返回 `phase: preflight-complete`；失败时先处理报错。

### 5.3 安装

```bash
bash deploy/install-cce.sh install \
  --context "$CONSUMER_CONTEXT" \
  --namespace "$CONSUMER_NAMESPACE" \
  --release "$CONSUMER_RELEASE" \
  --values ../consumer-values.yaml \
  --resolved-images ../consumer-images.yaml \
  --state-dir ../consumer-state \
  --operation-id "consumer-install-$(date +%Y%m%d-%H%M%S)" \
  --timeout-seconds 900
```

`install` 准备数据目录、创建应用并检查健康状态。成功时返回 `phase: ready`；已有安装使用 `upgrade` 更新。

### 5.4 验证和状态

```bash
bash deploy/install-cce.sh verify \
  --context "$CONSUMER_CONTEXT" \
  --namespace "$CONSUMER_NAMESPACE" \
  --release "$CONSUMER_RELEASE" \
  --values ../consumer-values.yaml \
  --resolved-images ../consumer-images.yaml \
  --state-dir ../consumer-state \
  --operation-id "consumer-verify-$(date +%Y%m%d-%H%M%S)" \
  --timeout-seconds 900
```

`verify` 检查服务健康和沙箱创建、执行及清理，成功时返回 `phase: verified`。

需要查询当前版本、运行状态和服务端点时执行 `status`：

```bash
bash deploy/install-cce.sh status \
  --context "$CONSUMER_CONTEXT" \
  --namespace "$CONSUMER_NAMESPACE" \
  --release "$CONSUMER_RELEASE"
```

操作编号由命令中的时间生成，返回结果的 `operationId` 用于定位记录和处理中断。安装验证通过后，按第6节确认资源状态和页面登录。

## 6. 安装结果确认

### 6.1 查看资源状态

```bash
kubectl --context "$CONSUMER_CONTEXT" -n "$CONSUMER_NAMESPACE" get pods,pvc
```

| 检查对象 | 预期结果 |
| --- | --- |
| runtime Pod | `READY` 为 `3/3` |
| auth、frontend Pod | `READY` 分别为 `1/1` |
| runtime、auth PVC | `STATUS` 均为 `Bound` |
| 已启用的求解器 | Pod `READY` 为 `1/1`，独立 PVC 为 `Bound` |

### 6.2 登录页面

浏览器打开配置的网页地址，使用账号 `admin` 和认证密钥中 `bootstrap-password` 对应的初始密码登录，确认页面正常加载。保留数据重新安装时，使用原有账号密码。

### 6.3 异常时查看事件和日志

```bash
kubectl --context "$CONSUMER_CONTEXT" -n "$CONSUMER_NAMESPACE" get events --sort-by=.lastTimestamp
# 将名称替换为异常 Pod 及其中的容器名称。
kubectl --context "$CONSUMER_CONTEXT" -n "$CONSUMER_NAMESPACE" logs POD_NAME -c CONTAINER_NAME --tail=100
```

保留部署命令返回的 `operationId`、`phase`、`errorCode` 和 `message`，结合事件及日志排查。安装中断时先查询 `status`，再按 [命令接口](command-interface.md) 判断是否续跑。

## 7. 卸载

在发布包目录执行。将 `external`、`onto-consumer`、`consumer` 分别替换为安装时的 context、namespace 和 release；`--state-dir` 指定当前管理机上的包外可写目录。

```bash
cd "$CONSUMER_PACKAGE"
UNINSTALL_ID="uninstall-$(date +%Y%m%d%H%M%S)"
bash deploy/install-cce.sh uninstall \
  --context external --namespace onto-consumer --release consumer \
  --operation-id "$UNINSTALL_ID" --state-dir "$HOME/cce-deploy/consumer-state"
```

命令关闭入口、停止工作负载，清理 Helm 应用资源、已结束维护任务及安装状态。PVC、Secret、快照、备份记录、配置文件和操作目录保留。退出码为 0 且 `phase` 为 `uninstalled` 表示完成。

失败时检查结果中的原因并处理，再运行同一命令，追加 `--resume "$UNINSTALL_ID"`。资源已部分删除时仍按记录核对并清理；归属无法确认或存在未结束操作时先处理该问题。完成后按下一节使用原 PVC 重新安装。

## 8. 重新安装

适用于应用资源已删除、原数据卷仍保留的情况。应用仍在运行且需要更新版本时，使用 [升级流程](upgrade-and-recovery.md)。

### 8.1 确认资源

| 项目 | 重新安装时的要求 |
| --- | --- |
| 数据 PVC | 继续使用原 runtime、auth 及已启用求解器的 PVC，保留其中的数据。 |
| 应用密钥 | 复用原认证密钥、MCP密钥和服务调用令牌，保持原值。 |
| 环境配置 | 沿用原 `consumer-values.yaml`，保持命名空间、安装名称、PVC引用和认证配置一致。 |
| 发布包和镜像映射 | 使用与现有数据对应的原版本包及 `consumer-images.yaml`。 |
| 操作记录 | 保留原 `consumer-state` 目录，便于排查历史操作。 |

确认原安装已卸载，runtime、auth 及已启用求解器的 PVC 均为 `Bound`。如果只是删除了 Pod，应用仍属于原安装，应先检查已有工作负载和安装状态。

### 8.2 执行安装

按第5章依次执行 `plan`、`preflight`、`install` 和 `verify`，使用新的操作编号。安装前应确认上述所有 PVC 已停止被其他 Pod 使用。

`install` 会检查数据目录的读写、文件锁和 SQLite/WAL 能力，保留已有数据库、配置及其他文件。目录不存在时创建；出现路径冲突、权限不足或文件系统能力不满足要求时，安装停止并返回错误。

如果提示存在未完成操作，先根据原操作记录处理，再决定续跑或重新安装。

### 8.3 确认数据

按第6章检查资源状态并使用原账号密码登录，随后确认：

- 原工作空间和知识包可打开。
- 原模型、数据源配置仍存在。
- 原历史会话可读取。
