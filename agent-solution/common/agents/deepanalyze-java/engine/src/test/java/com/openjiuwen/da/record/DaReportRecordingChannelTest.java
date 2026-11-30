/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.record;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.ownstore.DaReportRepo;
import com.openjiuwen.da.tools.env.PushContentRequest;
import com.openjiuwen.da.tools.env.PushFileRequest;
import com.openjiuwen.da.tools.env.PushResult;
import com.openjiuwen.da.tools.env.PushedHistory;
import com.openjiuwen.da.tools.env.SessionOutputChannel;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * DaReportRecordingChannel 单测：落库时机（推送成功且未被
 * 去重拒绝才入免丢弃队列）、去重拒绝不落库、references 扩展字段透传、
 * 文件推送不落库、请求携带上下文优先。
 *
 * @since 0.1.4
 */
public class DaReportRecordingChannelTest {
    private static final String TENANT = "tenant-a";

    private CapturingWriter writer;

    /**
     * 关停桩 writer 后台线程。
     */
    @AfterEach
    void shutDownWriter() {
        if (writer != null) {
            writer.shutdown(500L);
        }
    }

    /**
     * 推送成功（pushed=true）→ 报告落库入免丢弃队列，tenant 取请求携带值
     * （池线程上的 supplier 不可靠，因此优先使用请求携带值）。
     */
    @Test
    void pushedContent_enqueuesReportWithCarriedTenant() {
        writer = new CapturingWriter();
        DaReportRecordingChannel channel = new DaReportRecordingChannel(
                okChannel(), noopReportRepo(), writer,
                () -> "supplier-session", () -> "supplier-tenant");
        channel.pushContent(new PushContentRequest("text", "标题", "内容", null,
                null, false, null, "sess-9", TENANT));
        assertThat(writer.ops).hasSize(1);
        assertThat(writer.ops.get(0).tenant()).isEqualTo(TENANT);
        assertThat(writer.ops.get(0).workflow()).isNull();
    }

    /**
     * 去重拒绝（pushed=false）与错误态不落库；文件推送不落库（报告产物面
     * 为 push_content 通道）。
     */
    @Test
    void duplicateOrFilePush_neverEnqueues() {
        writer = new CapturingWriter();
        DaReportRecordingChannel channel = new DaReportRecordingChannel(
                dedupChannel(), noopReportRepo(), writer,
                () -> "sess-9", () -> TENANT);
        channel.pushContent(new PushContentRequest("text", "t1", "same", null,
                null, false, null, "sess-9", TENANT));
        channel.pushContent(new PushContentRequest("text", "t2", "same", null,
                null, false, null, "sess-9", TENANT));
        channel.pushFile(new PushFileRequest("a.txt", "f", null, false, "sess-9", TENANT));
        assertThat(writer.ops).isEmpty();
    }

    /**
     * 请求未携带上下文（null）→ 回落 supplier（非工具发起的直推调用方）。
     */
    @Test
    void missingCarriedContext_fallsBackToSupplier() {
        writer = new CapturingWriter();
        DaReportRecordingChannel channel = new DaReportRecordingChannel(
                okChannel(), noopReportRepo(), writer,
                () -> "sess-fallback", () -> "tenant-fallback");
        channel.pushContent(new PushContentRequest("text", "标题", "内容", null,
                null, false, null, null, null));
        assertThat(writer.ops).hasSize(1);
        assertThat(writer.ops.get(0).tenant()).isEqualTo("tenant-fallback");
    }

    /**
     * references 扩展字段透传：推送成功后 op 执行 → references 到达
     * reportRepo.insertWithReferences，验证可选扩展字段落库。
     *
     * @throws Exception op 执行失败
     */
    @Test
    void referencesField_transferredToReportRepo() throws Exception {
        writer = new CapturingWriter();
        CapturingReportRepo repo = new CapturingReportRepo();
        DaReportRecordingChannel channel = new DaReportRecordingChannel(
                okChannel(), repo, writer, () -> "sess-9", () -> TENANT);
        channel.pushContent(new PushContentRequest("text", "标题", "内容", null,
                null, false, List.of(new com.openjiuwen.da.tools.env.PushReference(
                        "doc-1", "page-1", "引用", "paragraph", "片段", null)),
                "sess-9", TENANT));
        assertThat(writer.ops).hasSize(1);
        writer.rawOps.get(0).execute();
        assertThat(repo.references).hasSize(1);
        assertThat(repo.references.get(0).docId()).isEqualTo("doc-1");
    }

    /**
     * 错误态不落库（推送失败优先——落库只在成功态）。
     */
    @Test
    void errorPush_neverEnqueues() {
        writer = new CapturingWriter();
        DaReportRecordingChannel channel = new DaReportRecordingChannel(
                new StubChannel(PushResult.error("push failed")), noopReportRepo(),
                writer, () -> "sess-9", () -> TENANT);
        channel.pushContent(new PushContentRequest("text", "标题", "内容", null,
                null, false, null, "sess-9", TENANT));
        assertThat(writer.ops).isEmpty();
    }

    private static SessionOutputChannel okChannel() {
        return new StubChannel(PushResult.ok(Map.of("pushed", Boolean.TRUE, "timestamp", 1L)));
    }

    private static SessionOutputChannel dedupChannel() {
        return new StubChannel(PushResult.ok(Map.of("pushed", Boolean.FALSE, "timestamp", 1L)));
    }

    private static DaReportRepo noopReportRepo() {
        return new DaReportRepo(new org.springframework.jdbc.datasource.DriverManagerDataSource());
    }

    /**
     * 报告仓储桩（insertWithReferences 入参采集）。
     */
    private static final class CapturingReportRepo extends DaReportRepo {
        private final List<ReportReferenceRecord> references = new CopyOnWriteArrayList<>();

        private CapturingReportRepo() {
            super(new org.springframework.jdbc.datasource.DriverManagerDataSource());
        }

        @Override
        public void insertWithReferences(final ReportRecord report,
                final List<ReportReferenceRecord> references) {
            this.references.addAll(references);
        }
    }

    /**
     * 内层通道桩（固定结果）。
     */
    private record StubChannel(PushResult contentResult) implements SessionOutputChannel {
        @Override
        public PushResult pushContent(final PushContentRequest request) {
            return contentResult;
        }

        @Override
        public PushResult pushFile(final PushFileRequest request) {
            return contentResult;
        }

        @Override
        public PushedHistory listPushed(final int limit) {
            return new PushedHistory(0, List.of());
        }
    }

    /**
     * 采集桩（只记免丢弃 op 维度，不启真实落库）。
     */
    private static final class CapturingWriter extends DaExecutionRecordWriter {
        private final List<Captured> ops = new CopyOnWriteArrayList<>();

        private final List<NonDroppableOp> rawOps = new CopyOnWriteArrayList<>();

        private CapturingWriter() {
            super(new NoopLogRepo(), new DaRecordCounters(),
                    new DaExecutionRecordWriter.Limits(100, 10, 1, 50));
        }

        private record Captured(String tenant, String workflow) {
        }

        @Override
        public void enqueueNonDroppable(final NonDroppableOp op, final String tenantId,
                final String workflowId) {
            ops.add(new Captured(tenantId, workflowId));
            rawOps.add(op);
        }
    }

    /**
     * 空转日志仓储（writer 构造需要）。
     */
    private static final class NoopLogRepo extends com.openjiuwen.da.ownstore.DaWorkflowLogRepo {
        private NoopLogRepo() {
            super(new org.springframework.jdbc.datasource.DriverManagerDataSource());
        }
    }
}
