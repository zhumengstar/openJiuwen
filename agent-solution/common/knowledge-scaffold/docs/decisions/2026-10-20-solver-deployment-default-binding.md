# Solver 部署默认 Binding

## 背景

Consumer 发起求解前，`DurableSolverBindingResolver` 必须在当前 workspace 内找到恰好一条已启用、且与问题族、版本兼容的 Binding Revision。Revision 不可变，按配置摘要幂等，`solve_jobs` 通过外键引用它，作业历史因此可以审计。

Revision 由工作区所有者或全局管理员通过 `POST /api/solver/bindings` 逐个工作区登记。登记之前，新工作区第一次求解都会失败（`solver_binding_not_configured`）。然而单 Solver 部署里，这个 Solver 的地址、凭据引用和 Allowlist 早已写在部署配置中，再要求管理员逐个工作区登记同一条配置，并不能带来额外的控制。

## 决策

新增部署开关 `SOLVER_DEFAULT_BINDING_ENABLED`，默认关闭。开启后，由 `DeploymentDefaultBindingProvisioner`（`plugins/solver/backend/solver_coordination/binding_provisioning.py`）为工作区补充一条“部署默认 Binding”。

### 来源与内容

- 地址取自 `SOLVER_DEFAULT_BINDING_ENDPOINT`，凭据引用复用 `SOLVER_SERVICE_CREDENTIAL_REF`。仓库中只保存凭据引用，不保存任何密钥。
- 连接器类型、API 版本和问题族使用 OR-Tools Connector 自带的常量。
- `capability_fingerprint` 与 `neutral_limits` 在登记时通过 `GET /api/v1/capabilities` 从 Solver 实时读取，因此登记下的 Revision 总是描述当时实际提供服务的那个 Solver。求解前的能力握手仍照常进行。

### 标识与不可变

- Revision ID 为 `deployment-default-` 加配置规范 JSON 的 SHA-256 前 32 位十六进制。同一个 Solver 总是映射到同一行；重复登记幂等。
- Solver 升级后，能力指纹会变化，于是新增一行。旧行保持不变，旧作业仍引用旧行。旧行不会再被选中，所以不会出现“选择不唯一”的问题。
- `deployment-default-` 前缀保留给部署默认 Binding 使用，`POST /api/solver/bindings` 拒绝以它开头的 `binding_revision_id`（`solver_binding_invalid`）。

### 选择规则（仅限动态选择）

- 只看管理员 Revision，即不带该前缀的 Revision。
- 工作区内只要存在管理员 Revision，就完全按管理员 Revision 选择。这包括已禁用的 Revision：管理员禁用即表示拒绝，系统不会再自动补登。
- 工作区内没有管理员 Revision、且开关开启时，才登记或复用部署默认 Binding。
- 开关关闭时，已经登记的部署默认 Revision 一律不参与选择，行为与旧版本完全一致。

### 就绪检查

- `GET /api/solver/readiness` 和求解卡片的就绪状态与求解共用同一个 Resolver。工作区没有管理员 Revision、且开关开启时，按部署默认 Binding 判定。
- 就绪检查只在本地判定问题族、版本、声明能力和凭据引用能否解析，不访问 Solver，也不写入 Revision。限额和能力指纹只能在求解时按 Solver 实时能力确认。

### 启动校验（失败即关闭）

- 开关取值非法、开启时缺少地址或凭据引用、地址不符合 Host/端口 Allowlist：启动失败。
- 固定了 `SOLVER_BINDING_REVISION_ID` 时又开启开关：启动失败，因为固定 Revision 与自动补登互相矛盾。
- 运行期间 Solver 不可用或不支持该问题族时，本次解析失败，不写入任何 Revision。

## 备选方案

- **只靠管理员通过 `POST /api/solver/bindings` 登记。** 每个工作区都要管理员介入，单 Solver 部署下没有带来额外控制，新工作区无法直接使用。该接口仍是多 Solver、多租户场景下的长期方案，与本决策共存：管理员一旦在某个工作区登记了 Revision，该工作区就自动退出默认 Binding。
- **在配置里写死指纹。** 每次 Solver 升级都要同步改配置，不改就会导致握手失败，等于把漂移风险转给了运维。

## 影响

- 单 Solver 部署打开开关后，新工作区第一次求解时自动获得 Binding，无需人工介入。
- 每次自动登记都会写一条 INFO 日志，包含 Revision ID 和工作区；作业仍通过外键关联到具体 Revision，审计链完整。`GET /api/solver/bindings` 同样列出自动登记的 Revision。
- 打开开关意味着：凡是能调用求解的工作区，都可以使用该部署的 Solver。需要按工作区限制时，登记后禁用一条管理员 Revision 即可拒绝，或者保持开关关闭。
- 发布与源码 Solver Overlay 均默认关闭，需要部署方显式打开。
