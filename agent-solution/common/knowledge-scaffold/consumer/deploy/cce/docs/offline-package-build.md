# CCE 离线发布包构建指导

本文说明如何从源码一键构建 CCE 离线发布包，以及复用已有镜像重新组包。

## 1. 构建机要求

| 工具或条件 | 用途 |
|---|---|
| Docker、BuildKit/buildx | 构建并导出镜像，Docker 服务须正常运行 |
| Python 3.10+、PyYAML | 生成镜像元数据、执行组包校验 |
| Git | 获取 JiuwenBox 构建所需源码 |
| tar、sha256sum、flock | 压缩、校验及构建互斥 |
| 基础镜像、源码及依赖下载源可访问 | 获取构建所需内容 |

构建其他 CPU 架构的镜像时，buildx 须具备对应架构的构建能力。磁盘需容纳本地镜像、临时镜像归档、发布目录和压缩包。

## 2. 一键构建

在源码仓库根目录执行：

```bash
bash consumer/deploy/build_cce_release.sh \
  --version 0.1.0 --arch amd64 --cpu-level v1
```

脚本依次完成：

1. 构建 backend、frontend、auth-server、JiuwenBox、opsctl-runtime 五个镜像，MCP 共用 backend 镜像。
2. 导出镜像归档，自动生成与归档匹配的 manifest 和镜像元数据。
3. 校验镜像架构、配置及各层摘要，组装 CCE 发布目录。
4. 校验目录中的文件，只输出 `.tar.gz`，自动清理本次组装目录及临时文件，保留包内 `checksums.sha256`。

参数说明：

| 参数 | 说明 |
|---|---|
| `--version` | 必填，支持三段或四段发布版本，例如 `0.1.0`、`0.26.10.0` |
| `--arch` | 必填，`amd64` 或 `arm64` |
| `--cpu-level` | JiuwenBox 构建使用的 CPU 兼容级别，默认 `v1`；amd64 的 `v1` 使用兼容构建路径，`v2` 使用默认基础镜像路径 |
| `--output-dir` | 输出目录，默认 `consumer/dist/cce` |

Chart 版本直接读取 `consumer/deploy/cce/chart/Chart.yaml` 的 `version`，必须符合三段式 SemVer；仅在 Chart 有改动时手工更新，不跟随发布版本，也不支持参数覆盖。包内 `release.yaml` 的 `chartVersion` 与它一致；Chart 的 `appVersion` 跟随发布版本，构建不修改源码中的 `Chart.yaml`。

例如，指定四段发布版本和输出目录：

```bash
bash consumer/deploy/build_cce_release.sh \
  --version 0.26.10.0 --arch amd64 --cpu-level v1 \
  --output-dir /tmp/consumer-cce-release
```

同名压缩包已存在时，脚本停止并提示冲突。构建结束后清理本次临时文件，保留本地 Docker 镜像。不删除输出目录中已有的历史产物。

## 3. 复用已有镜像组包

仅更新包内部署脚本、Chart 或文档，且镜像内文件未变化时，可以复用已验证的镜像归档及元数据。若修改了打入 backend、opsctl-runtime 的维护脚本，仍须重建对应镜像，避免预检时脚本摘要不匹配。

`--input-root` 使用原始组包输入目录，不是发布包的解压目录；后者不包含完整的输入元数据。

```bash
bash consumer/deploy/build_cce_release.sh \
  --version 0.1.1 --arch amd64 \
  --images-manifest /path/to/cce-input/images.json \
  --input-root /path/to/cce-input
```

将两个路径替换为已有输入文件的位置。`--images-manifest` 和 `--input-root` 必须同时提供；此方式直接校验归档、组包并压缩。

输入目录包含 `images.json`、镜像 tar 归档及对应的 manifest 文件。若元数据中填写了发布版本或 Chart 版本，须分别与本次命令的发布版本、源码 `Chart.yaml` 的版本一致。镜像标签可以继续使用原版本。

## 4. 输出文件

以 `0.1.0`、`amd64` 为例，默认输出：

```text
consumer/dist/cce/
└── consumer-cce-0.1.0-amd64.tar.gz
```

压缩包内目录结构：

```text
consumer-cce-0.1.0-amd64/
    ├── release.yaml                 # 发布版本、架构及镜像信息
    ├── checksums.sha256             # 包内文件校验和
    ├── LICENSE
    ├── NOTICE
    ├── images/                     # 五个镜像归档
    ├── deploy/
    │   ├── chart/
    │   ├── install-cce.sh
    │   ├── values.example.yaml
    │   ├── resolved-images.example.yaml
    │   └── ...
    └── docs/                       # 安装、升级、镜像上传等指导
```

## 5. 交付检查

构建命令成功退出后，将发布包解压到部署位置并校验包内文件：

```bash
tar -xzf consumer/dist/cce/consumer-cce-0.1.0-amd64.tar.gz -C /path/to/deployment
cd /path/to/deployment/consumer-cce-0.1.0-amd64
sha256sum -c checksums.sha256
```

确认输出 `OK`，并核对发布目录中 `release.yaml` 的版本、架构和镜像。构建校验覆盖文件及镜像完整性，发布前还需完成部署和运行验证。

只交付 `.tar.gz`。部署配置放在解压目录之外，更新发布包时继续复用。保留与部署匹配的发布包，后续运维时在当前管理机解压使用。

## 6. 部署环境镜像准备

按 [镜像上传与配置](import-images.md) 将包内镜像上传到部署环境可访问的仓库，使用仓库返回的 manifest digest 填写 `consumer-images.yaml`，随后按 [安装指导](install.md) 部署。

构建时生成的 manifest 描述本地归档内容；上传后以目标仓库的 digest 为准。

## 7. 独立求解器镜像

一键构建只包含前述五个镜像，不包含求解器。启用求解器时，在源码仓库根目录单独构建：

```bash
# 版本仅为示例，替换为本次求解器镜像版本；arm64 使用 arm。
SOLVER_VERSION=0.26.10.0
ORTOOLS_SOLVER_IMAGE="onto-agent-ortools-solver:$SOLVER_VERSION" \
  bash plugins/solver/engine/build_image.sh "$SOLVER_VERSION" amd
```

CCE 显式指定镜像名称，不改变原虚拟机构建的默认名称。镜像单独上传；离线交付时另行导出并携带其镜像归档，不会自动加入上述发布包。上传及摘要配置见 [镜像上传与配置](import-images.md)。未修改求解器源码、依赖或镜像构建文件时，可复用原镜像摘要。
