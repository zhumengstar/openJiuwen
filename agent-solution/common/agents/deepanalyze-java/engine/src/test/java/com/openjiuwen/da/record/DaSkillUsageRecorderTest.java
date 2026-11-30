/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.record;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.ownstore.DaAgentSkillStore;
import com.openjiuwen.service.spec.dto.QueryChunk;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * DaSkillUsageRecorder 单测：skill_invoke 命中识别、遥测写入可丢弃通道、
 * 非技能调用不触发。
 *
 * @since 0.1.4
 */
public class DaSkillUsageRecorderTest {
    private CapturingWriter activeWriter;

    /**
     * 关停桩 writer 的后台线程（构造即启——守护线程，测试内显式收口）。
     */
    @AfterEach
    void shutDownWriter() {
        if (activeWriter != null) {
            activeWriter.shutdown(500L);
        }
    }

    /**
     * tool_call 命中 skill_invoke 主工具：提取技能名并入可丢弃通道
     * （tenant×workflow 记账维度随观察上下文固化）。
     */
    @Test
    void skillInvokeChunk_enqueuesDroppableOp() {
        CapturingWriter writer = new CapturingWriter();
        activeWriter = writer;
        DaSkillUsageRecorder recorder = new DaSkillUsageRecorder(
                new NoopSkillStore(), writer, new DaChunkEventMapper(),
                "tenant-a", "wf-1");
        recorder.onChunk(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "tool_call",
                "index", 2,
                "payload", Map.of("tool_name", DaSkillUsageRecorder.SKILL_INVOKE_TOOL,
                        "tool_args", Map.of("skill_name", "调研")))));
        assertThat(writer.droppableOps).hasSize(1);
        assertThat(writer.droppableOps.get(0).tenant()).isEqualTo("tenant-a");
        assertThat(writer.droppableOps.get(0).workflow()).isEqualTo("wf-1");
    }

    /**
     * 真实载荷回归：arguments 键携带 JSON 字符串时仍能提取技能名。
     * 该形态与生产 workflow_logs 记录一致。
     */
    @Test
    void skillInvokeChunk_realPayloadArgumentsString_resolved() {
        CapturingWriter writer = new CapturingWriter();
        activeWriter = writer;
        DaSkillUsageRecorder recorder = new DaSkillUsageRecorder(
                new NoopSkillStore(), writer, new DaChunkEventMapper(),
                "tenant-a", "wf-1");
        recorder.onChunk(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "tool_call",
                "index", 2,
                "payload", Map.of("tool_name", DaSkillUsageRecorder.SKILL_INVOKE_TOOL,
                        "arguments", "{\"skill_name\": \"skl-tel-069\", \"input\": \"x\"}"))));
        assertThat(writer.droppableOps).as("arguments JSON 字符串形态应提取命中").hasSize(1);
    }

    /**
     * 非技能调用（其他工具/非 tool_call chunk/名字解析不到）零触发。
     */
    @Test
    void nonSkillChunks_neverEnqueue() {
        CapturingWriter writer = new CapturingWriter();
        activeWriter = writer;
        DaSkillUsageRecorder recorder = new DaSkillUsageRecorder(
                new NoopSkillStore(), writer, new DaChunkEventMapper(),
                "tenant-a", "wf-1");
        recorder.onChunk(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "llm_output", "index", 1, "payload", "text")));
        recorder.onChunk(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "tool_call", "index", 2,
                "payload", Map.of("tool_name", "kb_search"))));
        recorder.onChunk(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                "type", "tool_call", "index", 3,
                "payload", Map.of("tool_name", DaSkillUsageRecorder.SKILL_INVOKE_TOOL,
                        "tool_args", Map.of("other_arg", "x")))));
        assertThat(writer.droppableOps).isEmpty();
    }

    /**
     * 技能名解析不到时不再静默跳过，而是留下 DEBUG 日志，保证该分支可观测。
     */
    @Test
    void skillInvokeChunk_unresolvableName_leavesDebugTrace() {
        CapturingWriter writer = new CapturingWriter();
        activeWriter = writer;
        DaSkillUsageRecorder recorder = new DaSkillUsageRecorder(
                new NoopSkillStore(), writer, new DaChunkEventMapper(),
                "tenant-a", "wf-1");
        Logger logger = recorderLogger();
        Level priorLevel = logger.getLevel();
        ListAppender<ILoggingEvent> traces = new ListAppender<>();
        traces.start();
        logger.addAppender(traces);
        logger.setLevel(Level.DEBUG);
        try {
            recorder.onChunk(new QueryChunk(QueryChunk.TYPE_CHUNK, Map.of(
                    "type", "tool_call", "index", 3,
                    "payload", Map.of("tool_name", DaSkillUsageRecorder.SKILL_INVOKE_TOOL,
                            "arguments", "{\"input\": \"x\"}"))));
            assertThat(writer.droppableOps).isEmpty();
            boolean skipTraced = false;
            for (ILoggingEvent event : traces.list) {
                if (event.getFormattedMessage().contains("skill name not resolvable")) {
                    skipTraced = true;
                    break;
                }
            }
            assertThat(skipTraced).as("技能名解析不到须留 DEBUG 痕").isTrue();
        } finally {
            logger.detachAppender(traces);
            traces.stop();
            logger.setLevel(priorLevel);
        }
    }

    private static Logger recorderLogger() {
        if (LoggerFactory.getLogger(DaSkillUsageRecorder.class) instanceof Logger logback) {
            return logback;
        }
        throw new AssertionError("logback classic logger expected for DaSkillUsageRecorder");
    }

    /**
     * 采集桩（writer 免启线程——只记可丢弃 op 的维度）。
     */
    private static final class CapturingWriter extends DaExecutionRecordWriter {
        private final List<Captured> droppableOps = new CopyOnWriteArrayList<>();

        private CapturingWriter() {
            super(new NoopLogRepo(), new DaRecordCounters(),
                    new DaExecutionRecordWriter.Limits(100, 10, 1, 50));
        }

        private record Captured(String tenant, String workflow) {
        }

        @Override
        public void enqueueDroppableOp(final NonDroppableOp op, final String tenantId,
                final String workflowId) {
            droppableOps.add(new Captured(tenantId, workflowId));
        }
    }

    /**
     * 空转日志仓储（构造需要——本测试不落库）。
     */
    private static final class NoopLogRepo extends com.openjiuwen.da.ownstore.DaWorkflowLogRepo {
        private NoopLogRepo() {
            super(new org.springframework.jdbc.datasource.DriverManagerDataSource());
        }
    }

    /**
     * 空转技能仓储（遥测 op 不执行）。
     */
    private static final class NoopSkillStore extends DaAgentSkillStore {
        private NoopSkillStore() {
            super(new org.springframework.jdbc.datasource.DriverManagerDataSource());
        }
    }
}
