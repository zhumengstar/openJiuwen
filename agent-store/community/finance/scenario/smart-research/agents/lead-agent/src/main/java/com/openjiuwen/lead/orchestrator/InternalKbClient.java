/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import com.openjiuwen.framework.retrieval.NoopRagClient;
import com.openjiuwen.framework.retrieval.RagClient;
import com.openjiuwen.framework.retrieval.RagClientFactory;
import com.openjiuwen.lead.admin.crypto.AesUtil;
import com.openjiuwen.lead.admin.knowledge.KnowledgeBaseEntity;
import com.openjiuwen.lead.admin.knowledge.KnowledgeBaseRepository;
import com.openjiuwen.lead.admin.knowledge.RagConnectionEntity;
import com.openjiuwen.lead.admin.knowledge.RagConnectionRepository;
import com.openjiuwen.lead.user.UserKnowledgeBaseEntity;
import com.openjiuwen.lead.user.UserKnowledgeBaseRepository;
import com.openjiuwen.mvp.KbClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 进程内知识库检索客户端 —— 桥接 standalone-mvp 的 {@link KbClient}，直连 lead-agent 持有的
 * {@link RagClient}（FastGptRagClient 等），无需 JWT token。
 * 
 * <p>背景：standalone-mvp 原有 {@code RemoteKbClient} 经 HTTP 调 lead-agent 检索端点，需 JWT；
 * 但在 internal://example.internal/ 桥接里 lead-agent 自己就在跑报告引擎，没有可用的 Agent JWT。
 * 好在 standalone-mvp 是 lead-agent 的依赖 jar（同 JVM），可直接复用 KnowledgeRetrieveController
 * 解析 knowledge_base → rag_connection → RagClientFactory 的同一套逻辑，省掉 HTTP 往返和鉴权。
 * 
 * <p>按 kb 名查 knowledge_base 表拿 ragConnectionId/externalKbId → 查 rag_connection 解密 apiKey →
 * RagClientFactory.create(provider, apiBase, apiKey) 持有 RagClient。KB 未注册/连接缺失时退化为
 * NoopRagClient（retrieve 返回空），由上层"检索空短路"统一处理（拒绝开始写作）。
 * 
 * <p>支持两种来源：公共 KB（knowledge_base 表）+ 用户 KB（user_knowledge_base 表）。
 *
 * @since v1.0.0
 */
public class InternalKbClient implements KbClient {
    private static final Logger log = LoggerFactory.getLogger(InternalKbClient.class);
    private static final int ERROR_THRESHOLD = 3;

    private final String kbName;
    private final KnowledgeBaseRepository kbRepo;
    private final AesUtil aes;
    private final RagConnectionRepository ragConnRepo;
    private final UserKnowledgeBaseRepository userKbRepo;

    /** 用户 KB Entity（非 null 表示从 user_knowledge_base 创建）。 */
    private final UserKnowledgeBaseEntity userKbEntity;

    /** 懒解析出的 RagClient（NoopRagClient 兜底，永不为 null）。 */
    private volatile RagClient ragClient;

    /** 外部 RAG 知识库 ID（fastgpt datasetId 等）。 */
    private volatile String externalKbId;

    /** 是否已尝试解析过配置（避免每次 retrieve 都查库）。 */
    private volatile boolean isResolved;

    /** 连续失败次数（HTTP/IO 异常） */
    private volatile int consecutiveErrors = 0;
    private volatile String lastError = "";

    InternalKbClient(String kbName, KnowledgeBaseRepository kbRepo, AesUtil aes,
                     RagConnectionRepository ragConnRepo) {
        this.kbName = kbName;
        this.kbRepo = kbRepo;
        this.aes = aes;
        this.ragConnRepo = ragConnRepo;
        this.userKbRepo = null;
        this.userKbEntity = null;
        // Noop 兜底，retrieve 前会 ensureResolved
        this.ragClient = new NoopRagClient();
    }

    /**
     * 从 UserKnowledgeBaseEntity 创建（用户 KB）。 
     *
     * @param userKbEntity 用户知识库实体。
     * @param aes 参数 aes。
     * @param ragConnRepo RAG连接仓库。
     */
    InternalKbClient(UserKnowledgeBaseEntity userKbEntity, AesUtil aes,
                     RagConnectionRepository ragConnRepo) {
        this.kbName = "user:" + userKbEntity.getName();
        this.kbRepo = null;
        this.aes = aes;
        this.ragConnRepo = ragConnRepo;
        this.userKbRepo = null;
        this.userKbEntity = userKbEntity;
        this.ragClient = new NoopRagClient();
    }

    /**
     * 懒解析知识库 → RagClient。失败/未注册保持 NoopRagClient（retrieve 返回空 → 触发空短路）。 
     */
    private synchronized void ensureResolved() {
        if (isResolved) {
            return;
        }
        isResolved = true;
        try {
            // 用户 KB：直接从 Entity 取配置
            if (userKbEntity != null) {
                resolveFromUserKbEntity();
                return;
            }
            // 公共 KB：按名查 knowledge_base 表
            KnowledgeBaseEntity kb = kbRepo.findAll().stream()
                    .filter(k -> kbName.equals(k.getName()))
                    .findFirst().orElse(null);
            if (kb == null) {
                lastError = "knowledge base not found: " + kbName;
                log.warn("InternalKbClient: knowledge base '{}' not registered → Noop", kbName);
                return;
            }
            resolveFromKbEntity(kb);
        } catch (org.springframework.dao.DataAccessException | IllegalArgumentException e) {
            // 边界兜底：JPA 查库失败或 RAG 连接配置非法；失败退化为 Noop
            lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            log.warn("InternalKbClient: resolve kb '{}' failed → Noop: {}", kbName, e.getMessage());
        }
    }

    private void resolveFromUserKbEntity() {
        String connId = userKbEntity.getRagConnectionId();
        if (connId == null || connId.isBlank()) {
            lastError = "user kb has no ragConnectionId: " + kbName;
            log.warn("InternalKbClient: '{}' ragConnectionId blank → Noop", kbName);
            return;
        }
        RagConnectionEntity conn = ragConnRepo.findById(connId).orElse(null);
        if (conn == null) {
            lastError = "rag_connection not found: " + connId;
            log.warn("InternalKbClient: '{}' ragConnectionId={} not in rag_connection → Noop", kbName, connId);
            return;
        }
        String apiKey = aes.decrypt(conn.getApiKey());
        this.ragClient = RagClientFactory.create(conn.getProvider(), conn.getApiBase(), apiKey);
        this.externalKbId = userKbEntity.getExternalKbId();
        log.info("InternalKbClient: resolved user kb '{}' → provider={}, externalKbId={}",
                kbName, conn.getProvider(), externalKbId);
    }

    private void resolveFromKbEntity(KnowledgeBaseEntity kb) {
        String connId = kb.getRagConnectionId();
        if (connId == null || connId.isBlank()) {
            lastError = "kb has no ragConnectionId: " + kbName;
            log.warn("InternalKbClient: '{}' ragConnectionId blank → Noop", kbName);
            return;
        }
        RagConnectionEntity conn = ragConnRepo.findById(connId).orElse(null);
        if (conn == null) {
            lastError = "rag_connection not found: " + connId;
            log.warn("InternalKbClient: '{}' ragConnectionId={} not in rag_connection → Noop", kbName, connId);
            return;
        }
        String apiKey = aes.decrypt(conn.getApiKey());
        this.ragClient = RagClientFactory.create(conn.getProvider(), conn.getApiBase(), apiKey);
        this.externalKbId = kb.getExternalKbId();
        log.info("InternalKbClient: resolved kb '{}' → provider={}, externalKbId={}",
                kbName, conn.getProvider(), externalKbId);
    }

    @Override
    public List<KbResult> retrieve(String query, int topK) {
        ensureResolved();
        try {
            List<RagClient.RagRetrievalResult> results = ragClient.retrieve(externalKbId, query, topK);
            List<KbResult> mapped = new ArrayList<>();
            for (RagClient.RagRetrievalResult r : results) {
                String sourceName = "";
                String chunkId = "";
                if (r.metadata != null) {
                    Object sn = r.metadata.get("sourceName");
                    if (sn instanceof String s) {
                        sourceName = s;
                    }
                    // chunk 级溯源 id（FastGPT dataId 等），kb cid 标注/落库的数据源头
                    Object id = r.metadata.get("id");
                    if (id instanceof String s) {
                        chunkId = s;
                    }
                }
                mapped.add(new KbResult(r.text, r.score, sourceName, chunkId));
            }
            consecutiveErrors = 0;
            lastError = "";
            return mapped;
        } catch (IllegalStateException e) {
            // 边界兜底：外部 RAG 客户端检索失败（实现侧包装为 IllegalStateException）；失败累计并降级空结果
            consecutiveErrors++;
            lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            log.warn("InternalKbClient: retrieve '{}' failed (consecutive={}): {}",
                    query, consecutiveErrors, e.getMessage());
            return List.of();
        }
    }

    @Override
    public boolean isAvailable() {
        return consecutiveErrors < ERROR_THRESHOLD;
    }

    @Override
    public String getLastError() {
        return lastError;
    }

    @Override
    public String fetchSectionText(String sectionId, int topK) {
        int fetchTopK = Math.max(topK, 50);
        List<KbResult> results = retrieve(sectionId, fetchTopK);
        if (results.isEmpty()) {
            return "*无检索结果*";
        }

        List<KbResult> deduped = deduplicate(results);
        StringBuilder sb = new StringBuilder();
        sb.append("【章节全文：").append(sectionId).append("（共 ").append(deduped.size()).append(" 条片段）】\n\n");
        for (int i = 0; i < deduped.size(); i++) {
            KbResult r = deduped.get(i);
            sb.append("【片段").append(i + 1).append("】");
            sb.append(KbClient.sourceAnnotation(r));
            sb.append("\n").append(r.text()).append("\n\n");
        }
        return sb.toString();
    }

    /**
     * 去重：前 100 字相同的片段只保留分数最高的（与 RemoteKbClient 同策略）。 
     *
     * @param results 结果列表。
     * @return 返回处理结果。
     */
    private List<KbResult> deduplicate(List<KbResult> results) {
        results.sort((a, b) -> Double.compare(b.score(), a.score()));
        List<KbResult> deduped = new ArrayList<>();
        for (KbResult r : results) {
            String prefix = r.text().length() > 100 ? r.text().substring(0, 100) : r.text();
            boolean isDup = false;
            for (KbResult existing : deduped) {
                String existingPrefix = existing.text().length() > 100
                        ? existing.text().substring(0, 100) : existing.text();
                if (prefix.equals(existingPrefix)) {
                    isDup = true;
                    break;
                }
            }
            if (!isDup) {
                deduped.add(r);
            }
        }
        return deduped;
    }

    /**
     * 工厂：按 kb 名创建 InternalKbClient。kb 名空白返回 {@link Optional#empty()}（退回无 KB 模式）。
     * 支持 "user:" 前缀的用户 KB。
     */
    @Component
    public static class Factory {
        private final KnowledgeBaseRepository kbRepo;
        private final AesUtil aes;
        private final RagConnectionRepository ragConnRepo;
        private final UserKnowledgeBaseRepository userKbRepo;

        public Factory(KnowledgeBaseRepository kbRepo, AesUtil aes,
                       RagConnectionRepository ragConnRepo,
                       UserKnowledgeBaseRepository userKbRepo) {
            this.kbRepo = kbRepo;
            this.aes = aes;
            this.ragConnRepo = ragConnRepo;
            this.userKbRepo = userKbRepo;
        }

        /**
         * 创建。
         *
         * @param kbName 知识库名称。
         * @return 返回创建的结果。
         */
        public Optional<KbClient> create(String kbName) {
            if (kbName == null || kbName.isBlank()) {
                return Optional.empty();
            }
            // 用户 KB：user: 前缀
            if (kbName.startsWith("user:")) {
                String realName = kbName.substring(5);
                UserKnowledgeBaseEntity userKb = userKbRepo.findByNameAndStatus(realName, "active");
                if (userKb != null) {
                    return Optional.of(new InternalKbClient(userKb, aes, ragConnRepo));
                }
                return Optional.empty();
            }
            // 公共 KB
            return Optional.of(new InternalKbClient(kbName, kbRepo, aes, ragConnRepo));
        }

        /**
         * 按 KB 名列表创建 MultiKbClient（聚合检索）。
         * 空列表返回 {@link Optional#empty()}（退回无 KB 模式）。
         *
         * @param kbNames 知识库名称列表。
         * @return 返回处理结果。
         */
        public Optional<KbClient> createMulti(List<String> kbNames) {
            if (kbNames == null || kbNames.isEmpty()) {
                return Optional.empty();
            }
            List<KbClient> clients = new ArrayList<>();
            List<String> resolved = new ArrayList<>();
            for (String name : kbNames) {
                Optional<KbClient> c = create(name);
                if (c.isPresent()) {
                    clients.add(c.get());
                    resolved.add(name);
                }
            }
            if (clients.isEmpty()) {
                return Optional.empty();
            }
            if (clients.size() == 1) {
                return Optional.of(clients.get(0));  // 单 KB 不需要包装
            }
            return Optional.of(new MultiKbClient(clients, resolved));
        }
    }
}
