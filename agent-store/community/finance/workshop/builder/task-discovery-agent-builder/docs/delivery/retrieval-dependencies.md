# 混合检索依赖、配置与许可证

## 交付边界

OpenSearch 是来源侧可重建查询投影，不是原始数据、权限事实或知识治理的所有者。来源适配器
在索引前生成稳定 chunk、locator、版本与 ACL；查询时在关键词和向量召回前应用同一 ACL；
Evidence 打开时按当前 Access Context 再次鉴权。删除投影不会删除来源事实，可从来源重新构建。

证据回查同时检查当前来源可见性和文档 ACL。内容同步将 PENDING 台账作为读取屏障：
新快照已确认但 Embedding、台账准备或投影发布尚未成功时，查询返回 blocked，旧证据不返回正文，
不能降级读取旧索引。当前投影与台账中的目标版本一致后才允许读取；最终台账提交失败但新投影已发布时，
可读取这一已核对的版本并在下次同步补齐台账。

持久化部署必须使用 SQLite 等持久台账，并在**暴露查询/证据端口前**将同一来源、台账和投影重新装配为
`ContentSyncCoordinator` 并完成同步。协调器构造时安装读取屏障，重启后也会读取原 PENDING 状态；
不要绕过端口直接查询 OpenSearch alias。台账写入失败时当前进程拒绝读取；若此时重启，必须先重新同步，
不能把旧台账当成来源最新状态。该屏障刻意牺牲未完成同步期间的可用性，包括只新增内容的更新。

投影指纹包括 Embedding provider/model/dimension、`embedding_revision`、切分长度和投影/切分实现版本。
同名模型权重或未体现在名称中的处理参数变更时，调用方应递增 `embedding_revision`；更换模型、维度或
切分长度会自动重建，来源内容版本校验仍独立保留。OpenSearch 的映射维度须与新 Embedding 配置一致。

摄取输入必须显式提供 ACL、带时区的观察时间和完整原文定位；即使文档允许全员访问，也必须
显式传入 `"*"`。任一文档缺少必需元数据、内容为空或无法生成片段时，整个批次失败，不创建或
切换残缺投影。

基础 wheel 不包含检索依赖。`retrieval` extra 提供 OpenSearch Python 客户端，开发组合固定
到 OpenSearch `2.19.6`。客户端通过公开的 3.x→OpenSearch 2.x 兼容范围使用，不把客户端
对象暴露到 `SourceQueryAdapter` 之外。

## 依赖清单

| 组件 | 版本/范围 | 用途 | 许可证 | 交付方式 |
|---|---|---|---|---|
| OpenSearch | 2.19.6 | BM25、k-NN 与版本化查询投影 | Apache-2.0 | 可选本地容器/行内托管 |
| opensearch-py | >=3.2,<4 | OpenSearch Python API | Apache-2.0 | `retrieval` extra |
| Qwen3 Embedding | 部署环境确认 | 文档与问题向量 | 模型许可证由部署方复核 | 可替换 Provider，不随包 |
| Reranker | 部署环境确认 | 已授权候选可选精排 | 模型许可证由部署方复核 | 可替换 Provider，不随包 |

确定性本地 Embedding 仅用于无网络单元测试，不用于业务答案或生产质量声明。

## 运行与降级

- `keyword`：仅 BM25；不调用 Embedding。
- `vector`：Embedding + k-NN；强制依赖失败时返回 `blocked`。
- `hybrid`：BM25 与 k-NN 并行召回，应用侧确定性 RRF 融合，可选精排。
- Profile 允许时，Embedding、向量查询或精排失败可降级为 BM25，返回 `degraded` 与稳定原因码。
- Profile 声明 `vector_required=true` 时失败关闭，不静默降级。
- 对外披露的连接级别取来源能力、索引、实际使用的 Embedding 和 Reranker 中的最低可信级别；
  production 来源若组合了 reference/sandbox 组件，查询在召回前以 `connection-level-mismatch`
  阻断，不得把本地确定性组件的成功冒充为 production。

阶段收据只包含阶段、状态、候选计数、版本、耗时、模型标识和原因码，不包含无权文档、
提示词、身份明文、endpoint 或异常原文。

## 生产前置

生产宿主需要提供受保护的 OpenSearch、Embedding/Reranker Provider、可信身份、来源级 ACL
语义、索引生命周期、容量与备份。仓库组合只证明接口、原子发布、授权前置和受控降级行为，
不表示真实行内数据或模型已完成验收。
## 查询过程中的投影代次

授权检索在召回开始时保存 `read_generation`，返回候选或证据前同时检查台账
可读性及代次一致性。代次包含物理索引名和当前组合实例的发布计数；因此
关键词召回后成功撤回/收权、向量或 reranker 等待期间发布、甚至切换后又
回到原索引，都不能把旧的在途结果作为正常候选返回。代次变化返回空候选、
`blocked`、`retryable=true` 和 `projection-generation-changed`，由调用方重试。

查询代次是请求内局部值，不保存在共享适配器状态。自定义 SearchProjectionStore
须实现只读 `read_generation`，且成功发布时原子地更新本地发布计数；内存与
OpenSearch 参考实现均已提供。此计数不是跨进程协调机制：外部发布方必须
使用同一受管发布/台账流程，禁止原地修改已发布索引或绕过该流程切换 alias。
本轮验证包含受控 OpenSearch 传输，未替代真实服务或生产并发验收。
