# FEAT-020 快意图扩展接入

该能力为显式 opt-in，原 `IntentDeepAgentBinder` 可继续单独使用。示例和协议适配位于 `common/example/fast-intent-versatile-routing-demo`。

装配顺序：

1. 创建并初始化 `IntentSuite`，保留原慢路径 Matcher。
2. 安装既有 `A2ADelegateRail`，声明内部 `a2a_delegate` ToolCard；该声明应从模型可见工具中隐藏。
3. 用 `FastIntentDeepAgentBinder.bind(agent, new FastIntentBinding(suite, config, originalModel, recognizer, fastMatcher))` 安装能力。若已调用旧 Binder，向新 Binder 构造器传入同一个旧 Binder 实例。
4. 可信入口为每次执行创建 `FastIntentInvocationState`，通过回调 `extra.run_context[FastIntentInvocationState.KEY]` 传入。缺少状态时自动跳过快路径。
5. 跨中断保存 `state.checkpoint()`；恢复时校验既有中断 ToolCall，创建 `REMOTE_RESULT_RESUME`。普通续办不能标记为新请求。
6. 协议适配器确认控制信号后调用 `expectControl`，必须关联原 ToolCall ID 和规范化结果。通用模块不知道 Versatile 的协议字段。

`FastIntentRail` 在模型选择 Rails 后运行，优先级 -1000。单任务只执行一次 fastMatcher；其他任务数或识别异常进入旧模型。Matcher 失败不会变成正常未匹配，也不会自动降级。通用 Matcher 正常未匹配时仅执行已配置的 fallback；没有 fallback 时固定返回 `FAST_INTENT_UNMATCHED`。

`FastIntentModelBridge` 包装原实例；没有内部指令时保留同步、流式、异步、模型配置与 KV Cache 的委托行为。有指令时生成唯一合成 `a2a_delegate` ToolCall，继续交由原 ReAct 和 Runtime 执行。

`FastIntentResultRail` 只处理调用记录和 ID 都匹配的快路径结果。中断不强制结束，已有 ForceFinish 不覆盖，普通远端失败交给旧 Rail。控制结果回填原 ToolCall 后才允许重新识别。最小实现最多重新分流一次，禁止回到已执行意图。

公共 `IntentSuite.resolve` 仅将原编排委托到共享 `IntentResolutionKernel`，保留快照身份校验、fallback、结果函数与动作校验。正式快路径目标为远端 Agent；`FinishAction` / `ReturnAction` 可以返回本地结果，均不执行远端目标。

`TaskCountRecognizer` 实现者负责设置其外部调用超时，并把可预期的服务失败包装为
`TaskCountRecognitionException`；通用 Rail 捕获该领域异常并进入慢路径，不创建后台线程或跨调用共享判断状态。
`TaskCountContext.messages` 只包含类型化的 `ProjectedMessage`，角色限于 user/assistant 业务文本；系统提示、Tool 消息、内部控制对象和敏感字段不得传入部署方 SPI。
生产协议适配与任务事实校验可参考示例 README，不能直接信任用户提交的 run_context 或 metadata。
