# Tool Identity Context Contract

## 1. 目标与边界

本契约定义身份信息从 Scheduling Agent 入口，经 AgentSession 和 Schedule Tool，透传到客户日程 IT 系统的方式。

第一阶段 Identity Context 只包含两个 HTTP Header：

- `Authorization`；
- `Cookie`。

Schedule Tool 和 Schedule Adapter 只负责透传，不解析 Token、不解析 Cookie、不认证身份、不计算权限。客户日程 IT 系统负责认证、授权和数据隔离。

## 2. Builder 评测身份解析与注入

Builder 测试集只保存不透明 `identity_ref`，不保存 `Authorization`、`Cookie` 或 Credential Provider
访问凭据。评测链路固定为：

```mermaid
flowchart LR
    C["Test Case\nidentity_ref"] --> E["Trusted Evaluation Adapter"]
    E -->|"按当前 Task/租户授权解析"| P["Test Credential Provider"]
    P -->|"单次调用 Secret"| E
    E -->|"受信 Runtime 注入通道"| R["Candidate Agent Runtime"]
    R -->|"请求级 Identity Context"| S["AgentSession"]
    S --> T["Schedule Tool / Adapter"]
```

职责与约束：

- Data Factory 生成 `identity_ref`，但无权解析凭据；
- Test Credential Provider 保存测试身份映射，并校验当前 Builder Task、测试租户和调用方权限；
- 只有受信的 Evaluation 调用适配层可以解析引用；Evaluation Agent 模型和普通 A2A 消息不可见凭据；
- 凭据通过 Runtime 的受信入口元数据或等价的进程内注入通道传递，不得放入 Query、Message Part、
  Data Part、测试集或工作区文件；
- Candidate Runtime 为每次调用重新构造只读 Identity Context，并绑定到请求级 AgentSession；
- 调用结束后释放内存中的 Secret 引用，不写入 Checkpoint、Trace、日志、报告或 Manifest；
- 测试环境所有者负责凭据预置、轮换、撤销和底层测试数据清理；Builder 只释放当前调用资源，
  不创建、续期或持久化真实凭据。

本节只定义 Builder 评测场景的目标注入边界。当前 Builder 尚未实现 Data Factory、Evaluation
Agent 和 Candidate Runtime，因此上述按 Case 解析 `identity_ref` 的链路是待实现能力，不应理解为
当前 Builder 已具备。

### 2.1 当前用户 Swarm 部署身份

当前运行态采用“一份 JiuwenSwarm Agent 部署对应一个登录用户”的部署模型。Scheduling Extension
启动时根据受信环境中的 `AUTH_OWNER_USER_ID` 向认证服务换取身份，构造只读 Identity Context，
并把它绑定到该部署创建的 `direct`、`room_participant` 和 `room_host` Profile Session。

该模式下：

- 身份来源是部署配置和认证服务，不是用户 Query、模型输出或 Tool 输入；
- 一个部署实例不得同时承载多个登录用户；切换用户必须建立独立部署实例并重新初始化 Extension；
- 同一部署内可以缓存当前用户的只读凭据，但不得把凭据写入 Prompt、Checkpoint、Trace、日志或前端；
- 每个 AgentSession 都通过 `SESSION_IDENTITY_CONTEXT_KEY` 获得该部署的身份，不从历史会话恢复或修改；
- Adapter 仍必须在每次 HTTP 请求上显式设置 Header，不得把凭据写入共享 HTTP Client 默认 Header。

未来若改为一个 AgentServer 承载多个用户，必须切换为本节前述请求级绑定模型，不能继续使用部署级缓存。

## 3. Identity Context Schema

```python
from pydantic import BaseModel, ConfigDict, SecretStr, model_validator


class IdentityContext(BaseModel):
    model_config = ConfigDict(frozen=True, extra="forbid")

    authorization: SecretStr | None = None
    cookie: SecretStr | None = None

    @model_validator(mode="after")
    def require_identity_header(self):
        authorization = (
            self.authorization.get_secret_value().strip()
            if self.authorization is not None else ""
        )
        cookie = (
            self.cookie.get_secret_value().strip()
            if self.cookie is not None else ""
        )
        if not authorization and not cookie:
            raise ValueError("Authorization or Cookie is required")
        return self
```

规则：

- 至少提供一个非空的 `Authorization` 或 `Cookie`；
- 同时存在时必须同时透传，由 IT 系统决定如何使用；
- 值是入口收到的完整 Header value，不做解析、拼接、刷新或改写；
- 不接受其他 Header 或动态扩展字段；
- Header 名称按 HTTP 规则大小写不敏感，进入 IdentityContext 后规范化为上述字段名。

## 4. Session 绑定

固定 Session 参数键：

```python
SESSION_IDENTITY_CONTEXT_KEY = "scheduling.identity_context"
```

每个 AgentSession 都必须把受信 Runtime 提供的 Identity Context 放入当前 Session 参数。Identity Context：

- 不进入用户 Query；
- 不进入 ToolCard input schema；
- 不写入 Session state；
- 不写入 Checkpoint；
- 不保存在跨用户共享的 Agent 单例或全局变量；当前单用户部署允许 Extension 缓存本部署用户的只读身份；
- 不从历史会话恢复。

Builder Evaluation 的同一 `conversation_id` 新一轮调用必须使用本轮入口提供的 Identity Context 重新
绑定 Session。当前单用户 Swarm 部署的新 Session 使用该部署已认证的固定用户身份。

## 5. Schedule Tool 行为

`ScheduleTool.invoke(inputs, session=session)` 从 Session 参数读取 Identity Context，并与模型产生的业务参数分开传给 Adapter：

```python
identity = session.get_env(SESSION_IDENTITY_CONTEXT_KEY)
if not isinstance(identity, IdentityContext):
    return {
        "code": "IDENTITY_CONTEXT_MISSING",
        "message": "Identity context is required",
    }

return await adapter.execute(
    business_input=validated_inputs,
    identity=identity,
)
```

此处只检查下游调用参数是否完整，不是鉴权。Schedule Tool 不得从业务输入、Query、Memory、Knowledge 或 Checkpoint 补充身份。

## 6. HTTP Header 映射

Schedule Adapter 仅生成以下 Header：

| IdentityContext 字段 | 下游 HTTP Header |
| --- | --- |
| `authorization` | `Authorization` |
| `cookie` | `Cookie` |

```python
def to_http_headers(identity: IdentityContext) -> dict[str, str]:
    headers: dict[str, str] = {}
    if identity.authorization is not None:
        headers["Authorization"] = identity.authorization.get_secret_value()
    if identity.cookie is not None:
        headers["Cookie"] = identity.cookie.get_secret_value()
    return headers
```

约束：

- 不透传入口的其他 Header；
- 业务参数和普通请求 Header 不得覆盖 `Authorization` 或 `Cookie`；
- Adapter 不添加匿名身份、默认 Token 或默认 Cookie；
- Adapter 不把 `Authorization` 转换为 Cookie，也不做反向转换；
- 下游响应中的 `Set-Cookie` 不得自动写回 Identity Context；
- 重定向到不同 origin 时不得继续携带身份 Header；第一阶段建议禁用自动跨 origin 重定向。

## 7. 缺失与下游拒绝

| 情况 | 处理方式 |
| --- | --- |
| 两个 Header 都缺失 | Schedule Tool 在调用 Adapter 前返回 `IDENTITY_CONTEXT_MISSING` |
| Identity Context 类型错误 | 视为身份上下文缺失，不调用 Adapter |
| IT 系统返回未认证 | Adapter 映射为客户约定的拒绝结果，不尝试刷新或替换身份 |
| IT 系统返回无权限 | Adapter 映射为 `FORBIDDEN`，Agent 停止相关动作 |
| IT 系统不可用 | 按 Standard Schedule Tool Contract 映射为 `UNAVAILABLE` 或 `UNKNOWN_RESULT` |

如果需要区分 HTTP 401 与 403，Adapter 可以在 `data.extensions` 中保留下游状态码；对 Agent 的核心语义均是不能继续当前操作。

## 8. 敏感信息处理

`Authorization` 和 `Cookie` 都按凭据处理：

- 使用 `SecretStr` 或等效敏感类型保存；
- 禁止输出到模型上下文、Agent 回复、日志、Trace、指标标签和异常消息；
- 禁止写入 Checkpoint、Memory、Knowledge 或测试快照；
- 调试日志只能记录字段是否存在，例如 `authorization_present=true`；
- 错误信息不得包含 Header 长度、前缀、摘要或其他可用于识别凭据的内容；
- 测试使用无效的固定假值，不使用真实 Cookie 或 Token。

## 9. 并发与生命周期

- Builder Evaluation 的 Identity Context 生命周期仅限一次 Agent 运行；当前单用户 Swarm 的
  Identity Context 生命周期限于该部署实例；
- 同一运行中的多个 Schedule Tool Call 只读同一个 Identity Context；
- 不同用户必须由独立部署或请求级可信绑定隔离，不能在同一缓存身份实例中切换；
- Adapter 不缓存最近一次 Identity Context；
- HTTP 连接池可以共享，但请求 Header 必须逐次设置，不能写入共享 Client 的默认 Header。

## 10. Contract Test 最小集合

- 仅 Authorization 时正确透传；
- 仅 Cookie 时正确透传；
- 两者同时存在时均正确透传；
- 两者都缺失时 Adapter 未被调用；
- 其他入站 Header 不被透传；
- 业务 Header 不能覆盖身份 Header；
- 下游 `Set-Cookie` 不修改 Identity Context；
- 并发请求之间不串用 Header；
- `identity_ref` 只能由受信 Evaluation 调用适配层解析，测试集和 A2A 消息不出现凭据；
- 凭据在调用后不进入 Checkpoint、Trace、日志、报告或 Manifest；
- 日志、Trace、Checkpoint 和 Agent 输出中不存在 Header 明文；
- IT 系统拒绝后不刷新、不替换身份，也不绕过调用。
