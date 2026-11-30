# 本地运行观测

本模块收敛全部观测代码：运行事件契约、运行事实写入、读模型、全局配置、存储治理、进程指标与生命周期。业务代码与 API 路由只从包根 `integration.observability`（及其 `query` 读模型）导入，包内其余模块都是内部实现；业务代码也不自行构造运行事件，一律经追踪门面上报（两条都由 `tests/test_observability_architecture.py` 扫描全部业务代码约束）；所有门面吞掉自身异常，观测开、关或故障都不改变运行结果，也不改变前端流里的 trace 编号。观测纯本地，没有任何对外出口。

## 数据流

```text
运行管理器   record_run_queued / record_run_started / record_run_ended
运行时       compose_run_observer(bridge, run_id)   # 先交事实记录，再原样调用前端流事件桥
追踪门面     AgentRuntimeTrace / LLMRuntimeTrace / DirectExecutionRuntimeTrace / ToolRuntimeTrace -> RuntimeEvent
模型调用层   observe_routed_llm_call(...)           # 运行内辅助模型调用，只进事实记录器
        |
        v
facts/  FactRecorder：RunProjector 投影 -> sanitize_record 白名单 -> RunAccumulator 入队前累加
        |
        v
facts/  FactWriter：后台线程；明细通道可丢，汇总通道预留容量
        |
        v
{workspace}/runtime/observability/runs-YYYY-MM-DD.jsonl    每次运行一条汇总
{workspace}/runtime/observability/events-YYYY-MM-DD.jsonl  每个执行单元一条明细（附 .idx）
        |
        v
query/  读模型（总览 / 运行列表 / 运行详情 / Modeling 回退）-> api/routes/performance.py
```

## 目录与职责

| 位置 | 职责 |
| --- | --- |
| `events.py`、`observer.py`、`context.py`、`identity.py` | 运行事件契约、观察者协议、观测上下文、稳定的 trace / span id |
| `traces/` | 业务侧追踪门面：循环、迭代、模型调用、工具批次、直达执行；`tool.py` 是单次工具调用（含图检索等提供方内部工具）的门面，并以 `ToolSpanKeys` 唯一定义工具 / 批次 / 迭代的 span 键 |
| `facts/` | 新格式（`schema_version=3`）契约与白名单、事件投影、门面侧累加与耗时四分段、失败类别、有界写入、崩溃恢复、跨进程在途运行租约（`leases.py`），以及对业务的门面 `facts/runtime.py` |
| `query/` | 读模型：可见工作空间、时间窗、按日汇总缓存（`rollup-*.json`）、总览 / 列表 / 详情 |
| `config.py` | 唯一的配置对象：`enabled`、`retention_days`、`max_storage_bytes` 保存在 `{PROJECT_ROOT}/runtime/observability/config.json`，环境变量只给初值；保存即热刷新 |
| `storage.py` | 保留期清理、容量水位淘汰（≥ 90% 按日期从最旧淘汰至 < 80%，先删明细再删汇总）、当天数据达到上限 90% 时暂停写明细（UTC 日期切换时重新评估） |
| `metrics.py` | 低基数指标目录（唯一定义）与本地快照 `_system/metrics-*.jsonl`；页面不读取 |
| `performance.py` | 请求级 `Server-Timing` 与阶段 / 缓存指标 |
| `lifecycle.py` | 统一生命周期：启动（开启记录、维护线程）、热刷新、关停冲刷；由执行运行的后端进程调用 |
| `otel.py`、`trace_context.py` | OpenTelemetry 只做追踪上下文：继承入站 `traceparent`、出站透传；不导出 span 或指标 |
| `local_storage.py`、`paths.py` | 按日分片的追加写与 `.idx` 索引；观测文件位置 |

## 进程与维护线程

运行都在后端进程里执行和记录；独立部署的 MCP 服务把对话运行转发给后端（`entry=mcp`），自身不启动观测生命周期。后端重启交接时新旧实例可能短暂共用同一个运行时目录，租约与文件锁用于防止此时误补写仍在执行的运行。维护线程每秒：

- 检查配置文件是否被其他进程保存或在磁盘上被修改（`reload_if_changed`），开关与保留期据此即时生效；
- 发布本进程的在途运行租约（`_system/live-runs/`），5 秒心跳、15 秒过期；
- 启动 20 秒后在独立线程执行一次崩溃恢复（不阻塞心跳）：跳过其他存活进程租约中的运行，并以文件锁串行；已结束但汇总尚未落盘的运行仍留在租约中；
- 每 10 分钟及每次配置变更后执行保留期清理与容量水位检查；每 60 秒写一次指标快照（每行带进程 `instance_id`）。

页面读取接口在独立的小并发限制（2 个线程）上执行，不占用业务 `short_io` 线程池；容量占用最多每分钟重新测量一次，占用率按当前上限计算。文件锁按锁文件区分，等待一把锁不会挡住其他目录的读写。

## 开关语义

- `enabled=false`：之后新开始的运行不再记录；在途运行照常写完；指标停止记录；页面读取接口返回 `OBSERVABILITY_DISABLED`；Modeling 回退接口照常返回历史。
- 每个运行在开始时决定是否记录，开关切换不会产生半截记录。

## 阅读顺序

1. `facts/runtime.py`：业务能调用的全部写入门面。
2. `facts/recorder.py`、`facts/projector.py`、`facts/accumulator.py`：事件如何成为明细与汇总。
3. `query/views.py`：页面数字如何从运行事实算出。
4. `lifecycle.py`、`storage.py`：数据如何被清理与限量。
