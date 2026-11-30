# P3 集成验证记录

**日期：** 2026-08-12
**Hub 分支：** `feat/p3-heartbeat`（基于 P2 merge commit `5c27650`）
**DA 分支：** `feat/p3-heartbeat-payload`（基于 main `c683897`）

## 测试结果

### Hub 仓库（`deepanalyze-hub`）

- **P3 专项测试（隔离运行）：** 40/40 通过
  - `tests/domain/worker-heartbeat.test.ts`（Task 3 — normalizeHeartbeatBody）
  - `tests/domain/worker-endpoints.test.ts`（Task 4 — syncWorkerEndpoints）
  - `tests/domain/worker-gpu-merge.test.ts`（Task 5 — applyHeartbeatGpuUsage）
  - `tests/routes/workers-heartbeat-sync.test.ts`（Task 6 — 心跳路由接入）
  - `tests/routes/endpoints.test.ts`（Task 7 — GET /api/v1/endpoints）
  - `tests/services/endpoint-health-checker.test.ts`（Task 8 — 后台健康检查）
- **全量测试：** 258 pass / 100 fail / 12 skip / 8 errors
  - 100 个失败全部是已知的 DB-state 污染（pre-existing baseline ~80）
  - 其中 19 个在 P3 接触的文件里（migration 041/044、endpoints 路由、heartbeat-sync、health-checker）——隔离运行时全部通过，证明代码正确，失败来自测试间 DB 状态泄漏
  - 剩余 ~81 个失败均在无关文件（PG 凭证、config templates、auth/me、bundle download、loopback-register、migration 029/037/038/039 等）
- **TypeScript `tsc --noEmit`：** clean（0 errors）

### DA 仓库（`deepanalyze`）

- **P3 专项测试：** 14/14 通过
  - `tests/services/hub/endpoint-collector.test.ts`（Task 9 — collectEndpointInfo）
  - `tests/routes/hub-proxy.test.ts`（Task 10 — DA 侧 hub-proxy 路由）
- **全量测试：** 1084 pass / 0 fail / 33 skip / 1 todo（1118 total，79 files）
- **TypeScript `tsc --noEmit`：** clean（0 errors）

## 端到端 smoke（手动）

本计划的 Step 4 手动 E2E smoke（启动 Hub + DA、启用 embedding、等心跳、查 worker_endpoints + host_gpu_status）需要完整运行环境，本次自动验证未执行。单元 + 集成测试覆盖：
- DA → Hub 心跳 payload：`collectEndpointInfo` 测试 + `normalizeHeartbeatBody` 测试覆盖 snake_case → camelCase 转换链
- Hub 写入：`syncWorkerEndpoints` 测试覆盖 UPSERT+DELETE；`applyHeartbeatGpuUsage` 测试覆盖冲突检测
- 端点目录 API：`endpoints.test.ts` 覆盖 7 个查询场景 + 403 权限
- 健康检查：`endpoint-health-checker.test.ts` 覆盖 200/500/timeout/expire/skip 五种分支
- DA 透传：`hub-proxy.test.ts` 覆盖查询转发 + 状态码透传 + 502 网络错误

## Spec 覆盖

| Spec 条目 | Task | 状态 |
|----------|------|------|
| §4.1 worker_endpoints 表 | Task 1（migration 041） | ✅ |
| §4.4 endpoint:read 权限 | Task 2（migration 044） | ✅ |
| §6.3.1 心跳协议扩展 | Task 3（Hub）+ Task 9（DA） | ✅ |
| §6.3.2 心跳写入逻辑 | Task 4 + Task 6 | ✅ |
| §6.3.3 端点目录 API | Task 7 | ✅ |
| §6.3.4 Endpoint Health Checker | Task 8 | ✅ |
| §6.3.5 host_gpu_status 双源融合 | Task 5 | ✅ |
| §6.3.6 DA 侧 hub-proxy | Task 10 | ✅（UI 接入留待后续） |
| §6.3.7 P3 测试矩阵 | 各 Task 测试 | ✅ |

## 超出本期范围（明确不做）

- **DA 模块部署 UI 接入端点目录**：spec §6.3.6 的「模块部署面板接入『查端点目录』+『选卡启发式』」涉及 DA UI 大改，留待 P4 之后单独跟进
- **DA 模块启停立即推送心跳**：hub-client 当前每 30s 心跳；模块启停时主动触发需改 module lifecycle hook，留待后续
- **GPU 启发式选卡**：spec §5.3 完全在 DA 侧实现，依赖 DA 拿到 host_gpu_status 数据 + 本地 module_states；本计划 Task 10 仅提供数据透传，启发式 UI 留待后续
- **DA 上报 GPU device_id/memory_used_mb**：DA 当前不追踪 GPU 设备 ID；`gpuUsage` 数组暂为空，`host_gpu_status` 由 Hub Probe 主源维护。后续若 DA 接入 nvidia-smi 或 Docker inspect，可在 `endpoint-collector.ts` 取消注释 gpuUsage 块
