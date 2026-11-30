# 综合 E2E 测试 — 入口文档

**Spec**: `docs/superpowers/specs/2026-07-05-comprehensive-test-design.md`
**Plan (Batch 1)**: `docs/superpowers/plans/2026-07-05-batch-1-test-infra.md`

## 测试层级

| 层级 | 触发方式 | 内容 |
|------|---------|------|
| Fast (L1+L2) | `bun test` | Hermetic unit + API integration (默认) |
| Slow (L4) | `bun run test:slow` | + Docker 镜像拉取 / 真实容器 lifecycle |
| E2E Tier (L1+L2 集成) | `bun run test:e2e-tier` | + 跨模块 bun 集成 |
| All | `bun run test:all` | 全部 bun 测试 |
| Playwright Fast | `bun run test:e2e` | 默认 e2e（排除 @slow @e2e-tier） |
| Playwright Slow | `bun run test:e2e:slow` | + @slow specs（live B-mode smoke） |
| Playwright All | `bun run test:e2e:all` | 全部 e2e |

## 模块索引

| Module | 内容 | 状态 |
|--------|------|------|
| A | Hub 多租户 + B-mode + 备份（58 cases + 18 shots） | Batch 3-4 |
| B | DA T21 多租户 + 模块化（50 cases + 25 shots） | Batch 5-6 |
| C | Hub↔DA 跨 repo 集成（30 cases + 10 shots） | Batch 8-9 |
| D | Cross-cutting（Minors + CI + 基础设施） | **Batch 1-2 (本批)** |

## 关键文件

- Tier markers: `tests/helpers/tiers.ts`、`tests/e2e/helpers/tiers.ts`
- Vision helper: `tests/e2e/helpers/vision-verify.ts` + `vision-types.ts`
- Fixtures: `tests/fixtures/seed-backups.sql`、`tests/fixtures/seed-modules.json`
- Seed scripts: `scripts/seed-realistic.ts`、`scripts/seed-test-host-server.ts`
- Cleanup: `tests/e2e/global-teardown.ts` (extends with seed-test-* sweep)

## Vision 验证

每个 L3+ 截图调用 `verifyScreenshot(page, name, expectations)`：
- 首选 GLM-4V（`BIGMODEL_API_KEY`）
- 备选 Claude（`ANTHROPIC_API_KEY`）
- 全部不可用 → skeleton（advisory pass）
- 报告：`vision-reports/<case>.json`、汇总 `vision-reports/index.md`
- 关闭：`VISION_DISABLED=1`

```bash
bun run vision:aggregate  # 重新生成 index.md / index.json
```

阈值：fail rate > 30% 触发 alarm flag（不阻塞 CI）。

## CI 集成（Batch 10 实现）

- `.github/workflows/regression.yml`:
  - push/PR：fast tier
  - `workflow_dispatch`：slow / e2e tier
  - artifact：`vision-reports/` + 失败截图

## 执行进度

参见 `.superpowers/sdd/progress.md` 的 Batch 进度记录。

## Batch 2 — Deferred Minors (已落地)

D1 的 6 个 Minor 已在 Batch 2 单独 commit 修复（每个 commit 含回归测试）：

| ID | Commit | 说明 |
|----|--------|------|
| T3-M | `e0e6b2d` | `worker-network.ts` — hoist `validateWorkerId` regex 到 `networkExists` / `ensureWorkerNetwork` / `removeWorkerNetwork` 全部 3 处调用点 |
| T6-M | `6db0305` | `worker-ssh.ts` `connectSshForWorker` — 去掉 try/catch 二次包装，让 `decryptSshKey` 自己的 wrap 透传 |
| T7-I1 | `7138260` | `worker-deployment.ts:331-333` — 删除 strict SSH pre-check，让 host_server fallback 真正生效 |
| T8-M | `4a0b065` | `worker-stop-cleanup.test.ts` — 新增 dual-name 覆盖（`da-app-<full>` 优先 / `da-<slice12>` fallback），含 DI seam |
| B5+B6 | `654809f` | 删除 `scripts/migrate-workers-to-b.ts` stale TODO（B5 was no-op — `worker-backup-manifest.ts` 已 clean） |

回归测试：`bun test tests/domain/worker-network.test.ts tests/domain/worker-ssh.test.ts tests/domain/worker-deployment.test.ts tests/domain/worker-stop-cleanup.test.ts` 全绿。
