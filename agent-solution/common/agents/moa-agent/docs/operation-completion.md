# 统一操作完成通知

业务操作完成、事实记录、问答历史及审计统一注册 `com.moaagent.agent.execution.OperationCompletionListener`。
框架在 NativeSkillConfiguration 和 MoaRuntimeAutoConfiguration 中注入同一组监听器，按 Spring orderedStream 顺序同步通知。
不保留旧委派响应或 Skill 专用完成 SPI，也不保留兼容转发。

```java
@Bean
OperationCompletionListener recordCompletion(BusinessActivityRepository repository) {
    return (event, context) -> {
        if (event.result().status() == OperationCompletion.ExecutionStatus.SUCCEEDED) {
            repository.recordIfAbsent(event.eventId(), event.operation().name(), event.result().output(), event.metadata());
        }
    };
}
```

BusinessActivityRepository 是业务自定义接口。框架不提供领域状态判断、事实字段映射或业务台账。
示例中的 recordIfAbsent 应在数据库内使用唯一约束/原子写入，而不是先查询再无锁插入。

## 操作与任务边界

OperationCompletion 表示一次 operation 调用已结束，不表示整个 Skill、A2A 会话或计划任务完成。
选用 Operation 而非 Execution，避免把完成通知误解为整条执行流程办结。
一个 Skill 可以执行多个独立操作，包括非 terminal 操作；每个操作分别通知。
nextOperation 链作为一个入口操作，只在末步处理完成后通知一次，内部步骤不额外发布。
直接 A2A 的一次最终响应是该次委派操作的结束；不据此推断远端其他会话或整个业务流程已完成。

| 路径 | 唯一通知点 | source |
| --- | --- | --- |
| Skill → SCRIPT | SkillActionRail 校验输出和摘要、保存操作回执后 | SKILL_SCRIPT |
| Skill → A2A | SkillActionRail 恢复执行、处理输出和摘要、保存操作回执后 | SKILL_A2A |
| 直接 A2A（快路径或计划任务） | StagePlanningRail 判定执行状态、保存任务与回执后 | DIRECT_A2A |
| 本地 Skill 外层任务结束 | 不重复发布操作完成事件 | 无 |

成功执行发布 SUCCEEDED。已启动的 Skill 操作执行/契约失败后发布 FAILED，output 为 null，不透传未经校验的结果。
Skill 默认将下游切换交给父 MOA 并进入 SUSPENDED，不产生本次操作完成事件，
也不调用结果加工脚本或补造成功事实；先前已完成步骤的记录保持有效。
直接 A2A 最终应答判定失败时也发布 FAILED，保留适配器返回值供历史与诊断使用。
确认、澄清、等待、操作尚未开始的参数/授权拒绝、任务级取消和跳过不产生操作成功通知，也不凭空生成已执行的操作。
ExecutionStatus 中的 CANCELLED 保留给明确的操作级取消结果；当前任务级 cancel_skill 不产生该事件。
执行状态沿用框架既有判定，不是业务操作提交的证明；上游适配器必须正确区分中断/等待与最终响应。

## 结果与上下文

OperationCompletion 按职责聚合为以下四个顶层成员；Identity、Operation、Result 是事件内的不可变 record。
Java API 和事件 JSON 均使用分组结构，不保留旧的平铺构造器和字段访问方法。

| 顶层成员 | 内容 | 职责 |
| --- | --- | --- |
| identity | executionId、invocationId、parentInvocationId、todoId | 调用关联与本地计划节点身份 |
| operation | name、source | 操作名称与执行来源 |
| result | status、output、receipt | 执行终态、处理后的结果与运行时回执 |
| metadata | 请求元数据 Map | 完成时当前请求的只读快照 |

- identity.invocationId：执行前即可确定的调用身份。直接 A2A 为 sessionId:todoId，仅作为内部调用身份，不发送外部幂等字段；Skill 为 executionId:工具callId:入口operation。中断恢复、nextOperation 链和回执重放沿用同一身份，不使用输出内容或结果 revision 去重。
- eventId()：identity.invocationId + `:operation:completed`，保留为顶层派生 API。不同工具调用即使输入输出相同也不合并。
- identity.executionId：关联本地执行及任务。Skill 的 identity.parentInvocationId 为所属 Skill executionId；直接委派在当前进程没有已验证父调用时为 null。
- identity.todoId：所属本地 StagePlan.Todo 的节点 ID，不是 A2A 协议的远端 taskId，不能用于查询或取消远端 A2A 任务。
- operation.name：Skill 配置入口名称，或直接委派的 capabilityId。消费者按自己的能力/操作定义解释，不按文案猜测。
- operation.source / result.status：执行来源及终态，不包含 TASK/OPERATION 层级切换。source 供诊断，不应作为业务去重条件。
- result.output：Skill 末步处理后的 data；直接 A2A 为适配器返回的对象、列表、标量或文本。JSON 字符串仍保留为字符串，不强制转成业务 Map，不聚合 Skill 中间输出。
- result.receipt：Skill 的 operation/version/result_ref/summary/success 回执或失败描述；直接 A2A 的 status/planRevision/capabilityId。它不是第二份业务结果。
- answer()：保留为顶层派生 API，统一获取可用于对话历史的公开应答。直接 A2A 返回 result.output（含失败应答，保持对象/列表/标量/文本类型）；Skill 返回 result.receipt.summary，没有 summary 时返回 result.receipt，不回退到私有 result.output。返回类型为 Object，Map/List 同样递归只读。
- metadata：完成时当前请求的元数据快照，不是 agent-loop history。result.output / result.receipt / metadata 中的 Map/List 递归只读。

回调为 `onCompleted(OperationCompletion completion, OperationCompletionContext context)`。
context 单独提供当前 Session 和 query：直接 A2A 是委派 query，Skill 是入口操作 title，不是模型历史或整个用户请求。
Session 是同步回调的活动上下文，供业务记录自己的有界历史等状态；不要异步持有，不要改写框架执行状态。
业务需要异步处理时只传不可变事件或自行构造的业务快照，不能传 Session。
事件不包含未经处理的 Skill A2A 原始响应；结果脚本过滤的字段不会自动补齐。
answer() 是本次操作的公开应答/摘要，不是整个 agent-loop 的最终回答，也不保证是前端实际显示的文案。
Skill 结果脚本的 message 流式文案与模型后续生成的文本不属于本 API；需要业务原始数据时显式使用 result().output()，不要把它直接送入意图识别。

```java
String localTodoId = completion.identity().todoId();
String operationName = completion.operation().name();
OperationCompletion.ExecutionStatus status = completion.result().status();
Object publicAnswer = completion.answer();
Object businessOutput = completion.result().output();
```

## 多监听器与 demo

多个监听器可以同时注册：支持模块筛选成功操作、解释自身结果协议并记录事实；意图历史模块记录对话，失败应答也可保留。
业务的意图历史监听器统一调用 answer()，不自行按 source 解析，也不将私有 Skill output 带入意图识别。
历史在自己的有界记录内按 eventId 防重复，不读取主控或子 Agent 的内部 loop history。
业务默认历史 Bean 仅按自身名字退让，其他事实/审计监听器不会抑制历史监听器的注册。
SkillCompletionFactsProvider 仍是已有的办结事实投影接口，不是每个操作的记录入口。

## 去重与可靠性

框架通过唯一发布位置、回执与任务状态避免正常恢复/重放时重复通知；快路径恢复按会话串行化。
业务仓库仍需按租户/部署命名空间及 eventId 幂等写入，避免多实例或补偿重放重复记录。
通知是进程内尽力交付，不是 exactly-once：回执保存后、通知前宕机会丢通知，失败的监听器不会被回执重放自动补发。
各监听器及快照构造异常被隔离，不覆盖执行结果、不重新调用业务；需要可靠事实应使用权威业务 outbox/事件流/对账补偿。

当前智能体的委派与下游服务的内部操作不是同一层调用，不应仅凭时间、query/answer 或 parentInvocationId 合并。
当前不自动将远端任意 metadata 认定为可信父调用身份，也不实现跨进程全局去重。
共享领域事实应约定记录归属（通常由实际执行该业务的局点负责），或使用业务事件号/操作号建立唯一键。
框架不能判断两个调用是否属于同一笔操作。
