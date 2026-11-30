# agent-bus — Agent 总线与入口平面

`common/agent-bus/` 汇聚 Agent 解决方案的总线转发与入口治理组件，下含 3 个可独立部署的子目录：

| 子目录 | 组件 | 职责 |
|---|---|---|
| [`event-bus/`](./event-bus/README.md) | 转发总线 | 两跳治理 relay（`event-bus-relay`）+ 生产/消费 SDK（`event-bus-spi` / `event-bus-sdk` / `event-bus-testkit`）。gateway/caller 与 runtime 之间的 broker 转发 |
| [`agent-gateway/`](./agent-gateway/README.md) | A2A 入口网关 | 接收 `/a2a` A2A JSON-RPC，治理（鉴权/租户/校验/幂等/审计）后按 DIRECT/BUS 转发到 runtime |
| [`registry-discovery-center/`](./registry-discovery-center/README.md) | 注册发现中心 | agent 注册、发现、健康探活（PostgreSQL + RLS 多租户隔离） |

## 组件关系

- **DIRECT 模式**：`agent-gateway` 经 `registry-discovery-center` 解析路由后，直连 runtime `/a2a`（HTTP/SSE），不经 `event-bus`。
- **BUS 模式**：`agent-gateway`（caller 角色）把请求产出到 `event-bus`，`event-bus-relay` 两跳转发（req → deliver → resp_in → resp_out）到 runtime；runtime 经 `event-bus` 回响应给 `agent-gateway`。

```
client ──POST /a2a──▶ agent-gateway ──┐
                       │  (RDC 解析路由)
                       ├──DIRECT─▶ runtime /a2a (HTTP/SSE)
                       └──BUS──▶ event-bus-relay ──▶ runtime
                                     ◀── resp ── (两跳回程)
```

## 构建

3 个子目录继承仓库根目录 `pom.xml` 的统一版本管理。可从仓库根目录执行
`mvn -pl :agent-gateway,:event-bus-relay -am install -DskipTests` 一起构建。
也可先在仓库根目录用 `mvn -N install` 安装统一父 POM，再按**依赖顺序**分别构建：
`registry-discovery-center`（无依赖）→ `event-bus`（relay 依赖 RDC lib jar）→ `agent-gateway`（依赖 event-bus-spi）。

```bash
# 1. RDC（无依赖，必须先构建——event-bus-relay 依赖其 lib jar）
cd common/agent-bus/registry-discovery-center && mvn install -DskipTests

# 2. event-bus reactor（4 模块，event-bus-relay 依赖 RDC）
cd ../event-bus && mvn install -DskipTests

# 3. agent-gateway（依赖 event-bus-spi）
mvn -f ../agent-gateway/pom.xml install -Dmaven.test.skip=true

# 4.（可选）agent-gateway-demo 胖 jar（依赖 agent-gateway + event-bus-sdk）
cd ../../example/agent-gateway-demo && mvn clean package -DskipTests
```

详细构建 / 运行 / 配置见各子目录 README。
