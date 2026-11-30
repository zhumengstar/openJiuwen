# 按操作与脚本阶段注入环境变量

## 边界

沙箱只执行代码，不预置业务连接配置。通用 MOA 不硬编码下游协议、业务领域、服务地址或凭证名称。
部署端为每个 operation 的 `before-script`、`result-script` 分别声明环境变量授权。
每次执行前，框架将可信的 operation、阶段和绑定表交给 `ScriptEnvironmentProvider`；
配置值通过 `executeCode` 的 environment 参数发送，不放入 `SKILL_INPUT`、提示词、业务结果或检查点。
操作配置及脚本仍在启动时加载；本阶段不支持热更新授权、脚本、自动重载文件或 MCP 主备重试。

## 部署配置

在已有 operation 下增加以下配置；变量名称保留大小写，必须使用大写 ASCII 字母、数字和下划线：

```yaml
moa:
  skill-agent:
    operations:
      lookup:
        script-environment:
          before-script:
            SERVICE_POLICY: {ref: service.policy, required: false}
          result-script:
            SERVICE_URL: {ref: SERVICE_MASTER_URL}
            SERVICE_TOKEN: {ref: SERVICE_ACCESS_TOKEN}
            SERVICE_BACKUP_URL: {ref: SERVICE_STANDBY_URL, required: false}
```

这是已有 operation 的增量示例，仍需提供类型、脚本、输入输出 schema 等既有字段。
没有 `before-script` 的 operation 不能声明前置阶段的绑定。

- 左侧为脚本进程内的环境变量名，`ref` 为 Spring 配置键或自定义配置提供器的引用键。
- `ref` 不是明文值，不接受 `${...}` 占位表达式。不要把凭证写进绑定表。
- `required` 默认为 true；必填缺失或空白时在进入沙箱前拒绝。可选缺失/空白不注入。
- 同一个脚本用于多个操作或阶段时，也只收到当前操作、当前阶段的授权变量，不取并集。
- 没有绑定时不调用 provider，仅注入框架原有的 `SKILL_INPUT`、`PYTHONIOENCODING`。
- 模型工具参数不能增加绑定或覆盖配置。metadata-bindings 仍单独承载入口请求参数。

默认 provider 只读取被引用的属性，不复制 `System.getenv()` 或整个 Spring Environment。
可以在启动 MOA 前设置系统环境变量，也可以通过外置、受控访问的 Spring 配置文件提供值。
不要把密钥放入命令行参数、版本库或聊天记录。系统环境变量变化不会自动影响已运行 JVM。

## 替换 SPI

接口位于 `com.moaagent.agent.skill.environment`：

```java
@FunctionalInterface
public interface ScriptEnvironmentProvider {
    Map<String, String> resolve(ScriptEnvironmentContext context);
}
```

`context.operation()` 标识操作；`context.stage()` 为 BEFORE_SCRIPT 或 RESULT_SCRIPT；
`context.bindings()` 是本阶段不可变的变量名到 ref/required 的映射，不含请求正文、用户 metadata 或配置值。
业务提供一个 Spring Bean 即可替换 `SpringScriptEnvironmentProvider`，无需 @Primary 或允许 Bean 同名覆盖。
默认 Bean 由自动发现的 ScriptEnvironmentConfiguration 提供，且仅在 Skill 开启、没有业务 provider 时生效。
业务 provider 的自动配置须 before=ScriptEnvironmentConfiguration，不需要手动 Import 框架配置。
具体接入见 [业务二开](business-extension.md)。

业务 provider 可以读取自有配置中心或密钥服务，但返回键只能来自本次 bindings。
可选缺失项应省略；不能返回 null Map、null 键值或额外变量。缺少必填值由 Runner 统一拒绝。
自定义 provider 应支持并发调用，并从一个有效配置版本中取齐本次所有值，避免混用地址和凭证版本。
不要在 provider 中记录密钥或包含密钥的异常。

默认实现每次调用读取当前 Spring PropertySource，不缓存值。因此已经被外部组件更新的属性可在下一次调用使用；
但它本身不监听 YAML，也不提供配置中心刷新机制或跨属性原子更新。
Runner 在 provider 返回后复制、验证当前调用的 Map；该次执行不受随后返回的新值影响。
真实热更新、版本号、轮换/撤销、主备切换留给后续实现，不能仅因存在此 SPI 就认为这些能力已经具备。

若业务替换的是 `SkillScriptRunner` 而非 provider，应实现带 `ScriptEnvironmentContext` 的四参数 run。
三参数实现仍可运行无绑定操作，但遇到有绑定操作会拒绝，避免静默漏传授权配置。

## 约束与诊断

- 每阶段至多 32 个变量；单值至多 16384 个字符，禁止 NUL 字符。
- `SKILL_INPUT`、`PYTHON*`、`PATH`、`HOME`、`ENV`、`BASH_ENV`、`LD_*`、`DYLD_*`、Java 启动选项等属于保留项。
- provider 返回越权键、必填缺失、格式错误或取值异常，均不执行沙箱代码。
- `[SKILL-ENV] reason=required_missing` 只记录 operation、阶段和变量名；不打印值或配置引用。
- `[SKILL-SANDBOX] stage=prepare_environment` 表示注入前检查失败，不是 MCP 服务错误。
- provider 抛出的异常正文及 cause 不传播到通用执行错误，避免引用值被下游日志打印。

白名单约束的是 MOA 发送的业务变量，不保证沙箱没有其他继承变量或同容器进程。
沙箱网关仍须保护传输、关闭敏感请求正文日志，并确保 environment 只用于本次执行、不污染后续调用。
授权脚本能读取其凭据，因此脚本、依赖、配置提供器及沙箱都是受信任边界；本机制不自动阻止恶意脚本输出密钥。

## 业务脚本接入示例

例如查询操作的 result-script 可声明以下映射：

| Python 读取的变量 | MOA 配置引用 |
| --- | --- |
| SERVICE_URL | SERVICE_MASTER_URL |
| SERVICE_TOKEN | SERVICE_ACCESS_TOKEN |

映射由部署配置声明，框架不硬编码业务变量名。两项均为必填，无默认真实地址或凭证。
下游工具名、固定协议版本等由受信任的业务脚本或部署配置确定，不接受模型或前端覆盖。
只有脚本实现了备用连接逻辑时，才声明并消费 SERVICE_BACKUP_URL；绑定本身不提供重试或主备切换。
更新 Java 代码需重新构建部署 JAR；外置 YAML 和脚本需另行同步并重启加载。
