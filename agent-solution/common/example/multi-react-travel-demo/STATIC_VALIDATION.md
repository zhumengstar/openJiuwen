# 纯静态发现验证记录

日期：2026-10-28。模型：`deepseek-v4-pro`，Provider：`OpenAI`，
API Base：`https://api.deepseek.com/v1`，`LLM_SSL_VERIFY=false`。
API Key 通过启动进程环境注入，未写入代码、配置、脚本或本报告。

## 环境与拓扑

- Windows，JDK 21.0.6，Maven 3.9.16；Java 编译目标为 17。
- Core `0.1.17`、Runtime `0.1.4`、runtime-ext/direct-registry `0.1.3`。
- 三个进程均使用 `static` profile：mainplan `18091`、trip `18092`、hotel `18093`。
- Hotel 同进程发布 `travel-hotel`、`travel-hotel-alt`，各自拥有独立 handler、工具作用域和任务状态。
- Mainplan 静态目录仅包含 `travel-trip` 和 `travel-hotel`；hotel 使用显式 hosted 路径。
- 未启动 RDC/Nacos/Bus/gateway，注册与动态发现均关闭。日志确认 mainplan 静态目录大小为 2，叶子目录为空。
- 模型调用真实发生；酒店数据来自 demo 自带的 mock 库存，不代表在线酒店供应商实时房态。

## 验证结果

| 检查 | 结果 | 证据 |
|---|---|---|
| Agent Card 和 hosted 目录 | 通过 | 四个身份的卡面与 RPC 地址匹配；hotel 根 Card 保留为主实例别名 |
| 完整差旅 `SendMessage` + `GetTask` | 通过 | 主任务 `9627accc-ad10-4eb0-82dc-fe00389c4064` 为 COMPLETED；同一父任务分别完成 trip、hotel 调用 |
| `SendStreamingMessage` | 通过 | 主任务 `41e6011f-a3bb-4b68-b787-4a19c3b32d66` 为 COMPLETED；5738 个 SSE JSON 事件，包含两个直接委派及父任务完成事件 |
| Hosted 主实例 | 通过 | 任务 `fda56570-1155-48d1-a657-4067ddb692d3` 完成；另一个实例查此任务返回 `-32001` |
| Hosted 第二实例 | 通过 | 任务 `f8688042-0431-4f14-99e8-912fbccc50c1` 完成；主实例查此任务返回 `-32001` |
| 缺信息追问及续传 | 通过 | 任务 `ce82d31e-8237-41b6-bbd2-cefaf2c9cb20` 从 INPUT_REQUIRED 恢复至 COMPLETED，taskId/contextId 保持不变，两个下游均完成 |

两个 hosted 请求刻意使用同一 contextId，任务仍按实例隔离。完整请求的最终答案包含行程与可匹配库存的酒店名。
同步调用不保留委派投影事件，验证通过父任务 ID 关联实际调用日志；SSE 验证直接读取协议中的 source/target。
调用路径均为 `mainplan → trip`、`mainplan → hotel`，没有继续使用原来的 `trip → hotel` 链路。

自动验证汇总：[summary.json](target/static-verification/run-20261028/summary.json)。
原始请求、响应、卡面、SSE 和调用关联证据位于 `target/static-verification/run-20261028/`；
完整进程日志位于 `target/runs/static/<角色>/application.log`。这些本地产物被 Git 忽略。

## 构建与配置检查

执行 `mvn -o -f common/example/multi-react-travel-demo/pom.xml package`。
四个参数化配置检查全部通过，实际加载三个进程的四种 profile，检查 Spring 列表覆盖、
发现/注册开关、tenant、注册地址和 hosted 定义。三个可执行 jar 包含当前 direct-registry/ext 构件，
未包含 Bus consumer/event-bus/gateway 构件。

验证后已停止本轮三个 Java 进程；可按 [README.md](README.md) 重新启动并运行 `scripts/verify_static.py`。
Windows 上重新打包前应先停止 demo，避免运行中的 jar 被锁定而导致 repackage 失败。

## 验证范围

本记录对应的真实运行覆盖纯静态模式。后续已完成 `dynamic`、`mixed-trip-static`、`mixed-hotel-static`
主链路联调，结果和发现的特性问题见 [DYNAMIC_VALIDATION.md](DYNAMIC_VALIDATION.md)。
下线、故障切换等全面特性验证不在这两次 demo 联调范围内。
