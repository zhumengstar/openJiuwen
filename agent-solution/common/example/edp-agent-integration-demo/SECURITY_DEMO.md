# EDP-AGENT 授权与传输安全验证 Demo（需求与实现）

## 1. 需求背景

当前 `runtime + EDPA` 组合下，`openjiuwen.service.security` 下的授权（auth）与传输安全（tls）配置默认全部关闭，且 **EDP-AGENT 本身不内置 IAM 决策逻辑**（只提供判定框架，真正的“谁可以访问什么”由业务方实现 SPI 注入）。

默认配置如下，三者均为 `false`：

```yaml
openjiuwen:
  service:
    security:
      enabled: false      # 总开关
      auth:
        enabled: false    # 细粒度授权子开关
      tls:
        enabled: false    # TLS/mTLS 子开关
```

> 边界说明：这里的 `auth` 是**授权**，不是用户认证。Runtime 从 `X-User-ID` 等请求头读取调用方信息并交给 `FineGrainedAuthorizer`，但不会验证这些头是谁签发的；生产环境必须由可信网关/IAM 先完成认证并清洗、注入身份头。mTLS 的客户端证书校验属于传输层对等方认证。本文配置与 EDPA 引擎层的 `deep-agent.input-security`（输入内容边界校验，默认开启）也无关。

## 2. 验证目标

在 `edp-agent-integration-demo` 基础上，验证下列两组行为：

1. **默认关闭基线**：不写任何 `security` 配置时，系统保持无授权拦截 + 明文 HTTP，且不会因缺少安全 Bean 而启动失败。
2. **打开后生效**：验证总开关对子能力的门控，以及授权 AOP、TLS/mTLS 的实际效果。

覆盖开关：`security.enabled` / `security.auth.enabled` / `security.tls.enabled`。

## 3. 三个配置项说明

三者是**嵌套的总分开关**，都绑定到 `SecurityProperties`（前缀 `openjiuwen.service.security`），生效关系为 **AND（与）**：子开关要生效，必须“总开关 `true` **且** 对应子开关 `true`”。

### 3.1 `security.enabled` — 总开关

- 含义：安全能力主闸门，`false` 时与“未引入安全能力前”行为完全一致。
- 机制：[`SecurityAutoConfiguration`](../../../../agent-runtime-java/service/agent-service-app/src/main/java/com/openjiuwen/service/app/autoconfigure/SecurityAutoConfiguration.java) 是唯一入口，用
  `@ConditionalOnProperty(prefix = "openjiuwen.service.security", name = "enabled", havingValue = "true")` 门控 `@Import({TlsAutoConfiguration, AuthAutoConfiguration})`。
  `false` 时两个子装配类根本不加载。

### 3.2 `security.auth.enabled` — 细粒度授权开关

- 含义：入站 HTTP 请求细粒度授权（AOP + SPI）。`false` 时不执行该授权检查。
- 机制：
  1. [`AuthAutoConfiguration`](../../../../agent-runtime-java/service/agent-service-app/src/main/java/com/openjiuwen/service/app/autoconfigure/AuthAutoConfiguration.java) 需 **双重条件**（`security.enabled=true` **且** `auth.enabled=true`）才装配，并注册 AOP 切面、403 处理器、启动校验器。
  2. 启动时 [FineGrainedAuthorizerBootstrapValidator](../../../../agent-runtime-java/service/agent-service-app/src/main/java/com/openjiuwen/service/app/security/FineGrainedAuthorizerBootstrapValidator.java) 校验容器里 **必须恰好一个** `FineGrainedAuthorizer` @Bean，缺失/重复即启动失败。
  3. 对标注 `@AuthorizedResource` 的接口（如 `/v1/query`、`/a2a`、`agent-card`、`reset`），AOP 组装 `AuthorizationRequest`（`resource`/`action` + 请求头 `X-User-ID`/`X-Space-ID`/`X-Tenant-ID`），交给 SPI 判定。
  4. `deny()` 统一转 HTTP **403**，响应 `code=ACCESS_DENIED`。
- SPI：业务方实现 [`FineGrainedAuthorizer`](../../../../agent-runtime-java/service/agent-service-spec/src/main/java/com/openjiuwen/service/spec/security/FineGrainedAuthorizer.java)，生产环境在此接入机构 IAM/RBAC/ABAC。

### 3.3 `security.tls.enabled` — TLS/mTLS 开关

- 含义：把明文 HTTP 切换到 HTTPS（或双向 mTLS）。`false` 时只提供明文 HTTP。
- 机制：
  1. [`TlsAutoConfiguration`](../../../../agent-runtime-java/service/agent-service-app/src/main/java/com/openjiuwen/service/app/autoconfigure/TlsAutoConfiguration.java) 双重条件 + 要求 Servlet Web，注册 `WebServerFactoryCustomizer`，把 `tls.*` 映射到 `server.ssl.*`。
  2. 密码统一经过 `CredentialDecryptor`。默认实现是明文透传，仅适合本地开发；生产环境如使用 `ENC(...)` 等密文格式，必须注入真正的 `CredentialDecryptor` 实现。
  3. 启动时校验密钥库/信任库存在且密码可解，缺失 fail-fast。

## 4. 依赖版本

| 组件 | 版本 |
|------|------|
| `agent-runtime-java`（含 `agent-service-app` / `agent-service-spec`） | **0.1.3** |
| `agent-core-java` | **0.1.16** |
| `edp-agent-engine` | 0.1.2 |
| `agent-service-adapters-agentcore-ext` / `agent-service-app-custom-rest` / `adapter-versatile-agent-java` | 0.1.2 |

## 5. 实现方案

### 5.1 原则

- Demo 代码与配置采用纯新增方式，不改动 `application.yml`、`pom.xml`、`CustomerApplication.java`、`solution/pom.xml`；仓库根 `.gitignore` 仅增加本 demo 的 `tls/` 临时目录规则。
- 依赖框架在“不写 `security` 段”时的 Java 默认值 `false` 来验证默认关闭基线；打开场景用 Spring profile 文件叠加。
- `base application.yml` 保持不含 `security` 段，满足 D1 的严格验证。

### 5.2 改动清单（8 个新增文件）

| # | 文件 | 用途 |
|---|------|------|
| 1 | `src/main/java/com/customer/agent/security/CustomerSecurityConfig.java` | `@ConditionalOnProperty` 注册 `FineGrainedAuthorizer` lambda @Bean |
| 2 | `src/main/resources/application-security-authonly.yml` | D2：只开 `auth.enabled=true`（验证总开关门控） |
| 3 | `src/main/resources/application-security-auth.yml` | D3：`security.enabled=true` + `auth.enabled=true` |
| 4 | `src/main/resources/application-security-tls.yml` | D4：`security.enabled=true` + `tls.enabled=true`（单向 TLS） |
| 5 | `src/main/resources/application-security-mtls.yml` | D5：`security.enabled=true` + `auth.enabled=true` + `tls.enabled=true`（mTLS） |
| 6 | `scripts/generate-tls-material.ps1` | Windows：生成本地证书物料 |
| 7 | `scripts/verify-security.ps1` | Windows：一键验证 D1~D5 |
| 8 | `scripts/MtlsClient.java` | Windows mTLS 状态码验证客户端 |

> 另：`scenarios/wealth-demo/governance/*.yaml`（3 个）为让 demo 可启动的最小场景治理配置，属启动前提补充，非安全验证本身。

### 5.3 关键实现

`FineGrainedAuthorizer` 是 `@FunctionalInterface`，直接以 lambda Bean 形式注册，无需单独实现类：

```java
package com.customer.agent.security;

import com.openjiuwen.service.spec.security.AuthorizationResult;
import com.openjiuwen.service.spec.security.FineGrainedAuthorizer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConditionalOnProperty(prefix = "openjiuwen.service.security.auth",
        name = "enabled", havingValue = "true")
public class CustomerSecurityConfig {

    @Bean
    public FineGrainedAuthorizer fineGrainedAuthorizer() {
        return request -> {
            String userId = request.userId();
            return (userId == null || userId.isBlank())
                    ? AuthorizationResult.deny("X-User-ID header is required")
                    : AuthorizationResult.allow();
        };
    }
}
```

> 说明：`com.customer.agent` 已在 `CustomerApplication.scanBasePackages` 内，无需改入口类。
>
> 安全限制：这个 demo 仅以“请求头中存在非空 `X-User-ID`”作为允许条件，用于观察授权开关是否生效；它不校验身份真实性，不能直接作为生产授权策略。

## 6. 验证矩阵

| 场景 | 启动方式 | 断言 | 验证点 |
|------|---------|------|--------|
| **D1 默认关闭** | 无 profile | ① 正常启动（无授权 Bean 不报错）；② 受保护的 `agent-card` 无身份头/带身份头均 200；③ 使用明文 HTTP | 三开关默认均 `false` |
| **D2 总开关门控** | `--spring.profiles.active=security-authonly` | 只设 `auth.enabled=true`、不设 `security.enabled` → 仍无授权拦截（无头也 200） | 单独开子开关无效，总开关是闸门 |
| **D3 打开 auth** | `--spring.profiles.active=security-auth` | 无 `X-User-ID` → 403 `ACCESS_DENIED`；带 `X-User-ID` → 200 | `security.enabled` + `auth.enabled` 生效 |
| **D4 打开 tls** | `--spring.profiles.active=security-tls` | 明文 HTTP 失效，`curl -k https://.../health` → 200 | `security.enabled` + `tls.enabled` 生效 |
| **D5 mTLS + auth**（扩展） | `--spring.profiles.active=security-mtls` | 无客户端证书握手失败；带客户端证书但无 `X-User-ID` → 403；两者均有 → 200 | mTLS 与授权组合生效 |

### 6.1 D4 与 D5 的安全边界

#### D4：单向 TLS（`security-tls` profile）

- 开关组合：`security.enabled=true`、`tls.enabled=true`，`auth.enabled` 保持默认值 `false`。
- 服务端使用自己的 `tls/server.p12` 建立 HTTPS，客户端不需要提供证书。
- `client-auth: none` 明确关闭客户端证书校验，因此不配置、也不使用 trust store。
- 验证只覆盖传输层：`curl.exe -k https://127.0.0.1:8443/health` 返回 200，向同一端口发送明文 HTTP 返回 400，证明端口已经切换为 HTTPS。
- `-k` 会跳过客户端对服务端证书的可信校验，所以该检查证明 TLS 加密链路可用，但不证明服务端证书已被客户端信任。

#### D5：mTLS + auth 组合（`security-mtls` profile）

- 开关组合：`security.enabled=true`、`auth.enabled=true`、`tls.enabled=true`，两个子开关同时生效。
- TLS 配置使用 `client-auth: need` 强制双向认证。服务端除自身的 `tls/server.p12` 外，还配置 `tls/server-trust.p12`；该 trust store 包含受信任的客户端证书。
- 未提供客户端证书时，请求在 TLS 握手阶段直接失败，尚未进入 HTTP 和授权处理。
- 客户端证书通过校验后才进入授权检查：有客户端证书但无 `X-User-ID` 返回 403；客户端证书与 `X-User-ID` 均提供时返回 200。
- 客户端证书解决的是 TLS 层的客户端身份校验，`X-User-ID` 检查解决的是应用层授权，两者缺一不可。

对“打开三个配置项”的最小验证而言，D1-D4 已足够：D2 证明子开关受总开关门控，D3 验证授权，D4 验证 TLS。D5 是组合回归，用于额外证明 mTLS 与授权可以同时工作，不是三个开关验证的硬性前提。

## 7. 验证命令

### 7.1 一键验证（推荐）

Windows 脚本自动完成「打包 → 生成证书 → 依次启动/验证/停止 D1~D5」。执行过程可见：每条检查实时打印 `PASS`/`FAIL`，应用启动超时会打印日志尾部；最后输出汇总（总数/通过/失败），任一失败返回非零退出码（便于接 CI）。mTLS 带证书正向验证使用 Java 客户端 `scripts/MtlsClient.java`。

脚本完成后**默认清理中间产物**（`tls/`、`logs/`、`target/vrf-*.log`），保留 `target/*.jar` 以便下次复用 `-SkipBuild`；需保留现场排查时加 `-KeepArtifacts`。

可选参数：

| 参数 | 说明 |
|------|------|
| `-SkipBuild` | 已打包过，跳过 `mvn package` |
| `-SkipCert` | 已生成过证书，跳过证书生成 |
| `-KeepArtifacts` | 完成后保留中间产物（默认清理） |
| `-HttpPort <port>` | HTTP 验证端口，默认 `8190` |
| `-HttpsPort <port>` | HTTPS/mTLS 验证端口，默认 `8443` |

```powershell
powershell -ExecutionPolicy Bypass -File scripts\verify-security.ps1
powershell -ExecutionPolicy Bypass -File scripts\verify-security.ps1 -SkipBuild      # 已打包时跳过
powershell -ExecutionPolicy Bypass -File scripts\verify-security.ps1 -KeepArtifacts  # 保留产物排查
powershell -ExecutionPolicy Bypass -File scripts\verify-security.ps1 `
  -HttpPort 18190 -HttpsPort 18443                                      # 默认端口被占用时覆盖
```

### 7.2 手动逐场景验证

以下命令均以 Windows PowerShell 在本 demo 根目录执行。

手动验证使用两个终端：终端 A 启动应用并观察日志，终端 B 执行请求。每个场景验证完成后，先在终端 A 按 `Ctrl+C` 停止应用，再在终端 B 等待对应端口释放，之后才能启动下一个场景。D1-D3 共用 `8190`，D4-D5 共用 `8443`。

profile 名与配置文件名一一对应（如 `application-security-auth.yml` 对应 `security-auth`），通过 `--spring.profiles.active` 激活。

#### 7.2.1 准备构建产物和证书

首先打包应用。此命令只构建当前 demo；`com.openjiuwen` 依赖必须已存在于本地 Maven 仓库，或者 Maven 已配置可访问的制品仓库。

```powershell
mvn package -Dmaven.test.skip=true
```

确认生成了 `target/customer-agent-app-0.1.2.jar`，然后生成 D4/D5 使用的本地临时证书：

```powershell
powershell -ExecutionPolicy Bypass -File scripts\generate-tls-material.ps1
```

证书生成成功后，`tls/` 中至少应包含 `server.p12`、`server-trust.p12` 和 `client.p12`。同一次手动验证可一直复用这些证书，不需要在每个场景前重新生成。

如果默认端口已被占用，可在启动命令末尾增加 `--server.port=<空闲端口>`，并同步替换请求地址和端口释放检查中的端口号。

#### 7.2.2 场景验证和停止方式

以下每个场景都遵循相同顺序：

1. 在终端 A 执行该场景的 `java -jar` 命令，等待应用启动完成。
2. 在终端 B 执行该场景列出的请求并核对 HTTP 状态。
3. 回到终端 A 按 `Ctrl+C`，等待 Java 进程退出。
4. 在终端 B 执行该场景后的端口释放命令；命令结束代表端口已释放，可以继续下一个场景。

#### D1（默认关闭）

终端 A：

```powershell
java -jar target/customer-agent-app-0.1.2.jar
```

终端 B：以下 3 项都应返回 HTTP 200。

```powershell
curl.exe -s -o NUL -w "HTTP %{http_code}`n" http://127.0.0.1:8190/health
curl.exe -s -o NUL -w "HTTP %{http_code}`n" http://127.0.0.1:8190/.well-known/agent-card.json
curl.exe -s -o NUL -w "HTTP %{http_code}`n" `
  http://127.0.0.1:8190/.well-known/agent-card.json `
  -H "X-User-ID: demo-user-1"
```

验证后在终端 A 按 `Ctrl+C`，再在终端 B 等待 8190 释放：

```powershell
while (Get-NetTCPConnection -LocalPort 8190 -State Listen -ErrorAction SilentlyContinue) {
  Start-Sleep -Milliseconds 500
}
```

#### D2（总开关门控）

终端 A：

```powershell
java -jar target/customer-agent-app-0.1.2.jar --spring.profiles.active=security-authonly
```

终端 B：不带 `X-User-ID` 应返回 HTTP 200，证明只开授权子开关、不开总开关时授权不生效。

```powershell
curl.exe -s -o NUL -w "HTTP %{http_code}`n" `
  http://127.0.0.1:8190/.well-known/agent-card.json
```

验证后在终端 A 按 `Ctrl+C`，再等待 8190 释放：

```powershell
while (Get-NetTCPConnection -LocalPort 8190 -State Listen -ErrorAction SilentlyContinue) {
  Start-Sleep -Milliseconds 500
}
```

#### D3（打开授权）

终端 A：

```powershell
java -jar target/customer-agent-app-0.1.2.jar --spring.profiles.active=security-auth
```

终端 B：无 `X-User-ID` 应返回 HTTP 403 / `ACCESS_DENIED`，带 `X-User-ID` 应返回 HTTP 200。

```powershell
curl.exe -s -o NUL -w "HTTP %{http_code}`n" `
  http://127.0.0.1:8190/.well-known/agent-card.json

curl.exe -s -o NUL -w "HTTP %{http_code}`n" `
  http://127.0.0.1:8190/.well-known/agent-card.json `
  -H "X-User-ID: demo-user-1"
```

验证后在终端 A 按 `Ctrl+C`，再等待 8190 释放：

```powershell
while (Get-NetTCPConnection -LocalPort 8190 -State Listen -ErrorAction SilentlyContinue) {
  Start-Sleep -Milliseconds 500
}
```

#### D4（打开 TLS）

终端 A：

```powershell
java -jar target/customer-agent-app-0.1.2.jar --spring.profiles.active=security-tls
```

终端 B：HTTPS `/health` 应返回 HTTP 200；向同一端口发送明文 HTTP 不应返回 200（通常返回 400），证明该端口已经切换到 TLS。

```powershell
curl.exe -k -s -o NUL -w "HTTP %{http_code}`n" https://127.0.0.1:8443/health
curl.exe -s -o NUL -w "HTTP %{http_code}`n" http://127.0.0.1:8443/health
```

验证后在终端 A 按 `Ctrl+C`，再等待 8443 释放：

```powershell
while (Get-NetTCPConnection -LocalPort 8443 -State Listen -ErrorAction SilentlyContinue) {
  Start-Sleep -Milliseconds 500
}
```

#### D5（mTLS + auth，可选）

终端 A：

```powershell
java -jar target/customer-agent-app-0.1.2.jar --spring.profiles.active=security-mtls
```

终端 B：无客户端证书应握手失败；带证书后再分别验证授权拒绝与允许。Windows 自带 `curl.exe`（Schannel 后端）不直接支持 PKCS12 客户端证书，因此带证书场景使用仓库中的 Java 客户端：

```powershell
# 无客户端证书（预期握手失败）
curl.exe -k https://127.0.0.1:8443/health

# 有客户端证书、无身份头（预期 HTTP 403）
java scripts/MtlsClient.java tls/client.p12 demo-tls-pass `
  https://127.0.0.1:8443/.well-known/agent-card.json 403

# 有客户端证书和身份头（预期 HTTP 200）
java scripts/MtlsClient.java tls/client.p12 demo-tls-pass `
  https://127.0.0.1:8443/.well-known/agent-card.json 200 demo-user-1
```

验证后在终端 A 按 `Ctrl+C`，再等待 8443 释放：

```powershell
while (Get-NetTCPConnection -LocalPort 8443 -State Listen -ErrorAction SilentlyContinue) {
  Start-Sleep -Milliseconds 500
}
```

至此手动完成与一键脚本相同的 11 项检查。手动流程不会自动删除 `tls/` 或 Maven 的 `target/`；不再需要这些产物时，可分别删除 `tls/` 并执行 `mvn clean`。

## 8. 前置条件

执行一键或手动验证前，运行环境必须满足：

- JDK 17 或更高版本，确保 `java`、`keytool.exe` 可用。
- Maven 3.8 或更高版本，确保 `mvn` 可用。
- Windows 自带或其他可用的 `curl.exe`。
- 本地 Redis 已启动，默认地址为 `localhost:6379`。
- 默认使用的 8190、8443 端口未被其他进程占用；如有冲突，通过 `-HttpPort` / `-HttpsPort` 指定其他空闲端口。
- 所有 `com.openjiuwen` 依赖已安装到本地 Maven 仓库，或者已通过项目 `pom.xml` / Maven `settings.xml` 配置可访问的制品仓库。
- 源码中包含默认场景目录 `./scenarios/wealth-demo`。

> `tls/` 已加入仓库忽略规则。脚本中的 `demo-tls-pass` 仅用于本地临时证书，不得用于生产。

## 9. 验证记录（2026-09-18）

- Windows 一键脚本完整执行成功：D1-D5 共 11 项断言，11 项通过、0 项失败。
- 2026-09-20 使用自定义端口 `-HttpPort 18190 -HttpsPort 18443` 再次执行，11 项断言全部通过；无参数执行仍默认使用 `8190/8443`。
- `mvn package -Dmaven.test.skip=true` 成功，应用可打包和启动。
- D1：默认 HTTP 与 Agent Card 均为 200；D2：仅开 `auth.enabled` 时 Agent Card 仍为 200；D3：无/有 `X-User-ID` 分别为 403/200。
- D4：HTTPS `/health` 为 200，向 8443 发送明文 HTTP 返回 400；D5：无客户端证书握手失败，带证书但无身份头为 403，证书与身份头齐全为 200。
- PowerShell 脚本已通过语法检查和 Windows 端到端验证。本 demo 不提供 Linux/macOS 安全验证脚本。
- `mvn test` 未进入测试执行阶段：现有 `src/test/java/com/customer/agent/a2agateway/*` 引用了当前依赖中缺失的 `com.openjiuwen.edp.a2a.gateway.*`、`EdpaA2aGatewayProperties` 等类型，导致 `testCompile` 失败。该问题不属于本次安全实现，但意味着不能宣称此 demo 的全量测试基线通过。
