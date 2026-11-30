# versatile-controller-handoff-acceptance-demo

FEAT-002「Versatile 控制器意图转调」子能力的验收示例，按 `feat-acceptance-to-issue` 流程落盘于 fork
`zhangdengjiecai/agent-solution`（不落上游）。受测实现（SUT）为
`agent-service-adapters-versatile-controller-handoff` 模块（生产代码在上游 `openJiuwen/agent-solution`）。

## 拓扑

单 jar + 多 profile，每个实例一个 runtime：

| 实例 | profile | 端口 | 角色 |
|---|---|---|---|
| layer1 | `layer1,mock-controller` | 18091 | 一级控制器：命中本域 / 意图转调二级 |
| layer2 | `layer2,mock-controller` | 18092 | 二级控制器：命中本域 / 退回一级 |
| handoff-disabled | `handoff-disabled,mock-controller` | 18093 | 回归：`handoff.enabled=false` 走基线 Versatile 代理 |

`mock-controller` profile 挂载进程内 mock Versatile 控制器（`MockControllerController`），
发出真实 `node_finished` 线格式。层间转调走 runtime 默认 `RemoteAgentCaller`（A2A）静态发现。

## 用例映射

见测试计划文档 `04-testplan/FEAT-002-versatile-controller-handoff.md`。核心对齐两份事实来源：

- 需求文档 §6.1「至少覆盖」13 条（`02-features/FEAT-002-heterogeneous-agent-framework-compatibility.md` 第 408–420 行）
- 设计文档 §7.2 场景旅程 15 个（`Feat-Func-002-versatile-controller-intent-message-routing.md`）

脚本 `scripts/local-e2e.sh` 覆盖 15 场景 + 1 流式变体：

```
1 一级命中本地   2/2b 一级转调二级   3 二级退回一级   3b 二级命中本域(补)
4 真正异常       5 缺目标           6 越权          7 不可达
8 下游要输入     9 循环保护         10 超时         11 /a2a 多轮恢复
12 中断续调退回  13 流式中断先答后   14 无结果节点流式 15 普通Versatile兼容(补)
16 上游取消(补，单测为主)
```

## 运行

```bash
export JAVA_HOME="D:\Program Files\Java\jdk-21"
export PATH="$JAVA_HOME/bin:$PATH"
export NO_PROXY="127.0.0.1,localhost,::1"
export no_proxy="127.0.0.1,localhost,::1"

# 打包 + 全量验收
MSYS_NO_PATHCONV=1 cmd.exe /c "mvn clean package -DskipTests"
SKIP_BUILD=1 bash scripts/local-e2e.sh
```

## 目录

```
src/main/java/com/openjiuwen/example/handoff/
├── HandoffDemoApplication.java                 # 入口（runtime 层）
├── mock/MockControllerController.java          # 进程内 mock Versatile 控制器
└── config/HandoffDisabledVersatileConfiguration.java  # handoff.enabled=false 回归装配
src/main/resources/
├── application.yml                             # 共享：转调识别条件 + handoff.enabled=true
├── application-layer1.yml / application-layer2.yml
└── application-handoff-disabled.yml            # 回归 profile
scripts/local-e2e.sh                            # 场景旅程验收脚本
```

## 备注

- `handoff.enabled=false` 时 demo 需显式注册基线 `VersatileAgentHandler`（`HandoffDisabledVersatileConfiguration`），否则报 `agent not loaded`。
- 「上游取消」（场景16）在 demo legacy servlet 传输层下无法被 e2e 可靠触发，以 JUnit 单测（mock `observer.isCancelled()==true`）兜底。