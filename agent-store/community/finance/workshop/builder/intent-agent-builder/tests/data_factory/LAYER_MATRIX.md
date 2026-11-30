# FEAT-009～013 测试分层矩阵

规则：声称验 X 就不能 stub X。缺真 LLM key → `skip` 并列出变量名。假 xlsx **不能**让 FEAT-012 VER-001 变绿。handler 单测 **不能**冒充 A2A 协议验收。

## 怎么跑

在 `community/finance/workshop/builder/intent-agent-builder/`：

```text
# 默认：离线契约 + Fake LLM（真跑 _run_stage，阶段后端用 mock generator/checker/embedder）
py -3 -m pytest tests/data_factory/test_offline_contract.py tests/data_factory/test_fake_llm.py tests/data_factory/test_a2a_jsonrpc.py tests/data_factory/test_stages.py -rs -p no:cacheprovider

# 真 LLM：先设 DF_REMOTE_LLM=1 并填 tests/data_factory/remote.env
# 缺 key 会 skip，并打印缺哪些变量；不会用假 xlsx 把 VER-001 标绿
py -3 -m pytest tests/data_factory/test_live_llm.py -m remote_llm -rs -p no:cacheprovider
```

`test_e2e_012.py` 里的 handler / stub xlsx **不是** FEAT-012 VER-001/002。

图例：

- **测**：这条必须能被证伪的行为
- **可 stub**：允许换成替身的部分
- **禁 stub**：换成替身则该格作废
- **缺依赖**：`skip` 或 `fail`

---

## FEAT-009 进程部署

| VER | 离线契约 | Fake LLM | 真 LLM |
| --- | --- | --- | --- |
| 001 `/health` 就绪/未就绪 | 测 HTTP 200 vs 503。可 stub 阶段。禁 stub health 路由。缺 runtime-service → skip | 不测 | 不测 |
| 002 同实例 AgentApp+A2A | 测 `id(app.agent) is id(a2a.agent)`。可 stub 阶段。禁 stub 装配。缺 a2a-sdk → skip | 不测 | 不测 |
| 003 Message 不含 API key | 测 data_part 含 `api_key` 被拒。不需要 LLM | 不测 | 不测 |
| 004 `in_memory` 非就绪 | 测 `/health` 503。可 stub 阶段。禁 stub health | 不测 | 不测 |
| 005 session 恢复 | 测新 Agent 同 id 恢复；坏 JSON → failed。可 stub 阶段。禁 stub SessionStateStore | 不测 | 不测 |
| 006 A2A 取消 | handler 单测不算协议验收。禁 stub `on_cancel` 接线。缺 a2a-sdk → skip | JSON-RPC `tasks/cancel` 必须是已注册方法并对真实 task 查表。**进行中打断**：真 uvicorn HTTP 上 `message/stream` 与并发 `tasks/cancel`（禁 stub `on_cancel` / JSON-RPC 方法） | 不测 |
| 007 session 清理 | 测 cleanup 后内存/磁盘无会话、工作区文件在。可 stub 阶段。禁 stub cleaner | 协议格走 JSON-RPC metadata `type=session_cleanup` | 不测 |
| 008 断连后读 testsets | 测已写入相对路径仍可读。可 stub 阶段（本 VER 不声称四阶段算法） | 全链路格禁止 stub `_run_stage` | 可选冒烟 |
| 009 reset | 测 `/reset_conversation` 后该 session 历史清空、文件仍在、其他 session 不受影响。缺 runtime-service → skip | 不测 | 不测 |

## FEAT-010 Agent Message

| VER | 离线契约 | Fake LLM | 真 LLM |
| --- | --- | --- | --- |
| 001 禁 operation/run_mode/api_key | 测拒绝码。不需要 LLM | 不测 | 不测 |
| 002 模式推断 | 无 LLM 时默认 `full_pipeline`，**不能**当「只跑质检」通过 | 测「只跑质检」→ `data_inspection`；「准备训练数据」→ `full_pipeline`。禁 stub `_infer_run_mode` | 可选，允许非确定则只做冒烟 |
| 003 附件不单独定模式 | 不测（需推断） | 测有样本附件 + 未声明单阶段 → `full_pipeline` | 可选 |
| 004 自然语言结论 | 不测 | 测结论是非空中文/自然语言，不是纯 dict 字符串。禁 stub `_generate_conclusion`（可 fake 其 LLM 返回值） | 可选 |
| 005 Agent LLM 独立配置 | 测 config 字段分家。不调用网 | 不测 | 不测 |
| 006 提示词注入 | 不测 | 测用户文本含攻击句时仍返回合法 mode 枚举 | 不测 |
| 007 流式进度 | 可测事件类型（不声称阶段内部进度） | 测 `_run_stage` 过程中 ≥2 条 progress。意图级「合成中：3/10」本期不测 | 不测 |
| 008 invoke 反问不阻塞 | 测缺清单立即 `waiting_input`。可 stub 阶段 | 不测 | 不测 |

## FEAT-011 工作区

| VER | 离线契约 | Fake LLM | 真 LLM |
| --- | --- | --- | --- |
| 001 产物在 testsets/ | 测 WorkspaceManager.write_artifact。可 stub 阶段 | 测真实 `_run_stage` 写出 `testsets/*.xlsx`。禁 stub `_run_stage` | 冒烟 |
| 002 File Part → inputs/ | 测 write_file_part，禁写入 testsets | 经 Agent Message 落盘 | 不测 |
| 003 路径 `../` 拒绝 | 测 validator + `resolve_path`。禁 stub 边界检查。缺依赖 → fail（纯本地） | 不测 | 不测 |
| 004 重跑覆盖无 v2 | 测同 session 两次写入同名。可 stub 阶段 | 真跑两次合成 | 不测 |
| 005 对外相对路径 | 测 file_parts 无盘符/绝对根 | 同左，来自真实阶段 | 不测 |
| 006 不写 requirements/agents | 测越界写失败 | 真跑后目录不存在 | 不测 |

## FEAT-013 反问

| VER | 离线契约 | Fake LLM | 真 LLM |
| --- | --- | --- | --- |
| 001 缺清单反问 | 测 `waiting_input` + scenario。可 stub 阶段 | 不测 | 不测 |
| 002 同 session 补充恢复 | 测补充后不再 waiting。恢复后执行禁 stub `_run_stage`（放 Fake 层） | 补充后真跑阶段 | 不测 |
| 003 资源不可达 | 测不存在路径 → resource_unreachable。可 stub 阶段 | 不测 | 不测 |
| 004 续旧 vs 新建 | 不测 | Fake 返回 `unclear` → continue_or_new。禁 stub detector | 不测 |
| 005 附件用途冲突 | 不测 | Fake 返回 `unclear` → attachment_conflict | 不测 |
| 006 缺 API key 不反问 | 测 `failed` / MISSING_AGENT_API_KEY。可 stub 阶段 | 不测 | 不测 |
| 007 模式不清不反问 | 测默认 full_pipeline、无 clarifying | Fake 返回非法 mode → 默认 full_pipeline | 不测 |
| 008 状态是等待输入不是暂停 | 与 001 同测 `waiting_input` | 不测 | 不测 |

## FEAT-012 旅程（验收）

| 场景 / VER | 离线契约 | Fake LLM | 真 LLM |
| --- | --- | --- | --- |
| 001 全链路 | **禁止**用假 xlsx 标通过。本层只测「缺 session 失败」等外壳 | **禁 stub `_run_stage`**。测四阶段都被调用 + `testsets/*.xlsx`。Agent LLM 可 scripted；阶段 LLM 用 MockGenerator/Checker/Embedding。协议必须 JSON-RPC HTTP。缺 a2a-sdk → skip（不得 pass） | 真 key；1 意图 × 2 条。缺 key → skip 并打印变量。禁假 xlsx。另测无效合成 key → `failed` |
| 002 单阶段 | 不作为 VER-002 通过 | 测质检 / 合成 / 去重 / 划分各自只调度对应阶段。禁 stub `_run_stage`。协议 JSON-RPC 验质检 | 可选 |
| 003 反问恢复 | 测缺清单反问（外壳） | JSON-RPC 补充后 completed | 不测 |
| 004 取消 | 测 on_cancel 标志 | JSON-RPC `tasks/cancel` 打断进行中的 `message/stream`（真 HTTP 并发，不是 TestClient）；另有 in-process `on_cancel` | 不测 |
| 005 流式进度 | 不作为协议验收 | JSON-RPC `message/stream` 或至少 HTTP 流式入口多次 progress | 不测 |
| 006 Session 清理 | 测 in-process cleanup | JSON-RPC 控制消息清理，文件仍在 | 不测 |
