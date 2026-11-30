/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.record;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 记录写降级计量（FEAT-069 设计变更 v3 落地）——按租户×类×workflow×原因
 * 记账（#404 立法：进程级全局计数是反模式——单租户故障不得隐藏在聚合里；
 * 证据与损失作用域同维：展示面按 workflow×turn 配对，丢失证据必须落在
 * workflow 维）。入队丢弃与写失败丢失分列（L2 §3.2）。
 *
 * <p>条目生命周期＝损失的可见性窗口（自记账原则的推论）：丢弃记录按
 * workflow 聚成窗口（首末丢弃时刻＋分类计数），恢复补 drop_marker 时经
 * {@link #drainPending()} 整体销账——键空间上界＝发生过丢弃且尚未补记的
 * workflow 数，长期运行不增长。记账与销账经 ConcurrentHashMap 每键原子
 * （compute 与 drain 的逐键移除互斥）——迟到计数不会落进已销账死窗口。</p>
 *
 * <p>CAS 事故门保证一次事故一行 WARN（多生产者并发降级时不产生日志
 * 风暴；持续饱和时每个补记周期重开一次——按事故语义，每轮突发一行）。
 * system 桶（无 workflow 维的损失，如报告面）窗口租户取首笔归属——
 * 多租户合并面仅作粗归因（不参与 marker，细粒度在各笔 ERROR/WARN 里）。
 * 计数面归属宿主实例（随写机制 bean 生命周期），本类不提供静态面。</p>
 *
 * @since 0.1.4
 */
public class DaRecordCounters {
    /**
     * 事件类：可丢弃（workflow_logs 增量行、skill_usage 遥测 upsert）。
     */
    public static final String CLASS_DROPPABLE = "droppable";

    /**
     * 事件类：免丢弃（终态/会话记忆/报告）。
     */
    public static final String CLASS_NON_DROPPABLE = "non_droppable";

    /**
     * 丢失原因：入队丢弃（队列满淘汰/降级期快速丢弃）。
     */
    public static final String REASON_ENQUEUE_DROP = "enqueue_drop";

    /**
     * 丢失原因：写失败丢失（批次放弃/隔离/崩溃/关停超时未排空）。
     */
    public static final String REASON_WRITE_LOSS = "write_loss";

    /**
     * 丢失原因：免丢弃类内限量拒绝（L2 §7.3——类内上界击穿）。
     */
    public static final String REASON_REJECTED = "rejected";

    /**
     * 无 workflow 维损失（报告面等）的归一桶名（只计不发 marker——单源：
     * 记账归一点与 writer 的断路判定共用）。
     */
    public static final String SYSTEM_WORKFLOW = "system";

    private final ConcurrentHashMap<String, DropWindow> pendingByWorkflow = new ConcurrentHashMap<>();

    private final AtomicBoolean dropIncidentOpen = new AtomicBoolean(false);

    /**
     * 构造计量（无参——键空间按需增长，销账即收缩）。
     */
    public DaRecordCounters() {
    }

    /**
     * 单 workflow 的丢失窗口（首末时刻＋分类×原因计数）。
     *
     * <p>记账经外层 map 的每键原子承载（compute 内调用 {@link #record}），
     * 窗口内锁仅供 drain 侧快照读取与记账合并不交错；窗口一旦被 drain
     * 取走即脱离本类，不再接受记账（后续丢弃开新窗口）。</p>
     */
    public static final class DropWindow {
        private final String workflowId;

        private final String tenantId;

        private final Map<String, Long> counts = new java.util.LinkedHashMap<>();

        private long windowStartMs;

        private long windowEndMs;

        private DropWindow(final String workflowId, final String tenantId) {
            this.workflowId = workflowId;
            this.tenantId = tenantId;
        }

        /**
         * 读取所属 workflow。
         *
         * @return workflow id
         */
        public String workflowId() {
            return workflowId;
        }

        /**
         * 读取租户（system 桶为首笔归属——粗归因）。
         *
         * @return 租户 id
         */
        public String tenantId() {
            return tenantId;
        }

        /**
         * 读取窗口起点（首笔丢弃时刻，epoch 毫秒）。
         *
         * @return 起点毫秒
         */
        public long windowStartMs() {
            return windowStartMs;
        }

        /**
         * 读取窗口终点（末笔丢弃时刻，epoch 毫秒）。
         *
         * @return 终点毫秒
         */
        public long windowEndMs() {
            return windowEndMs;
        }

        /**
         * 读取分类×原因计数快照（marker content 原料）。
         *
         * @return 键为「类.原因」的计数快照
         */
        public Map<String, Long> countsSnapshot() {
            synchronized (this) {
                return Map.copyOf(counts);
            }
        }

        /**
         * 读取窗口计数总和。
         *
         * @return 全部原因计数和
         */
        public long totalCount() {
            synchronized (this) {
                return counts.values().stream().mapToLong(Long::longValue).sum();
            }
        }

        /**
         * 合并另一窗口（emission 积压跨轮叠加——计数累加、窗口外扩）。
         *
         * @param later 被并入的窗口（时间轴不早于本窗口）
         * @return 本窗口（合并载体）
         */
        DropWindow mergeInto(final DropWindow later) {
            synchronized (this) {
                windowStartMs = Math.min(windowStartMs, later.windowStartMs);
                windowEndMs = Math.max(windowEndMs, later.windowEndMs);
                for (Map.Entry<String, Long> entry : later.countsSnapshot().entrySet()) {
                    counts.merge(entry.getKey(), entry.getValue(), Long::sum);
                }
            }
            return this;
        }

        private void record(final String eventClass, final String reason) {
            long now = System.currentTimeMillis();
            synchronized (this) {
                if (windowStartMs == 0L) {
                    windowStartMs = now;
                }
                windowEndMs = now;
                counts.merge(eventClass + "." + reason, 1L, Long::sum);
            }
        }
    }

    /**
     * 记一笔丢弃（打开或续上该 workflow 的丢失窗口）。经 map 每键原子
     * （compute）承载——与 drainPending 的逐键移除互斥，迟到计数不会
     * 合并进已销账窗口。
     *
     * @param tenantId 租户
     * @param eventClass 事件类
     * @param workflowId 所属 workflow（免丢弃的 rejected 面可空——落 system 桶）
     * @param reason 丢失原因
     */
    public void recordDrop(final String tenantId, final String eventClass,
            final String workflowId, final String reason) {
        String workflow = workflowId == null || workflowId.isBlank()
                ? SYSTEM_WORKFLOW : workflowId;
        String tenant = tenantId == null || tenantId.isBlank()
                ? SYSTEM_WORKFLOW : tenantId;
        pendingByWorkflow.compute(workflow, (key, existing) -> {
            DropWindow window = existing == null ? new DropWindow(key, tenant) : existing;
            window.record(eventClass, reason);
            return window;
        });
    }

    /**
     * 丢弃事故门：首个观察到满载的生产者开启（一行 WARN 的守卫），恢复路径
     * 关闭以备下次事故。
     *
     * @return 本次调用是否为事故开启者（true 则调用方出 WARN）
     */
    public boolean tryOpenDropIncident() {
        return dropIncidentOpen.compareAndSet(false, true);
    }

    /**
     * 关闭丢弃事故门（恢复时调用——下一次满载重新开事故）。
     */
    public void closeDropIncident() {
        dropIncidentOpen.set(false);
    }

    /**
     * 取走全部待销账窗口（drop_marker 补记的原料——取走即销账）。
     *
     * @return 待补记窗口列表（调用方负责落 marker）
     */
    public List<DropWindow> drainPending() {
        List<DropWindow> drained = new ArrayList<>(pendingByWorkflow.size());
        pendingByWorkflow.entrySet().removeIf(entry -> {
            drained.add(entry.getValue());
            return true;
        });
        return drained;
    }

    /**
     * 累计丢弃总数（测试与观测面）。
     *
     * @return 全部窗口计数和
     */
    public long totalDropped() {
        return pendingByWorkflow.values().stream().mapToLong(DropWindow::totalCount).sum();
    }
}
