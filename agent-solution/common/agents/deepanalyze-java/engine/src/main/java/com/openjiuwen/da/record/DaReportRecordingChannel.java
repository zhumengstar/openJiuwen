/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.record;

import com.openjiuwen.da.ownstore.DaReportRepo;
import com.openjiuwen.da.tools.env.PushContentRequest;
import com.openjiuwen.da.tools.env.PushFileRequest;
import com.openjiuwen.da.tools.env.PushResult;
import com.openjiuwen.da.tools.env.PushedHistory;
import com.openjiuwen.da.tools.env.SessionOutputChannel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 报告产出落库通道（FEAT-069 §3.4）——装饰既有
 * {@link com.openjiuwen.da.push.DaSessionOutputChannel}：推送成功且未被
 * 去重拒绝时落 reports（＋可选 references）；去重拒绝不落库；落库失败只
 * 记 ERROR（推送语义优先，调用方无感）。
 *
 * <p>message_id 以推送产物标识落（TS 列 NOT NULL）；tenant_id 按任务
 * 上下文落键（落键错误会导致 DA 侧 RLS 查询不可见）。</p>
 *
 * @since 0.1.4
 */
public class DaReportRecordingChannel implements SessionOutputChannel {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaReportRecordingChannel.class);

    private final SessionOutputChannel delegate;

    private final DaReportRepo reportRepo;

    private final com.openjiuwen.da.record.DaExecutionRecordWriter writer;

    private final java.util.function.Supplier<String> sessionIdSupplier;

    private final java.util.function.Supplier<String> tenantSupplier;

    /**
     * 构造装饰通道（会话/租户＝请求携带值优先、supplier 回落——单例通道
     * 服务多会话；#446 池线程上请求携带是唯一可靠来源）。
     *
     * @param delegate 被装饰的内层通道（去重/历史/链接语义载体）
     * @param reportRepo 报告仓储
     * @param writer 记录写者（落库经免丢弃通道——执行线程零同步 DB）
     * @param sessionIdSupplier 会话 id 回落解析（请求未携带时）
     * @param tenantSupplier 租户回落解析（请求未携带时）
     */
    public DaReportRecordingChannel(final SessionOutputChannel delegate,
            final DaReportRepo reportRepo,
            final com.openjiuwen.da.record.DaExecutionRecordWriter writer,
            final java.util.function.Supplier<String> sessionIdSupplier,
            final java.util.function.Supplier<String> tenantSupplier) {
        this.delegate = delegate;
        this.reportRepo = reportRepo;
        this.writer = writer;
        this.sessionIdSupplier = sessionIdSupplier;
        this.tenantSupplier = tenantSupplier;
    }

    /**
     * 推送内容并在成功态落库（去重/失败不落）。
     *
     * @param request 推送请求
     * @return 内层结果原样返回
     */
    @Override
    public PushResult pushContent(final PushContentRequest request) {
        PushResult result = delegate.pushContent(request);
        if (result.error().isEmpty()) {
            record(request, result);
        }
        return result;
    }

    /**
     * 推送文件（文件推送不落 reports——报告产物面为 push_content 通道）。
     *
     * @param request 推送请求
     * @return 内层结果
     */
    @Override
    public PushResult pushFile(final PushFileRequest request) {
        return delegate.pushFile(request);
    }

    private static java.util.Optional<String> entitiesJson(final String filePath) {
        if (filePath == null || filePath.isBlank()) {
            return java.util.Optional.empty();
        }
        try {
            return java.util.Optional.of(new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(java.util.Map.of("filePath",
                            com.openjiuwen.da.record.DaChunkEventMapper.sanitize(filePath).orElse(null))));
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            return java.util.Optional.empty();
        }
    }

    /**
     * 历史查询透传（查询面无落库语义）。
     *
     * @param limit 条数上限
     * @return 内层结果
     */
    @Override
    public PushedHistory listPushed(final int limit) {
        return delegate.listPushed(limit);
    }

    private void record(final PushContentRequest request, final PushResult result) {
        boolean pushed = result.fields().get("pushed") instanceof Boolean flag && flag;
        if (!pushed) {
            return;
        }
        // #446：工具体可能被核心跳到池线程执行，ThreadLocal 在池线程不可见——
        // 优先取请求携带值（rail 保留键注入），空才回落 supplier
        String sessionId = resolveContext(request.sessionId(), sessionIdSupplier);
        String tenantId = resolveContext(request.tenantId(), tenantSupplier);
        // filePath 长文路径：内容不落库（声明限制——正文经推送文件面承载），
        // entities 记 filePath 供回溯
        String content = com.openjiuwen.da.record.DaChunkEventMapper.sanitize(
                request.data() != null ? request.data() : "").orElse(null);
        String entities = entitiesJson(request.filePath()).orElse(null);
        String messageId = String.valueOf(result.fields().getOrDefault("timestamp",
                System.currentTimeMillis()));
        String safeTitle = com.openjiuwen.da.record.DaChunkEventMapper.sanitize(request.title())
                .orElse(null);
        String reportId = java.util.UUID.randomUUID().toString();
        writer.enqueueNonDroppable(() -> reportRepo.insertWithReferences(
                new DaReportRepo.ReportRecord(reportId, sessionId, messageId, safeTitle,
                        content, content, entities, tenantId),
                DaReportReferencesMapper.map(request.references())),
                tenantId, null);
        LOGGER.info("report recorded: session={} title={}", sessionId, safeTitle);
    }

    /**
     * 解析推送上下文（请求携带值优先——#446 池线程上 ThreadLocal 不可见；
     * 携带值为空时回落 supplier，覆盖非工具发起的直推调用方）。
     *
     * @param carried 请求携带值（rail 保留键注入；可空）
     * @param fallback 推送时动态解析（调用线程上下文）
     * @return 非空解析值
     */
    private static String resolveContext(final String carried,
            final java.util.function.Supplier<String> fallback) {
        if (carried != null && !carried.isBlank()) {
            return carried;
        }
        return fallback.get();
    }
}
