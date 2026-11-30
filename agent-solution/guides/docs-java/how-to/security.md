---
title: 配置 Java Agent 服务安全边界
description: 为入站授权、出站认证和 TLS 配置 agent-runtime-java 的公开安全扩展点
audience: both
status: verified
---

# 配置 Java Agent 服务安全边界

runtime 的安全契约分为入站细粒度授权、出站目标认证和服务端 TLS；认证材料与业务结果分离，密钥不应进入日志、DTO 或公共示例。

## 适用场景 / 不适用场景

使用 `FineGrainedAuthorizer` 接入企业 IAM/RBAC/ABAC，使用 `ExternalAuthenticator` 为 MCP、远端 Agent 或 Sandbox 等出站目标生成认证材料，使用 runtime TLS 配置保护服务端连接。不在 Handler 中散落鉴权，不在 Tool 参数中传递明文凭证。

## 最小装配契约

```java
@Bean
FineGrainedAuthorizer authorizer() {
    return request -> AuthorizationResult.allow();
}

@Bean
ExternalAuthenticator authenticator() {
    return (target, config) -> AuthMaterial.none();
}
```

示例中的 `allow()`/`none()` 仅表示公开结果工厂；实际应用应调用组织已有授权和凭证服务。

## 能力点逐个展开

### 入站授权

`com.openjiuwen.service.spec.security.FineGrainedAuthorizer` 接收 runtime 组装的 `AuthorizationRequest`，返回 `AuthorizationResult`。授权输入应包含调用方、资源和动作所需的上下文；拒绝结果要保持明确，不能通过返回空业务结果伪装成功。

### 出站认证

`ExternalAuthenticator.authenticate(ExternalTargetRef, ExternalAuthConfig)` 返回 `AuthMaterial`。实现可以对接 OAuth、HMAC、机构 token 或其他凭证服务；`AuthMaterial.none()` 只用于目标确实不需要认证的情况。

### TLS

服务端 TLS 使用 runtime 的 `openjiuwen.service.security.tls.*` 配置和 `TlsMaterial` 契约。keystore/truststore 路径可以来自部署配置，但密码必须由环境变量、加密配置或 secret provider 注入；不要把本机绝对路径写入文档。

## 配置项参考

- **`openjiuwen.service.security.enabled`**：开启 runtime 安全能力。
- **`openjiuwen.service.security.tls.enabled`**：开启服务端 TLS；启用后同时提供完整 keystore/truststore 及密码来源。
- **`openjiuwen.service.security.tls.client-auth`**：按部署要求选择客户端认证策略。
- **外部认证扩展字段**：放在 `ExternalAuthConfig.extensions()` 支持的配置中，不把凭证本身作为普通业务字段传播。

## 坑位与排错

> ⚠️ 授权和认证是两个方向：`FineGrainedAuthorizer` 决定调用方能否访问本服务资源，`ExternalAuthenticator` 为本服务访问外部目标生成材料。不要用一个接口替代另一个。

正确：日志只记录目标标识和授权结果，不记录 token、密钥或完整 `AuthMaterial`。

错误：在 `QueryRequest`、Tool 参数或 `QueryChunk.data` 中回传明文凭证。

## 端到端校验

1. 未授权请求得到稳定的拒绝状态和错误契约。
2. 已授权请求只访问允许的资源范围。
3. 出站认证失败时，确认凭证不会回显到日志或流式结果。
4. 启用 TLS 后用客户端验证证书链、协议和客户端认证策略。

## API 锚点

- `com.openjiuwen.service.spec.security.FineGrainedAuthorizer`
- `com.openjiuwen.service.spec.security.AuthorizationRequest`
- `com.openjiuwen.service.spec.security.AuthorizationResult`
- `com.openjiuwen.service.spec.security.ExternalAuthenticator`
- `com.openjiuwen.service.spec.security.ExternalAuthConfig`
- `com.openjiuwen.service.spec.security.ExternalTargetRef`
- `com.openjiuwen.service.spec.security.AuthMaterial`
- `com.openjiuwen.service.spec.security.TlsMaterial`

## See also

- [安全 SPI](../spi/security.md)
- [生命周期与部署](lifecycle.md)
- [自定义 REST](custom-rest.md)
