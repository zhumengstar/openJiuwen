# DeepAgent 结构化上下文压缩示例

一个通过 Runtime A2A 服务持续运行的洗衣机选购 Agent。启动后等待请求；用 `curl` 手工发送一条问题，观察正常 Agent 调用触发历史压缩、重新查询商品并回答，再使用同一会话继续追问。

本例使用真实 DeepAgent、OpenAI 兼容模型和本地只读工具。商品及历史对话均为虚拟数据，无需购物平台账号。

## 场景与预期

历史最早一条用户消息提出三个硬性要求：**价格不超过 3000 元、宽度不超过 60 厘米、深度不超过 55 厘米**。后续历史包含商品搜索、四款商品参数与评价查询，以及装载、噪声、安装和维护的讨论，形成较大的上下文。历史包含完整的工具调用及返回配对，没有提前给出最终推荐。

首次请求只问“按最初要求选一款”，不重述这些数字。Agent 需要从压缩后的历史恢复条件，并实际调用 `get_product_details` 重新核对商品。工具只返回商品事实，不保存用户要求或预设推荐。

| 型号 | 价格/元 | 宽度/cm | 深度/cm | 预期判断 |
|---|---:|---:|---:|---|
| A | 2899 | 59 | 54 | 全部满足 |
| B | 2699 | 60 | 60 | 深度超限 |
| C | 3299 | 59 | 52 | 价格超限 |
| D | 2499 | 62 | 53 | 宽度超限 |

数据见 [catalog.json](src/main/resources/shopping/catalog.json)，历史见 [DemoHistory.java](src/main/java/com/openjiuwen/example/compact/DemoHistory.java)。

## 1. 准备环境

需要 JDK 17+、Maven 3.8+，以及支持工具调用的 OpenAI 兼容模型服务。Maven 仓库须可解析 core 0.1.17、runtime 0.1.4 和公共依赖。

在 Solution 仓库根目录安装扩展，然后进入示例目录：

```bash
mvn -Pmechanism -pl :agent-core-ext-context-compression -am clean install
cd common/example/agentcore-ext-structured-compact-demo
```

本例独立构建，使用 `agent-core-ext-context-compression:0.1.3`；Runtime 随示例启动，无需另起一个 Runtime 进程。

## 2. 配置 Runtime 与压缩参数

本例使用 Runtime 标准的 `openjiuwen.service.llm` 模型配置和 Spring Boot YAML 加载方式。[application.yml](src/main/resources/application.yml) 提供 A2A 服务及场景默认值，自动加载示例目录下的 `application-local.yml`。

首次使用时复制完整模板，再编辑模型地址、密钥和模型名称：

```bash
cp -n application-local.example.yml application-local.yml
chmod 600 application-local.yml
```

[配置模板](application-local.example.yml) 列出了本例支持的模型、超时、压缩与观察参数。`application-local.yml` 已被 Git 忽略，且不在打包资源目录内。

| 配置项 | 填写内容 |
|---|---|
| `openjiuwen.service.llm.provider` | OpenAI 兼容接口填 `OpenAI` |
| `openjiuwen.service.llm.api-base` | 模型服务地址 |
| `openjiuwen.service.llm.api-key` | 本地凭据，替换 `YOUR_API_KEY` |
| `openjiuwen.service.llm.model-name` | 支持工具调用的模型名称 |
| `openjiuwen.service.llm.ssl-verify` | 默认 `true` |
| `openjiuwen.service.llm.timeout` | 单次模型请求超时，默认 `60s` |
| `openjiuwen.service.llm.connect-timeout` / `stream-idle-seconds` | Runtime 连接/流空闲超时，默认 `10s` / `600s` |
| `openjiuwen.service.llm.temperature` / `top-p` | 默认 `0.0` / `1.0` |
| `openjiuwen.service.llm.max-iterations` | Agent 单次请求最大迭代数，默认 `12` |
| `demo.compression.*` | 全部五项压缩参数，见下文“阈值与装配” |
| `demo.task-max-tokens` / `demo.summary-max-tokens` | 任务/摘要输出上限，默认 `4096` / `12000` |
| `demo.workspace` / `demo.diagnostics` | 工作区与本机诊断，启动命令会开启诊断 |

任务和摘要共用 Runtime 解析后的模型连接。参数由 Java `DemoProperties` 和 `StructuredCompactProcessorConfig` 承载，启动时校验。配置覆盖遵循 Spring Boot 规则：命令行参数优先于环境变量，环境变量优先于 YAML。例如端口可用 `SERVER_PORT` 覆盖；压缩参数可用 `--demo.compression.trigger-total-tokens=22000` 覆盖。启动后修改文件需要重启。

本例保留完整历史，不使用 Runtime 的 `context-window-limit` 裁剪消息；购物系统提示由场景代码定义。请先保留模板中的压缩值完成首次验证。

## 3. 启动 A2A 服务

在第一个终端执行并保持运行：

```bash
mvn spring-boot:run -Dspring-boot.run.arguments=--demo.diagnostics=true
```

默认只监听本机 `127.0.0.1:18330`；可用 `SERVER_PORT` 更换端口。出现 `Shopping agent ready` 表示装配完成，该行列出实际生效的五项压缩参数。启动不会请求模型、执行商品工具或压缩历史。

上述命令开启示例自带的本地诊断，将模型请求和响应保存到 `target/structured-compact/diagnostics-<随机标识>/`，用于核对压缩后的内容。文件包含对话正文，请仅用于本机验证，不要提交或分享真实会话内容。

在第二个终端检查 Agent Card：

```bash
curl --fail-with-body -sS http://127.0.0.1:18330/.well-known/agent-card.json
```

本例使用非流式 A2A `SendMessage`。停止服务使用 `Ctrl+C`。

## 4. 手工发起第一轮对话

```bash
curl --fail-with-body -sS --max-time 600 http://127.0.0.1:18330/a2a/ \
  -H 'Content-Type: application/json' \
  -d '{
    "jsonrpc": "2.0",
    "id": 1,
    "method": "SendMessage",
    "params": {
      "message": {
        "role": "ROLE_USER",
        "contextId": "shopping-001",
        "parts": [{"text": "刚才看了不少，帮我选出符合最初要求的一款，重新核对最新价格和尺寸，再告诉我其他几款为什么不合适。"}]
      }
    }
  }'
```

第一个终端应依次出现以下信息。token 数取决于模型名称与计数器，不要求与某个固定结果一致。

| 日志 | 观察内容 |
|---|---|
| `History phase=import` | 首次请求导入历史，显示消息数和估算 token；导入本身不调用模型 |
| `phase=start` | `before_tokens` 严格超过 `trigger_tokens`，开始压缩；同一操作可用 `operation` 串联 |
| `phase=partition` | 中间段分组数、完整保留的尾部消息数、标识符选取及截断数 |
| `phase=attempt` | 摘要尝试次数、输入 token 和已跳过的旧分组数 |
| `phase=retry` / `phase=fallback` | 若发生重试或本地摘录降级，给出固定原因码 |
| `phase=complete` | 最终 `outcome/reason`、压缩前后 token、中间段保留率、补全标识符数和耗时 |
| `Model phase=request purpose=task` | 实际任务请求的估算 token，以及 `historical_summary=true` |
| `Tool phase=complete` | 本轮确实执行了商品核对工具 |

确认压缩生效时，检查 `outcome` 为 `LLM_COMPACTED` 或 `DETERMINISTIC_COMPACTED`，且 `after_tokens < before_tokens`，随后任务请求携带历史摘要。不能仅凭出现“开始压缩”判断成功。

回答在 A2A 响应的 `result.task.artifacts` 中。人工核对回答是否记住三个最初条件、推荐 A，并正确解释 B/C/D 的排除原因。工具重新返回事实，因此还需检查回答使用了历史条件，而非仅重复商品参数。模型回答具有不确定性，本例不把预设答案注入工具或系统提示词。

## 5. 在同一会话继续追问

```bash
curl --fail-with-body -sS --max-time 600 http://127.0.0.1:18330/a2a/ \
  -H 'Content-Type: application/json' \
  -d '{
    "jsonrpc": "2.0",
    "id": 2,
    "method": "SendMessage",
    "params": {
      "message": {
        "role": "ROLE_USER",
        "contextId": "shopping-001",
        "parts": [{"text": "你刚才推荐的那款，安装和日常使用还应该注意什么？原来的尺寸限制不能放宽。"}]
      }
    }
  }'
```

应看到 `History phase=continue`，不会重新导入预制历史。Agent 应接着上一轮推荐回答。是否再次压缩取决于当前 token 是否超过阈值。

换成新的 `contextId`（例如 `shopping-002`）可重新体验首次压缩。不同会话互相隔离；本例串行执行请求，适合单人本机验证。会话保存在当前进程，重启服务后请使用新的 `contextId`，避免与 Runtime 仍保存的任务记录混淆。

## 6. 查看摘要与实际请求

常规日志只记录数值、阶段和固定原因码，不记录用户消息、摘要正文、工具参数/返回或服务端错误正文。

按第 3 节启动并发送请求后，示例将以下文件写入 `target/structured-compact/diagnostics-<随机标识>/`。这是 example 独立的 `ModelDiagnostics` 通过 core 模型回调提供的观察能力，压缩制品本身不会写入这些文件。

- `summary-*-request.json`：摘要提示和被压缩的中间段；`summary-*-response.json`：成功返回的模型摘要。
- `task-*-request.json`：压缩后的实际任务消息和工具定义；其中 `[Historical reference: ...]` 为最终写入的历史摘要，模型摘要和本地摘录均可在这里查看。
- `task-*-response.json`：模型回复及工具调用。

先查看 `task-1-request.json` 中的历史摘要，再对照 `task-1-response.json` 的工具参数和 `task-2-response.json` 的回答。`summary-*-response.json` 中的候选可能被算法拒绝，不能将它当作最终采用的摘要。调用编号在服务运行期间按 `summary`、`task` 分别累加，后续会话需按日志中的编号查找。

core 仅在模型调用成功时输出响应回调，失败时不会生成 response 文件；失败原因查看算法的 `phase=fallback` 日志。观察代码不包装模型，不改变 Agent 的正常装配。

`mvn clean` 会删除诊断产物。诊断写入失败不会中断 Agent。

## 阈值与装配

演示设置 `triggerTotalTokens=22000`、`messagesToKeep=10`。预制历史约 24441 个估算 token，因此第一轮请求会超过触发线。正常模型调用获取窗口时自动触发压缩。

| 配置 | 含义 |
|---|---|
| `demo.compression.trigger-total-tokens=22000` | 系统提示词与历史估算 token 严格超过该值时触发，不需提供模型窗口或工具预算 |
| `demo.compression.messages-to-keep=10` | 最近消息保留目标；完整 API 分组与未完成尾部优先，实际可能更多 |
| `demo.compression.compression-call-max-tokens=200000` | 沿用默认值，一次摘要请求的输入上限；不是压缩后目标 |
| `demo.compression.identifier-limit=300` | 优先选入并保证完整保留的标识符总数上限 |
| `demo.compression.min-middle-retention-ratio=0.10` | 模型摘要及标识符保护块 / 原中间段的最低 token 保留率，不是节省目标或准确率 |

任务与摘要使用标准 core 模型配置，共用服务，分别设置任务输出上限 4096、摘要输出上限 12000。模型须能容纳本例约 2.5 万 token 的摘要输入及输出；模块不自动推断物理窗口。日常接入通常只调整触发阈值和消息保留数。

保留率计算为 `count(最终摘要消息) / count(原始中间段)`，最终摘要消息包括历史提示前缀和标识符保护块，不包含原样保留的系统消息与尾部。例如中间段 10000 token、摘要 800 token，保留率为 8%，低于 10% 会重试；连续两次不足则降级为本地摘录。

该比例只是长度检查，不能判断关键事实是否完整。规则摘录不受 10% 下限约束，可能更短；降级表示使用了有界的原文摘录，并不表示信息质量更好。`LLM_COMPACTED` 表示模型摘要通过检查；`DETERMINISTIC_COMPACTED` 表示本地摘录写回；`NO_OP` 表示原文未替换。两种成功路径都需核对最终摘要及回答是否保留最初条件。

`before_tokens/after_tokens` 使用同一算法计数口径，包括系统提示词与对话。`message_tokens` 为一次实际模型请求的估算，不含工具定义；摘要调用另有开销。默认 `SimpleTokenCounter` 的估算不等同服务计费 token，一次请求缩小也不代表本次总账单降低。

[ShoppingAgent.java](src/main/java/com/openjiuwen/example/compact/ShoppingAgent.java) 使用 `ContextProcessorRail(preset=false, sessionMemory=null)` 显式装配 `ToolResultBudgetProcessor → MicroCompactProcessor → StructuredCompactProcessor`，关闭消息数/轮数裁剪，使用标准模型配置，无需提交工具预算快照。前两个处理器各按自身条件执行。本例没有 session memory；此链是显式配置，core 0.1.17 的无记忆内置 preset 使用另一组处理器。

三个处理器均通过 core 的 `ProcessorSpec` 装配。`StructuredCompactProcessorConfig` 使用与 Full 一致的阈值、消息数量以及 `model/modelClient` 配置；扩展处理器通过 `ContextEngine.registerProcessor` 注册，配置和使用方式与内置 `FullCompactProcessor` 保持一致。

历史只通过 `beforeInvoke` 导入；代码不主动获取窗口或调用压缩算法，由正常模型调用触发。SDK 接入方式见 [扩展模块文档](../../agent-core-ext-java/agent-core-ext-context-compression/README.md)。

## 自动测试

```bash
mvn verify formatter:validate
```

测试无需真实密钥。本地 HTTP 模型替身驱动真实 Runtime A2A 服务、DeepAgent 和工具循环，验证配置模板绑定和覆盖、非默认压缩参数生效、启动零调用、请求触发压缩、实际请求缩小、工具核对、同会话续聊与新会话隔离。模型语义质量仍需按上述步骤使用真实服务验证。

## 排障

| 现象 | 处理方式 |
|---|---|
| 启动提示配置缺失 | 检查示例目录中的 `application-local.yml`，确认模型地址、密钥及名称已填写 |
| 请求失败或超时 | 检查模型服务、凭据及摘要重试耗时；先查看固定错误码 |
| `NO_OP` 或没有摘要 | 查看 `reason`、触发 token 和 `above_trigger_tokens`；确认使用新的 `contextId` |
| `DETERMINISTIC_COMPACTED` | 查看 fallback 原因；模型不可用、摘要格式或保留率不达标时使用本地摘录 |
| 回答遗漏最初条件 | 检查诊断目录中实际任务请求的历史摘要，再核对模型回答 |
| 端口占用 | 设置 `SERVER_PORT` 并相应修改 curl 地址 |

## 许可证

[Apache License 2.0](../../../LICENSE)。
