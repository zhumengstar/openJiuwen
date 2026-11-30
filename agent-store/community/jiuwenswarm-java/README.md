# jiuwenswarm-java

JiuwenSwarm 0.2.5 的 Java 迁移工程。首期采用混合运行：Java 负责资源安装、运行时诊断和安全启动，经运行时安装的 Python/JavaScript 技能保持外部进程运行（资源 JAR 不再内置技能脚本）。

## 技术文档

[文档总览](docs/README.md) · [中文](docs/zh/README.md) · [English](docs/en/README.md)

[单 Agent 模式](docs/zh/single-agent-mode.md) ·
[集群（Swarm）模式](docs/zh/swarm-mode.md) · [Code 模式](docs/zh/code-mode.md)

文档按当前 Java 执行链介绍使用流程、配置、协议、持久化、安全边界和验证方法；
参考 Python 文档结构，但不将上游全部能力视为已经迁移。

## 环境

- Ubuntu 22.04/24.04 x86_64
- JDK 21、Maven 3.9.16（使用 `--release 21`；代码尽量沿用 Java 17 风格，但运行时要求 JDK 21）
- Node.js 20+
- Python 3.11–3.13

先运行环境检查：

```bash
scripts/doctor-linux.sh
```

在 VS Code 中以此仓库为工作区新建 Linux 集成终端时，会默认使用
`${JIUWENSWARM_JAVA_HOME:-$HOME/.jiuwenswarm/runtime/jdk-21}`，因此终端内执行
`java`、`javac` 和 Maven 均应使用 JDK 21；请用 `mvn -version` 核实。
当前仓库没有 Maven Wrapper，可通过 `MAVEN_CMD` 指定 Maven 3.9.16。
修改配置后需关闭已有终端并新建终端；
其他终端可手动设置 `JIUWENSWARM_JAVA_HOME`，或先运行
`scripts/bootstrap-jdk21-linux.sh`。

## 模块

- `jiuwenswarm-resources`：无 Java 源码的资源 JAR，包含静态资源和迁移清单。
- `jiuwenswarm-plugin`：Cordis 插件宿主 + 加载器 + SPI；vendored 的 cordis 内核作为 `com.openjiuwen.swarm.plugin.cordis.*` 子包 co-located 在本模块内（来自上游 `io.cordis:cordis-java`，上游 SHA 与改码规则见 `jiuwenswarm-plugin/src/main/java/com/openjiuwen/swarm/plugin/cordis/README.md`）。
- `jiuwenswarm-common`：资源目录、资源安装、外部运行时探测、脚本启动及通用扩展生命周期。
- `scripts`：Linux 运维脚本（doctor、构建、运行时安装、NFS）与独立 Node 工程（agent 目录生成/监听与 WhatsApp bridge）。
- `jiuwenswarm-gateway`、`jiuwenswarm-agents`：Java 网关与 Agent 生产模块。
- `jiuwenswarm-extensions`：扩展 SPI、YuanRong 客户端及 AgentOS 路由的 Java 实现。
- `jiuwenswarm-server`：Spring Boot 服务入口，组装 Gateway、Agent、Extension 与 E2A WebSocket。
- `tests`：跨模块兼容、集成和系统测试；pytest 迁移规则见该目录的 README。

## 构建与测试

```bash
# 单元测试与 Python 0.2.5 兼容契约
"${MAVEN_CMD:-mvn}" test

# 本机跨模块和 I/O 集成测试
"${MAVEN_CMD:-mvn}" verify -Pintegration

# 使用相邻 agent-runtime-java/develop 源码构建并测试 Server
scripts/build-with-agent-runtime-linux.sh -pl jiuwenswarm-server -am test

# 完整 Linux 构建和发布目录
scripts/build-linux.sh
```

Agent Server 当前依赖 Agent Core Java `0.1.17`、Agent Runtime Java `0.1.4`。
本次外置前端适配使用固定版本 JAR，不覆盖本地同版本依赖；版本规则、接口边界和
可复现构建方式见 [Agent Runtime Java 本地开发说明](docs/agent-runtime-java-development.md)。
后续六阶段的依赖顺序、行为契约及完成门禁见
[全局实现路线图](docs/global-implementation-roadmap.md)。

系统测试、慢测试需显式启用：

```bash
"${MAVEN_CMD:-mvn}" verify -Psystem-test
"${MAVEN_CMD:-mvn}" verify -Pslow
```

## Node 工程

```bash
cd scripts
npm ci
npm test
npm run generate:agent-folders
npm run watch:agent-folders
npm run whatsapp:bridge
```

生成器优先读取 `JIUWENSWARM_JAVA_DATA_DIR/agent`；开发环境才回退到资源模块。WhatsApp 测试使用模拟协议，不连接真实账号。

## 混合运行时

默认运行目录为 `${JIUWENSWARM_JAVA_DATA_DIR:-$HOME/.jiuwenswarm-java}/runtime`：

```bash
scripts/setup-runtime-linux.sh
scripts/setup-runtime-linux.sh --skill playwright
```

可用 `JIUWENSWARM_NODE`、`JIUWENSWARM_PYTHON` 和 `JIUWENSWARM_RUNTIME_DIR` 覆盖解释器或运行目录。重型技能依赖按 `--skill <id>` 安装；普通构建和测试不会连接云服务、真实 WhatsApp 或请求凭据。

`jiuwenswarm-server` 同时生成供模块依赖的普通 JAR 和带 `-exec` 后缀的 Spring Boot 可执行 JAR；资源模块保留为可执行 JAR 的 `BOOT-INF/lib` 内嵌 JAR，集成测试会逐项校验资源索引和 SHA-256。`run_gateway_acp.sh` 尚未提供，因为 Java ACP 主入口仍未实现。Windows、macOS、HarmonyOS 和 ARM64 也不属于首期发布门禁。

## 前端

WebUI 直接维护在本仓库的 `jiuwenswarm-channel/web/frontend`，不再需要外置 Python 仓库或应用补丁。
跨栈浏览器验收位于 `tests/webui`。Java 行为迁移基线仍为 Python 0.2.5；前端基于 v0.2.7，不代表后端全量迁移。

```bash
npm ci --prefix jiuwenswarm-channel/web/frontend
```

前端仅使用 Java 后端，不运行 Python 工作区生成器，也不开放 Vite 本地文件访问中间件。
完整启动、测试、打包与兼容边界见 [WebUI 开发说明](docs/webui-development.md)。

## WebUI 与 Java 后端启动

支持已实现的单 Agent、集群，以及 work/code 工作模式；不支持的新版能力明确报错。
模型配置有两种方式：

- 在 WebUI 的“设置 → 模型”中新增或导入模型，保存后写入 `${JIUWENSWARM_JAVA_DATA_DIR:-$HOME/.jiuwenswarm-java}/config/config.yaml`。连接测试由 Gateway 发起，不等同于保存。
- 启动前设置下列 `LLM_*` 环境变量，或在 `${JIUWENSWARM_JAVA_DATA_DIR:-$HOME/.jiuwenswarm-java}/config/.env` 中设置兼容的 `API_BASE`、`API_KEY`、`MODEL_NAME`、`MODEL_PROVIDER`。

持久化的 `config.yaml` 优先于环境回退，不会在启动时重置已保存的默认选择。
API key 在 WebSocket 响应中只返回掩码，不写入会话、日志或 Vite 构建变量；应限制配置文件的读取权限。
保存后的配置在后续请求生效，无须重启正在运行的 AgentServer。

```bash
export LLM_API_KEY='...'
export LLM_API_BASE='https://your-openai-compatible-endpoint/v1'
export LLM_MODEL_NAME='your-model'
export LLM_PROVIDER='OpenAI'

mvn -B -pl jiuwenswarm-server -am package -DskipTests
```

推荐用同一个启动脚本运行 AgentServer、Gateway 和仓库内 WebUI。两项 Java 服务使用同一数据目录和模型配置来源。
允许不配置模型先启动，再从 WebUI 保存配置：

```bash
scripts/run-webui-linux.sh --data-dir /path/to/java-data
# 可选：--api-config /path/to/apiconfig.json
```

也可以先导出 `LLM_*` 后不带 `--api-config` 运行。需要分别调试进程时，先为两个 Java 终端设置相同
`JIUWENSWARM_DATA_DIR` 和 `JIUWENSWARM_JAVA_DATA_DIR`，然后依次启动：

```bash
# 1. AgentServer: ws://127.0.0.1:18093/ws
java -jar jiuwenswarm-server/target/jiuwenswarm-server-0.2.5-SNAPSHOT-exec.jar --server.address=127.0.0.1 --server.port=18093

# 2. Gateway: ws://127.0.0.1:18999/ws
WEB_HOST=127.0.0.1 WEB_PORT=18999 GATEWAY_PORT=0 AGENT_SERVER_URL=ws://127.0.0.1:18093/ws \
java -Dloader.main=com.openjiuwen.swarm.gateway.AppGateway \
  -cp jiuwenswarm-server/target/jiuwenswarm-server-0.2.5-SNAPSHOT-exec.jar \
  org.springframework.boot.loader.launch.PropertiesLauncher

# 3. WebUI: http://127.0.0.1:5174
cd jiuwenswarm-channel/web/frontend
npm ci
npm run dev
```

Gateway 还支持 `--dotenv <path>`；进程环境优先于 dotenv。可用 `AGENT_SERVER_URL` 覆盖 Gateway 上游，默认值为 `ws://127.0.0.1:18093/ws`。会话元数据、文本、推理和工具调用链保存在 `${JIUWENSWARM_JAVA_DATA_DIR:-$HOME/.jiuwenswarm-java}/agent/sessions`；刷新页面或重启 Java 服务后可恢复，正在生成的流不恢复。

WebUI 创建项目时可以浏览服务器上的目录、创建子目录并选择当前目录。默认只允许访问存在的
`$HOME/workspace` 和 JiuwenSwarm 托管工作区；Linux 上可用冒号分隔的
`JIUWENSWARM_WORKSPACE_ROOTS` 增加其他受信任根目录。Gateway 会拒绝相对路径、越界路径和符号链接，
选定目录随会话持久化，并作为该会话 Agent、文件工具和权限检查的工作区。

单 Agent 运行时默认注册确定性诊断、工作区文件、Web 获取、Todo、Memory 和固定清单外部脚本工具；
免费搜索默认启用 DuckDuckGo，可通过 `FREE_SEARCH_DDG_ENABLED`/`FREE_SEARCH_BING_ENABLED` 控制。
MCP 同时读取 Spring `openjiuwen.service.external.mcp` 和 JiuwenSwarm `mcp.servers` 配置。
Cron、浏览器、多模态和团队工具只有在宿主注入真实运行时后才注册，避免把不可执行的空壳 Schema 发给模型。
当前仍不启用 follow-up 自主循环、规划、子 Agent 或文件上传。
