/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * S3 签名节点承重测试（P1 记账面——预注册 v1.1；mutation-RED 面）。
 *
 * <p>锁定：状态转移/死胡同查询/回滚寻址（父链最近 ACTIVE）/贡献记账/
 * beginRun 清零/未知分支 fail-loud。
 *
 * @since 2026-08
 */
class SignatureNodeTest {
    private static LoopForestTrace trace() {
        return new LoopForestTrace(List.of(),
                com.openjiuwen.agents.reactrails.loopforest.observability.LoopForestTrace.TerminalReason.PASSED, 0);
    }

    @Test
    void markBranchTransitionsAndDeadendsFilter() {
        TraceForest f = new TraceForest();
        String root = f.addRoot(trace()).branchId();
        String a = f.addFork(root, 0, trace()).branchId();
        String b = f.addFork(root, 0, trace()).branchId();
        f.markBranch(a, BranchStatus.DEADEND, "combo-maxrows-trio");
        f.markBranch(b, BranchStatus.CONVERGED, null);

        assertThat(f.deadends()).as("死胡同查询只含 DEADEND 态").hasSize(1);
        assertThat(f.deadends().get(0).branchId()).isEqualTo(a);
        assertThat(f.signatureOf(a)).hasValueSatisfying(sig -> {
            assertThat(sig.status()).isEqualTo(BranchStatus.DEADEND);
            assertThat(sig.pruneReason()).as("归因进签名（择优/审计可见）").isEqualTo("combo-maxrows-trio");
        });
        assertThat(f.signatureOf(b))
                .hasValueSatisfying(sig -> assertThat(sig.status()).isEqualTo(BranchStatus.CONVERGED));
    }

    @Test
    void rollbackPlanCarriesWorldFingerprintForP3() {
        // S3-P1.5：世界面恢复载荷（b2-survey §6-4）——目标分支+世界指纹；
        // 未记录指纹=UNKNOWN（P3 视为需全量重建的诚实值）
        TraceForest f = new TraceForest();
        String root = f.addRoot(trace()).branchId();
        String b = f.addFork(root, 0, trace()).branchId();
        f.markBranch(b, BranchStatus.DEADEND, "fp-hit");
        TraceForest.RollbackPlan plan = f.rollbackPlan(b).orElseThrow();
        assertThat(plan.branchId()).isEqualTo(root);
        assertThat(plan.worldFingerprint()).isEqualTo(BranchSignature.UNKNOWN_FINGERPRINT);
        // 记录指纹后 plan 携带真实世界面载荷（P3 恢复+漂移检测的输入）
        f.recordWorldFingerprint(root, "sha-draft-v1");
        assertThat(f.rollbackPlan(b).orElseThrow().worldFingerprint()).isEqualTo("sha-draft-v1");
    }

    @Test
    void rollbackTargetWalksParentChainToNearestActive() {
        TraceForest f = new TraceForest();
        String root = f.addRoot(trace()).branchId();
        String a = f.addFork(root, 0, trace()).branchId();
        String b = f.addFork(a, 0, trace()).branchId();
        // 全链未标记 → b 自身即目标（默认活跃语义）
        assertThat(f.rollbackTarget(b)).as("未标记分支视为 ACTIVE（含自身）").hasValue(b);
        // b 死胡同 → 回滚到父 a
        f.markBranch(b, BranchStatus.DEADEND, "dead");
        assertThat(f.rollbackTarget(b)).as("子分支死胡同回滚到父分叉点").hasValue(a);
        // a 也死胡同 → 回滚到根
        f.markBranch(a, BranchStatus.DEADEND, "dead-too");
        assertThat(f.rollbackTarget(b)).hasValue(root);
        // 根也弃置 → empty（全链无活跃）
        f.markBranch(root, BranchStatus.ROLLED_BACK, null);
        assertThat(f.rollbackTarget(b)).as("全链无 ACTIVE 为 empty（诚实边界）").isEmpty();
    }

    @Test
    void contributionAccumulatesAcrossCalls() {
        TraceForest f = new TraceForest();
        String root = f.addRoot(trace()).branchId();
        f.recordContribution(root, "baseline.file=ok");
        f.recordContribution(root, "margin_days=41");
        assertThat(f.signatureOf(root)).hasValueSatisfying(sig -> {
            assertThat(sig.contributionCount()).isEqualTo(2);
            assertThat(sig.contributions()).containsExactly("baseline.file=ok", "margin_days=41");
            assertThat(sig.status()).as("记账不改状态").isEqualTo(BranchStatus.ACTIVE);
        });
    }

    @Test
    void beginRunClearsSignaturesButKeepsIdSeq() {
        TraceForest f = new TraceForest();
        String root = f.addRoot(trace()).branchId();
        f.markBranch(root, BranchStatus.DEADEND, "x");
        f.beginRun();
        assertThat(f.deadends()).as("跨任务清零签名").isEmpty();
        assertThat(f.signatureOf(root)).isEmpty();
        String next = f.addRoot(trace()).branchId();
        assertThat(next).as("idSeq 保留递增——跨任务 branchId 唯一").isNotEqualTo(root);
    }

    @Test
    void unknownBranchFailsLoud() {
        TraceForest f = new TraceForest();
        assertThatThrownBy(() -> f.markBranch("b-999", BranchStatus.PRUNED, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("b-999");
        assertThatThrownBy(() -> f.recordContribution("b-999", "c")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> f.recordWorldFingerprint("b-999", "fp"))
                .as("指纹写与另两写方法同款 fail-loud（孤儿签名防写入）")
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("b-999");
    }

    @org.junit.jupiter.api.Test
    void signatureWritesAreAtomicUnderConcurrentRmw() throws Exception {
        // 并发回归探针：旧 get→put 实现下 8 线程并发
        // recordContribution 丢 40-85%（视调度——多轮观测区间）、
        // markBranch 与其交错可把 DEADEND 抹回——compute 化后两者必须零丢失
        TraceForest f = new TraceForest();
        String root = f.addRoot(trace()).branchId();
        int writers = 8;
        int iters = 500;
        int marks = 200;
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.List<Exception> errors = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        java.util.concurrent.ThreadFactory factory = r -> {
            Thread t = java.util.concurrent.Executors.defaultThreadFactory().newThread(r);
            t.setDaemon(true);
            t.setUncaughtExceptionHandler((th, e) -> errors.add(new IllegalStateException("uncaught: " + e, e)));
            return t;
        };
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(
                writers + 1, writers + 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(), factory);
        java.util.List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
        for (int w = 0; w < writers; w++) {
            futures.add(pool.submit(() -> safeRun(errors, () -> {
                go.await();
                for (int i = 0; i < iters; i++) {
                    f.recordContribution(root, "act");
                }
            })));
        }
        futures.add(pool.submit(() -> safeRun(errors, () -> {
            go.await();
            for (int i = 0; i < marks; i++) {
                f.markBranch(root, BranchStatus.DEADEND, "storm");
            }
        })));
        go.countDown();
        try {
            for (java.util.concurrent.Future<?> fu : futures) {
                fu.get(30, java.util.concurrent.TimeUnit.SECONDS);
            }
        } catch (java.util.concurrent.TimeoutException e) {
            assertThat(false).as("任务超时=fixture 失真").isTrue();
        } catch (java.util.concurrent.ExecutionException e) {
            errors.add(new IllegalStateException("execution: " + e.getCause(), e));
        } finally {
            pool.shutdownNow();
        }
        assertThat(errors).as("并发签名写零异常").isEmpty();
        assertThat(f.signatureOf(root).orElseThrow().contributionCount())
                .as("贡献零丢失（compute 单键原子）").isEqualTo(writers * iters);
        assertThat(f.signatureOf(root).orElseThrow().status())
                .as("DEADEND 不被并发贡献写抹回").isEqualTo(BranchStatus.DEADEND);
    }

    @org.junit.jupiter.api.Test
    void childrenOfSurvivesConcurrentForks() throws Exception {
        // 迭代期防御承重：synchronizedList 迭代须持 monitor——无防御时并发
        // addFork 与 childrenOf 同跑抛 ConcurrentModificationException
        TraceForest f = new TraceForest();
        String root = f.addRoot(trace()).branchId();
        for (int i = 0; i < 20; i++) {
            f.addFork(root, 0, trace());
        }
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.List<Exception> errors = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        // 显式 ThreadPoolExecutor（daemon 工厂）
        java.util.concurrent.ThreadFactory factory = r -> {
            Thread t = java.util.concurrent.Executors.defaultThreadFactory().newThread(r);
            t.setDaemon(true);
            t.setUncaughtExceptionHandler((th, e) -> errors.add(new IllegalStateException("uncaught: " + e, e)));
            return t;
        };
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(2, 2, 0L,
                java.util.concurrent.TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>(), factory);
        Runnable readerTask = () -> safeRun(errors, () -> {
            go.await();
            for (int i = 0; i < 200; i++) {
                assertThat(f.childrenOf(root).size()).isGreaterThanOrEqualTo(20);
            }
        });
        Runnable writerTask = () -> safeRun(errors, () -> {
            go.await();
            for (int i = 0; i < 50; i++) {
                f.addFork(root, 0, trace());
            }
        });
        java.util.concurrent.Future<?> rf = pool.submit(readerTask);
        java.util.concurrent.Future<?> wf = pool.submit(writerTask);
        go.countDown();
        try {
            rf.get(5, java.util.concurrent.TimeUnit.SECONDS);
            wf.get(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            assertThat(false).as("任务超时=fixture 失真").isTrue();
        } catch (java.util.concurrent.ExecutionException e) {
            errors.add(new IllegalStateException("execution: " + e.getCause(), e));
        } finally {
            pool.shutdownNow();
        }
        assertThat(errors).as("并发读写零异常（CME 已治本）").isEmpty();
        assertThat(f.childrenOf(root).size()).isEqualTo(70);
    }

    private static void safeRun(java.util.List<Exception> errors, ThrowingRunnable body) {
        try {
            body.run();
        } catch (InterruptedException e) {
            errors.add(e);
        }
    }

    /**
     * 可抛受检异常的任务体（测试并发小件）。
     */
    interface ThrowingRunnable {
        /**
         * 执行任务体。
         *
         * @throws InterruptedException 等待被中断时
         */
        void run() throws InterruptedException;
    }
}