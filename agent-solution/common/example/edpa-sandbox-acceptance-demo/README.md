# edpa-sandbox-acceptance-demo

FEAT-049「EDPA 沙箱降级收口与自动重连」黑盒验收 example。

以 `acceptance-tests` 模块拉起 edp-agent-engine fat jar（SUT），配合 FakeJiuwenBox（内存版
jiuwenbox REST 桩）与 A2A 驱动真实 DeepSeek LLM 触发 `call_mcp`，对降级收口（F 族）、自动重连
（R 族）、多实例隔离（M/C 族）、基线（G 族）做黑盒端到端验证。P 族（沙箱多进程）依赖真实
jiuwenbox，标 `manual`。

被测对象与白盒单测（U 族）已随实现落地于 `agent-solution` 的
`common/agents/edp-agent-java/engine/src/test`（SandboxFallbackPolicyResolverTest 等 8 个测试类），
本 example 不再重复。

## 结构

```text
edpa-sandbox-acceptance-demo/
├── pom.xml                      # 父 POM（packaging=pom，唯一子模块 acceptance-tests）
├── acceptance-tests/
│   ├── pom.xml                  # 依赖 edp-agent-engine 0.1.2 + junit/assertj/mockito/wiremock
│   └── src/test/java/com/openjiuwen/example/edpasandbox/
│       ├── support/             # FakeJiuwenBox / SutStack / A2aServiceClient / DriveResult / LogTailProbe
│       └── acceptance/          # 黑盒验收：F/G 族、R 族（feat-049）+ M/C/P 族（manual）
└── run-acceptance.sh            # 一键运行脚本
```

## 运行前置

1. **engine fat jar**：先在 fork 的 `common/agents/edp-agent-java` 执行 `mvn package`，
   产出 `engine/target/edp-agent-engine-0.1.2.jar`。也可用
   `-Dedpa.engine.jar=/abs/path/to/jar` 显式指定。
2. **真实 LLM**：设 `EDP_AGENT_MODEL_API_KEY` / `EDP_AGENT_MODEL_BASE_URL`（及
   `EDP_AGENT_MODEL_NAME` / `EDP_AGENT_MODEL_PROVIDER`，缺省 `deepseek-v4-pro` / `openai`）。
3. **场景目录**：`EDP_AGENT_SCENARIO_HOME` 指向含 `governance/` 与 `skills/` 的场景目录
   （engine 默认 `../scenarios/wealth-demo`）。

## 运行

```bash
# 默认跑 feat-049（F/G/R 族），跳过 manual（M/C/P 族）
mvn -pl acceptance-tests -Pexample-acceptance test

# 仅编译验证（不跑测试）
mvn -pl acceptance-tests test-compile

# 放开 manual（需多实例 profile + 真实 jiuwenbox 环境）
mvn -pl acceptance-tests -Pexample-acceptance -DexcludedGroups= test
```

## 测试分组

| 分组 | 场景 | 依赖 |
| --- | --- | --- |
| `feat-049` | G1、F1、F2、F3（含恢复）、R2 | FakeJiuwenBox + 真实 LLM |
| `manual` | M1、C1、C2、P1、P2、P3 | 多实例 profile / 真实 jiuwenbox |
