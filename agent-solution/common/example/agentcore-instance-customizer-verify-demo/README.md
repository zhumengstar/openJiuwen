# agentcore-instance-customizer-verify-demo（FEAT-056 测试验证 Demo）

本模块是 FEAT-056（业务 Agent 以 Library JAR 二开扩展）**托管模式**的动态验证夹具，
属于**测试资产而非产品代码**：不参与发布与安装（`maven.deploy.skip` / `maven.install.skip`）。

## 定位

- 用真实 Runtime A2A 入口验证托管模式下 `AgentInstanceCustomizer` 的接线，补足组件用例里被 mock 掉的部分。
- 不改 Runtime，不改业务库；只在外部宿主里按模式注册一个自定义器。
- 两个 hosted 成员分别注册为 `agent-a` / `agent-b`，对应的 A2A 入口是 `/a2a/agents/agent-a`、`/a2a/agents/agent-b`。

## 三种模式

由 `VERIFY_CUSTOMIZER_MODE` 选择：

| 模式 | 行为 | 用途 |
|---|---|---|
| `canary`（默认） | 装一个 canary Rail | 托管双成员成功路径：各自安装、各自触发、不串用 |
| `fail` | `@Order(1)` 自定义器抛错，`@Order(2)` 只计数 | 失败即停 + 托管启动失败回滚、不发布半套集合 |
| `reserved` | 装一个 `priority = RESERVED_FLOOR` 的 Rail | 保留区 Rail 在护栏安装点被拦截 |

`reserved` 模式需要在启动时把 `VERIFY_GUARDRAIL_ENABLED=true`（对应 `openjiuwen.service.guardrail.enabled`）。

## 两种部署形态

由 `VERIFY_DEPLOYMENT` 选择：

| 形态 | 行为 |
|---|---|
| `hosted`（默认） | 单进程托管 `agent-a`/`agent-b`，入口 `/a2a/agents/{id}` |
| `singleton` | 非托管单 Agent（`agent-a`），入口 `/a2a`；需同时指定 `--openjiuwen.service.agent-id=<id>`（hosted 形态下该属性必须为空） |

`singleton` 形态配合 `VERIFY_CUSTOMIZER_MODE=fail` 与 `openjiuwen.service.lifecycle.init-fail-fast=false`，
用于验证"初始化失败但进程不退出、Agent 未就绪"。

## 构建与运行

```bash
mvn -f pom.xml clean package -DskipTests
VERIFY_CUSTOMIZER_MODE=canary java -jar target/agentcore-instance-customizer-verify-demo-0.1.2.jar
```

模型配置通过 `LLM_API_KEY` / `LLM_API_BASE` / `LLM_MODEL` 注入；默认值指向不可达地址，
只用于验证 Rail 回调与生命周期，不验收模型业务质量。

## 已知结论（2026-10-12）

`canary` 与 `fail` 变体按要求通过；`reserved` 变体**未拦截**：
护栏的保留区检查只遍历 `DeepAgent.getRegisteredRails()`，而自定义器按官方写法把 Rail 注册在内层 BaseAgent 上，
该清单为空。该现象已作为 P1 发现登记，详见测试仓
`01-Design_File/20261012/FEAT-056/FEAT-056-新发现-保留区Rail未被护栏拦截.md`。
