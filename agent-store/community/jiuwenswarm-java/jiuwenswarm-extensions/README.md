# jiuwenswarm-extensions

Python 0.2.5 `jiuwenswarm/extensions` 的 Java 行为迁移模块。扩展契约、默认 Registry 和
ServiceLoader Manager 位于 `jiuwenswarm-common`，YuanRong 客户端和 AgentOS 实现在本模块。

## 已实现

- `ServiceLoader` 扩展发现、清单解析、依赖校验、Hook 优先级、失败隔离和逆序关闭；Gateway
  standalone 入口拥有完整的加载、started/stopped Hook 和关闭生命周期。
- Gateway/AgentServer Hook 注入，以及固定清单驱动的 AgentServer 客户端选择。
- YuanRong E2A 请求、SSE、会话亲和、FaaS 包装、沙箱和容器文件 API。
- AgentOS 模型、配置、鉴权、Ed25519 SSH 密钥、运行实例管理和 Registry 客户端。
- AgentOS 沙箱路由、真正的惰性流式转发、第三方切换、team 模式注入、文件转发及空闲实例回收。
- 外部 JAR 插件隔离加载、清单/Schema/依赖校验、失败报告以及 ClassLoader 逆序释放。
- Gateway 类型化连接生命周期、TUI Bearer/`x-token` 鉴权、single-flight 冷启动重试与可取消后台任务。
- 北向 MINA SSH Server、临时 Ed25519 公钥、进程内 relay broker，以及严格校验主机密钥的南向
  YuanRong shell/exec/PTY 字节流中继。

## 尚未完成

- 真实 YuanRong、Registry 和 SSH 环境仅属于 `system-test`，默认测试不会联网或使用凭据。
- `clawee.py` 不在本次迁移范围内，也不会注册对应 Provider。
