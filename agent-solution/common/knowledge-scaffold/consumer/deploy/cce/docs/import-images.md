# 镜像上传与配置

按 **确认镜像清单 → 上传镜像 → 填写镜像映射 → 配置拉取密钥** 的顺序操作。最终准备好包外的 `consumer-images.yaml`，供部署命令使用。

## 1. 确认需要上传的镜像

使用已解压并校验通过的发布包。打开包内 `release.yaml`，查看 `images` 下的五项：

| 镜像 ID | 用途 |
| --- | --- |
| `backend` | backend 和 MCP 服务共用 |
| `frontend` | 网页服务 |
| `auth-server` | 登录认证服务 |
| `jiuwenbox` | 沙箱运行服务 |
| `opsctl-runtime` | 安装检查等一次性运维任务 |

启用独立求解器时，共需六个镜像。第六个镜像不在发布包内，按 [独立求解器构建指导](offline-package-build.md#7-独立求解器镜像) 另行准备，确保架构与节点一致。其配置 ID 固定为 `ortools-solver`，CCE 构建名称使用 `onto-agent-ortools-solver`。

`archive` 是包内归档路径，`archiveRef` 是归档中的镜像名称和标签，上传时以这两个字段为准。

## 2. 上传镜像

控制台上传与 Docker 上传选择一种即可。

### 2.1 通过 SWR 控制台上传

1. 在 SWR 控制台选择目标组织，使用镜像上传功能导入 `images/` 中的五个归档。
2. 上传成功后，查看每个镜像版本，记录完整仓库地址及镜像摘要。
3. 按第3节填写 `consumer-images.yaml`。

### 2.2 通过 Docker 命令上传

**第一步：登录仓库。**在已安装 Docker 的上传机器上执行 SWR 控制台生成的登录指令，确认返回 `Login Succeeded`。

**第二步：填写一个镜像的上传参数。**以下三个值分别取自发布包清单和目标仓库：

```bash
export CONSUMER_PACKAGE="$HOME/cce-deploy/consumer-cce-0.1.0-amd64" # 改为实际解压目录
export IMAGE_ARCHIVE='images/实际镜像归档.tar'       # release.yaml 中的 archive
export SOURCE_IMAGE='原镜像名称:标签'               # release.yaml 中的 archiveRef
export TARGET_IMAGE='目标仓库地址/组织/镜像名称:标签' # 本次上传的位置
```

**第三步：导入并上传。**

```bash
docker load -i "$CONSUMER_PACKAGE/$IMAGE_ARCHIVE"
docker tag "$SOURCE_IMAGE" "$TARGET_IMAGE"
docker push "$TARGET_IMAGE"
```

`load` 将归档导入本机 Docker，`tag` 设置目标名称，`push` 上传至仓库。上传成功后，记录输出中的 `digest: sha256:...`。

对五个镜像分别执行第二、三步。本机已存在清单对应的同一镜像时，可从 `tag` 开始。

启用求解器时，将单独构建的 `onto-agent-ortools-solver:<版本>` 按同样步骤上传并记录摘要。跨离线环境交付时，先在构建机用 `docker save` 导出，在上传机用 `docker load` 导入；该镜像的源标签取自独立构建命令，不在 `release.yaml` 中。

## 3. 填写 consumer-images.yaml

### 3.1 确认使用的摘要

填写上传后目标仓库中该架构镜像的 manifest digest，可从 SWR 镜像版本页面或 `docker push` 输出取得。

| release.yaml 中的字段 | 用途 |
| --- | --- |
| `archiveSha256` | 校验 tar 文件完整性 |
| `configDigest` | 核验镜像配置及层信息 |
| `sourceManifestDigest` | 上传前的镜像 manifest 摘要，用于与目标仓库摘要对照 |

目标摘要与 `sourceManifestDigest` 一致时直接使用；不一致时先按第5节核对镜像内容，再填写目标摘要。

### 3.2 复制模板并填写

首次准备时，在部署机执行：

```bash
cd "$HOME/cce-deploy"
export CONSUMER_PACKAGE="$PWD/consumer-cce-0.1.0-amd64"
cp -n "$CONSUMER_PACKAGE/deploy/resolved-images.example.yaml" consumer-images.yaml
```

编辑 `consumer-images.yaml`，将五项替换为上传后的完整引用：

```yaml
global:
  resolvedImages:
    backend: 目标仓库地址/组织/backend@sha256:实际64位摘要
    frontend: 目标仓库地址/组织/frontend@sha256:实际64位摘要
    auth-server: 目标仓库地址/组织/auth-server@sha256:实际64位摘要
    jiuwenbox: 目标仓库地址/组织/jiuwenbox@sha256:实际64位摘要
    opsctl-runtime: 目标仓库地址/组织/opsctl-runtime@sha256:实际64位摘要
```

左侧五个镜像 ID 保持不变；右侧镜像名称按仓库中的实际名称填写，格式为 `仓库地址/组织/镜像名称@sha256:摘要`。配置文件保存在发布包目录外，升级时更新需要变更的镜像引用。

启用求解器时，在同一 `global.resolvedImages` 下追加：

```yaml
    ortools-solver: 目标仓库地址/组织/onto-agent-ortools-solver@sha256:实际64位摘要
```

## 4. 配置集群拉取密钥

在 CCE 控制台进入目标集群的密钥页面，选择应用部署命名空间，确认已有可访问目标仓库的镜像拉取密钥。将实际名称填入 `consumer-values.yaml`：

```yaml
global:
  imageDelivery:
    pullSecretNames:
      - default-secret
```

上传机器的 Docker 登录用于上传镜像，这里的密钥用于集群拉取镜像。后续 `preflight` 会运行任务检查实际拉取结果。

完成后，继续 [安装指导](install.md) 的部署步骤；更新已有应用时按 [升级与恢复](upgrade-and-recovery.md) 操作。

## 5. 摘要不一致时核对镜像内容

仓库转换镜像格式可能改变 manifest digest。遇到这种情况，在有 Docker 且能访问目标仓库的机器上，比较源镜像和上传后镜像的配置摘要、平台和层列表。

先从 `release.yaml` 取得待核对镜像的归档路径和标签，填写以下变量。控制台上传的镜像也需在本机加载源归档后再比较：

```bash
export CONSUMER_PACKAGE="$HOME/cce-deploy/consumer-cce-0.1.0-amd64"
export IMAGE_ARCHIVE='images/实际镜像归档.tar'
export SOURCE_IMAGE='release.yaml中的archiveRef'
export TARGET_IMAGE_REF='目标仓库地址/组织/镜像名称@sha256:实际64位摘要'

docker load -i "$CONSUMER_PACKAGE/$IMAGE_ARCHIVE"
docker pull "$TARGET_IMAGE_REF"
docker image inspect "$SOURCE_IMAGE" \
  --format 'config={{.Id}} platform={{.Os}}/{{.Architecture}} layers={{json .RootFS.Layers}}'
docker image inspect "$TARGET_IMAGE_REF" \
  --format 'config={{.Id}} platform={{.Os}}/{{.Architecture}} layers={{json .RootFS.Layers}}'
```

两份输出的配置摘要、平台和层列表应一致，配置摘要还须对应 `release.yaml` 的 `configDigest`。核验通过后，将目标仓库的 digest 填入映射；内容不一致时先检查是否上传了错误的归档或覆盖了目标标签。
