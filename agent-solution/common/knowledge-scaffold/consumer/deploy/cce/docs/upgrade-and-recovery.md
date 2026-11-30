# 升级与恢复

本文只说明已有 CCE 安装的维护，不包含虚拟机到 CCE 的数据迁移。

| 目的 | 操作 | 数据处理 |
| --- | --- | --- |
| 安装新版本 | 第 2 节 `upgrade` | 先备份，再使用原卷升级 |
| 恢复备份数据 | 第 4.2 节 `restore` | 同组快照创建新卷，再切换；保留原卷 |
| 单独备份 | 第 5.2、5.3 节 | 停写、备份、恢复原运行状态 |
| 回退应用镜像 | 第 5.4 节 `rollback` | 保留当前配置和数据，不还原历史数据 |
| 卸载后重装 | [安装指导第 7、8 节](install.md#7-卸载) | 保留 PVC、Secret，使用原卷重装 |

## 1. 升级前准备

每次升级都会停写，为 runtime、auth 的 PVC 创建同一组快照；启用独立求解器时，同组包含其 PVC 快照，保存备份记录，再执行系统配置迁移、数据目录检查、更新应用和健康检查。全部快照及记录成功后才继续升级。请安排业务维护时间；首次安装不执行升级快照。

### 1.1 准备新包和配置

在具备集群权限的管理机操作，使用对应 kubeconfig，沿用原安装的 namespace、release、PVC 和应用 Secret。本例将发布版本升级为 `0.1.1`；发布版本与 Chart 版本独立，以新包的 `release.yaml` 为准，不需要人为改成相同版本。

把新包放入当前管理机的 `$HOME/cce-deploy`，准备包外配置和操作记录目录：

```text
$HOME/cce-deploy/
├── consumer-cce-0.1.1-amd64.tar.gz   # 新发布包
├── consumer-values.yaml            # 沿用并按新版本说明补充
├── consumer-images.yaml            # 更新为新包对应的目标仓库镜像
└── consumer-state/                 # 保存本机执行的操作及备份记录
```

1. 先备份当前部署使用的 `consumer-values.yaml` 和 `consumer-images.yaml`。
2. 按 [镜像导入](import-images.md) 上传新版本需要的镜像，更新 `consumer-images.yaml`；未变化的镜像保留原地址和摘要。按新模板核对 values，保持原 PVC 名称、认证配置、Secret 内容、ELB ID及类型，补齐下节快照配置。
3. 将配置文件放在发布包目录之外，保持包内文件完整。

维护脚本变化时，发布方需提供包含相同脚本的 backend、opsctl-runtime 镜像。预检会核对脚本摘要；不匹配时应取得配套镜像及发布包后再升级。

### 1.2 配置升级快照

在 `consumer-values.yaml` 填写各数据卷对应的快照类，后续升级继续使用：

```yaml
upgradeBackup:
  runtimeSnapshotClass: csi-disk-snapclass # 示例，替换为 runtime 卷可用的快照类
  authSnapshotClass: csi-disk-snapclass    # 示例，替换为 auth 卷可用的快照类
  solverSnapshotClass: ''               # 启用求解器时填写其卷快照类
  retainGroups: 2                        # 保留最近两组成功升级或回滚的操作前快照
```

部署环境需要满足以下条件：

| 项目 | 要求 |
| --- | --- |
| 快照组件 | 已启用 VolumeSnapshot API、快照控制器及 CSI 快照能力 |
| 快照类 | 与各自源 PV 的 CSI 驱动一致，`deletionPolicy` 为 `Delete` |
| 权限 | 部署身份具备快照创建、查询和删除，PVC/PV 查询，工作负载控制及 Lease 管理权限 |
| 配额 | 能够同时创建 runtime、auth 及已启用求解器的快照，并容纳尚在保留期内的快照 |
| 操作记录 | `consumer-state` 可写、访问受限且持久保留 |

快照类名称可通过以下命令查看，具体选择需与 PVC 绑定的 PV 驱动核对：

```bash
kubectl --context external get volumesnapshotclass
kubectl --context external -n onto-consumer get pvc
kubectl --context external get pv
```

将示例中的 `external` 和 `onto-consumer` 替换为安装时使用的集群连接名称和命名空间。云侧快照配额不足时，快照创建失败会阻止升级。

在镜像仓库中保留备份引用的镜像，保留时间覆盖备份有效期。

## 2. 执行升级

以下命令在同一个 Bash 终端执行。按[安装指导第 1.2 节](install.md#12-连接集群)准备集群连接，修改变量中的 context、namespace 和 release，连接原安装所在的集群和应用。

### 2.1 解压并设置参数

```bash
cd "$HOME/cce-deploy"
export CONSUMER_PACKAGE="$PWD/consumer-cce-0.1.1-amd64"
export CONSUMER_CONTEXT=external
export CONSUMER_NAMESPACE=onto-consumer
export CONSUMER_RELEASE=consumer

tar -xzf consumer-cce-0.1.1-amd64.tar.gz
cd "$CONSUMER_PACKAGE"
sha256sum -c checksums.sha256
```

校验和全部显示 `OK` 后继续。后续命令均在发布包解压目录执行。

### 2.2 渲染和预检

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

逐条执行，上一条成功后再执行下一条。每条命令均应退出码为 `0`、JSON 中 `status` 为 `succeeded`。检查 plan 返回的 `artifacts` 中的渲染文件，确认 PVC、认证配置、镜像和入口正确。

`preflight` 检查集群权限、节点、PVC、Secret、入口及镜像拉取条件，会创建检查任务。升级快照能力、原卷身份及备份记录目录的完整检查由下一步 `upgrade` 在停写前完成。

<a id="backup"></a>

### 2.3 执行升级

```bash
UPGRADE_ID="consumer-upgrade-$(date +%Y%m%d-%H%M%S)"
bash deploy/install-cce.sh upgrade \
  --context "$CONSUMER_CONTEXT" \
  --namespace "$CONSUMER_NAMESPACE" \
  --release "$CONSUMER_RELEASE" \
  --values ../consumer-values.yaml \
  --resolved-images ../consumer-images.yaml \
  --state-dir ../consumer-state \
  --operation-id "$UPGRADE_ID" \
  --timeout-seconds 900
```

记录返回结果中的 `operationId`，中断后续跑沿用这个编号。入口自动完成以下步骤：

| 阶段 | 执行内容 |
| --- | --- |
| 预检和操作锁 | 获取并持续续租 Lease，检查包、镜像、源卷身份、快照条件及记录目录，保存原工作负载副本数 |
| 停写 | 暂停入口和后台写入，等待在途业务结束，正常停止工作负载；确认相关 Pod 退出、所有数据 PVC 无其他 Pod 使用 |
| 创建快照 | 为所有数据 PVC 创建快照，核验源卷 UID、SnapshotContent 绑定及底层卷身份，等待全部快照为 `readyToUse=true` |
| 保存记录 | 原子写入 `consumer-state/<升级操作ID>/consumer-backup.json`，权限为 `0600` |
| 更新与验收 | 执行维护任务及 Helm 升级，使用原 PVC；检查卷身份、挂载、接口健康及沙箱创建、执行和清理 |
| 恢复服务 | 验收通过后开放入口，记录成功，清理过期快照并释放锁 |

成功结果为 `status: succeeded`、`phase: ready`，备份记录路径通过 `artifacts` 返回。命令退出码非零、超时或未返回有效 JSON 时，按第 3 节检查，避免重复提交升级。

整个快照阶段保持停写。后台循环空闲等待队列时不单独阻塞升级；问答、工具调用及待处理业务任务需要结束。旧版本缺少细分诊断时，入口还需取得应用正常关闭的证据；证据不足时停止流程。

### 2.4 升级后检查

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

bash deploy/install-cce.sh status \
  --context "$CONSUMER_CONTEXT" \
  --namespace "$CONSUMER_NAMESPACE" \
  --release "$CONSUMER_RELEASE"

kubectl --context "$CONSUMER_CONTEXT" -n "$CONSUMER_NAMESPACE" \
  get pods,pvc,volumesnapshot
```

`verify` 应返回 `status: succeeded`、`phase: verified`；`status` 应显示目标发布版本及 `phase: ready`。确认工作负载就绪、原 PVC 仍绑定、同组所有新快照就绪。

随后打开网页，用原账号登录，进入原工作空间，检查知识包、数据源、模型配置和历史会话，并完成一次问答。已启用外部 MCP 时，再验证原地址上的连接及调用。脚本健康检查与这些业务检查分别完成。

## 3. 失败检查与续跑

### 3.1 查看操作状态

在发布包解压目录中，使用第 2 节已设置的集群、命名空间和安装名称执行：

```bash
bash deploy/install-cce.sh status \
  --context "$CONSUMER_CONTEXT" \
  --namespace "$CONSUMER_NAMESPACE" \
  --release "$CONSUMER_RELEASE"

kubectl --context "$CONSUMER_CONTEXT" -n "$CONSUMER_NAMESPACE" \
  get pods,jobs,volumesnapshot
kubectl --context "$CONSUMER_CONTEXT" -n "$CONSUMER_NAMESPACE" \
  get configmap "${CONSUMER_RELEASE}-cce-state" -o jsonpath='{.data.state\.json}'
```

结合命令返回的 `errorCode`、`phase`、本地 `consumer-state/<升级操作ID>/` 记录及集群事件定位原因。

| 失败情况 | 处理方式 |
| --- | --- |
| 停写前预检失败 | 旧服务继续运行；修复配置、权限或资源问题后重新发起 |
| 快照或备份记录失败 | 应用尚未更新、持有有效锁且确认卷无写入时，入口恢复旧服务；再次升级使用新操作 ID 和新快照组 |
| 超时、中断、丢锁或状态不明 | 保留维护状态、快照和记录；先核实阶段、原卷及任务状态 |
| 数据维护、Helm 更新或验收失败 | 保留维护状态和原卷；先检查应用、任务和数据，再决定续跑或恢复 |

### 3.2 续跑未完成操作

仅在确认原操作可续跑后执行：包、values、镜像映射须与中断时一致，原 PVC/PV 身份和快照组不变，要求停写的阶段仍处于停写状态，且没有其他操作持锁。租约过期本身不能证明可以续跑。

```bash
# 将值替换为中断操作的真实 ID，不能重新生成。
UPGRADE_ID=consumer-upgrade-20261023090000-upgrade

bash deploy/install-cce.sh upgrade \
  --context "$CONSUMER_CONTEXT" \
  --namespace "$CONSUMER_NAMESPACE" \
  --release "$CONSUMER_RELEASE" \
  --values ../consumer-values.yaml \
  --resolved-images ../consumer-images.yaml \
  --state-dir ../consumer-state \
  --operation-id "$UPGRADE_ID" \
  --resume "$UPGRADE_ID"
```

入口会重新核验配置指纹、操作记录及快照，只继续可以确认安全的阶段。旧发布包留下的未完成升级记录若使用不同的迁移流程，返回 `RECOVERY_REQUIRED`；需保留维护状态，使用原发布包检查任务、快照和数据状态，确定恢复方式后再操作。数据迁移、Helm 更新或恢复旧服务的执行状态不明时，会要求人工检查。旧服务已经恢复写入，则本次尝试结束，应使用新操作 ID 重新创建整组快照。

换管理机续跑时，准备与原操作内容一致的发布包、values 和镜像映射，沿用原操作 ID，为 `--state-dir` 指定当前管理机上的包外可写目录。工具读取集群中的操作阶段和备份记录；先确认失败阶段允许续跑，再执行原操作的 resume 命令。

## 4. 快照保留与数据恢复

### 4.1 保留规则

默认保留最近两组成功升级或回滚对应的操作前快照，每组包括 runtime、auth 各一份，启用求解器时还包括求解器一份。升级或回滚验收成功后才清理本 release 管理的过期成功组，连同底层快照一起删除。独立备份不参与自动轮转，需人工清理；启用求解器时，两组自动备份共六份快照，而不是两份快照。

失败、未完成和标记为正在恢复的快照组保留；快照不属于业务 Helm release，应用卸载不会顺带删除。清理失败会返回 `warnings`，应用升级结果保持成功，需要另行检查清理问题。

备份记录包含集群和 namespace 身份、发布版本、Chart 版本、镜像、原 PVC/PV UID、底层卷标识及整组快照的绑定、就绪状态。记录与发布包、镜像和配置一起保留，供恢复时核对。

<a id="restore"></a>

### 4.2 从同组快照恢复到新 PVC

先按第 5.1 节设置命令环境。查询备份组，选择要恢复的一组，再查看该组的快照记录。

```bash
kubectl --context "$CONSUMER_CONTEXT" -n "$CONSUMER_NAMESPACE" get configmaps \
  -l "app.kubernetes.io/instance=${CONSUMER_RELEASE},consumer.cce/backup-group=true" \
  -o custom-columns='GROUP:.metadata.name,CREATED:.metadata.creationTimestamp'
BACKUP_GROUP=backup-demo
kubectl --context "$CONSUMER_CONTEXT" -n "$CONSUMER_NAMESPACE" get configmap "$BACKUP_GROUP" \
  -o jsonpath='{.data.backup\.json}'
```

将 `backup-demo` 替换为查询到的备份组名称，核对记录中的状态及快照信息。在 CCE 控制台为 runtime、auth 分别创建新 PVC；备份组包含求解器时同时准备其新 PVC。选择该组对应快照作为数据源，容量至少为快照的恢复容量，等待全部 PVC 为 Bound。

备份源 PVC、PV 须保留，且与备份记录中的身份一致；恢复流程会核验源卷，仅保留快照不足以执行恢复。

复制当前 values 为 `consumer-restore-values.yaml`，只替换 `consumer.persistence.existingClaim`、`sharedAuth.persistence.existingClaim` 及已启用的 `solver.persistence.existingClaim`。保留原 values。恢复沿用当前应用版本和镜像。

```bash
RESTORE_ID="restore-$(date +%Y%m%d%H%M%S)"
bash deploy/install-cce.sh restore \
  --context "$CONSUMER_CONTEXT" \
  --namespace "$CONSUMER_NAMESPACE" \
  --release "$CONSUMER_RELEASE" \
  --values ../consumer-restore-values.yaml \
  --resolved-images ../consumer-images.yaml \
  --state-dir ../consumer-state \
  --backup-group "$BACKUP_GROUP" \
  --operation-id "$RESTORE_ID"
```

脚本检查同组快照来源、新卷身份和挂载条件，停写后检查文件系统、文件锁和 SQLite/WAL，再切换整组数据卷。成功返回 `restored-values.yaml`；将此文件作为后续验证、升级的 values，原卷继续保留。

失败时先看 `phase`、`errorCode`、`message`。可确认的切换失败会尝试切回原卷并检查服务；状态不明、超时或丢锁时保持现场。回切记录分为停止新卷服务、恢复原配置、验收原卷、恢复入口；回切中断后以原操作编号续跑，完成回切后报告原恢复操作失败。修复后沿用同一恢复配置、操作编号，移除 `--backup-group`，追加 `--resume "$RESTORE_ID"`；备份组从集群操作记录读取。记录显示已回切并结束的操作，应使用新编号重新开始。

## 5. 独立备份与应用回滚

### 5.1 设置命令环境

在部署机执行，替换包目录、context、namespace、release 为当前安装的实际值。保留当前发布包及镜像摘要引用；在备份保留期间保持对应镜像可拉取。Secret 引用保存在配置中，其内容由环境的备份机制保留。

集群连接按[安装指导第 1.2 节](install.md#12-连接集群)准备。

备份、应用回滚和数据恢复使用的发布包，其 Chart 版本须与当前安装一致。首次操作使用当前部署的镜像映射；备份和应用回滚使用当前部署的 values，数据恢复按第 4.2 节复制 values 并只替换 PVC 名称。

```bash
export CONSUMER_PACKAGE="$HOME/cce-deploy/consumer-cce-0.1.1-amd64"
export CONSUMER_CONTEXT=external
export CONSUMER_NAMESPACE=onto-consumer
export CONSUMER_RELEASE=consumer
cd "$CONSUMER_PACKAGE"
```

换终端或管理机后，先完成上述设置，再查询集群操作记录：

```bash
kubectl --context "$CONSUMER_CONTEXT" -n "$CONSUMER_NAMESPACE" \
  get configmap "${CONSUMER_RELEASE}-cce-state" -o jsonpath='{.data.state\.json}'
```

核对操作类型和阶段，将原 `operationId` 填入对应变量：备份及恢复运行使用 `BACKUP_ID`，数据恢复续跑使用 `RESTORE_ID`，回滚续跑使用 `ROLLBACK_ID`。例如 `BACKUP_ID=backup-demo`，其中 `backup-demo` 替换为记录中的原编号；续跑时跳过后文生成新编号的赋值命令。

### 5.2 人工停写并备份

先查看当前操作状态；仅在没有未完成操作时开始。停写命令记录原副本数、入口和 PVC 身份，关闭新请求，等待在途任务结束，依次正常停止 frontend、runtime、求解器和 auth。原来停止或已缺失的工作负载保持原状。

```bash
bash deploy/install-cce.sh status \
  --context "$CONSUMER_CONTEXT" \
  --namespace "$CONSUMER_NAMESPACE" \
  --release "$CONSUMER_RELEASE"
BACKUP_ID="backup-$(date +%Y%m%d%H%M%S)"
python3 deploy/lib/manual_maintenance.py stop \
  --context "$CONSUMER_CONTEXT" \
  --namespace "$CONSUMER_NAMESPACE" \
  --release "$CONSUMER_RELEASE" \
  --values ../consumer-values.yaml \
  --resolved-images ../consumer-images.yaml \
  --state-dir ../consumer-state \
  --operation-id "$BACKUP_ID"
bash deploy/install-cce.sh backup \
  --context "$CONSUMER_CONTEXT" \
  --namespace "$CONSUMER_NAMESPACE" \
  --release "$CONSUMER_RELEASE" \
  --values ../consumer-values.yaml \
  --resolved-images ../consumer-images.yaml \
  --state-dir ../consumer-state \
  --operation-id "$BACKUP_ID" --confirm-writes-stopped
```

停写成功的阶段为 `maintenance-stopped`。备份成功的阶段为 `backup-complete`，返回同组快照记录和部署材料路径。两种结果均保持服务停止。恢复运行前，查询集群操作记录，核对操作编号和停写前的服务状态：

```bash
kubectl --context "$CONSUMER_CONTEXT" -n "$CONSUMER_NAMESPACE" \
  get configmap "${CONSUMER_RELEASE}-cce-state" \
  -o jsonpath='{.data.state\.json}' | python3 -m json.tool
```

停写前的服务状态位于记录的 `maintenance.original` 中。

备份失败后保持停写。处理错误后执行原备份命令，追加 `--resume "$BACKUP_ID"`；重新核验整组快照和部署材料后才报告成功。停写命令中断时以原编号重跑 stop，不手工删除状态。

### 5.3 恢复原运行状态

备份成功，或决定放弃本次备份且确认相关任务已结束后，执行：

```bash
python3 deploy/lib/manual_maintenance.py restart \
  --context "$CONSUMER_CONTEXT" \
  --namespace "$CONSUMER_NAMESPACE" \
  --release "$CONSUMER_RELEASE" \
  --values ../consumer-values.yaml \
  --resolved-images ../consumer-images.yaml \
  --state-dir ../consumer-state \
  --operation-id "$BACKUP_ID"
```

命令取得操作锁，按原状态启动 auth、求解器、runtime 和 frontend，检查就绪及健康后恢复原入口。原来停止的服务和关闭的入口保持原状；部分工作负载缺失时只恢复记录中的资源，并报告完整验证未执行的提示。结果 `phase=ready` 表示原状态恢复。恢复失败时入口保持关闭，处理原因后以同一编号重跑 restart。此后再次备份使用新的操作编号。

备份目录中的 `consumer-backup.json` 保存快照和来源身份。`deployment/` 中的 `values.yaml`、`images.yaml`、`release.yaml` 和 `services.json` 分别保存部署配置、镜像映射、版本和服务状态，`materials.json` 保存这些材料文件的摘要。独立备份由运维人员明确清理，升级轮转不会自动删除。

### 5.4 应用回滚

使用升级后保留的当前发布包和当前配置执行，目标由部署状态中的前一版本记录确定：

```bash
ROLLBACK_ID="rollback-$(date +%Y%m%d%H%M%S)"
bash deploy/install-cce.sh rollback \
  --context "$CONSUMER_CONTEXT" \
  --namespace "$CONSUMER_NAMESPACE" \
  --release "$CONSUMER_RELEASE" \
  --values ../consumer-values.yaml \
  --resolved-images ../consumer-images.yaml \
  --state-dir ../consumer-state \
  --operation-id "$ROLLBACK_ID"
```

脚本先确认旧镜像可用，停写并备份当前数据，再切换旧镜像、验收和恢复入口；当前 Chart、配置和数据卷保留，不执行 Helm 历史 revision 回滚，也不恢复旧数据。MCP 随 backend 切换；升级新加入的服务保持当前镜像。成功后状态中的应用版本与镜像一致。后续镜像映射沿用操作目录中的 `recovery-images.yaml`。需要恢复历史数据时，另按第 4.2 节操作。

备份或回滚失败保持停写，不报告成功。修复后运行原命令并追加 `--resume "$ROLLBACK_ID"`，从记录阶段继续；已切换镜像的阶段会重新验收后才开放访问。
