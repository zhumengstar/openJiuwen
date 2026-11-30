/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.knowledge;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.openjiuwen.framework.retrieval.RagClient;
import com.openjiuwen.framework.retrieval.RagClientFactory;
import com.openjiuwen.lead.admin.crypto.AesUtil;
import com.openjiuwen.lead.user.UserKnowledgeBaseEntity;
import com.openjiuwen.lead.user.UserKnowledgeBaseRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 知识库检索/入库代理端点（C13，适配成熟 RAG 产品）。
 * 
 * <p>子 Agent 不持外部 RAG 配置，经此代理调 retrieve/upload。lead-agent 按知识库的
 * ragConnectionId 查 rag_connection（取 provider/apiBase/apiKey）创建 RagClient（RagClientFactory 路由），
 * 调 fastgpt/ragflow/none（NoopRagClient fallback）。
 * 
 * <p>embedding/解析/分片/召回都由外部 RAG 产品自管，框架不干预。
 * 
 * <ul>
 *   <li>{@code POST /registry/knowledge-bases/{name}/retrieve} — 检索（子 Agent 调）</li>
 *   <li>{@code POST /registry/knowledge-bases/{name}/upload} — 上传文档入库（子 Agent 调，RAG 自管解析分片）</li>
 *   <li>{@code GET /registry/knowledge-bases/{name}/documents} — 列出知识库文档（admin 文档管理页，
 *       响应形状与 /api/user/knowledge-bases/{id}/docs 一致：docId/name/type/chunkCount/createdAt）</li>
 *   <li>{@code GET /registry/knowledge-bases} — 列出该岗位可用知识库名（岗位下发用）</li>
 * </ul>
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/registry/knowledge-bases")
public class KnowledgeRetrieveController {
    private static final Logger log = LoggerFactory.getLogger(KnowledgeRetrieveController.class);

    private final KnowledgeBaseRepository kbRepo;
    private final AesUtil aes;
    private final KnowledgeBaseRegistry kbRegistry;
    private final RagConnectionRepository ragConnRepo;
    private final UserKnowledgeBaseRepository userKbRepo;

    public KnowledgeRetrieveController(KnowledgeBaseRepository kbRepo, AesUtil aes,
                                       KnowledgeBaseRegistry kbRegistry,
                                       RagConnectionRepository ragConnRepo,
                                       UserKnowledgeBaseRepository userKbRepo) {
        this.kbRepo = kbRepo;
        this.aes = aes;
        this.kbRegistry = kbRegistry;
        this.ragConnRepo = ragConnRepo;
        this.userKbRepo = userKbRepo;
    }

    /**
     * 检索知识库（子 Agent 调）。 
     *
     * @param name 名称。
     * @param body 请求体。
     * @return 返回处理结果。
     */
    @PostMapping("/{name}/retrieve")
    public Map<String, Object> retrieve(@PathVariable String name, @RequestBody RetrieveRequest body) {
        KnowledgeBaseEntity kb = findByName(name).orElse(null);
        if (kb == null) {
            return Map.of("results", List.of(), "kbName", name, "count", 0, "error", "knowledge base not found");
        }
        RagClient client = createRagClient(kb);
        String query = body.getQuery() == null ? "" : body.getQuery();
        int topK = body.getTopK() > 0 ? body.getTopK() : 5;
        try {
            // 2026-09-12：改调全参数检索接口（支持混合检索/重排）。
            // 旧接口 retrieve(String,String,int) 只传 {datasetId,text,topK} → FastGPT 默认 embedding
            // 向量检索，混合检索(mixedRecall)/重排(reRank) 都没开（灰度实测专有名词/精确匹配召回差）。
            // 新接口 RetrieveRequest 带 searchMode/useReRank——写作链路用上混合检索+重排。
            // 默认 MIXED + reRank=true（RagClient 实现降级安全：FastGPT 支持，Noop 降级旧接口空）。
            RagClient.SearchMode mode = body.getSearchMode() == null
                ? RagClient.SearchMode.MIXED
                : parseSearchMode(body.getSearchMode());
            boolean isReRankUsed = body.getUseReRank() != null ? body.getUseReRank() : true;
            List<RagClient.RetrievalResult> results = client.retrieve(kb.getExternalKbId(),
                new RagClient.RetrieveRequest(query, topK, mode, isReRankUsed, false, null, 0.0));
            List<Map<String, Object>> mapped = results.stream().map(r -> {
                Map<String, Object> m = new java.util.LinkedHashMap<>();
                m.put("text", r.text());
                m.put("embeddingScore", r.embeddingScore());
                m.put("fullTextScore", r.fullTextScore());
                m.put("rrfScore", r.rrfScore());
                m.put("metadata", r.metadata());
                return m;
            }).collect(Collectors.toList());
            log.debug("KB retrieve: {} (conn={}) query='{}' mode={} reRank={} → {} results",
                name, kb.getRagConnectionId(), query, mode, isReRankUsed, mapped.size());
            return Map.of("results", mapped, "kbName", name, "count", mapped.size());
        } catch (IllegalStateException e) {
            // 边界兜底：RAG 客户端状态异常（连接配置失效），降级为空结果
            log.warn("KB retrieve failed for {}: {}", name, e.getMessage());
            return Map.of("results", List.of(), "kbName", name, "count", 0, "error", e.getMessage());
        }
    }

    /**
     * 解析请求的检索模式字符串（FastGPT 语义：embedding/fullTextRecall/mixedRecall）；未知默认 MIXED。 
     *
     * @param raw 原始。
     * @return 返回解析搜索模式的结果。
     */
    private static RagClient.SearchMode parseSearchMode(String raw) {
        if (raw == null) {
            return RagClient.SearchMode.MIXED;
        }
        return switch (raw.trim()) {
            case "embedding", "EMBEDDING" -> RagClient.SearchMode.EMBEDDING;
            case "fullTextRecall", "FULL_TEXT", "FULL_TEXT_RECALL" -> RagClient.SearchMode.FULL_TEXT;
            case "mixedRecall", "MIXED", "MIXED_RECALL" -> RagClient.SearchMode.MIXED;
            default -> RagClient.SearchMode.MIXED;
        };
    }

    /**
     * 上传文档入库（子 Agent 调，multipart 文件）。RAG 产品自管解析/分片/向量化/存储。 
     *
     * @param name 名称。
     * @param file 文件。
     * @return 返回上传的结果。
     */
    @PostMapping("/{name}/upload")
    public Map<String, Object> upload(@PathVariable String name, @RequestParam("file") MultipartFile file) {
        KnowledgeBaseEntity kb = findByName(name).orElse(null);
        if (kb == null) {
            return Map.of("ok", false, "error", "knowledge base not found");
        }
        RagClient client = createRagClient(kb);
        try {
            byte[] content = file.getBytes();
            RagClient.RagUploadResult result = client.uploadDocument(kb.getExternalKbId(), file.getOriginalFilename(),
                    content);
            log.info("KB upload: {} (conn={}) file={} → success={}", name, kb.getRagConnectionId(),
                    file.getOriginalFilename(), result.success);
            // 上传成功维护列表「文档数」（doc_count 本地表列，admin 列表页直读；对齐用户侧
            // UserKbController.upload 的递增先例——2026-10-09 三个库存量文档数全显示 0 即此缺口）。
            // user: 前缀 KB 的计数由用户侧端点维护，且其适配实体无 id（save 会落脏记录），跳过。
            if (result.success && kb.getId() != null && !name.startsWith("user:")) {
                kb.setDocCount(kb.getDocCount() + 1);
                kbRepo.save(kb);
            }
            Map<String, Object> resp = new java.util.LinkedHashMap<>();
            resp.put("ok", result.success);
            resp.put("docId", result.docId);
            resp.put("message", result.message);
            resp.put("kbName", name);
            return resp;
        } catch (java.io.IOException | org.springframework.dao.DataAccessException e) {
            // 边界兜底：文件读取失败或上传后文档计数落库失败
            log.warn("KB upload failed for {}: {}", name, e.getMessage());
            return Map.of("ok", false, "error", e.getMessage());
        }
    }

    /**
     * 列出知识库文档（admin 文档管理页）。listDocuments 各 provider 实现自带 catch 回落空，不阻断列表。 
     *
     * @param name 名称。
     * @param page 页面。
     * @param pageSize 页面大小。
     * @return 返回处理结果。
     */
    @GetMapping("/{name}/documents")
    public List<Map<String, Object>> listDocuments(@PathVariable String name,
                                                   @RequestParam(defaultValue = "1") int page,
                                                   @RequestParam(defaultValue = "50") int pageSize) {
        KnowledgeBaseEntity kb = findByName(name).orElse(null);
        if (kb == null) {
            return List.of();
        }
        RagClient client = createRagClient(kb);
        List<RagClient.DocumentInfo> docs = client.listDocuments(kb.getExternalKbId(), page, pageSize);
        return docs.stream().map(d -> {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("docId", d.docId());
            m.put("name", d.name());
            m.put("type", d.type());
            // -1 = mineru 的「无记数」哨兵（chunk_count null：解析未完成/存量无记录）→ JSON null，前端「分块」列显示 —
            m.put("chunkCount", d.dataAmount() < 0 ? null : d.dataAmount());
            m.put("createdAt", d.createTime());
            return m;
        }).toList();
    }

    /**
     * 列出知识库（可按 agentId 过滤，简化为全部 active）。 
     *
     * @param agentId 智能体ID。
     * @return 返回处理结果。
     */
    @GetMapping
    public List<String> listForAgent(@RequestParam(required = false) String agentId) {
        return kbRegistry.listAll().stream().map(KnowledgeBaseEntity::getName).toList();
    }

    /**
     * 按名查知识库 entity（拿 RAG 配置）。先查公共 KB，再查用户 KB（user: 前缀）。 
     *
     * @param name 名称。
     * @return 返回名称对应的结果。
     */
    private Optional<KnowledgeBaseEntity> findByName(String name) {
        // 1. 用户 KB（user: 前缀）
        if (name.startsWith("user:")) {
            String realName = name.substring(5);
            UserKnowledgeBaseEntity userKb = userKbRepo.findByNameAndStatus(realName, "active");
            if (userKb != null) {
                return Optional.of(adaptFromUserKb(userKb));
            }
            return Optional.empty();
        }
        // 2. 公共 KB
        return kbRepo.findAll().stream()
                .filter(k -> name.equals(k.getName()))
                .findFirst();
    }

    /**
     * 把 UserKnowledgeBaseEntity 适配为 KnowledgeBaseEntity（供 createRagClient 复用）。 
     *
     * @param userKb 用户知识库。
     * @return 返回处理结果。
     */
    private KnowledgeBaseEntity adaptFromUserKb(UserKnowledgeBaseEntity userKb) {
        KnowledgeBaseEntity kb = new KnowledgeBaseEntity();
        kb.setName("user:" + userKb.getName());
        kb.setExternalKbId(userKb.getExternalKbId());
        kb.setRagConnectionId(userKb.getRagConnectionId());
        return kb;
    }

    /**
     * 按知识库的 ragConnectionId 查 rag_connection，创建 RagClient（provider 路由 + 解密 apiKey）。
     *  包内可见（非 private）：测试子类覆写注入 mock RagClient（lead 无 MockMvc/mockStatic 基建）。 
     *
     * @param kb 知识库。
     * @return 返回创建RAG客户端的结果。
     */
    RagClient createRagClient(KnowledgeBaseEntity kb) {
        String connId = kb.getRagConnectionId();
        if (connId == null || connId.isBlank()) {
            return RagClientFactory.create("none", null, null);
        }
        RagConnectionEntity conn = ragConnRepo.findById(connId).orElse(null);
        if (conn == null) {
            log.warn("KB '{}' ragConnectionId={} not found in rag_connection → Noop", kb.getName(), connId);
            return RagClientFactory.create("none", null, null);
        }
        String apiKey = aes.decrypt(conn.getApiKey());
        return RagClientFactory.create(conn.getProvider(), conn.getApiBase(), apiKey);
    }

    /**
     * RetrieveRequest 定义。
     */
    public static class RetrieveRequest {
        /**
         * 查询。
         */
        private String query;

        /**
         * topK 字段。
         */
        private int topK;

        /** 检索模式（embedding/fullTextRecall/mixedRecall）；null=默认混合检索 mixedRecall */
        private String searchMode;

        /** 是否重排（FastGPT reRank）；null=默认 true */
        @JsonProperty("useReRank")
        private Boolean isUseReRank;

        // --- getter/setter ---
        public String getQuery() {
            return query;
        }
        public void setQuery(String query) {
            this.query = query;
        }
        public int getTopK() {
            return topK;
        }
        public void setTopK(int topK) {
            this.topK = topK;
        }
        public String getSearchMode() {
            return searchMode;
        }
        public void setSearchMode(String searchMode) {
            this.searchMode = searchMode;
        }
        public Boolean getUseReRank() {
            return isUseReRank;
        }
        public void setUseReRank(Boolean isUseReRank) {
            this.isUseReRank = isUseReRank;
        }
    }
}
