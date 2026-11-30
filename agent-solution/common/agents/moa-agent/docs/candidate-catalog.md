# 候选目录与部署边界

MOA 提供候选加载、路由、规划和执行机制，不预设行业或组网层级。
“当前智能体”“调用方”“下游服务”描述一次调用中的相对角色，同一 MOA 实现可处于任意位置。
L1/L2 拓扑、服务注册和领域能力由应用部署确定，示例在 `moa_demo` 仓库中维护。

## 部署资源

框架默认加载 `classpath:candidates/empty.yaml`，内容为 `candidates: []`。
未配置业务候选时不提供内置可执行能力；应用须显式接入自己的业务目录。
部署应用通过既有属性指定自己的 classpath 资源、磁盘路径或 file URI：

```yaml
moa:
  orchestration:
    candidate-pack: ${MOA_CANDIDATE_PACK:classpath:candidates/application.yaml}
```

也可注册 `CandidatePack` Bean 接管目录，默认自动配置会退让。指定的资源缺失或格式非法时拒绝加载，
不回退到示例资源或测试夹具。环境变量和配置属性名保持不变。

候选包定义稳定 ID、名称、描述、风险、资源类型和执行路由；ID 和文件名不编码组网层级。
以下仅演示格式，部署时须注册对应的远端服务：

```yaml
candidates:
  - id: cap.document.lookup
    name: 查询文档
    description: 查询授权范围内的文档
    utterances: [查找文档]
    keywords: [文档]
    risk: LOW
    kind: AGENT
    versatile: {adapter: document-service, intent: 查询文档}
```

## 业务示例

业务候选、服务注册和 profile 配置由 `moa_demo` 仓库维护。
部署应用显式加载自己的候选资源，并注册候选执行所需的远端服务或本地 Skill。
业务资源的导出、合并与校验方式以业务仓文档为准，框架不依赖其文件名或目录结构。
具体哪一个部署是入口或下游节点，由业务仓的服务注册、候选路由和部署方式决定。

## 回归测试

框架测试使用 `src/test/resources/fixtures/routing.yaml`。
它使用工作区容量、会议改期、活动取消、工时分配和场地预订等通用场景，覆盖多候选澄清、风险确认、规划和中断恢复。
测试显式加载此路径，不覆盖框架默认目录，也不依赖另一个仓库或运行中的业务服务。
该夹具不随正式 JAR 发布，不作为业务目录的同步副本；业务目录的修改由业务仓测试验证。

默认空目录与配置加载由 `IntentCandidateConfigurationTest`、`BootSmokeTest` 验证；
已有规划、路由和 HTTP 集成用例继续使用测试夹具验证执行机制。
升级时应删除部署中的旧 `classpath:candidates/l1-pack.yaml` 引用，改为业务应用自己的候选资源。
