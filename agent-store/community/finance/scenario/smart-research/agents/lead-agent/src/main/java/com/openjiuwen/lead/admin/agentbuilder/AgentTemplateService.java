/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.agentbuilder;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.openjiuwen.lead.skill.SkillEntity;
import com.openjiuwen.lead.skill.SkillRepository;
import com.openjiuwen.mvp.model.AgentDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import jakarta.annotation.PostConstruct;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Agent 模板服务 —— 已发布框架构建子智能体 → 模板快照的标记/导入/导出/列表/删除。
 * 
 * <p>语义（与需求对齐）：
 * <ul>
 *   <li><b>标记</b>：仅 {@code status=published} 的 {@link AgentDefinitionEntity} 可标记；快照 definitionJson
 *       并剥离 model.apiKey/apiBase。</li>
 *   <li><b>去重</b>：agent_templates 按 agent_id UNIQUE + upsert，同一子智能体多次标记/导入只保留最新一次。</li>
 *   <li><b>导入</b>：结构硬校验（JSON 可解析 / agentId 非空 / 章节流程非空）+ 引用软校验（技能缺失不阻断、返回提示）。</li>
 *   <li><b>A2A 智能体</b>：无 agent_definitions 行，天然不在标记范围。</li>
 * </ul>
 *
 * @since v1.0.0
 */
@Service
public class AgentTemplateService {
    private static final Logger log = LoggerFactory.getLogger(AgentTemplateService.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AgentTemplateRepository repo;
    private final AgentDefinitionRepository definitionRepo;
    private final SkillRepository skillRepo;

    public AgentTemplateService(AgentTemplateRepository repo,
                                AgentDefinitionRepository definitionRepo,
                                SkillRepository skillRepo) {
        this.repo = repo;
        this.definitionRepo = definitionRepo;
        this.skillRepo = skillRepo;
    }

    /**
     * 启动时从镜像内置种子导入模板（agent-templates.json，随镜像构建产出；
     * 种子目录经 {@link FreeWritingPresetSeeder#seedDir()} 解析，可由配置重定向）。
     * 仅补充缺失（agent_id 已存在则跳过，不覆盖环境内已标记/导入的模板）。
     * <p>文件不存在（本地开发/未走镜像构建）时静默跳过。
     */
    @PostConstruct
    public void seedTemplatesFromImage() {
        Path seedFile = FreeWritingPresetSeeder.seedDir().resolve("agent-templates.json");
        if (!Files.exists(seedFile)) {
            log.info("template seed file not found, skip (local development or not built via image): {}", seedFile);
            return;
        }
        try {
            String content = Files.readString(seedFile, StandardCharsets.UTF_8);
            JsonNode root = MAPPER.readTree(content);
            if (root == null || !root.isArray()) {
                log.warn("template seed file format error (should be a JSON array): {}", seedFile);
                return;
            }
            int inserted = 0;
            for (JsonNode wrapper : root) {
                if (seedOne(wrapper)) {
                    inserted++;
                }
            }
            if (inserted > 0) {
                log.info("template seed import done: {} items", inserted);
            }
        } catch (IOException | DataAccessException e) {
            // 边界兜底：种子文件读取/Jackson 解析（IO）+ 仓储读写（DAO），失败不阻断启动
            log.warn("template seed import exception: {}", e.getMessage());
        }
    }

    /**
     * 导入单条种子：非对象、缺 agentId、解析失败、同名已存在均跳过。
     *
     * @param wrapper 单个种子节点。
     * @return 是否实际写入。
     */
    private boolean seedOne(JsonNode wrapper) {
        if (wrapper == null || !wrapper.isObject()) {
            return false;
        }
        JsonNode defNode = wrapper.has("definition") ? wrapper.get("definition") : wrapper;
        if (defNode == null || !defNode.isObject()) {
            return false;
        }
        Optional<String> defJson = toJsonQuietly(defNode);
        if (defJson.isEmpty()) {
            return false;
        }
        Optional<AgentDefinition> parsed = parseDefinitionQuietly(defJson.get());
        if (parsed.isEmpty()) {
            return false;
        }
        AgentDefinition def = parsed.get();
        String agentId = def.getAgentId();
        if (agentId == null || agentId.isBlank()) {
            return false;
        }
        String templateName = resolveTemplateName(wrapper, defNode);
        // 同名去重：agent_id 或 template_name 任一已存在则跳过（不覆盖环境内已有模板）
        if (isDuplicate(agentId, templateName)) {
            return false;
        }
        repo.save(newTemplate(agentId, templateName, defJson.get()));
        log.info("template seed import: agentId={} name={}", agentId, templateName);
        return true;
    }

    /**
     * 序列化定义节点，失败仅告警（种子导入场景跳过该条）。
     *
     * @param defNode 定义节点。
     * @return 序列化结果；失败为空。
     */
    private Optional<String> toJsonQuietly(JsonNode defNode) {
        try {
            return Optional.of(MAPPER.writeValueAsString(defNode));
        } catch (JsonProcessingException e) {
            log.warn("seed template serialization failed, skip: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 解析定义，失败仅告警（种子导入场景跳过该条）。
     *
     * @param defJson 定义 JSON。
     * @return 解析结果；失败为空。
     */
    private Optional<AgentDefinition> parseDefinitionQuietly(String defJson) {
        try {
            return Optional.ofNullable(MAPPER.readValue(defJson, AgentDefinition.class));
        } catch (IOException e) {
            // 边界兜底：定义解析（Jackson 解析异常）失败跳过该条种子
            log.warn("seed template definition parse failed, skip: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 解析模板名：wrapper.templateName &gt; def.agentName &gt; 兜底。
     *
     * @param root 根节点。
     * @param defNode 定义节点。
     * @return 模板名。
     */
    private String resolveTemplateName(JsonNode root, JsonNode defNode) {
        if (root.isObject() && root.hasNonNull("templateName")) {
            String name = root.get("templateName").asText();
            if (!name.isBlank()) {
                return name;
            }
        }
        if (defNode.hasNonNull("agentName")) {
            String name = defNode.get("agentName").asText();
            if (!name.isBlank()) {
                return name;
            }
        }
        return "未命名模板";
    }

    /**
     * 判断 agent_id 或 template_name 是否已存在。
     *
     * @param agentId 智能体ID。
     * @param templateName 模板名。
     * @return 是否重复。
     */
    private boolean isDuplicate(String agentId, String templateName) {
        if (repo.findByAgentId(agentId).isPresent()) {
            return true;
        }
        return repo.findAll().stream().anyMatch(t -> templateName.equals(t.getTemplateName()));
    }

    /**
     * 组装待保存的模板实体（种子导入）。
     *
     * @param agentId 智能体ID。
     * @param templateName 模板名。
     * @param defJson 定义 JSON。
     * @return 实体。
     */
    private AgentTemplateEntity newTemplate(String agentId, String templateName, String defJson) {
        AgentTemplateEntity tpl = new AgentTemplateEntity();
        tpl.setId(UUID.randomUUID().toString().replace("-", ""));
        tpl.setAgentId(agentId);
        tpl.setTemplateName(templateName);
        tpl.setDefinitionJson(stripSensitive(defJson));
        tpl.setVersion(1);
        tpl.setCreatedAt(LocalDateTime.now());
        tpl.setUpdatedAt(LocalDateTime.now());
        return tpl;
    }

    /**
     * 列出所有模板，按更新时间倒序（画廊/管理用）。 
     *
     * @return 返回列表全部的结果。
     */
    public List<Map<String, Object>> listAll() {
        List<AgentTemplateEntity> all = repo.findAll();
        all.sort((a, b) -> {
            LocalDateTime ta = a.getUpdatedAt() != null ? a.getUpdatedAt() : a.getCreatedAt();
            LocalDateTime tb = b.getUpdatedAt() != null ? b.getUpdatedAt() : b.getCreatedAt();
            if (ta == null) {
                return 1;
            }
            if (tb == null) {
                return -1;
            }
            return tb.compareTo(ta);
        });
        List<Map<String, Object>> out = new ArrayList<>();
        for (AgentTemplateEntity t : all) {
            out.add(toMap(t));
        }
        return out;
    }

    /**
     * 获取。
     *
     * @param id ID。
     * @return 返回获取的结果。
     */
    public AgentTemplateEntity get(String id) {
        return repo.findById(id).orElseThrow(() -> new NoSuchElementException("Template not found: " + id));
    }

    /**
     * 获取单个模板详情（含 definitionJson，创建向导「选用」时用）。 
     *
     * @param id ID。
     * @return 返回详情的结果。
     */
    public Map<String, Object> detail(String id) {
        return toMap(get(id));
    }

    /**
     * 标记已发布定义为模板（upsert：同 agentId 覆盖为最新）。 
     *
     * @param definitionId 定义ID。
     * @return 返回标记的结果。
     */
    public Map<String, Object> mark(String definitionId) {
        AgentDefinitionEntity def = definitionRepo.findById(definitionId)
            .orElseThrow(() -> new NoSuchElementException("Agent definition not found: " + definitionId));
        if (!"published".equals(def.getStatus())) {
            throw new IllegalStateException("仅已发布的智能体可标记为模板");
        }
        AgentDefinition parsed;
        try {
            parsed = MAPPER.readValue(def.getDefinitionJson(), AgentDefinition.class);
        } catch (IOException e) {
            // 边界兜底：定义解析（Jackson 解析异常）失败时按业务错误上抛
            throw new IllegalArgumentException("定义 JSON 无法解析: " + e.getMessage());
        }
        String agentId = parsed.getAgentId();
        if (agentId == null || agentId.isBlank()) {
            throw new IllegalArgumentException("定义缺少 agentId，无法标记为模板");
        }

        AgentTemplateEntity tpl = repo.findByAgentId(agentId).orElse(null);
        if (tpl == null) {
            tpl = new AgentTemplateEntity();
            tpl.setId(UUID.randomUUID().toString().replace("-", ""));
            tpl.setAgentId(agentId);
            tpl.setCreatedBy(def.getCreatedBy());
            tpl.setCreatedAt(LocalDateTime.now());
            tpl.setVersion(1);
        } else {
            tpl.setVersion((tpl.getVersion() == null ? 0 : tpl.getVersion()) + 1);
        }
        String templateName = (def.getAgentName() != null && !def.getAgentName().isBlank())
            ? def.getAgentName() : "未命名模板";
        tpl.setTemplateName(templateName);
        tpl.setDefinitionJson(stripSensitive(def.getDefinitionJson()));
        tpl.setSourceDefinitionId(definitionId);
        tpl.setUpdatedAt(LocalDateTime.now());
        repo.save(tpl);
        log.info("Agent template marked: agentId={} version={}", agentId, tpl.getVersion());
        return toMap(tpl);
    }

    /**
     * 导出模板文件内容（wrapper JSON：templateName/version/exportedAt/definition）。 
     *
     * @param tpl 模板。
     * @return 返回导出JSON的结果。
     */
    public String exportJson(AgentTemplateEntity tpl) {
        Map<String, Object> wrapper = new LinkedHashMap<>();
        wrapper.put("templateName", tpl.getTemplateName());
        wrapper.put("version", tpl.getVersion());
        wrapper.put("exportedAt", tpl.getUpdatedAt() != null ? tpl.getUpdatedAt().toString() : LocalDateTime.now(
                ).toString());
        try {
            wrapper.put("definition", MAPPER.readTree(tpl.getDefinitionJson()));
        } catch (JsonProcessingException e) {
            wrapper.put("definition", tpl.getDefinitionJson());
        }
        try {
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(wrapper);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize template: " + e.getMessage(), e);
        }
    }

    /**
     * 导入模板文件（multipart）。结构硬校验 + 引用软校验 + agent_id upsert。
     * 兼容 wrapper JSON（含 definition 字段）与裸 agent-def.json。
     *
     * @param file 文件。
     * @return 模板 summary + missingSkills（当前环境缺失的技能清单，软提示不阻断）
     */
    public Map<String, Object> importTemplate(MultipartFile file) {
        String content = readContent(file);
        JsonNode root = parseRoot(content);
        JsonNode defNode = resolveDefNode(root);
        String templateName = resolveTemplateName(root, defNode);
        String defJson = serializeDefinition(defNode);
        AgentDefinition def = parseDefinitionStrict(defJson);
        requireImportable(def);
        List<String> missingSkills = collectMissingSkills(def);
        AgentTemplateEntity tpl = upsert(def.getAgentId(), templateName, defJson);
        log.info("Agent template imported: agentId={} version={} missingSkills={}",
            def.getAgentId(), tpl.getVersion(), missingSkills);
        Map<String, Object> result = toMap(tpl);
        result.put("missingSkills", missingSkills);
        return result;
    }

    /**
     * 读取上传文件内容（UTF-8）并做空校验。
     *
     * @param file 文件。
     * @return 文本内容。
     */
    private String readContent(MultipartFile file) {
        String content;
        try {
            content = new String(file.getBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalArgumentException("读取文件失败: " + e.getMessage());
        }
        if (content.isBlank()) {
            throw new IllegalArgumentException("文件为空");
        }
        return content;
    }

    /**
     * 解析 JSON 根节点。
     *
     * @param content 文本内容。
     * @return 根节点。
     */
    private JsonNode parseRoot(String content) {
        try {
            return MAPPER.readTree(content);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("文件不是合法的 JSON");
        }
    }

    /**
     * 取定义节点（兼容 wrapper 的 definition 字段与裸 agent-def.json）。
     *
     * @param root 根节点。
     * @return 定义节点。
     */
    private JsonNode resolveDefNode(JsonNode root) {
        JsonNode defNode = (root != null && root.isObject() && root.has("definition"))
            ? root.get("definition") : root;
        if (defNode == null || !defNode.isObject()) {
            throw new IllegalArgumentException("模板内容格式错误");
        }
        return defNode;
    }

    /**
     * 序列化定义节点（严格：失败按业务错误上抛）。
     *
     * @param defNode 定义节点。
     * @return 定义 JSON。
     */
    private String serializeDefinition(JsonNode defNode) {
        try {
            return MAPPER.writeValueAsString(defNode);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("模板内容序列化失败");
        }
    }

    /**
     * 解析定义（严格：失败按业务错误上抛）。
     *
     * @param defJson 定义 JSON。
     * @return 定义。
     */
    private AgentDefinition parseDefinitionStrict(String defJson) {
        try {
            return MAPPER.readValue(defJson, AgentDefinition.class);
        } catch (IOException e) {
            // 边界兜底：定义解析（Jackson 解析异常）失败时按业务错误上抛
            throw new IllegalArgumentException("模板定义无法解析: " + e.getMessage());
        }
    }

    /**
     * 结构硬校验：agentId 非空 + 章节/流程至少一项非空。
     *
     * @param def 定义。
     */
    private void requireImportable(AgentDefinition def) {
        if (def.getAgentId() == null || def.getAgentId().isBlank()) {
            throw new IllegalArgumentException("模板缺少 agentId，无法导入");
        }
        boolean isStructureEmpty = (def.getTemplate() == null || def.getTemplate().getSections() == null
                || def.getTemplate().getSections().isEmpty())
            && (def.getWorkflow() == null || def.getWorkflow().getNodes() == null
                || def.getWorkflow().getNodes().isEmpty());
        if (isStructureEmpty) {
            throw new IllegalArgumentException("模板章节/流程为空，无法导入");
        }
    }

    /**
     * 软校验：引用技能在当前环境是否存在（缺失不阻断导入，返回提示供选用时手选）。
     *
     * @param def 定义。
     * @return 缺失技能清单。
     */
    private List<String> collectMissingSkills(AgentDefinition def) {
        Set<String> validSkills = skillRepo.findAll().stream()
            .map(SkillEntity::getName).collect(Collectors.toSet());
        List<String> missingSkills = new ArrayList<>();
        if (def.getSkills() != null) {
            for (String s : def.getSkills()) {
                if (s != null && !s.isBlank() && !validSkills.contains(s)) {
                    missingSkills.add(s);
                }
            }
        }
        return missingSkills;
    }

    /**
     * 按 agent_id upsert 模板快照（重复导入仅保留最新一次版本）。
     *
     * @param agentId 智能体ID。
     * @param templateName 模板名。
     * @param defJson 定义 JSON。
     * @return 已保存的实体。
     */
    private AgentTemplateEntity upsert(String agentId, String templateName, String defJson) {
        Optional<AgentTemplateEntity> existing = repo.findByAgentId(agentId);
        AgentTemplateEntity tpl;
        if (existing.isPresent()) {
            tpl = existing.get();
            tpl.setVersion((tpl.getVersion() == null ? 0 : tpl.getVersion()) + 1);
        } else {
            tpl = new AgentTemplateEntity();
            tpl.setId(UUID.randomUUID().toString().replace("-", ""));
            tpl.setAgentId(agentId);
            tpl.setCreatedAt(LocalDateTime.now());
            tpl.setVersion(1);
        }
        tpl.setTemplateName(templateName);
        tpl.setDefinitionJson(stripSensitive(defJson));
        tpl.setSourceDefinitionId(null);  // 导入无来源
        tpl.setUpdatedAt(LocalDateTime.now());
        repo.save(tpl);
        return tpl;
    }

    /**
     * 删除模板（仅删模板快照，不影响源智能体）。 
     *
     * @param id ID。
     */
    public void delete(String id) {
        if (!repo.existsById(id)) {
            throw new NoSuchElementException("Template not found: " + id);
        }
        repo.deleteById(id);
    }

    /**
     * 剥离敏感字段：model.apiKey / model.apiBase（凭证不进模板表，导出/导入对称）。 
     *
     * @param definitionJson 定义JSON。
     * @return 返回处理结果。
     */
    private String stripSensitive(String definitionJson) {
        try {
            JsonNode root = MAPPER.readTree(definitionJson);
            JsonNode model = root.get("model");
            if (model instanceof ObjectNode objectModel) {
                objectModel.remove("apiKey");
                objectModel.remove("apiBase");
            }
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root);
        } catch (JsonProcessingException e) {
            log.warn("stripSensitive failed, keep original: {}", e.getMessage());
            return definitionJson;
        }
    }

    private Map<String, Object> toMap(AgentTemplateEntity t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", t.getId());
        m.put("agentId", t.getAgentId());
        m.put("templateName", t.getTemplateName());
        m.put("version", t.getVersion());
        m.put("definitionJson", t.getDefinitionJson());
        m.put("createdAt", t.getCreatedAt());
        m.put("updatedAt", t.getUpdatedAt());
        return m;
    }
}
