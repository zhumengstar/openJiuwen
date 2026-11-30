# 规划候选显式关联

## 职责边界

| 环节 | 职责 |
| --- | --- |
| IntentRecognition | 基于本次 query 与服务带出上下文返回意图候选 |
| CapabilityDiscovery | 慢路径规划前召回完整候选范围 |
| 规划模型 | 分解 todo，为每项显式选择一个或多个 candidate_ids |
| stage_plan | 校验任务和候选引用，原子提交整份草稿 |
| stage_bind_next | 唯一候选自动绑定；多个候选通过用户交互澄清 |

已移除 TaskCandidateSelector、默认关键词筛选及其 Bean 装配，stage_plan 不再隐式补全候选。
召回 SPI 仍可由业务实现接管，模型只能在该 SPI 返回的本轮快照中选择。

## 召回输入

接口统一为 `recall(RoutingAnalysisInput input, List<CandidateCard> routingCandidates)`，
与意图识别、任务数判断、意图仲裁使用相同的输入类型，不再保留字符串重载或嵌套 Input 类型。
input.query() 是用户原始输入，input.serviceLeadOut() 是本轮服务带出只读快照，
routingCandidates 是本轮意图识别、仲裁或交接确定的只读候选，不包含历史候选。
默认目录实现直接复用非空路由候选，只有候选为空时才按原始 query 匹配目录；不重新加入已被路由筛掉的能力。
因此“好的”等上下文回复不会因缺少业务关键词而丢失已识别候选。
业务只需实现这一方法，即可自行决定完整候选范围；调用外部模型或服务时可用 input.modelData() 获取公开投影。
独立调用规划器 beginRequest(session, query) 时同样提供上下文快照，routingCandidates 为空列表。

所有慢路径（含 COMPOSE 交接、快路径不支持时的回退）均调用召回 SPI；
交接范围和用户历史明确选择只能收窄其结果，不能补入集合外能力。
快路径不调用此 SPI；规划重试、绑定与中断恢复复用快照，不按拆分后的 query 重新召回。

## stage_plan 契约

```json
{
  "tasks": [
    {"query": "查询容量", "candidate_ids": ["cap.workspace.capacity.query"]},
    {"query": "取消", "candidate_ids": ["cap.conference.cancel", "cap.event.cancel"]}
  ]
}
```

每项 candidate_ids 必填且非空，只能包含本轮候选集合中的非空字符串 ID，不能重复。
缺失、空列表、类型错误、重复或集合外 ID 均拒绝整份计划，不提交部分 todo、不发布部分任务清单。
模型应根据错误修正规划；能力不足时应说明限制，不能删除用户目标来绕过校验。

单任务也遵守相同规则：保留模型提交的有效候选，不再覆盖为整个召回集合。
单任务 query 仍保留用户原文；多任务 query 是分解后的独立业务请求。
模型结合 query、服务带出公开对话和候选描述明确选出唯一能力时，可以只提交一个 ID；
仍有歧义则提交多个 ID，交由 stage_bind_next 澄清，不能仅因某服务曾展示过就选择它。

框架用本轮候选原卡完成绑定，不允许模型改写 adapter、intent、risk 或资源。
唯一候选自动绑定后仍经过 stage_finalize 和 stage_execute_next；
低风险按现有策略自动批准，高风险整单确认和下游操作确认保持有效。
服务带出肯定回复与候选选择均不替代操作授权。
