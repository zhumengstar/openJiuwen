# Nacos 直连动态发现验证记录

日期：2026-10-28。本次验证了 demo 的纯动态及两种混合模式主链路，发现两个特性层问题/限制，
仅记录，没有修改 RDC、Runtime 或 direct-registry 的特性实现。此前的纯静态结果见
[STATIC_VALIDATION.md](STATIC_VALIDATION.md)。本记录不是 FEAT-062 的全面验收报告。

## 部署

- WSL `Ubuntu-24.04`：Docker 容器 `travel-demo-nacos`，镜像
  `nacos-registry.cn-hangzhou.cr.aliyuncs.com/nacos/nacos-server:v3.2.4`。
- Nacos 单机，`JAVA_OPT=-Dnacos.extension.ai.enabled=true`，本机验证关闭鉴权。
  Windows 实测 `/nacos/v3/admin/core/state` 返回版本 `3.2.4`、`ai_enabled=true`。
- 回环映射 `8848:8848`、`9848:9848`、`18848:8080`；控制台 <http://127.0.0.1:18848>。
  原拟用的 `18080` 被已有程序占用，因此改用 `18848`，未停止该程序。
- 数据、日志持久化到 `travel-demo-nacos-data`、`travel-demo-nacos-logs`。
- Windows：RDC `0.1.3`，端口 `8092`，`backend=nacos`，排除 JDBC 自动配置。
  三个 demo runtime 也在 Windows；没有部署 Bus、gateway 或 PostgreSQL。
- Core `0.1.17`、Runtime `0.1.4`、direct-registry/ext `0.1.3`，JDK `21.0.6`。
- 模型：`deepseek-v4-pro`，Provider `OpenAI`，Base `https://api.deepseek.com/v1`，
  `LLM_SSL_VERIFY=false`。模型真实调用；酒店库存来自 demo 的 mock 数据。
  API Key 和临时 RDC API token 通过进程环境注入，没有保存到源码或报告。

| Profile | mainplan / trip / hotel 端口 | Namespace ID | 静态目标 | 动态注册身份 |
|---|---|---|---|---|
| `dynamic` | 18091 / 18092 / 18093 | `travel-demo-dynamic` | 无 | trip、hotel、hotel-alt |
| `mixed-trip-static` | 28091 / 28092 / 28093 | `travel-demo-mixed-trip-static` | trip | hotel、hotel-alt |
| `mixed-hotel-static` | 38091 / 38092 / 38093 | `travel-demo-mixed-hotel-static` | hotel | trip |

表中身份均以 `travel-` 为前缀。混合模式使用额外端口做了并行验证，由此发现下述同名跨 namespace 问题。
日常复现建议逐场景运行并在切换时重启 RDC，三个 runtime 可继续使用默认端口。
Mainplan 不注册；叶子仅按 profile 注册，不启用下游发现。
Hotel 在一个 runtime 内发布两个不同 agentId，每个 agentId 一条候选，
本轮不涉及同一个 agentId 的多个副本或负载均衡。

## 主链路结果

| 检查 | 纯动态 | trip 静态 + hosted hotel 动态 | trip 动态 + hosted hotel 静态 |
|---|---|---|---|
| D3 目录精确集合、D1 ONLINE 候选、D2 卡面、D4 直连地址 | 通过；重启 RDC 后再次通过 | 调用前后均通过 | 调用前后均通过 |
| 注册身份和静态发现来源核对 | 通过 | 通过 | 通过 |
| 主入口 SendMessage / GetTask | 通过 | 通过 | 通过 |
| 主入口 SSE 完成及两个下游实际完成 | 通过，动态委派用日志证明 | 通过，仅 trip 有委派投影 | 通过，仅 hotel 有委派投影 |
| hosted 两个身份同 contextId 的任务隔离 | 通过，交叉 GetTask 均为 `-32001` | 本轮未重复 | 本轮未重复 |
| INPUT_REQUIRED 后沿原 taskId/contextId 恢复 | 隔离运行复验通过；并行阶段失败见问题 2 | 本轮未重复 | 本轮未重复 |

完整业务结果均核对 mainplan 直接调用 `travel-trip` 和 `travel-hotel`，叶子没有继续委派，
最终回答包含可匹配本地库存的酒店名称。单看父任务 `COMPLETED` 不足以判断完整业务成功。

代表任务：

- 纯动态同步：`72655f43-2cff-4bba-b09b-d15c5c1a525a`；SSE：`34ea216e-3b20-43c1-9bda-06fac4b060fb`。
- 纯动态恢复复验：`b178175f-730e-4156-96b4-c40281e6767a`。
- trip 静态混合同步：`e42129b2-2cc6-49b9-b0c7-44c64cebcc64`；SSE：`a0e25a86-d582-40c8-b25a-92810982c939`。
- hotel 静态混合同步：`9b408d02-3e95-4b3e-be23-3d1e5c74910b`；SSE：`394bc10d-06a1-4831-92f4-23d561ee983d`。

## 特性问题记录（未修改实现）

### 1. 动态目录默认关闭下游流式调用

`UnifiedRegistryDynamicSource` 将 `DEFAULT_STREAMING` 固定为 `false`，创建目录条目时使用该值，
即使 Agent Card 声明支持 streaming，动态下游仍通过非流式请求调用。
定位：[UnifiedRegistryDynamicSource.java](../../agent-runtime-ext-java/agent-service-app/direct-registry/src/main/java/com/openjiuwen/service/app/directregistry/catalog/UnifiedRegistryDynamicSource.java)。

实测纯动态主入口 SSE 正常完成，但无远端 delegation 投影事件；两种混合模式分别只有静态下游的投影。
最初复用静态验证脚本，因要求两个 delegation 事件而失败。现已修正 demo 验证脚本：
根据 profile 检查应有的静态投影，用父任务 ID 关联完成日志证明动态调用，仍检查 SSE 的父任务完成事件。
纯动态 SSE 使用原始已捕获响应重新核验，没有为消除断言失败而重跑该模型请求。

这表示主入口 SSE 可用，不表示动态下游端到端流式投影已通过。初始断言失败记录保留在
`target/dynamic-verification/run-20261028/initial-summary-before-streaming-check-correction.json`。

### 2. 同一 RDC 内跨 namespace 的同名 agent 候选串扰

触发条件：纯动态已运行，再在同一 RDC 上启动另外两个 namespace 的混合场景，agentId 保持同名、端口不同。
随后纯动态 D1 中出现新的实例 ID，D4 返回 `INSTANCE_NOT_FOUND`，runtime 持续记录 stale route handles
及心跳自愈重注册。原先的纯动态恢复请求 `4f9a328f-639c-472c-bd74-050ab817816a` 只完成 trip，
hotel 调用返回 `REMOTE_UNAVAILABLE`；父任务虽为 COMPLETED，最终回答明确缺少酒店查询结果。
demo 的双下游断言正确将该请求判定为失败。

已确认的证据：

- 纯动态 trip 原实例为 `i-e6034ae4ce75b8ed`，异常候选变为 `i-5115e45538dfb2ea`。
  后者恰好是按纯动态 tenant + trip 名称 + **另一个 namespace 的 38092 端口**推导出的 ID。
- hotel、hotel-alt 同样出现按纯动态 tenant + **混合场景 28093 端口**推导的异常 ID。
  三者 D4 都返回 INSTANCE_NOT_FOUND；卡面快照仍保留各自原地址。
- 两种混合模式的动态身份互不重叠，其调用前后的目录和路由检查均通过。
- 停止两组混合 runtime，重启 RDC，仅保留纯动态 runtime 后，三条候选恢复原 ID、D4 地址恢复正确，
  新的 HITL 请求完成两个下游调用。

定位线索：RDC 的 `NacosInstanceNamingRegistrar` 本地缓存键包含 tenant，但监听器直接接收 SDK 推送卡面。
本地 Nacos client `3.2.4` 字节码显示：`NacosAiService` 将 notifier 注册到全局 `NotifyCenter`；
`AgentCardChangedEvent` 没有 namespace 字段；`AiChangeNotifier` 按 agentName/version 分发事件。
线索指向同进程多个 namespace client 的同名订阅事件互相影响。此为已有真实失败与代码线索，
尚未进行 SDK 最小复现或特性层修复、回归。

现阶段 demo 使用方式：逐场景运行；切换前停止上一组 runtime 并重启 RDC，再启动下一组。
只改 runtime 端口或只换 namespace，不能规避该并行问题。

## 本次 demo 配套修改

- 新增 `scripts/start-rdc.ps1` / `stop-rdc.ps1`：隐藏启动、记录 PID/启动时间、核对身份后停止。
  就绪探测使用带 token/tenant 的 `/v2/agents`；修正了探测不存在的 `/health` 导致误报超时的问题。
- 新增 `scripts/verify_registry.py`：检查动态目录、候选、卡面、解析地址与静态来源；不保存 API token，
  保存候选证据时隐藏 routeHandle。
- `scripts/verify_static.py` 增加 `--mode`，支持四种 profile 的业务核验并明确区分 SSE 投影与完成日志证据。
- 更新 README，记录 WSL Nacos / Windows RDC-runtime 拓扑、启动方法、场景切换要求及已知限制。
- Python、PowerShell 语法检查通过；`git diff --check` 无空白错误。本轮未修改 Java 应用或特性实现，未重新打包。

## 证据与结束状态

- [纯动态汇总](target/dynamic-verification/run-20261028/summary.json)、[恢复后目录](target/dynamic-verification/run-20261028/recovered-registry/registry-summary.json)。
- [trip 静态混合汇总](target/mixed-trip-static-verification/run-20261028/summary.json)。
- [hotel 静态混合汇总](target/mixed-hotel-static-verification/run-20261028/summary.json)。
- [并行异常快照](target/dynamic-verification/run-20261028/concurrent-namespace-routing-failure.json)、
  [异常实例 ID 与其他 namespace 端口对应关系](target/dynamic-verification/run-20261028/cross-namespace-instance-id-proof.json)。
- 失败 HITL 请求、响应、任务及当时汇总位于 `target/dynamic-verification/run-20261028/initial-hitl-failure/`。
  SDK 字节码定位证据和 runtime 注册时间线也保存在同一轮纯动态证据目录。
- 原始请求、SSE、卡面与关联日志位于上述 `target/*-verification/run-20261028/`，
  完整进程日志位于 `target/runs/<profile>/`。这些产物被 Git 忽略。

验证后已停止本轮九个 demo Java 进程及 RDC；Nacos 容器和三个 namespace 保留，控制台仍可访问。
没有继续扩展到下线收敛、故障切换、负载均衡、鉴权或全面多租户用例；这些由后续特性测试覆盖。
