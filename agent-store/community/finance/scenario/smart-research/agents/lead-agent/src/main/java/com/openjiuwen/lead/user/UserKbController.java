/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.user;

import com.openjiuwen.framework.retrieval.RagClient;
import com.openjiuwen.framework.retrieval.RagClientFactory;
import com.openjiuwen.lead.admin.config.SystemSettingEntity;
import com.openjiuwen.lead.admin.config.SystemSettingRepository;
import com.openjiuwen.lead.admin.crypto.AesUtil;
import com.openjiuwen.lead.admin.knowledge.KbSettingsController;
import com.openjiuwen.lead.admin.knowledge.KnowledgeBaseRegistry;
import com.openjiuwen.lead.admin.knowledge.RagConnectionEntity;
import com.openjiuwen.lead.admin.knowledge.RagConnectionRepository;
import com.openjiuwen.lead.security.AuthContext;
import com.openjiuwen.lead.security.UserPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 用户知识库 Controller（/api/user/knowledge-bases）。
 * 
 * <p>用户创建个人知识库 → 自动调默认 rag_connection 的 RagClient.createDataset（fastgpt=服务端建库；
 * mineru=namespace 净化即 externalKbId）→ 存 user_knowledge_base 表。
 * 上传文档 → 调 RagClient.uploadDocument 入库。
 * 所有操作从 JWT 取 userId，确保用户只能管理自己的 KB。
 * 
 * <p>公司库·会话级隔离（2026-10）：{@code GET /candidates} 供用户前端对话栏「公司库选择器」
 * 拉候选（私有库为主 + 平台库少量公共，D3/D4）；默认接入连接可由 admin 配置
 * （system_setting.userKbDefaultConnectionId，配置 > fastgpt > mineru）。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/user/knowledge-bases")
public class UserKbController {
    private static final Logger log = LoggerFactory.getLogger(UserKbController.class);

    private final UserKnowledgeBaseRepository repo;
    private final RagConnectionRepository ragConnRepo;
    private final AesUtil aes;
    private final SystemSettingRepository settingsRepo;
    private final KnowledgeBaseRegistry knowledgeBaseRegistry;

    public UserKbController(UserKnowledgeBaseRepository repo,
                            RagConnectionRepository ragConnRepo,
                            AesUtil aes,
                            SystemSettingRepository settingsRepo,
                            KnowledgeBaseRegistry knowledgeBaseRegistry) {
        this.repo = repo;
        this.ragConnRepo = ragConnRepo;
        this.aes = aes;
        this.settingsRepo = settingsRepo;
        this.knowledgeBaseRegistry = knowledgeBaseRegistry;
    }

    /**
     * 列出当前用户的 KB。 
     *
     * @param req 请求。
     * @return 返回列表的结果。
     */
    @GetMapping
    public List<Map<String, Object>> list(HttpServletRequest req) {
        String userId = requireUserId(req);
        return repo.findByUserIdAndStatus(userId, "active").stream()
                .map(this::toView).toList();
    }

    /**
     * 公司库选择器候选（公司库·会话级隔离 D3/D4）：私有库（当前用户 active 全量）
     * + 平台库（active 且挂了 RAG 连接的公共 KB，不做权限限制）。
     * routingName=随首条消息回传的 selectedKbName 值（KB 路由名：私有库 "user:库名"、平台库 "库名"）。
     *
     * @param req 请求。
     * @return 返回处理结果。
     */
    @GetMapping("/candidates")
    public Map<String, Object> candidates(HttpServletRequest req) {
        String userId = requireUserId(req);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("private", repo.findByUserIdAndStatus(userId, "active").stream()
                .map(e -> candidateView(e.getName(), "user:" + e.getName(),
                        e.getDocCount(), providerOf(e.getRagConnectionId()).orElse(null))).toList());
        // 平台库：registry 只缓存 active；挂连接才可检索，未挂的列出来必空召回
        resp.put("platform", knowledgeBaseRegistry.listAll().stream()
                .filter(kb -> kb.getRagConnectionId() != null)
                .map(kb -> candidateView(kb.getName(), kb.getName(),
                        kb.getDocCount(), providerOf(kb.getRagConnectionId()).orElse(null))).toList());
        return resp;
    }

    /**
     * 候选项视图（跨栈字段名=契约：name/routingName/docCount/provider，前端选择器与 admin 下拉同口径）。 
     *
     * @param name 名称。
     * @param routingName 路由名称。
     * @param docCount 文档数量。
     * @param provider 提供者。
     * @return 返回处理结果。
     */
    private Map<String, Object> candidateView(String name, String routingName, int docCount, String provider) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("name", name);
        v.put("routingName", routingName);
        v.put("docCount", docCount);
        v.put("provider", provider);
        return v;
    }

    /**
     * 连接 ID → provider 名（连接缺失/删删停停返回 null，前端容错显示）。 
     *
     * @param ragConnectionId RAG连接ID。
     * @return 返回处理结果。
     */
    private Optional<String> providerOf(String ragConnectionId) {
        if (ragConnectionId == null || ragConnectionId.isBlank()) {
            return Optional.empty();
        }
        return ragConnRepo.findById(ragConnectionId).map(RagConnectionEntity::getProvider);
    }

    /**
     * 创建用户 KB。 
     *
     * @param body 请求体。
     * @param req 请求。
     * @return 返回创建的结果。
     */
    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        String name = str(body.get("name"));

        if (name.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "知识库名称不能为空");
        }

        // 取默认 rag_connection：admin 配置（system_setting.userKbDefaultConnectionId）优先，
        // 未配置/已失效回落内置优先级——fastgpt 优先（既有行为不变），无 FastGPT 时回落
        // MinerU+ES 投价管线（provider 并列非替代，2026-10 接入）
        RagConnectionEntity conn = pickDefaultConnection(ragConnRepo.findAll(), configuredDefaultConnectionId());
        if (conn == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "未找到可用的 RAG 接入配置");
        }

        String apiKey = aes.decrypt(conn.getApiKey());
        RagClient client = RagClientFactory.create(conn.getProvider(), conn.getApiBase(), apiKey);

        // 创建外部 dataset（fastgpt=服务端建库；mineru=namespace 净化即 externalKbId，零服务端调用）
        String userId = requireUserId(req);
        String datasetName = "user_" + userId + "_" + name;
        String description = str(body.get("description"));
        String externalKbId = client.createDataset(datasetName, description);
        if (externalKbId == null) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "创建知识库失败");
        }

        // 落库
        UserKnowledgeBaseEntity entity = new UserKnowledgeBaseEntity();
        entity.setId("ukb_" + Long.toString(System.currentTimeMillis(), 36));
        entity.setUserId(userId);
        entity.setName(name);
        entity.setExternalKbId(externalKbId);
        entity.setRagConnectionId(conn.getId());
        entity.setDescription(description);
        entity.setStatus("active");
        repo.save(entity);

        log.info("User KB created: userId={} name={} externalKbId={} datasetName={}",
                userId, name, externalKbId, datasetName);
        return toView(entity);
    }

    /**
     * 删除用户 KB。 
     *
     * @param id ID。
     * @param req 请求。
     * @return 返回删除的结果。
     */
    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id, HttpServletRequest req) {
        String userId = requireUserId(req);
        UserKnowledgeBaseEntity entity = repo.findById(id).orElse(null);
        if (entity == null || !entity.getUserId().equals(userId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "知识库不存在");
        }

        // 删除 FastGPT dataset
        if (entity.getExternalKbId() != null) {
            try {
                RagConnectionEntity conn = ragConnRepo.findById(entity.getRagConnectionId()).orElse(null);
                if (conn != null) {
                    String apiKey = aes.decrypt(conn.getApiKey());
                    RagClient client = RagClientFactory.create(conn.getProvider(), conn.getApiBase(), apiKey);
                    client.deleteDataset(entity.getExternalKbId());
                }
            } catch (org.springframework.dao.DataAccessException | IllegalArgumentException
                    | IllegalStateException e) {
                // 边界兜底：跨服务 RAG 删除调用（含结果解析）失败不阻断本地删除主流程
                log.warn("Failed to delete FastGPT dataset {}: {}", entity.getExternalKbId(), e.getMessage());
            }
        }

        repo.deleteById(id);
        log.info("User KB deleted: userId={} name={}", userId, entity.getName());
        return Map.of("ok", true);
    }

    /**
     * 上传文档到用户 KB。 
     *
     * @param id ID。
     * @param file 文件。
     * @param req 请求。
     * @return 返回上传的结果。
     */
    @PostMapping("/{id}/upload")
    public Map<String, Object> upload(@PathVariable String id,
                                      @RequestParam("file") MultipartFile file,
                                      HttpServletRequest req) {
        String userId = requireUserId(req);
        UserKnowledgeBaseEntity entity = repo.findById(id).orElse(null);
        if (entity == null || !entity.getUserId().equals(userId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "知识库不存在");
        }

        RagClient client = getRagClient(entity).orElseThrow(
                () -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "RAG 服务不可用"));

        try {
            String fileName = file.getOriginalFilename();
            if (fileName == null || fileName.isBlank()) {
                fileName = "uploaded_file";
            }
            RagClient.RagUploadResult result = client.uploadDocument(
                    entity.getExternalKbId(),
                    fileName,
                    file.getBytes());

            if (result.success) {
                entity.setDocCount(entity.getDocCount() + 1);
                repo.save(entity);
                log.info("User KB upload: userId={} kb={} file={} collectionId={}",
                        userId, entity.getName(), file.getOriginalFilename(), result.docId);
            }

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("ok", result.success);
            resp.put("docId", result.docId);
            resp.put("message", result.message);
            return resp;
        } catch (java.io.IOException | IllegalStateException | org.springframework.dao.DataAccessException e) {
            // 边界兜底：读取文件字节 + 跨服务 RAG 上传 + 落库混合，无法确定唯一异常族
            log.warn("User KB upload failed: {} {}", e.getClass().getSimpleName(), e.getMessage(), e);
            return Map.of("ok", false, "error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /**
     * 列出知识库中的文档。 
     *
     * @param id ID。
     * @param page 页面。
     * @param pageSize 页面大小。
     * @param req 请求。
     * @return 返回处理结果。
     */
    @GetMapping("/{id}/docs")
    public List<Map<String, Object>> listDocuments(@PathVariable String id,
                                                   @RequestParam(defaultValue = "1") int page,
                                                   @RequestParam(defaultValue = "50") int pageSize,
                                                   HttpServletRequest req) {
        String userId = requireUserId(req);
        UserKnowledgeBaseEntity entity = repo.findById(id).orElse(null);
        if (entity == null || !entity.getUserId().equals(userId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "知识库不存在");
        }

        RagClient client = getRagClient(entity).orElse(null);
        if (client == null) {
            return List.of();
        }

        List<RagClient.DocumentInfo> docs = client.listDocuments(entity.getExternalKbId(), page, pageSize);
        return docs.stream().map(d -> {
            Map<String, Object> m = new LinkedHashMap<>();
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
     * 删除文档。 
     *
     * @param id ID。
     * @param docId 文档ID。
     * @param req 请求。
     * @return 返回删除文档的结果。
     */
    @DeleteMapping("/{id}/docs/{docId}")
    public Map<String, Object> deleteDocument(@PathVariable String id,
                                              @PathVariable String docId,
                                              HttpServletRequest req) {
        String userId = requireUserId(req);
        UserKnowledgeBaseEntity entity = repo.findById(id).orElse(null);
        if (entity == null || !entity.getUserId().equals(userId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "知识库不存在");
        }

        RagClient client = getRagClient(entity).orElse(null);
        if (client == null) {
            return Map.of("ok", false, "error", "RAG 服务不可用");
        }

        boolean isOk = client.deleteDocument(entity.getExternalKbId(), docId);
        if (isOk) {
            entity.setDocCount(Math.max(0, entity.getDocCount() - 1));
            repo.save(entity);
        }
        return Map.of("ok", isOk);
    }

    // ── 辅助方法 ──

    /**
     * 用户 KB 默认接入配置选取：仅认 active。优先级 = admin 配置（system_setting 的
     * userKbDefaultConnectionId，配置的连接须仍 active——失效自动跳过）→ fastgpt（既有行为不变）
     * → mineru（投价 MinerU→ES 管线，2026-10 接入），均无返回 null。
     * 包内可见供纯单测锁优先级语义（configuredId 为 null/空白=未配置）。
     *
     * @param conns 连接列表。
     * @param configuredConnId 参数 configuredConnId。
     * @return 返回挑选默认连接的结果。
     */
    static RagConnectionEntity pickDefaultConnection(List<RagConnectionEntity> conns, String configuredConnId) {
        List<RagConnectionEntity> active = conns == null ? List.of() : conns.stream()
                .filter(c -> "active".equals(c.getStatus())).toList();
        // admin 配置优先（配置了不存在/非 active 的连接 = 失效，静默跳过回落内置优先级）
        if (configuredConnId != null && !configuredConnId.isBlank()) {
            RagConnectionEntity configured = active.stream()
                    .filter(c -> configuredConnId.equals(c.getId())).findFirst().orElse(null);
            if (configured != null) {
                return configured;
            }
        }
        return active.stream()
                .filter(c -> "fastgpt".equals(c.getProvider())).findFirst()
                .orElse(active.stream()
                        .filter(c -> "mineru".equals(c.getProvider())).findFirst()
                        .orElse(null));
    }

    /**
     * 读 admin 配置的默认接入连接 ID（未配置/空白 → null）。键契约见 {@link KbSettingsController}。 
     *
     * @return 返回处理结果。
     */
    private String configuredDefaultConnectionId() {
        return settingsRepo.findById(KbSettingsController.KEY_USER_KB_DEFAULT_CONNECTION)
                .map(SystemSettingEntity::getValue)
                .filter(v -> v != null && !v.isBlank()).orElse(null);
    }

    private String requireUserId(HttpServletRequest req) {
        UserPrincipal p = AuthContext.current(req).orElse(null);
        if (p == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录");
        }
        return p.userId();
    }

    private Optional<RagClient> getRagClient(UserKnowledgeBaseEntity entity) {
        if (entity.getRagConnectionId() == null) {
            return Optional.empty();
        }
        RagConnectionEntity conn = ragConnRepo.findById(entity.getRagConnectionId()).orElse(null);
        if (conn == null) {
            return Optional.empty();
        }
        String apiKey = aes.decrypt(conn.getApiKey());
        return Optional.ofNullable(RagClientFactory.create(conn.getProvider(), conn.getApiBase(), apiKey));
    }

    private Map<String, Object> toView(UserKnowledgeBaseEntity e) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", e.getId());
        v.put("name", e.getName());
        v.put("docCount", e.getDocCount());
        v.put("externalKbId", e.getExternalKbId());
        v.put("status", e.getStatus());
        v.put("description", e.getDescription());
        v.put("createdAt", e.getCreatedAt() == null ? null : e.getCreatedAt().toString());
        return v;
    }

    private String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}