-- agent-bus v830: terminal-row TTL cleanup — inbox updated_at + cleanup partial indexes.
--
-- P1 gap (agent-bus上线需求与DFX差距分析 §1.3⑥ / §2.1 / §2.7): outbox/inbox terminal rows
-- (ACKED/DLQ/EXPIRED, CONSUMED/REJECTED/DUPLICATE_SUPPRESSED) are only ever transitioned by
-- markAcked/markExpired/moveToDlq/markConsumed/markRejected — never DELETEd — so long-running
-- deployments grow the tables unboundedly (disk bloat, claim/query degradation, VACUUM pressure).
-- The TTL cleanup worker (JdbcForwardingCleanup + ForwardingCleanupScheduler, assembled by
-- AgentBusCleanupAutoConfiguration) deletes terminal rows past a retention horizon.
--
-- The outbox already carries updated_at (V1) — its terminal transitions stamp it. The inbox has
-- only received_at / consumed_at, and no per-transition timestamp, so this migration aligns it:
-- receive() stamps updated_at = now, markConsumed/markRejected/upsertRejected stamp it on the
-- terminal transition. Backfill maps existing CONSUMED rows to consumed_at (their terminal
-- instant) and everything else to received_at — a single CASE WHEN, because a received_at-first
-- backfill would leave the consumed_at branch unmatchable (received_at is NOT NULL).
--
-- DEPLOYMENT COUPLING: updated_at is NOT NULL after this migration, so the OLD
-- JdbcForwardingInbox INSERT (7 columns, no updated_at) violates the constraint immediately.
-- The migration and the inbox JDBC/codec changes MUST ship in the same version. relay and
-- gateway share one database (relay owns Flyway; gateway disables it) — both processes must
-- deploy within the same window.
--
-- The partial cleanup indexes let the batched DELETE (ctid subquery on terminal statuses,
-- ORDER BY updated_at LIMIT n) walk an index instead of a seq scan, and contain only terminal
-- rows so the ix_outbox_claim_due hot path (PENDING/RETRY_SCHEDULED) is untouched.
-- DUPLICATE_SUPPRESSED is listed for completeness: no adapter path ever persists a row in
-- that status (receive's conflict branch leaves the stored row untouched; the status is
-- returned to the caller only), so the bucket matches zero rows in practice.

-- inbox 补 updated_at（与 outbox 对齐；CONSUMED 行回填 consumed_at = 终态到达时间）
ALTER TABLE agent_bus_forwarding_inbox ADD COLUMN IF NOT EXISTS updated_at BIGINT;
UPDATE agent_bus_forwarding_inbox
   SET updated_at = CASE WHEN status = 'CONSUMED' AND consumed_at IS NOT NULL
                         THEN consumed_at
                         ELSE received_at END
 WHERE updated_at IS NULL;
ALTER TABLE agent_bus_forwarding_inbox ALTER COLUMN updated_at SET NOT NULL;

-- 清理用部分索引：让 DELETE 走索引、不全表扫，且不拖慢 claim 热路径
CREATE INDEX IF NOT EXISTS ix_outbox_terminal_cleanup
  ON agent_bus_forwarding_outbox (updated_at)
  WHERE status IN ('ACKED','DLQ','EXPIRED');

CREATE INDEX IF NOT EXISTS ix_inbox_terminal_cleanup
  ON agent_bus_forwarding_inbox (updated_at)
  WHERE status IN ('CONSUMED','REJECTED','DUPLICATE_SUPPRESSED');
