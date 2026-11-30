# 请求级响应元数据（agent-solution 扩展）

本文档描述 `agent-solution` 对 `agent-runtime-java` 响应元数据能力的扩展接入方式；Runtime 的公共
数据结构、传输语义和生命周期边界见 Runtime 的《响应元数据增量契约》。本扩展不改变 Runtime 对
业务字段的无感知原则。

## 设计与接入边界

响应元数据是业务结果以外的结构化通道，适合服务带出建议、已校验的业务标签等。
采用增量接口，不替换 AgentHandler、原有 Query 结果、A2A 业务文本或 a2a_delegate 工具返回值。

- Runtime 的 QueryResponse 增加可选 metadata；旧构造器不变，空 metadata 不出现在 JSON 中。
- QueryStreamObserver 增加默认 onComplete(QueryResponse)；默认仍调用旧 onComplete()。
  流式 result 可以为空，因为业务内容已经通过 onNext 发送；不要再次渲染它。
- RemoteCallOutcome 增加 responseMetadata，保留五参数／六参数构造方式。
- AgentCore-ext 提供写入访问器和远端读取访问器；没有 MOA、理财、leadOut schema 等业务依赖。

旧 observer 不需要修改；需要消费元数据的协议适配器才覆盖新完成方法。
Query 非流式响应可以携带 metadata，但既有 Custom REST/SSE 适配器不会因默认回调而增加展示事件。
此次没有修改 Custom REST 报文约定，也没有把元数据转换成前端 event/content。

## 开关

使用 JiuwenCoreAgentExtHandler 的宿主显式配置：

```yaml
openjiuwen:
  service:
    agentcore:
      response-metadata:
        enabled: true
```

默认 false；与 request-context.enabled 相互独立。
L2 写出与 L1 从恢复 Session 读取都需要各自在宿主启用。
开关开启后强制使用请求级 AgentSessionApi，避免把应答放到单例 Agent config 或全局 Map。
未开启／没有有效收集器的 Session 调用写入访问器时不做修改。

业务撤销某个尚未导出的字段时使用 `ResponseMetadataAccessor.remove(session, key)`，
仅移除该键，保留其他业务已写入的响应元数据；不要用 `clear` 代替局部清理。

## 业务如何写入

在业务实际成功且结果已校验后，由 Rail 或工具实现写入：

```java
import com.openjiuwen.service.adapters.agentcore.ext.context.ResponseMetadataAccessor;

ResponseMetadataAccessor.put(ctx.getSession(), "leadOut",
        Map.of("items", List.of(Map.of("capabilityId", "cap.next-service"))));
```

这只是使用示例，Runtime 不识别 leadOut 的含义。
也可调用 putAll、snapshot、clear；Map/List 写入和读取均做递归复制。
仅传入 JSON 兼容的数据，禁止循环引用、任意运行时对象和不必要的敏感凭据；业务负责字段与大小控制。
同名字段的后一次写入覆盖前一次；需要累计时由业务先读取、合并，再写入。

## L1 如何读取远端响应

远端成功后，Runtime 在恢复父 Agent 前按 toolCallId 保存独立的应答上下文。
在处理对应的工具返回结果时读取：

```java
import com.openjiuwen.service.adapters.agentcore.ext.context.RemoteResponseMetadataAccessor;

Map<String, Object> metadata = RemoteResponseMetadataAccessor.forToolCall(
        ctx.getSession(), toolCallId);
Object leadOut = metadata.get("leadOut");
```

- 读取的是当前恢复调用中该工具的响应，不是最新一轮用户输入的 metadata。
- 未命中、失败、取消或尚未完成的工具返回空 Map。
- 此上下文为只读访问接口；返回副本不会改动当前 Session。
- 不自动写进模型输入或工具 answer；业务可以在校验、裁剪后显式放入专用 Skill 的输入。
- 不自动从子 Agent 提升为父 Agent 的应答；父 Agent 如需继续向上导出，应显式写入自己的收集器。
- 仅在本次恢复有效。需要在后续业务步骤继续使用的内容，由业务自行保存经过筛选的状态。

Runtime 内部使用 ServeRequest.remoteResponseMetadata 承载恢复用数据，按 toolCallId 分组。
该字段由 Runtime 赋值，带 JsonIgnore，不能由外部 JSON 写入，也不会进入 runtime.request_context。
它不是 ServeRequest.metadata 的键，也不改变 runtime.remoteToolResults 的业务结果类型。

## 生命周期和 A2A

1. 每次 Handler 调用创建新的 runtime.response_metadata 收集器；同一 conversationId 也不复用旧应答。
   同时在请求环境中保留不参与 Map 深拷贝的收集器引用，确保内层会话写入的响应元数据能由
   外层 Handler 导出。应使用 ResponseMetadataAccessor 写入和读取快照，不直接修改 getEnvs() 的副本。
   本地子会话若需隔离响应，移除 runtime.response_metadata 即可停止向父请求收集器写入。
2. 正常完成才导出快照；中断、失败、取消不导出。
3. A2A 完成态 TaskStatusUpdateEvent.metadata 使用保留键 _agentcore_response_metadata，
   SDK 将其合并到最终 Task.metadata；不生成空 TextPart 或响应元数据 artifact。
   业务结果 artifact 仍可使用 _agentcore_terminal 标记，两者互不替代。
4. 客户端只在 TASK_STATE_COMPLETED 读取聚合 Task.metadata 中的响应元数据；
   原生单消息响应从 Message.metadata 读取同一保留键。
   中间 SSE 不视为办结，迟到事件不覆盖已完成的结果。
5. 协调器只转发业务 artifact；响应元数据不混入可见输出或工具结果文本。
6. 并行调用按 toolCallId 保留各自 metadata，不对同名业务字段做 putAll 合并。
   未完成 batch 的成功成员 metadata 保存在 batch snapshot 中，恢复同一 batch 时可继续使用。
7. resume=false 的单调用直接返回远端 metadata；多调用按 toolCallId 返回，避免同名字段覆盖。

因此应在业务最终完成阶段重新声明需要导出的字段，不依赖中断前的临时收集器。
服务带出的可选项过滤、整体任务完成后展示、候选目录校验，仍由 MOA 或业务层承担。
本轮仅完成 Runtime/Solution 通道；MOA 原生 leadOut 消费与真实部署联调需要在依赖更新后单独接入。

## 构建与验证

先构建并安装配套的 agent-runtime-java 工作分支，再构建 agent-runtime-ext-java 的 agentcore-ext 模块。
这些改动尚未代表已发布的同版本制品；不要只升级其中一端的扩展 JAR 而仍引用旧接口包。
测试覆盖同步／流式、旧回调、响应读取、batch 快照与隔离、失败／取消／中断、同一会话新请求不继承旧数据。
