---
title: Java 安全与外部调用 SPI
description: 使用外部认证和细粒度授权 SPI 接入企业安全系统，并保持凭证、TLS 和拒绝语义清晰
audience: both
status: verified
---

# Java 安全与外部调用 SPI

runtime 为外部 MCP、Remote、Sandbox 请求和入站 REST 授权提供公开安全扩展点；solution 的 tool-guardrail 还提供工具风险提示、审计补全和审计落库接口。runtime 不内置企业 IAM 客户端；应用通过 Spring Bean 或对应构造入口注入自己的安全实现。

## 出站认证：ExternalAuthenticator

```java
@FunctionalInterface
public interface ExternalAuthenticator {
    AuthMaterial authenticate(ExternalTargetRef target, ExternalAuthConfig authConfig);
}
```

实现可以接入 OAuth、HMAC、企业 Token 或其他认证系统。返回的 `AuthMaterial` 只描述要合并的 headers/query 参数，
`AuthMaterial.none()` 表示不增加认证材料。`ExternalAuthConfig` 支持 `none`、`bearer`、`header`、`custom` 类型，并可通过 `extensions` 传递扩展输入。

认证实现必须：

- 使用 `ExternalTargetRef` 区分 `MCP`、`Remote` 和 `Sandbox` 目标；
- 通过凭证解密器或安全 provider 获取密钥，不把明文写入日志、异常、配置仓库或 `AgentLifecycleContext`；
- 对 token 过期、认证失败和网络失败给出可区分的异常；
- 不擅自把认证 header 透传给不在目标范围内的外部请求。

## 入站授权：FineGrainedAuthorizer

```java
@FunctionalInterface
public interface FineGrainedAuthorizer {
    AuthorizationResult authorize(AuthorizationRequest request);
}
```

runtime 从 `@AuthorizedResource(resource, action)`、`X-User-ID`、`X-Space-ID` 和 `X-Tenant-ID` 组装 `AuthorizationRequest`。
返回 `AuthorizationResult.allow()` 放行，返回 `AuthorizationResult.deny(reason)` 产生拒绝结果。

授权实现必须明确租户隔离、缺失身份字段、拒绝原因脱敏和外部 IAM 超时策略。不要在每个 Handler 中复制一套 if/else 鉴权。

## TLS 与授权边界

`TlsMaterial`、外部 TLS 配置和 HTTP client 工厂由 runtime/adapters 负责组合；业务 SPI 只提供认证或授权决策，不应自己绕过 TLS 校验。
开发或测试环境需要不校验证书时，也必须通过明确配置开启，不能在代码中永久关闭。

## 凭据解密：CredentialDecryptor

`com.openjiuwen.service.adapters.common.credential.CredentialDecryptor` 是 runtime adapters 共用的 Spring Bean 式扩展点。`decrypt(ciphertext)` 兼容已有实现，`decrypt(ciphertext, sceneType)` 允许按凭据场景选择 KMS 或密钥。实现不得把密文、明文或 KMS 返回详情写进日志；空配置的处理要与调用方约定一致。

## Tool Guardrail 策略与审计

tool-guardrail 的扩展接口按职责分为两层：

| 接口 | 作用 | 边界 |
| --- | --- | --- |
| `RiskHintResolver` | 根据工具名和命中规则生成 `high`/`medium` 风险事实 | 只分级，不拼接面向用户的提示语 |
| `PermissionEngineEnricher` | 为已放行调用补查命中规则 | 只补全审计，不改变原授权决定 |
| `GuardrailAuditListener` | 接收 core guardrail 决策摘要 | 构造注入；自行负责异步与失败隔离 |
| `GuardrailAuditIdentity` | 在工具调用线程读取 tenant/trace/task/runtime 等身份 | Spring Bean 式 runtime 扩展 |
| `GuardrailAuditSink` | 写出已补齐 runtime 身份的审计记录 | Spring Bean 可替换；不要自行启动线程 |

`GuardrailAuditListener` 的调用失败不能影响工具调用，模块也不会自动重试。runtime dispatcher 已经处理投递线程、顺序和隔离，`GuardrailAuditSink.write(...)` 只负责写入。若合规要求审计失败必须阻断业务，应在更高层明确设计 fail-closed 策略，不能假设 listener 默认具有该语义。

## API 锚点

- `com.openjiuwen.service.spec.security.ExternalAuthenticator`
- `com.openjiuwen.service.spec.security.ExternalAuthConfig`
- `com.openjiuwen.service.spec.security.ExternalTargetRef`
- `com.openjiuwen.service.spec.security.AuthMaterial`
- `com.openjiuwen.service.spec.security.FineGrainedAuthorizer`
- `com.openjiuwen.service.spec.security.AuthorizedResource`
- `com.openjiuwen.service.spec.security.AuthorizationRequest`
- `com.openjiuwen.service.spec.security.AuthorizationResult`
- `com.openjiuwen.service.spec.security.TlsMaterial`
- `com.openjiuwen.service.adapters.common.credential.CredentialDecryptor`
- `com.openjiuwen.agents.toolguardrail.rail.RiskHintResolver`
- `com.openjiuwen.agents.toolguardrail.rail.PermissionEngineEnricher`
- `com.openjiuwen.agents.toolguardrail.audit.GuardrailAuditListener`
- `com.openjiuwen.service.adapters.agentcore.ext.guardrail.GuardrailAuditIdentity`
- `com.openjiuwen.service.adapters.agentcore.ext.guardrail.GuardrailAuditSink`

## See also

- [中间件配置](../how-to/middleware.md)
- [生命周期 SPI](lifecycle.md)
- [Versatile 与外部 Agent](../how-to/versatile-agent.md)
- [日志、Trace 与轨迹扩展](observability.md)
