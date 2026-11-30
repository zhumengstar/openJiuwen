/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.knowledge;

import com.openjiuwen.framework.retrieval.RagClient;
import com.openjiuwen.framework.retrieval.RagClientFactory;
import com.openjiuwen.lead.admin.crypto.AesUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RAG 接入配置 Controller（/admin/rag-connections）。
 * 
 * <p>独立实体：provider + apiBase + apiKey + 测试。测试通过后保存；"添加知识库"时
 * 选接入配置 → GET /{id}/datasets 拉外部 KB 列表 → 选 externalKbId。
 * apiKey AES 加密入库、脱敏返回（同 mcp headers / model apiKey 模式）。
 * 
 * <ul>
 *   <li>{@code GET /admin/rag-connections} — 列表（apiKey 脱敏）</li>
 *   <li>{@code POST /admin/rag-connections} — 新增（按 id upsert）</li>
 *   <li>{@code PUT /admin/rag-connections/{id}} — 更新</li>
 *   <li>{@code DELETE /admin/rag-connections/{id}} — 删除</li>
 *   <li>{@code POST /admin/rag-connections/test} — 测试连接（body 传 provider/apiBase/apiKey，未保存前测）</li>
 *   <li>{@code GET /admin/rag-connections/{id}/datasets} — 拉外部知识库列表（添加知识库用）</li>
 * </ul>
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/admin/rag-connections")
public class RagConnectionController {
    private static final Logger log = LoggerFactory.getLogger(RagConnectionController.class);

    private final RagConnectionRepository repo;
    private final AesUtil aes;

    public RagConnectionController(RagConnectionRepository repo, AesUtil aes) {
        this.repo = repo;
        this.aes = aes;
    }

    /**
     * 列表。
     *
     * @return 返回列表的结果。
     */
    @GetMapping
    public List<Map<String, Object>> list() {
        return repo.findAll().stream().map(this::toView).toList();
    }

    /**
     * 创建。
     *
     * @param body 请求体。
     * @return 返回创建的结果。
     */
    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        RagConnectionEntity e = fromBody(body, new RagConnectionEntity());
        if (e.getId() == null || e.getId().isBlank()) {
            e.setId("rc_" + Long.toString(System.currentTimeMillis(), 36));
        }
        if (e.getStatus() == null) {
            e.setStatus("active");
        }
        if (e.getProvider() == null) {
            e.setProvider("none");
        }
        repo.save(e);
        log.info("RagConnection created: {} ({}/{})", e.getId(), e.getName(), e.getProvider());
        return toView(e);
    }

    /**
     * 更新。
     *
     * @param id ID。
     * @param body 请求体。
     * @return 返回更新的结果。
     */
    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> body) {
        RagConnectionEntity e = repo.findById(id).orElseThrow();
        fromBody(body, e);
        repo.save(e);
        return toView(e);
    }

    /**
     * 删除。
     *
     * @param id ID。
     * @return 返回删除的结果。
     */
    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        repo.deleteById(id);
        log.info("RagConnection deleted: {}", id);
        return Map.of("ok", true);
    }

    /**
     * 测试连接（未保存前，body 传 provider/apiBase/apiKey；body.id 可选）。 
     *
     * @param body 请求体。
     * @return 返回处理结果。
     */
    @PostMapping("/test")
    public Map<String, Object> test(@RequestBody Map<String, Object> body) {
        String provider = str(body.get("provider"));
        String apiBase = str(body.get("apiBase"));
        String apiKey = str(body.get("apiKey"));
        // 编辑弹窗的 key 字段按约定留空（"不改留空，保留原 Key"）；未保存测试带 id 时
        // 回落已存密文解密，避免 mineru/fastgpt 等鉴权 provider 拿空 key 恒 401（内网实测根因）。
        if (apiKey.isBlank()) {
            String id = str(body.get("id"));
            RagConnectionEntity saved = id.isBlank() ? null : repo.findById(id).orElse(null);
            if (saved != null) {
                apiKey = aes.decrypt(saved.getApiKey());
            }
        }
        try {
            RagClient client = RagClientFactory.create(provider, apiBase, apiKey);
            boolean isOk = client.testConnection();
            int count = isOk ? client.listDatasets().size() : 0;
            return Map.of("ok", isOk, "message", isOk ? ("连接成功，共 " + count + " 个知识库") : "连接失败（testConnection 返回 false）",
                    "datasetCount", count);
        } catch (IllegalStateException | IllegalArgumentException e) {
            // 边界兜底：RAG 客户端内部已自吞 RestClientException，对外只会抛未配置/参数非法
            return Map.of("ok", false, "message", "测试失败：" + rootMsg(e));
        }
    }

    /**
     * 测试已保存的连接（按 id 取存储的 apiKey 解密后测，不重发明文）。 
     *
     * @param id ID。
     * @return 返回处理结果。
     */
    @PostMapping("/{id}/test")
    public Map<String, Object> testById(@PathVariable String id) {
        RagConnectionEntity e = repo.findById(id).orElse(null);
        if (e == null) {
            return Map.of("ok", false, "message", "接入配置不存在");
        }
        try {
            RagClient client = RagClientFactory.create(e.getProvider(), e.getApiBase(), aes.decrypt(e.getApiKey()));
            boolean isOk = client.testConnection();
            int count = isOk ? client.listDatasets().size() : 0;
            return Map.of("ok", isOk, "message", isOk ? ("连接成功，共 " + count + " 个知识库") : "连接失败", "datasetCount", count);
        } catch (IllegalStateException | IllegalArgumentException ex) {
            // 边界兜底：RAG 客户端内部已自吞 RestClientException，对外只会抛未配置/参数非法
            return Map.of("ok", false, "message", "测试失败：" + rootMsg(ex));
        }
    }

    /**
     * 列出外部 RAG 上的知识库/dataset（添加知识库时拉取）。 
     *
     * @param id ID。
     * @return 返回处理结果。
     */
    @GetMapping("/{id}/datasets")
    public List<Map<String, Object>> datasets(@PathVariable String id) {
        RagConnectionEntity e = repo.findById(id).orElse(null);
        if (e == null) {
            return List.of();
        }
        String apiKey = aes.decrypt(e.getApiKey());
        RagClient client = RagClientFactory.create(e.getProvider(), e.getApiBase(), apiKey);
        try {
            return client.listDatasets().stream().map(d -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", d.id);
                m.put("name", d.name);
                m.put("docCount", d.docCount);
                return m;
            }).toList();
        } catch (IllegalStateException | IllegalArgumentException ex) {
            // 边界兜底：RAG 客户端内部已自吞 RestClientException，对外只会抛未配置/参数非法
            log.warn("listDatasets failed for {}: {}", id, ex.getMessage());
            return List.of();
        }
    }

    private RagConnectionEntity fromBody(Map<String, Object> body, RagConnectionEntity e) {
        if (body.get("id") != null) {
            e.setId(String.valueOf(body.get("id")));
        }
        if (body.get("name") != null) {
            e.setName(String.valueOf(body.get("name")));
        }
        if (body.get("provider") != null) {
            e.setProvider(String.valueOf(body.get("provider")));
        }
        if (body.get("apiBase") != null) {
            e.setApiBase(String.valueOf(body.get("apiBase")));
        }
        if (body.get("description") != null) {
            e.setDescription(String.valueOf(body.get("description")));
        }
        if (body.get("status") != null) {
            e.setStatus(String.valueOf(body.get("status")));
        }
        // apiKey：非空且非脱敏值才加密更新（避免 **** 覆盖密文）
        Object key = body.get("apiKey");
        if (key != null && !String.valueOf(key).isBlank() && !String.valueOf(key).contains("****")) {
            e.setApiKey(aes.encrypt(String.valueOf(key)));
        }
        return e;
    }

    private Map<String, Object> toView(RagConnectionEntity e) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", e.getId());
        v.put("name", e.getName());
        v.put("provider", e.getProvider() == null ? "none" : e.getProvider());
        v.put("apiBase", e.getApiBase());
        String key = aes.decrypt(e.getApiKey());
        v.put("apiKeyMasked", (key == null || key.isEmpty()) ? null : AesUtil.mask(key));
        v.put("status", e.getStatus());
        v.put("description", e.getDescription());
        return v;
    }

    private String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private String rootMsg(Throwable e) {
        Throwable c = e;
        while (c.getCause() != null && c.getCause() != c) {
            c = c.getCause();
        }
        return c.getMessage() == null ? e.getClass().getSimpleName() : c.getMessage();
    }
}
