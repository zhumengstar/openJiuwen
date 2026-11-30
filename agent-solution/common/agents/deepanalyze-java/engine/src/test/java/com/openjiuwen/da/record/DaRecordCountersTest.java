/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.record;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * DaRecordCounters 单测：维度记账（租户×类×workflow×原因）、窗口合并、
 * 销账取走、事故门单开。
 *
 * @since 0.1.4
 */
public class DaRecordCountersTest {
    /**
     * 同 workflow 多笔丢弃合并进同一窗口（分类×原因分列），不同 workflow
     * 各自成窗；drain 取走即销账（后续丢弃开新窗）。
     */
    @Test
    void windowsMergeByWorkflow_andDrainSettles() {
        DaRecordCounters counters = new DaRecordCounters();
        counters.recordDrop("tenant-a", DaRecordCounters.CLASS_DROPPABLE,
                "wf-1", DaRecordCounters.REASON_ENQUEUE_DROP);
        counters.recordDrop("tenant-a", DaRecordCounters.CLASS_DROPPABLE,
                "wf-1", DaRecordCounters.REASON_ENQUEUE_DROP);
        counters.recordDrop("tenant-a", DaRecordCounters.CLASS_DROPPABLE,
                "wf-1", DaRecordCounters.REASON_WRITE_LOSS);
        counters.recordDrop("tenant-b", DaRecordCounters.CLASS_NON_DROPPABLE,
                "wf-2", DaRecordCounters.REASON_REJECTED);
        // 免丢弃 rejected 面可空 workflow——落 system 桶
        counters.recordDrop("tenant-b", DaRecordCounters.CLASS_NON_DROPPABLE,
                null, DaRecordCounters.REASON_REJECTED);
        assertThat(counters.totalDropped()).isEqualTo(5L);
        List<DaRecordCounters.DropWindow> windows = counters.drainPending();
        assertThat(windows).hasSize(3);
        assertThat(counters.totalDropped()).isZero();
        DaRecordCounters.DropWindow wf1 = windows.stream()
                .filter(w -> "wf-1".equals(w.workflowId())).findFirst().orElseThrow();
        assertThat(wf1.tenantId()).isEqualTo("tenant-a");
        assertThat(wf1.totalCount()).isEqualTo(3L);
        assertThat(wf1.countsSnapshot()).containsEntry("droppable.enqueue_drop", 2L)
                .containsEntry("droppable.write_loss", 1L);
        assertThat(wf1.windowEndMs()).isGreaterThanOrEqualTo(wf1.windowStartMs());
        assertThat(windows.stream().map(DaRecordCounters.DropWindow::workflowId))
                .contains("wf-2", "system");
        // 销账后新丢弃开新窗（不混入已取走窗口）
        counters.recordDrop("tenant-a", DaRecordCounters.CLASS_DROPPABLE,
                "wf-1", DaRecordCounters.REASON_ENQUEUE_DROP);
        assertThat(counters.totalDropped()).isEqualTo(1L);
    }

    /**
     * 事故门：首个开启者得 true（一行 WARN 的守卫），关闭后可再开。
     */
    @Test
    void dropIncidentGate_opensOnceUntilClosed() {
        DaRecordCounters counters = new DaRecordCounters();
        assertThat(counters.tryOpenDropIncident()).isTrue();
        assertThat(counters.tryOpenDropIncident()).isFalse();
        counters.closeDropIncident();
        assertThat(counters.tryOpenDropIncident()).isTrue();
    }
}
