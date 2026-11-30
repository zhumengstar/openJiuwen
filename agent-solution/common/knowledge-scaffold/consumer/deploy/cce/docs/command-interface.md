# 部署命令接口

`deploy/install-cce.sh` 管理一个知识消费 release，既可由运维人员直接执行，也可由自动化工具调用。运行条件及安装准备见 [安装指导](install.md)。

## 参数与操作

| 参数 | 含义 | 填写要求 |
| --- | --- | --- |
| `--context` | kubeconfig 中连接目标集群的配置名称 | 必填，使用 `kubectl config get-contexts` 查看。 |
| `--namespace` | 应用部署命名空间 | 必填，提前创建。 |
| `--release` | 本次安装的 Helm release 名称 | 必填，同一安装的后续操作沿用。 |
| `--values` | 环境配置文件路径 | plan、preflight、安装、升级、验证、备份、回滚、恢复必填，例如包外的 `consumer-values.yaml`。 |
| `--resolved-images` | 镜像地址及digest映射文件路径 | plan、preflight、安装、升级、验证、备份、回滚、恢复必填，例如包外的 `consumer-images.yaml`。 |
| `--operation-id` | 本次操作的唯一标识 | 除status外必填；独立操作使用新ID，续跑使用原ID。 |
| `--state-dir` | 本地操作及备份记录输出目录 | 除status外必填；选择包外的可写目录，换管理机时可使用新目录。 |
| `--timeout-seconds` | 命令使用的等待超时参数（秒） | 可选，须为正整数，默认900。 |
| `--resume` | 继续未完成的安装、升级、备份、回滚、恢复或卸载 | 仅确认可续跑后填写原操作ID，同时保持 `--operation-id` 一致。 |
| `--backup-group` | 集群中的备份组标识 | 首次 restore 必填；续跑通过原操作 ID 读取已记录的备份组，不传此参数。 |
| `--confirm-writes-stopped` | 确认已完成人工停写 | 仅 backup 使用，须先完成停写操作。 |
| `--chat-interactive` | 健康验证后追加交互问答 | 仅 verify 使用，可选。 |
| `--interactive` | 从终端读取问答验证凭据 | 仅 synthetic-chat 使用，可选；省略时从环境变量读取。 |
| `--since` | 容器日志的时间窗口 | logs export 使用，默认 `2h`；不限制文件日志。 |
| `--lock-holder` | 外部工具已持有的操作锁标识 | 自动化调用时使用，直接部署通常省略。 |


```bash
bash deploy/install-cce.sh plan \
  --context example-context --namespace onto-consumer --release consumer-demo \
  --values /path/to/consumer-values.yaml \
  --resolved-images /path/to/consumer-images.yaml \
  --operation-id install-demo --state-dir /path/to/state \
  --timeout-seconds 900
```

以上均为示例参数，实际取值由部署人员填写。`state-dir` 和部署配置文件放在发布包目录之外。

| action | 行为 |
| --- | --- |
| `plan` | 离线校验发布包、参数与镜像映射，渲染 YAML，不连接集群。 |
| `preflight` | 检查当前部署所需权限、资源、存储拓扑和镜像拉取条件。 |
| `install` | 准备数据目录并检查文件系统能力，保留已有文件，部署业务资源并检查运行结果；已有 release 拒绝覆盖。 |
| `upgrade` | 强制停写并创建 runtime/auth 及已启用求解器的同组 PVC 快照，保存备份记录后更新业务资源，验收通过再开放业务；保留源 PVC。 |
| `status` | 查询实际部署状态、版本和端点，不依赖原安装包或配置文件。 |
| `verify` | 验证运行状态及沙箱创建执行清理；`--chat-interactive` 追加交互问答。 |
| `logs export` | 导出当前及重启前容器日志、已有文件日志到本地 ZIP；`--since` 默认 `2h`。 |
| `synthetic-chat` | 执行一次合成问答并清理临时会话；`--interactive` 从终端读取凭据。 |
| `uninstall` | 清理应用资源和安装状态，保留存储、密钥、快照及配置。 |
| `backup` | 人工停写后创建完整快照组；要求 `--confirm-writes-stopped`，成功后保持停止。 |
| `rollback` | 从记录取得旧镜像，停写并备份当前数据，再切回应用版本。 |
| `restore` | `--backup-group` 选择集群中的备份，values 引用从同组快照创建的新 PVC；检查后切换并验收。 |

恢复未完成操作时使用原 `operation-id` 并附加 `--resume <operation-id>`。安装、升级、备份、回滚和数据恢复按各自流程核验发布包与配置摘要、资源身份及阶段记录，涉及快照时核验对应备份组。卸载续跑核验操作记录、待清理资源的归属和身份。需要持续停写的阶段，须确认停写状态和操作锁有效后才能继续。

## 结果与状态

标准输出为一个 `cce-operation/v1` JSON，日志写标准错误。结果包括 `operationId`、`side`（固定为 `consumer`）、`action`、`status`、`releaseName`、`namespace`、`releaseVersion`、`chartVersion`、`phase`、`errorCode`、`message`、`retryable`、`endpoints` 和 `artifacts`。退出码为 0 且 `status=succeeded` 才表示成功；非零退出、超时或没有有效 JSON 均不能判为成功。`warnings` 表示非阻断的告警。

本发布包通过 `cce-release/v1` 声明版本和镜像，通过 `cce-endpoints/v1` 声明服务及 API 版本；`plan/status` 返回实际服务名称、namespace 和端口。调用者读取这些结果，不猜测资源名称。

操作状态保存在当前 namespace 的 `<releaseName>-cce-state` ConfigMap，并写入本地 `state-dir`。状态描述当前 release 的实际版本、资源身份、操作阶段及已完成维护任务；恢复以实际集群资源和数据记录为依据，不只依赖本地文件。

## 操作互斥与自动化调用

会创建检查资源或改变部署的操作使用当前 namespace 的 `<releaseName>-cce-operation` Lease。直接执行时，入口负责获取、续租和释放该锁。`plan/status` 和日志导出不获取变更锁。

外部工具可预先持有同一个锁，再传入 `--lock-holder <holderIdentity>`。入口核验当前 release 锁的持有者和有效期；外部工具负责续租及最终释放。丢失租约后，入口阻止新的变更阶段；已有快照及操作阶段仍依赖持久化记录核验，租约过期不意味着可以立即重放操作。

外部工具负责自己的编排决策，只调用本入口执行当前 release 的操作。本入口报告当前操作结果，保留自身的资源和数据保护，不代表其他部署的结果。

`upgrade` 使用 values 中的 `upgradeBackup.runtimeSnapshotClass`、`upgradeBackup.authSnapshotClass`，启用求解器时还使用 `upgradeBackup.solverSnapshotClass`。`upgradeBackup.retainGroups` 默认 2，适用于成功升级及回滚的自动备份组，不清理独立备份。整组快照及 `<state-dir>/<operation-id>/consumer-backup.json` 全部成功才允许升级；记录文件以 `0600` 权限原子写入，路径通过 `artifacts` 返回。准备条件、保留策略和恢复步骤见 [升级与恢复](upgrade-and-recovery.md)。

## 日志与问答

在发布包目录执行，示例 `external`、`onto-consumer`、`consumer` 分别替换为实际安装的 context、namespace 和 release：

```bash
bash deploy/install-cce.sh logs export --since 2h \
  --context external --namespace onto-consumer --release consumer \
  --operation-id logs-demo --state-dir "$HOME/cce-deploy/consumer-state"
bash deploy/install-cce.sh synthetic-chat --interactive \
  --context external --namespace onto-consumer --release consumer \
  --operation-id chat-demo --state-dir "$HOME/cce-deploy/consumer-state"
```

日志包位于 `<state-dir>/log-bundles/consumer-logs-<operation-id>.zip`，由 `artifacts` 返回。文件日志按整文件导出；时间窗口仅作用于容器输出。部分来源失败通过 `warnings` 和包内清单报告；全部来源失败返回非零退出码。每次导出使用新操作编号。

非交互问答省略 `--interactive`，在终端设置 `OPSCTL_VERIFY_USERNAME` 和 `OPSCTL_VERIFY_PASSWORD`；用户名默认 `admin`。请求超时为 60 秒。成功要求 HTTP 200、`status=success` 和非空 `run_id`；临时会话清理失败仅产生告警。临时端口转发结束后自动关闭。问答与停写操作互斥。

独立备份的人工停写、续跑和恢复原状态命令见[升级与恢复](upgrade-and-recovery.md)。备份成功后保持停写，需执行恢复运行操作。
