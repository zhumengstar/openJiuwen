# logging-desensitize-demo：日志敏感信息脱敏示例

本示例演示如何在**用户自有应用层**实现全局日志脱敏，用于解决
[agent-core-java#139](https://gitcode.com/openJiuwen/agent-core-java/issues/139) /
[agent-solution#128](https://gitcode.com/openJiuwen/agent-solution/issues/128)
提出的日志明文泄露问题（用户密码、身份证号、银行卡号等随 LLM 请求/响应日志输出）。

核心立场：**不需要修改 openJiuwen 任何 SDK / 框架代码**（agent-core-java、agent-runtime-java、
EDPA 均零改动），脱敏能力完全由用户应用自己持有。本 demo 不依赖任何 openJiuwen 组件，
可独立运行；同样的代码放进集成了 EDPA / agent-runtime 的应用中同样生效（已在两条真实链路上验证）。

## 原理

一句话：在 Spring 容器就绪后，把 logback 流水线上每个 appender 的格式化零件（Layout）
包装一层，在日志写出前对整行文本应用脱敏策略。

```
logger.info(...) → Appender → Encoder → DesensitizingLayout（新增）
                                          ├─ 原 Layout 照常格式化
                                          └─ LogDesensitizeStrategy.desensitize(整行)
                                      → 输出（控制台/文件）
```

- 拦截点在**日志链路最末端**（logback Layout 层），因此无论日志来自用户代码、
  agent-core 的 `Loggers` 体系、框架内的裸 SLF4J 旁路，还是第三方库，只要最终落到
  logback 输出就都会被脱敏——不需要逐个修改打日志的位置。
- 脱敏规则是可替换的 SPI：`LogDesensitizeStrategy` 接口 + Spring 条件装配，
  用户注册自己的实现 Bean 即整体替换默认策略。
- 仅使用 logback 公开 API 与 Spring 公开事件（`ContextRefreshedEvent`），
  对 logback / Spring / openJiuwen 均无侵入。

## 快速开始

```bash
mvn spring-boot:run
```

启动后控制台可直接看到三组演示日志（`DemoLogRunner` 输出）：

```
[DEMO-EARLY] 启动窗口日志: 身份证 110101199001011234, ...   ← 不脱敏（已知限制，见下）
[LogDesensitize] desensitization activated, strategy: CustomerLogDesensitizeStrategy, wrapped appender count: ...
[DEMO-A-LLM] {"role":"user","content":"我的身份证号是 **************1234"}
[DEMO-B-BYPASS] password=***********
[DEMO-C-NORMAL] 用户查询产品列表成功，共返回 3 条记录        ← 无敏感内容，不误伤
```

运行中随时验证（脱敏持续生效）：

```bash
curl "http://localhost:8195/log-probe?text=我的银行卡号是6228480402564890018"
# 控制台输出：[DEMO-PROBE] 我的银行卡号是***************0018
```

## 如何替换成自己的脱敏策略

1. 实现 `com.example.logdesensitize.logging.LogDesensitizeStrategy`：
   ```java
   public class CompanyDesensitizeStrategy implements LogDesensitizeStrategy {
       @Override
       public String desensitize(String formattedLine) {
           // 接入企业密级词库 / 调用统一脱敏服务 / 自定义正则……
           return formattedLine;
       }
   }
   ```
2. 注册为 Spring Bean：
   ```java
   @Bean
   public LogDesensitizeStrategy logDesensitizeStrategy() {
       return new CompanyDesensitizeStrategy();
   }
   ```

默认策略上标注了 `@ConditionalOnMissingBean(LogDesensitizeStrategy.class)`：
用户提供了自己的实现，默认策略自动退出；启动日志中
`[LogDesensitize] desensitization activated, strategy: XxxStrategy, ...` 一行可确认实际生效的策略类。

## 开关

整体禁用脱敏（回退为明文日志），任一方式即可：

```yaml
# application.yml
logging:
  desensitize:
    enabled: false
```

```bash
# 或环境变量
LOGGING_DESENSITIZE_ENABLED=false mvn spring-boot:run
```

## 已知限制

- **启动窗口期不脱敏**：包装动作发生在 Spring `ContextRefreshedEvent`（IOC 容器就绪）时，
  此前的启动日志（如 `main` 方法开头的输出，见 `[DEMO-EARLY]` 演示行）仍是明文。
  绝大多数敏感日志产生于请求处理期，不受影响。
- **encoder 替换无跨线程可见性保证**：logback 1.5 写路径不经 appender 监视器锁，
  替换瞬间正在写出的个别事件可能仍走旧 encoder。包装在业务流量到来前完成，命中概率极低；
  对此敏感的场景应直接在 logback 配置中装配脱敏 Layout，而非依赖运行期替换。
- **热重载重扫是有界的**：logback 配置重置后按 1s/3s/6s 递增延迟重扫三次；
  装配比这更慢的极端场景，残留 appender 在下一次 Spring 刷新事件时补齐。
- **仅支持 logback**：底层日志实现须为 logback（Spring Boot 默认），且 appender 须为
  `OutputStreamAppender` + `PatternLayoutEncoder`（控制台/文件输出的常规配置）。
  其他日志实现（log4j2 等）或其他 appender 类型会被安全跳过，不影响启动。
- **整行文本匹配**：策略拿到的是格式化后的整行日志，正则规则需自行控制误伤范围
  （例如 16-19 位纯数字一律按银行卡处理）。
- **密码掩码长度封顶**：密码值掩码固定为至多 20 个 `*`，不反映原始值长度，
  原始字节不会出现在输出中（长度信息一并隐藏）。

## 文件清单

| 文件 | 作用 |
|---|---|
| `logging/LogDesensitizeStrategy.java` | 脱敏 SPI 接口（用户扩展点） |
| `logging/CustomerLogDesensitizeStrategy.java` | 默认策略：身份证/银行卡/密码正则脱敏 |
| `logging/DesensitizingLayout.java` | logback Layout 包装器：格式化后调策略 |
| `logging/LogDesensitizeInitializer.java` | 初始化器：容器就绪后包装所有 appender |
| `logging/LogDesensitizeAutoConfiguration.java` | 条件装配：默认策略 + 开关 |
| `DemoLogRunner.java` / `LogProbeController.java` | 演示探针（非机制代码） |

接入自己应用时，复制 `logging/` 包及
`src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`
中的登记行即可。
