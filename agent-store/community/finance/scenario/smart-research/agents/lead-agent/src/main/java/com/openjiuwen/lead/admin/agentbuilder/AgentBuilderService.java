/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.agentbuilder;

import com.openjiuwen.lead.admin.crypto.AesUtil;
import com.openjiuwen.lead.admin.knowledge.KnowledgeBaseRegistry;
import com.openjiuwen.gateway.config.ModelConfigEntity;
import com.openjiuwen.gateway.config.ModelConfigRepository;
import com.openjiuwen.lead.mcp.McpServiceConfig;
import com.openjiuwen.lead.mcp.McpServiceRegistry;
import com.openjiuwen.lead.orchestrator.RegistryService;
import com.openjiuwen.lead.skill.SkillEntity;
import com.openjiuwen.lead.skill.SkillRepository;
import com.openjiuwen.mvp.builder.AgentBuilderRunner;
import com.openjiuwen.mvp.builder.SkillLoader;
import com.openjiuwen.mvp.model.AgentDefinition;
import com.openjiuwen.mvp.model.AgentDefinition.KbEntry;
import com.openjiuwen.mvp.model.AgentDefinition.McpServerEntry;
import com.openjiuwen.mvp.model.ReportTemplate;
import com.openjiuwen.mvp.model.WorkflowDefinition;
import com.openjiuwen.mvp.runtime.ReportRunner;
import com.openjiuwen.mvp.runtime.modelroute.ModelRoutes;
import com.openjiuwen.mvp.MvpConfig;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import io.minio.errors.MinioException;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Agent Builder 服务 —— 包装 standalone-mvp 的 build/run 能力。
 * 模型配置从数据库 model_config 表读取，Skills 从 MinIO 下载到临时目录。
 *
 * @since v1.0.0
 */
@Service
public class AgentBuilderService {
    private static final Logger log = LoggerFactory.getLogger(AgentBuilderService.class);
    private static final com.fasterxml.jackson.databind.ObjectMapper REVIEW_MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private final AgentDefinitionRepository repo;
    private final ModelConfigRepository modelConfigRepo;
    private final AesUtil aesUtil;
    private final MinioClient minio;
    private final SkillRepository skillRepo;
    private final McpServiceRegistry mcpRegistry;
    private final KnowledgeBaseRegistry kbRegistry;
    private final RegistryService registryService;

    /** 发布前模型语义复核用（走 gateway intent 行解析，见 reviewForPublish）。 */
    private final com.openjiuwen.lead.llm.LlmClient llmClient;
    private final String minioBucket;

    public AgentBuilderService(AgentDefinitionRepository repo,
                               ModelConfigRepository modelConfigRepo,
                               AesUtil aesUtil,
                               MinioClient minio,
                               SkillRepository skillRepo,
                               McpServiceRegistry mcpRegistry,
                               KnowledgeBaseRegistry kbRegistry,
                               RegistryService registryService,
                               com.openjiuwen.lead.llm.LlmClient llmClient,
                               @Value("${minio.bucket:skills}") String minioBucket) {
        this.repo = repo;
        this.modelConfigRepo = modelConfigRepo;
        this.aesUtil = aesUtil;
        this.minio = minio;
        this.skillRepo = skillRepo;
        this.mcpRegistry = mcpRegistry;
        this.kbRegistry = kbRegistry;
        this.registryService = registryService;
        this.llmClient = llmClient;
        this.minioBucket = minioBucket;
    }

    // ===================== 孤儿 draft 清理（2026-10 清理窗，坑 9 残留治理）=====================

    /**
     * 清理被挤掉的同名旧 draft：发布向导每次进入第 2 步都会预热落一条 draft（{@code POST /build}），
     * 中途退出后再进即堆积——历史抽屉「继续编排」只有同名最新一条有意义，旧条纯垃圾
     * （管理面智能体列表只展示 published）。按 agent_name 保留 updatedAt 最新的一条，其余删除；
     * published/archived 不触碰。失败只记日志（纯卫生，不阻断启动）。
     * 启动清一次存量 + 每 6 小时清一次。静态包可见以便单测。
     *
     * @param repo 仓库。
     * @return 删除条数（日志/测试用）
     */
    static int deleteSupersededDrafts(AgentDefinitionRepository repo) {
        try {
            List<AgentDefinitionEntity> drafts = repo.findByStatus("draft");
            Map<String, AgentDefinitionEntity> newest = new HashMap<>();
            for (AgentDefinitionEntity d : drafts) {
                newest.merge(d.getAgentName(), d, (a, b) -> {
                    if (a.getUpdatedAt() == null) {
                        return b;
                    }
                    if (b.getUpdatedAt() == null) {
                        return a;
                    }
                    return b.getUpdatedAt().isAfter(a.getUpdatedAt()) ? b : a;
                });
            }
            int deleted = 0;
            for (AgentDefinitionEntity d : drafts) {
                if (newest.get(d.getAgentName()) != d) {
                    repo.delete(d);
                    deleted++;
                }
            }
            if (deleted > 0) {
                log.info("Swept {} superseded orphan draft(s), kept newest per name", deleted);
            }
            return deleted;
        } catch (DataAccessException e) {
            log.warn("Orphan draft sweep failed (ignored): {}", e.getMessage());
            return 0;
        }
    }

    @PostConstruct
    void sweepDraftsOnStartup() {
        deleteSupersededDrafts(repo);
    }

    @Scheduled(fixedDelay = 6 * 3600_000L)
    void sweepDraftsPeriodically() {
        deleteSupersededDrafts(repo);
    }

    /**
     * 获取解密后的模型配置，供 A2A 下发给子智能体（子智能体无独立配置，全部从框架获取）。
     *
     * @return {provider, model, apiBase, apiKey, temperature, maxTokens} 或空 Map
     */
    public java.util.Map<String, Object> resolveModelConfigForA2a() {
        List<ModelConfigEntity> configs = modelConfigRepo.findByStatus("active");
        if (configs == null || configs.isEmpty()) {
            log.warn("No active model config for A2A, sub-agent will fall back to its own config");
            return java.util.Map.of();
        }
        ModelConfigEntity mc = configs.stream()
            .filter(ModelConfigEntity::isDefault)
            .findFirst()
            .orElse(configs.get(0));

        String apiKey = aesUtil.decrypt(mc.getApiKeyEncrypted());
        java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("provider", mc.getProvider());
        result.put("model", mc.getModel());
        result.put("apiBase", mc.getApiBase());
        result.put("apiKey", apiKey != null ? apiKey : "");
        return result;
    }

    /**
     * 从管理面注入 MCP/KB 配置到 AgentDefinition。
     * 
     * <p><b>检索源定向（2026-09-22 编排页 search_provider）</b>：def 声明检索源时，其他
     * {@code web-search-*} 服务条目不注入——写手工具列表里根本不出现错源工具（确定性首选层）；
     * 非 web-search 服务与 KB 不受影响。未声明=全部注入（存量行为）。工具仍可见的场景
     * （如旧 def 缓存）由 WriterGateRail 定向闸兜底（standalone-mvp 侧）。
     *
     * @param def 定义。
     */
    private void enrichWithMcpAndKb(AgentDefinition def) {
        // MCP servers — 管理面维护的 MCP 服务列表
        List<McpServiceConfig> mcps = mcpRegistry.listAll();
        if (mcps != null && !mcps.isEmpty()) {
            String sp = def.getCapabilities() != null ? def.getCapabilities().getSearchProvider() : null;
            List<McpServerEntry> entries = new ArrayList<>();
            for (McpServiceConfig m : mcps) {
                if (isWebSearchService(m.getName()) && sp != null && !sp.isBlank()
                        && !m.getName().toLowerCase().endsWith(sp.strip().toLowerCase())) {
                    log.info("Def directed retrieval source {}, MCP service {} not injected (not a selected source)",
                        sp, m.getName());
                    continue;
                }
                McpServerEntry entry = new McpServerEntry();
                entry.setId(m.getName());
                entry.setName(m.getName());
                entry.setUrl(m.getEndpoint());
                entries.add(entry);
            }
            def.setMcp(entries);
            log.info("Injected {} MCP servers into agent-def", entries.size());
        }
        // KB — 管理面维护的知识库列表
        var kbs = kbRegistry.listAll();
        if (kbs != null && !kbs.isEmpty()) {
            List<KbEntry> entries = new ArrayList<>();
            for (var kb : kbs) {
                KbEntry entry = new KbEntry();
                entry.setName(kb.getName());
                entries.add(entry);
            }
            def.setKb(entries);
            log.info("Injected {} KBs into agent-def", entries.size());
        }
    }

    /**
     * 管理面 web 搜索服务命名规约（与 fin-mcp-server 端点对应）：web-search-{provider}。 
     *
     * @param serviceName 服务名称。
     * @return 返回布尔结果。
     */
    static boolean isWebSearchService(String serviceName) {
        return serviceName != null && serviceName.toLowerCase(Locale.ROOT).startsWith("web-search-");
    }

    /**
     * 根据 SOP 描述生成 agent-def.json。
     *
     * @param sopDescription SOP描述。
     * @return 返回构建的结果。
     */
    public AgentDefinition build(String sopDescription) {
        return build(sopDescription, "generic");
    }

    /**
     * 构建。
     *
     * @param sopDescription SOP描述。
     * @param reportType 报告类型。
     * @return 返回构建的结果。
     */
    public AgentDefinition build(String sopDescription, String reportType) {
        try {
            MvpConfig.get().reviewEnabled = false;  // M1：模型刷单例退役（平台默认活读），保留 HITL 侧效
            Path skillsDir = resolveSkillsDir();
            SkillLoader skillLoader = new SkillLoader(skillsDir);

            // LLM 编排路径（BuilderDeepAgent）仅服务 legacy 调用——向导已改传确定性 definitionJson
            // 走 buildFromDefinition（零 LLM，见下）。BuilderDeepAgent 凭证经 gateway intent 行解析
            // （!311/!314 收口）；AgentBuilderRunner 的 llmClient 为死参数（构造即抛 LLM_API_KEY 的
            // 源头），已删除。
            com.openjiuwen.gateway.route.Route builderRoute = ModelRoutes.resolve(ModelRoutes.INTENT, null, null);
            AgentBuilderRunner runner = new AgentBuilderRunner(skillsDir);
            AgentDefinition def = runner.build(null, sopDescription, reportType, builderRoute);
            // 重复校验：若 DB 已存在同名 agentId（重新发布），加时间戳后缀确保不重复
            String baseAgentId = def.getAgentId();
            if (baseAgentId != null && getByAgentId(baseAgentId) != null) {
                String newId = baseAgentId + "_" + System.currentTimeMillis();
                def.setAgentId(newId);
                log.info("agentId {} already exists, renamed to {}", baseAgentId, newId);
            }
            enrichWithMcpAndKb(def);
            return def;
        } catch (IOException | DataAccessException | IllegalStateException | IllegalArgumentException e) {
            // 边界兜底：LLM 编排构建混合技能加载（IO）/仓储查重（DAO）/配置与路由解析（运行时）
            log.error("Agent build failed", e);
            throw new AgentOperationException("Agent build failed: " + e.getMessage(), e);
        }
    }

    /**
     * 根据上传的文档 + SOP 描述生成 agent-def.json。
     *
     * @param docPath 文档路径。
     * @param sopDescription SOP描述。
     * @return 返回构建的结果。
     */
    public AgentDefinition build(Path docPath, String sopDescription) {
        return build(docPath, sopDescription, "generic");
    }

    /**
     * 构建。
     *
     * @param docPath 文档路径。
     * @param sopDescription SOP描述。
     * @param reportType 报告类型。
     * @return 返回构建的结果。
     */
    public AgentDefinition build(Path docPath, String sopDescription, String reportType) {
        try {
            MvpConfig.get().reviewEnabled = false;  // M1：模型刷单例退役（平台默认活读），保留 HITL 侧效
            Path skillsDir = resolveSkillsDir();
            SkillLoader skillLoader = new SkillLoader(skillsDir);

            // LLM 文档理解路径（BuilderDeepAgent 读上传文档），凭证经 gateway intent 行解析（!311/!314 收口）。
            com.openjiuwen.gateway.route.Route builderRoute = ModelRoutes.resolve(ModelRoutes.INTENT, null, null);
            AgentBuilderRunner runner = new AgentBuilderRunner(skillsDir);
            return runner.build(docPath, sopDescription, reportType, builderRoute);
        } catch (IOException | DataAccessException | IllegalStateException | IllegalArgumentException e) {
            // 边界兜底：文档理解构建路径混合技能加载（IO）/模型路由与文档读取（运行时）
            log.error("Agent build from doc failed", e);
            throw new AgentOperationException("Agent build failed: " + e.getMessage(), e);
        }
    }

    /**
     * 确定性构建（手动编排零 LLM）：前端 toDefinition 产物直接落库。
     * agentId 为空时确定性生成（report_时间戳），与库中重复自动加后缀（与 LLM 路径同一 dedup）；
     * KB/MCP 注入与 sopDescription 溯源语义与原 LLM 路径一致。
     *
     * @param definitionJson 定义JSON。
     * @param sopDescription SOP描述。
     * @param reportType 报告类型。
     * @return 返回构建源定义的结果。
     */
    public AgentDefinition buildFromDefinition(String definitionJson, String sopDescription, String reportType) {
        // 自由写作**全局唯一**（2026-10-09 用户定「不允许创建新的自由写作」）——拦在**创建**这个唯一入口。
        //
        // ⚠ 为什么不能只拦 publish：本方法产出的 def 紧接着被 controller 存进一个**新 entity**
        //   （`service.save`），于是那个新 entity 自己就带 `freeWriting: true`。publish 的护栏判据是
        //   「entity 本来是不是自由写作」→ 读到的正是它自己 → 判成「保持」而**放行** → 凭空造出第二个。
        //   （可达路径：把自由写作标记为模板 → 「自定义模板」选它 → 预热 build 落新 entity → 发布。）
        //
        // 编辑已有那个**不经过本方法**：「继续编排」复用原 entity id，预热的 startPrewarm 见
        // preparedRef 已 ready 直接跳过。故此处拦死不影响编辑。
        if (isFreeWritingJson(definitionJson)) {
            throw new IllegalStateException("自由写作智能体全局唯一，不能新建（只能在创建页编辑已有的那个）");
        }
        try {
            MvpConfig.get().reviewEnabled = false;  // HITL 侧效与 LLM 路径一致（试跑/build 禁审核）
            AgentDefinition def = REVIEW_MAPPER.readValue(definitionJson, AgentDefinition.class);
            if (def.getAgentId() == null || def.getAgentId().isBlank()) {
                def.setAgentId("report_" + System.currentTimeMillis());
            }
            String baseAgentId = def.getAgentId();
            if (getByAgentId(baseAgentId) != null) {
                String newId = baseAgentId + "_" + System.currentTimeMillis();
                def.setAgentId(newId);
                log.info("agentId {} already exists, renamed to {}", baseAgentId, newId);
            }
            if (sopDescription != null && !sopDescription.isBlank()) {
                def.setSopDescription(sopDescription);
            }
            enrichWithMcpAndKb(def);
            return def;
        } catch (IOException | DataAccessException | IllegalStateException | IllegalArgumentException e) {
            // 边界兜底：确定性构建混合 JSON 解析（IO）/仓储查重（DAO）/注册表注入（运行时）
            log.error("Agent build (deterministic) failed", e);
            throw new AgentOperationException("Agent build failed: " + e.getMessage(), e);
        }
    }

    // ===================== 发布前检查（发布确认页：代码硬校验 + 模型语义复核）=====================

    /**
     * 发布前检查关：
     * <ul>
     *   <li>硬校验（代码，不通过=blocker，前端发布按钮置灰）：智能体名称重复 / 章节依赖顺序（拓扑）/
     *       技能存在性；</li>
     *   <li>语义复核（LLM，建议性不阻断）：章节与技能匹配、章节缺漏、依赖设计合理性——走
     *       {@code LlmClient}（gateway intent 行），失败降级为「本次跳过」，检查关不成为单点故障。</li>
     * </ul>
     *
     * @param agentName 智能体名称。
     * @param definitionJson 定义JSON。
     * @return 返回处理结果。
     */
    public Map<String, Object> reviewForPublish(String agentName, String definitionJson) {
        List<Map<String, Object>> blockers = new ArrayList<>();
        List<Map<String, Object>> suggestions = new ArrayList<>();
        AgentDefinition def;
        try {
            def = REVIEW_MAPPER.readValue(definitionJson, AgentDefinition.class);
        } catch (IOException e) {
            // 边界兜底：定义解析（Jackson 解析异常，含字段类型不匹配）失败兜底为解析 blocker
            log.warn("Agent definition parse failed: {}", e.getMessage());
            blockers.add(Map.of("code", "parse",
                "message", "编排定义无法解析，请返回上一步重新进入发布确认"));
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("ok", false);
            r.put("blockers", blockers);
            r.put("suggestions", suggestions);
            return r;
        }
        Map<String, List<String>> skillDeps = loadSkillDependencies(def);
        checkNameDup(agentName, def, blockers);
        checkDependencyOrder(def, blockers);
        checkSkills(def, blockers);
        checkSkillDepOrder(def, skillDeps, suggestions);
        llmSemanticReview(agentName, def, suggestions, skillDeps);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", blockers.isEmpty());
        result.put("blockers", blockers);
        result.put("suggestions", suggestions);
        return result;
    }

    /**
     * 硬校验①：智能体名称与库中已有定义重复。
     * <p>排除两类：①自身 agentId——向导预热已建实体；②draft 态——发布向导每次进入都会预热落一条
     * draft，中途退出后草稿留在库里且管理面不展示（只见 published），若参与查重，用户发布失败后
     * 重发同名会被隐形草稿永久拦死（2026-09-27 交付预演实锤：两条同名 draft 互相+自拦）。
     * published/archived 照常拦截——同名已发布智能体确实是入口冲突。
     *
     * @param agentName 智能体名称。
     * @param def 定义。
     * @param blockers 阻塞项。
     */
    private void checkNameDup(String agentName, AgentDefinition def, List<Map<String, Object>> blockers) {
        if (agentName == null || agentName.isBlank()) {
            return;
        }
        String ownAgentId = def.getAgentId();
        for (AgentDefinitionEntity e : repo.findAll()) {
            if (ownAgentId != null && !ownAgentId.isBlank() && ownAgentId.equals(e.getAgentId())) {
                continue;
            }
            if ("draft".equals(e.getStatus())) {
                continue;
            }
            if (agentName.equals(e.getAgentName())) {
                blockers.add(Map.of("code", "name_dup",
                    "message", "已有同名智能体「" + agentName + "」，请返回第一步换一个名称再发布，否则管理面与对话入口难以区分"));
                return;
            }
        }
    }

    /**
     * 硬校验②：章节依赖顺序——node 的 dependsOn 必须排在其前（拓扑序），否则运行期被依赖内容尚未生成。 
     *
     * @param def 定义。
     * @param blockers 阻塞项。
     */
    private void checkDependencyOrder(AgentDefinition def, List<Map<String, Object>> blockers) {
        WorkflowDefinition wf = def.getWorkflow();
        if (wf == null || wf.getNodes() == null) {
            return;
        }
        Map<String, String> names = new HashMap<>();  // nodeId → 章节名（提示友好）
        if (def.getTemplate() != null && def.getTemplate().getSections() != null) {
            for (ReportTemplate.Section s : def.getTemplate().getSections()) {
                if (s.getWorkflowNodeId() != null) {
                    names.put(s.getWorkflowNodeId(), s.getName());
                }
            }
        }
        List<WorkflowDefinition.Node> nodes = wf.getNodes();
        Map<String, Integer> order = new HashMap<>();
        for (int i = 0; i < nodes.size(); i++) {
            order.put(nodes.get(i).getId(), i);
        }
        for (WorkflowDefinition.Node n : nodes) {
            if (n.getDependsOn() == null || n.getDependsOn().isEmpty()) {
                continue;
            }
            for (String dep : n.getDependsOn()) {
                Integer di = order.get(dep);
                Integer ni = order.get(n.getId());
                if (di == null || ni == null || di <= ni) {
                    continue;
                }
                blockers.add(Map.of("code", "dep_order",
                    "message", "章节「" + names.getOrDefault(n.getId(), n.getId()) + "」依赖的「"
                        + names.getOrDefault(dep, dep) + "」被排在其后，请回编排页调整章节顺序后再发布"));
            }
        }
    }

    /**
     * 软提示：技能声明的章节依赖（depends_on_chapters）vs 生成顺序——仅建议、不阻断发布。
     *  生成顺序 = 阶段序 + 阶段内顺序：串行阶段内按 chapters 顺序依次写（同一阶段内依赖在前即满足，不提示），
     *  并行阶段内多章并发（依赖与其同阶段并行才提示）。依赖章节排在依赖者之后才提示，避免误报。 
     *
     * @param def 定义。
     * @param skillDeps 技能依赖。
     * @param suggestions 建议列表。
     */
    private void checkSkillDepOrder(AgentDefinition def, Map<String, List<String>> skillDeps,
                                    List<Map<String, Object>> suggestions) {
        if (skillDeps == null || skillDeps.isEmpty()) {
            return;
        }
        WorkflowDefinition wf = def.getWorkflow();
        if (wf == null || wf.getNodes() == null) {
            return;
        }
        Map<String, String> names = collectSectionNames(def);
        Map<String, Integer> nodeOrder = buildNodeOrder(wf);
        Map<String, String> nodeBySkill = buildNodeBySkill(wf.getNodes());
        reportDepOrderViolations(skillDeps, nodeBySkill, nodeOrder, names, suggestions);
    }

    /**
     * 收集 nodeId → 章节名（成稿章号）。
     *
     * @param def 定义。
     * @return nodeId 到章节名的映射。
     */
    private static Map<String, String> collectSectionNames(AgentDefinition def) {
        Map<String, String> names = new HashMap<>();
        if (def.getTemplate() == null || def.getTemplate().getSections() == null) {
            return names;
        }
        for (ReportTemplate.Section s : def.getTemplate().getSections()) {
            if (s.getWorkflowNodeId() != null) {
                names.put(s.getWorkflowNodeId(), s.getName());
            }
        }
        return names;
    }

    /**
     * 全局写作顺序：串行阶段内 chapters 依次递增；并行阶段内同序（并发）。
     *
     * @param wf 工作流定义。
     * @return nodeId 到写作顺序位的映射。
     */
    private static Map<String, Integer> buildNodeOrder(WorkflowDefinition wf) {
        Map<String, Integer> nodeOrder = new HashMap<>();
        if (wf.getPhases() == null || wf.getPhases().isEmpty()) {
            return nodeOrder;
        }
        List<WorkflowDefinition.Phase> phases = new ArrayList<>(wf.getPhases());
        phases.sort(Comparator.comparingInt(WorkflowDefinition.Phase::getPhase));
        int pos = 0;
        for (WorkflowDefinition.Phase p : phases) {
            pos = putPhaseOrder(p, pos, nodeOrder);
        }
        return nodeOrder;
    }

    /**
     * 写入单个章节写作阶段的顺序位。
     *
     * @param p 阶段。
     * @param pos 当前顺序位。
     * @param nodeOrder 顺序位映射。
     * @return 下一个可用顺序位。
     */
    private static int putPhaseOrder(WorkflowDefinition.Phase p, int pos, Map<String, Integer> nodeOrder) {
        if (!"chapter_writing".equals(p.getType()) || p.getChapters() == null) {
            return pos;
        }
        if (Boolean.TRUE.equals(p.getParallel())) {
            for (String nid : p.getChapters()) {
                nodeOrder.put(nid, pos);
            }
            return pos + 1;
        }
        int order = pos;
        for (String nid : p.getChapters()) {
            nodeOrder.put(nid, order++);
        }
        return order;
    }

    /**
     * skill → nodeId（同技能多章取首个，罕见场景精度可接受）。
     *
     * @param nodes 工作流节点。
     * @return skill 名到 nodeId 的映射。
     */
    private static Map<String, String> buildNodeBySkill(List<WorkflowDefinition.Node> nodes) {
        Map<String, String> nodeBySkill = new HashMap<>();
        for (WorkflowDefinition.Node n : nodes) {
            if (n.getSkill() != null && !n.getSkill().isBlank() && !nodeBySkill.containsKey(n.getSkill())) {
                nodeBySkill.put(n.getSkill(), n.getId());
            }
        }
        return nodeBySkill;
    }

    /**
     * 逐条比对依赖与写作顺序，倒置时追加软提示。
     *
     * @param skillDeps 技能依赖。
     * @param nodeBySkill skill 到 nodeId 的映射。
     * @param nodeOrder nodeId 到写作顺序位的映射。
     * @param names nodeId 到章节名的映射。
     * @param suggestions 建议列表。
     */
    private static void reportDepOrderViolations(Map<String, List<String>> skillDeps, Map<String, String> nodeBySkill,
            Map<String, Integer> nodeOrder, Map<String, String> names, List<Map<String, Object>> suggestions) {
        for (Map.Entry<String, List<String>> e : skillDeps.entrySet()) {
            String skillNode = nodeBySkill.get(e.getKey());
            Integer skillPos = skillNode != null ? nodeOrder.get(skillNode) : null;
            if (skillPos == null) {
                continue;
            }
            for (String depSkill : e.getValue()) {
                String depNode = nodeBySkill.get(depSkill);
                if (depNode == null) {
                    continue; // 依赖技能不在本编排，跳过
                }
                Integer depPos = nodeOrder.get(depNode);
                if (depPos != null && depPos >= skillPos) {
                    suggestions.add(depOrderSuggestion(names, skillNode, depNode));
                }
            }
        }
    }

    /**
     * 构造依赖倒置软提示。
     *
     * @param names nodeId 到章节名的映射。
     * @param skillNode 依赖者的 nodeId。
     * @param depNode 被依赖者的 nodeId。
     * @return 提示项。
     */
    private static Map<String, Object> depOrderSuggestion(Map<String, String> names, String skillNode,
                                                          String depNode) {
        String cn = names.getOrDefault(skillNode, skillNode);
        String dn = names.getOrDefault(depNode, depNode);
        return Map.of("code", "skill_dep_order",
            "message", "章节「" + cn + "」绑定的技能声明依赖「" + dn + "」，但「" + dn
                + "」排在其后（或与其并行），建议把「" + dn + "」拖到「" + cn + "」之前");
    }

    /**
     * 硬校验③：章节绑定的技能必须存在（防技能被删后发布出跑不起来的智能体）。 
     *
     * @param def 定义。
     * @param blockers 阻塞项。
     */
    private void checkSkills(AgentDefinition def, List<Map<String, Object>> blockers) {
        if (def.getSkills() == null || def.getSkills().isEmpty()) {
            blockers.add(Map.of("code", "skill_empty",
                "message", "没有任何章节绑定技能，发布后无法生成内容，请回编排页为每章选择技能"));
            return;
        }
        Set<String> valid = skillRepo.findAll().stream()
            .map(SkillEntity::getName).collect(java.util.stream.Collectors.toSet());
        for (String s : def.getSkills()) {
            if (!valid.contains(s)) {
                blockers.add(Map.of("code", "skill_missing",
                    "message", "章节绑定的技能「" + s + "」不存在或已删除，请回编排页重新选择"));
            }
        }
    }

    /**
     * 软检查④：模型语义复核（章节与技能匹配/章节缺漏/生成顺序与依赖），建议性；失败降级跳过不阻断。
     *  <p>喂给模型的信息要完整且标注清楚维度：成稿章号顺序（template.sections）、生成顺序（workflow.phases+并行标记）、
     *  依赖关系（dependsOn）三者分开给，避免模型把「成稿章号」误当「生成顺序」臆测出依赖倒置（矛盾结论）。
     *  依赖顺序本身由硬校验 {@link #checkDependencyOrder} 把关，这里只做业务合理性复核。 
     *
     * @param agentName 智能体名称。
     * @param def 定义。
     * @param suggestions 建议列表。
     * @param skillDeps 技能依赖。
     */
    private void llmSemanticReview(String agentName, AgentDefinition def, List<Map<String, Object>> suggestions,
                                 Map<String, List<String>> skillDeps) {
        try {
            Map<String, String> nodeName = new LinkedHashMap<>();
            Map<String, String> nodeSkill = new LinkedHashMap<>();
            fillNodeSkill(def, nodeSkill);
            StringBuilder finalOrder = buildFinalOrder(def, nodeName, nodeSkill);
            StringBuilder genOrder = buildGenOrder(def, nodeName);
            StringBuilder deps = buildDeps(def, nodeName);
            StringBuilder skillDepsDesc = buildSkillDepsDesc(def, nodeName, skillDeps);
            StringBuilder existing = buildExistingSummary();
            String user = buildReviewUserPrompt(new ReviewPromptSpec(agentName, def, finalOrder, genOrder,
                deps, skillDepsDesc, existing));
            String system = buildReviewSystemPrompt(def);
            String reply = llmClient.chat(system, user, 0.2).orElse(null);
            if (reply == null || reply.isBlank()) {
                throw new IllegalStateException("模型空回复");
            }
            collectLlmIssues(cleanReply(reply), suggestions);
        } catch (IOException | DataAccessException | IllegalStateException | IllegalArgumentException e) {
            // 边界兜底：混合 Jackson 解析（IO）/仓储枚举（DAO）/模型空回复与编排校验（运行时），失败降级跳过
            log.warn("LLM semantic review skipped: {}", e.getMessage());
            suggestions.add(Map.of("code", "llm_skipped",
                "message", "模型复核本次未完成（模型暂不可用），基础校验已通过，不影响发布"));
        }
    }

    /**
     * 收集 nodeId → skill（仅保留有技能的节点）。
     *
     * @param def 定义。
     * @param nodeSkill 待填充的映射。
     */
    private static void fillNodeSkill(AgentDefinition def, Map<String, String> nodeSkill) {
        if (def.getWorkflow() == null || def.getWorkflow().getNodes() == null) {
            return;
        }
        for (WorkflowDefinition.Node n : def.getWorkflow().getNodes()) {
            if (n.getId() != null && n.getSkill() != null && !n.getSkill().isBlank()) {
                nodeSkill.put(n.getId(), n.getSkill());
            }
        }
    }

    /**
     * ① 成稿章节顺序（最终报告目录章号），同时回填 nodeId → 章节名。
     *
     * @param def 定义。
     * @param nodeName 待回填的 nodeId 到章节名映射。
     * @param nodeSkill nodeId 到 skill 的映射。
     * @return 成稿章节顺序描述。
     */
    private static StringBuilder buildFinalOrder(AgentDefinition def, Map<String, String> nodeName,
            Map<String, String> nodeSkill) {
        StringBuilder finalOrder = new StringBuilder();
        if (def.getTemplate() == null || def.getTemplate().getSections() == null) {
            return finalOrder;
        }
        int i = 1;
        for (ReportTemplate.Section s : def.getTemplate().getSections()) {
            nodeName.put(s.getWorkflowNodeId(), s.getName());
            String skill = s.getWorkflowNodeId() != null ? nodeSkill.get(s.getWorkflowNodeId()) : null;
            finalOrder.append(i++).append(". ").append(s.getName())
                .append(skill == null || skill.isBlank() ? "" : "（技能：" + skill + "）").append('\n');
        }
        return finalOrder;
    }

    /**
     * ② 生成顺序（工作流执行阶段，含并行/串行标记）。
     *
     * @param def 定义。
     * @param nodeName nodeId 到章节名的映射。
     * @return 生成顺序描述。
     */
    private static StringBuilder buildGenOrder(AgentDefinition def, Map<String, String> nodeName) {
        StringBuilder genOrder = new StringBuilder();
        if (def.getWorkflow() == null || def.getWorkflow().getPhases() == null
                || def.getWorkflow().getPhases().isEmpty()) {
            genOrder.append("（未声明分阶段，按节点依赖顺序执行）");
            return genOrder;
        }
        List<WorkflowDefinition.Phase> phases = new ArrayList<>(def.getWorkflow().getPhases());
        phases.sort(Comparator.comparingInt(WorkflowDefinition.Phase::getPhase));
        int pi = 1;
        boolean isAny = false;
        for (WorkflowDefinition.Phase p : phases) {
            if (!"chapter_writing".equals(p.getType())) {
                continue;
            }
            isAny = true;
            genOrder.append(phaseLine(pi++, p, nodeName));
        }
        if (!isAny) {
            genOrder.append("（无 chapter_writing 阶段）");
        }
        return genOrder;
    }

    /**
     * 单个阶段的生成顺序描述行。
     *
     * @param index 阶段序号。
     * @param p 阶段。
     * @param nodeName nodeId 到章节名的映射。
     * @return 描述行。
     */
    private static String phaseLine(int index, WorkflowDefinition.Phase p, Map<String, String> nodeName) {
        List<String> names = new ArrayList<>();
        if (p.getChapters() != null) {
            for (String nid : p.getChapters()) {
                names.add(nodeName.getOrDefault(nid, nid));
            }
        }
        return "第" + index + "阶段" + (Boolean.TRUE.equals(p.getParallel()) ? "（并行）" : "（串行）")
            + "：" + String.join("、", names) + '\n';
    }

    /**
     * ③ 章节依赖关系（dependsOn，硬校验已把关，这里仅供模型参照）。
     *
     * @param def 定义。
     * @param nodeName nodeId 到章节名的映射。
     * @return 依赖关系描述。
     */
    private static StringBuilder buildDeps(AgentDefinition def, Map<String, String> nodeName) {
        StringBuilder deps = new StringBuilder();
        if (def.getWorkflow() == null || def.getWorkflow().getNodes() == null) {
            return deps;
        }
        for (WorkflowDefinition.Node n : def.getWorkflow().getNodes()) {
            if (n.getDependsOn() == null || n.getDependsOn().isEmpty()) {
                continue;
            }
            deps.append(depLine(n.getId(), n.getDependsOn(), nodeName));
        }
        return deps;
    }

    /**
     * 单条「节点 ← 依赖 ← 依赖项」描述行（依赖项按名称映射）。
     *
     * @param nodeId 节点 ID。
     * @param dependsOn 依赖项 ID 列表。
     * @param names ID 到名称的映射。
     * @return 描述行。
     */
    private static String depLine(String nodeId, List<String> dependsOn, Map<String, String> names) {
        List<String> depNames = new ArrayList<>();
        for (String d : dependsOn) {
            depNames.add(names.getOrDefault(d, d));
        }
        return names.getOrDefault(nodeId, nodeId) + " ← 依赖 ← " + String.join("、", depNames) + '\n';
    }

    /**
     * ④ 技能声明的章节依赖（depends_on_chapters，权威数据流依赖，从 skill.schema.yaml 解析）。
     *
     * @param def 定义。
     * @param nodeName nodeId 到章节名的映射。
     * @param skillDeps 技能依赖。
     * @return 技能依赖描述。
     */
    private static StringBuilder buildSkillDepsDesc(AgentDefinition def, Map<String, String> nodeName,
            Map<String, List<String>> skillDeps) {
        Map<String, String> skillChapterName = skillChapterNames(def, nodeName);
        StringBuilder skillDepsDesc = new StringBuilder();
        for (Map.Entry<String, List<String>> e : skillDeps.entrySet()) {
            if (e.getValue() == null || e.getValue().isEmpty()) {
                continue;
            }
            skillDepsDesc.append(depLine(e.getKey(), e.getValue(), skillChapterName));
        }
        return skillDepsDesc;
    }

    /**
     * skill 名 → 章节名。
     *
     * @param def 定义。
     * @param nodeName nodeId 到章节名的映射。
     * @return skill 名到章节名的映射。
     */
    private static Map<String, String> skillChapterNames(AgentDefinition def, Map<String, String> nodeName) {
        Map<String, String> map = new LinkedHashMap<>();
        if (def.getWorkflow() == null || def.getWorkflow().getNodes() == null) {
            return map;
        }
        for (WorkflowDefinition.Node n : def.getWorkflow().getNodes()) {
            if (n.getSkill() != null && !n.getSkill().isBlank()) {
                map.put(n.getSkill(), nodeName.getOrDefault(n.getId(), n.getSkill()));
            }
        }
        return map;
    }

    /**
     * 系统中已有智能体摘要（最多列前 20 个）。
     *
     * @return 已有智能体摘要。
     */
    private StringBuilder buildExistingSummary() {
        StringBuilder existing = new StringBuilder();
        int c = 0;
        for (AgentDefinitionEntity e : repo.findAll()) {
            if (c++ >= 20) {
                existing.append("…（仅列前 20 个）");
                break;
            }
            existing.append(e.getAgentName()).append("；");
        }
        return existing;
    }

    /**
     * 拼装语义复核的 user 提示词（G.MET.01：7 参收敛为 ReviewPromptSpec 参数对象，拼装内容逐字不变）。
     *
     * @param spec 提示词素材包。
     * @return user 提示词。
     */
    private static String buildReviewUserPrompt(ReviewPromptSpec spec) {
        return "智能体名称：" + spec.agentName()
            + "\n说明：" + (spec.def().getDescription() == null || spec.def().getDescription().isBlank() ? "（无）"
                    : spec.def().getDescription())
            + "\n【成稿章节顺序（最终报告目录）】\n" + spec.finalOrder()
            + (spec.def().isFreeWriting()
                ? "（自由写作：大纲由对话确定、运行时生成——此处为空属设计使然）\n" : "")
            + "\n【生成顺序（工作流执行阶段）】\n" + spec.genOrder()
            + (spec.def().isFreeWriting()
                ? "（自由写作：无静态阶段，写作 DAG 在用户确认大纲时运行时生成——属设计使然）\n" : "")
            + "\n【章节依赖关系】\n"
            + (spec.deps().length() > 0 ? spec.deps() : "（无显式章节间依赖，各章仅依赖取材阶段）")
            + "\n【技能声明的章节依赖（depends_on_chapters）】\n"
            + (spec.skillDepsDesc().length() > 0 ? spec.skillDepsDesc() : "（无）")
            + "\n系统中已有智能体：" + spec.existing() + "\n请复核上述编排。";
    }

    /**
     * 语义复核提示词素材包（G.MET.01 参数对象：buildReviewUserPrompt 7 参收敛，组件顺序与原参数一致）。
     *
     * @param agentName 智能体名称。
     * @param def 定义。
     * @param finalOrder 成稿章节顺序。
     * @param genOrder 生成顺序。
     * @param deps 章节依赖关系。
     * @param skillDepsDesc 技能声明的章节依赖。
     * @param existing 已有智能体摘要。
     */
    private record ReviewPromptSpec(String agentName, AgentDefinition def, CharSequence finalOrder,
            CharSequence genOrder, CharSequence deps, CharSequence skillDepsDesc, CharSequence existing) {
    }

    /**
     * 清洗模型回复中的 markdown 代码块包裹，仅保留 JSON 主体。
     *
     * @param reply 模型原始回复。
     * @return 清洗后的 JSON 文本。
     */
    private static String cleanReply(String reply) {
        String cleaned = reply.trim();
        if (cleaned.startsWith("```")) {
            cleaned = cleaned.replaceAll("^```(json)?\\s*", "").replaceAll("```\\s*$", "").trim();
        }
        int l = cleaned.indexOf('{');
        int r = cleaned.lastIndexOf('}');
        if (l >= 0 && r > l) {
            cleaned = cleaned.substring(l, r + 1);
        }
        return cleaned;
    }

    /**
     * 解析模型回复中的 issues，追加为软建议。
     *
     * @param json 清洗后的 JSON 文本。
     * @param suggestions 建议列表。
     * @throws IOException JSON 解析失败。
     */
    private static void collectLlmIssues(String json, List<Map<String, Object>> suggestions) throws IOException {
        for (com.fasterxml.jackson.databind.JsonNode it : REVIEW_MAPPER.readTree(json).path("issues")) {
            String msg = it.asText("");
            if (!msg.isBlank()) {
                suggestions.add(Map.of("code", "llm", "message", msg));
            }
        }
    }

    /**
     * 构建发布前语义复核的 system 提示词。
     *
     * @param def 定义。
     * @return 返回 system 提示词。
     */
    private String buildReviewSystemPrompt(AgentDefinition def) {
        return "你是报告智能体编排的审查助手。用户手动编排了一个报告智能体，请从业务合理性角度做发布前复核。"
            + "重要：「成稿章节顺序」是最终报告目录的章号顺序，「生成顺序」是实际写作的执行阶段顺序，两者是不同维度、不要求一致"
            + "（例如目录里「结论」排最后，但生成时可以先写）。"
            + (def.isFreeWriting()
                ? "**本智能体是「自由写作」类型**：章节大纲由对话动态确定，写作 DAG 在用户确认大纲时**运行时生成**，"
                    + "因此它**故意没有静态 workflow / 阶段 / 章节**——「没有 chapter_writing 阶段」「成稿章节为空」"
                    + "都是设计使然，**不是缺陷，请勿作为问题提出**，也不要据此推测「无法成稿或导出」。"
                : "")
            + "重点检查：1) 章节名与其绑定技能的职责是否匹配（如「盈利预测」不应绑定行业分析类技能）；"
            + "2) 章节设置是否有明显缺漏或重复；3) 生成顺序是否满足「技能声明的章节依赖」（被依赖章节应先于依赖章节生成；以「技能声明的章节依赖」为准，勿臆测依赖）；"
            + "4) 其他可能影响报告质量的风险。"
            + "只输出 JSON，格式：{\"issues\":[\"问题或建议\"]}，不要输出任何其他内容；没有问题输出 {\"issues\":[]}。";
    }

    /**
     * 加载 def 引用技能的 depends_on_chapters（skillName → 依赖的 skillName 列表），供模型复核参照。
     *  从 MinIO 下载技能并解析 skill.schema.yaml；任何异常降级为空 map，绝不阻断复核。 
     *
     * @param def 定义。
     * @return 返回处理结果。
     */
    private Map<String, List<String>> loadSkillDependencies(AgentDefinition def) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        try {
            Set<String> used = def.getSkills() != null ? new HashSet<>(def.getSkills()) : Set.of();
            Path skillsDir = resolveSkillsDir();
            SkillLoader loader = new SkillLoader(skillsDir);
            for (SkillLoader.SkillInfo si : loader.getSkills()) {
                if (!used.contains(si.name())) {
                    continue;
                }
                if (si.schema() == null) {
                    continue;
                }
                Object dep = si.schema().get("depends_on_chapters");
                if (dep instanceof List<?> list && !list.isEmpty()) {
                    List<String> deps = new ArrayList<>();
                    for (Object o : list) {
                        deps.add(String.valueOf(o));
                    }
                    result.put(si.name(), deps);
                }
            }
        } catch (IOException | DataAccessException | IllegalStateException | IllegalArgumentException e) {
            // 边界兜底：技能目录加载（IO）/仓储枚举（DAO）/技能清单解析（运行时），失败降级为空 map 不阻断复核
            log.warn("loadSkillDependencies failed (skill deps omitted from review): {}", e.getMessage());
        }
        return result;
    }

    /**
     * 保存 agent 定义到数据库。
     *
     * @param agentId 智能体ID。
     * @param agentName 智能体名称。
     * @param reportType 报告类型。
     * @param definitionJson 定义JSON。
     * @param createdBy 参数 createdBy。
     * @return 返回保存的结果。
     */
    public AgentDefinitionEntity save(String agentId, String agentName, String reportType,
                                       String definitionJson, String createdBy) {
        AgentDefinitionEntity entity = new AgentDefinitionEntity();
        entity.setId(UUID.randomUUID().toString().replace("-", ""));
        entity.setAgentId(agentId);
        entity.setAgentName(agentName);
        entity.setReportType(reportType);
        entity.setDefinitionJson(definitionJson);
        entity.setStatus("draft");
        entity.setVersion(1);
        entity.setCreatedBy(createdBy);
        return repo.save(entity);
    }

    /**
     * 更新 agent 定义。
     *
     * @param id ID。
     * @param definitionJson 定义JSON。
     * @return 返回更新的结果。
     */
    public AgentDefinitionEntity update(String id, String definitionJson) {
        AgentDefinitionEntity entity = repo.findById(id)
            .orElseThrow(() -> new java.util.NoSuchElementException("Agent definition not found: " + id));
        entity.setDefinitionJson(definitionJson);
        entity.setUpdatedAt(java.time.LocalDateTime.now());
        return repo.save(entity);
    }

    /**
     * 发布 agent：写入 agents 表（注册表），状态改为 published。
     *
     * @param definitionJson 可选；非空时先落库再发布——修复"可视化编辑不落库"P0：
     *                        前端 commitDef 只改本地 state，发布须把编辑后的 def 一并带上来原子持久化，
     *                        否则发布的是 build 时的 AI 初版（parallel toggle / outline_gate 等编辑全丢）。
     * @param id ID。
     * @param agentNameOverride 智能体名称覆盖。
     * @return 返回发布的结果。
     */
    public AgentDefinitionEntity publish(String id, String agentNameOverride, String definitionJson) {
        AgentDefinitionEntity entity = repo.findById(id)
            .orElseThrow(() -> new java.util.NoSuchElementException("Agent definition not found: " + id));

        // 自由写作**双向护栏**（2026-10-09 用户定「全局唯一，不允许创建新的」）：
        // ⚠ 必须在下面覆盖 definitionJson **之前**读旧值，否则判不出「本来是不是」。
        //   ① 传入 freeWriting=true 但本来不是 → 凭空造出第二个自由写作智能体
        //   ② 本来 freeWriting=true 但传入不是 → 把自由写作改成普通智能体（另一种「删除」）
        boolean isFreeBefore = isFreeWritingJson(entity.getDefinitionJson());
        boolean isGoingFree = isFreeWritingJson(
            definitionJson != null && !definitionJson.isBlank() ? definitionJson : entity.getDefinitionJson());
        if (isGoingFree && !isFreeBefore) {
            throw new IllegalStateException("自由写作智能体全局唯一，不允许新建或改造出第二个");
        }
        if (isFreeBefore && !isGoingFree) {
            throw new IllegalStateException("自由写作智能体不允许改成普通智能体（全局唯一，且创建页不提供重建入口）");
        }

        // 编辑后的 def 先落库（原子：落库与发布在同一事务内，落库失败不污染注册表）
        if (definitionJson != null && !definitionJson.isBlank()) {
            entity.setDefinitionJson(definitionJson);
        }

        try {
            AgentDefinition def = REVIEW_MAPPER.readValue(entity.getDefinitionJson(), AgentDefinition.class);
            String agentId = def.getAgentId();
            // 从 agent-def.json 取 agentName（优先）或 entity 的 agentName
            String agentName = (agentNameOverride != null && !agentNameOverride.isBlank())
                ? agentNameOverride
                : (entity.getAgentName() != null ? entity.getAgentName() : "未命名");
            // 更新 entity 的 agentName
            if (agentNameOverride != null && !agentNameOverride.isBlank()) {
                entity.setAgentName(agentNameOverride);
            }

            // 1. 写入 agents 表（框架注册）
            RegistryService.AgentEntry entry = new RegistryService.AgentEntry();
            entry.setAgentId(agentId);
            entry.setDisplayName(agentName);
            entry.setEndpoint("internal://example.internal/" + agentId);
            // 版本统一 major.minor 格式：definitions.version 存整数（1/2），展示为 "1.0"/"2.0"
            entry.setVersion(entity.getVersion() == null ? "1.0" : entity.getVersion() + ".0");
            entry.setIntents(List.of(entity.getReportType() != null ? entity.getReportType() : "report"));
            entry.setTags(List.of(agentName));
            entry.setCapabilities(List.of("生成" + agentName));
            entry.setStatus("online");
            // 能力描述：优先取编排模型生成的 description（结构化能力描述+区分度，供 cap 路由识别），
            // 落回 sopDescription（用户原话）。缺失则该 agent 无法被 cap 路由选中。截断避免 prompt 膨胀。
            String desc = def.getDescription() != null && !def.getDescription().isBlank()
                ? def.getDescription() : def.getSopDescription();
            if (desc != null && desc.length() > 300) {
                desc = desc.substring(0, 300);
            }
            entry.setDescription(desc);
            registryService.register(entry);
            log.info("Agent registered: {} @ {}", agentId, entry.getEndpoint());
        } catch (IOException | DataAccessException | IllegalStateException | IllegalArgumentException e) {
            // 边界兜底：JSON 解析（IO）+ 注册表写入（DAO/运行时）
            log.error("Failed to register agent: {}", e.getMessage());
            throw new AgentOperationException("Publish failed: " + e.getMessage(), e);
        }

        entity.setStatus("published");
        entity.setUpdatedAt(java.time.LocalDateTime.now());
        return repo.save(entity);
    }

    /**
     * {@code definitionJson} → {@code freeWriting} 标志；空/解析失败按 false。
     * 
     * <p>容错口径与 {@link #delete} 的 agentId 解析一致（解析失败不拦，保持既有行为）；
     * 静态包可见便于直测。
     *
     * @param definitionJson 定义JSON。
     * @return 返回布尔结果。
     */
    static boolean isFreeWritingJson(String definitionJson) {
        if (definitionJson == null || definitionJson.isBlank()) {
            return false;
        }
        try {
            AgentDefinition def = REVIEW_MAPPER.readValue(definitionJson, AgentDefinition.class);
            return def != null && def.isFreeWriting();
        } catch (IOException e) {
            // 边界兜底：定义解析（Jackson 解析异常）失败按非自由写作处理
            return false;
        }
    }

    /**
     * 删除 agent 定义：注销注册 + 删定义行。
     * 
     * <p><b>自由写作不可删</b>（2026-10-09 用户定「全局唯一 + 不允许删除」）：它没有重建入口——
     * 创建页不提供「新建自由写作」（新建的 agent 拿不到 {@code freeWriting} 标志），删了只能裸 SQL 再造。
     * guard 放在一切副作用之前（注销注册表/删行都不执行）。
     *
     * @param id ID。
     */
    @org.springframework.transaction.annotation.Transactional
    public void delete(String id) {
        AgentDefinitionEntity entity = repo.findById(id)
            .orElseThrow(() -> new java.util.NoSuchElementException("Agent definition not found: " + id));
        // 从 definition_json 取 agentId（注册表按 agentId 关联）
        AgentDefinition def = null;
        try {
            def = REVIEW_MAPPER.readValue(entity.getDefinitionJson(), AgentDefinition.class);
        } catch (IOException ignored) {
            // 边界兜底：定义解析（Jackson 解析异常）失败时 def 保持 null，不拦截删除
        }
        if (def != null && def.isFreeWriting()) {
            throw new IllegalStateException("自由写作智能体不可删除（全局唯一，且创建页不提供重建入口）");
        }
        String agentId = def == null ? null : def.getAgentId();
        // 1. 注销 agents 表 + 内存 L1（deregister 删同 agentId 所有副本）
        if (agentId != null && !agentId.isBlank()) {
            registryService.deregister(agentId);
        }
        // 2. 删 agent_definitions 行
        repo.delete(entity);
        log.info("Agent deleted: id={} agentId={}", id, agentId);
    }

    /**
     * 查询所有 agent 定义。
     *
     * @return 返回列表全部的结果。
     */
    public List<AgentDefinitionEntity> listAll() {
        return repo.findAll();
    }

    /**
     * 查询单个 agent 定义。
     *
     * @param id ID。
     * @return 返回ID对应的结果。
     */
    public AgentDefinitionEntity getById(String id) {
        return repo.findById(id).orElse(null);
    }

    /**
     * 按智能体ID获取。
     *
     * @param agentId 智能体ID。
     * @return 返回智能体ID对应的结果。
     */
    public AgentDefinitionEntity getByAgentId(String agentId) {
        return repo.findFirstByAgentIdAndStatusOrderByUpdatedAtDesc(agentId, "published").orElse(null);
    }

    private Path resolveSkillsDir() {
        // 尝试从 MinIO 下载 skills 到临时目录
        List<SkillEntity> skills = skillRepo.findAll();
        if (skills.isEmpty()) {
            log.info("No skills in DB, using local directory");
            return resolveLocalSkillsDir();
        }

        try {
            Path tmpDir = Files.createTempDirectory("skills-");
            int count = 0;
            for (SkillEntity sk : skills) {
                if (!"published".equals(sk.getStatus())) {
                    continue;
                }
                try {
                    String objName = sk.getName() + ".zip";
                    Path zipPath = tmpDir.resolve(objName);
                    try (InputStream is = minio.getObject(GetObjectArgs.builder()
                            .bucket(minioBucket).object(objName).build())) {
                        Files.copy(is, zipPath, StandardCopyOption.REPLACE_EXISTING);
                    }
                    // 解压到以 skill 名命名的子目录
                    Path skillDir = tmpDir.resolve(sk.getName());
                    Files.createDirectories(skillDir);
                    try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(zipPath))) {
                        ZipEntry entry;
                        while ((entry = zis.getNextEntry()) != null) {
                            Path outPath = skillDir.resolve(entry.getName());
                            if (entry.isDirectory()) {
                                Files.createDirectories(outPath);
                            } else {
                                Files.createDirectories(outPath.getParent());
                                Files.copy(zis, outPath, StandardCopyOption.REPLACE_EXISTING);
                            }
                        }
                    }
                    Files.deleteIfExists(zipPath);
                    count++;
                } catch (IOException | MinioException | InvalidKeyException | NoSuchAlgorithmException e) {
                    // 边界兜底：MinIO 下载（MinIO/IO/鉴权）+ 解压（IO），单技能失败跳过继续
                    log.warn("Failed to download skill {}: {}", sk.getName(), e.getMessage());
                }
            }
            log.info("Downloaded {} skills from MinIO to {}", count, tmpDir);
            if (count > 0) {
                return tmpDir;
            }
        } catch (IOException e) {
            // 边界兜底：临时目录创建（IO）失败，回退本地目录（单个 skill 的 MinIO/解压异常已在内层自吞）
            log.warn("Failed to download skills from MinIO: {}", e.getMessage());
        }
        return resolveLocalSkillsDir();
    }

    /**
     * 从 MinIO 下载 skills 到临时目录（运行时用，不 fallback 到本地 jar）。
     * 下载不到任何 skill 时抛异常——skills 必须从 MinIO 拿，不能写死在 jar 里。
     *
     * @return 临时目录路径（每个 skill 一个子目录，内含 skill.schema.yaml + SKILL.md）
     * @throws IllegalStateException 无 skills 或全部下载失败
     */
    public Path resolveSkillsForRuntime() {
        return resolveSkillsForRuntime(Set.of());
    }

    /**
     * 同 {@link #resolveSkillsForRuntime()}，但按 {@code def.commonSkills} 分流：公共 skill 名
     * 下载到 {@code tmpDir/common/<name>/}（供 DeepAgent 协调层经 skillDirectories 注入 SkillUseRail），
     * 其余章节 skill 下载到 {@code tmpDir/<name>/}（供 SkillLoader 转章节模板）。
     * <p>不靠 common- 前缀命名约定，靠 agent-def 显式声明哪些是公共 skill。def 为 null 或无 commonSkills
     * 时退化为全部平铺（与原行为一致）。
     *
     * @param def 定义。
     * @return 返回处理结果。
     */
    public Path resolveSkillsForRuntime(AgentDefinition def) {
        Set<String> common = (def != null && def.getCommonSkills() != null)
            ? new HashSet<>(def.getCommonSkills()) : Set.of();
        // 只下载该 agent 声明的 skill（def.skills = 章节 skill + def.commonSkills = 公共 skill），
        // 过滤掉其它 agent 的 skill（防串台：投价 agent 不该下到 EDD 的 chapter skill）。
        // def 为 null 或 skills 空 → 退化为全部（与原行为一致，向后兼容）。
        Set<String> allowed = null;
        if (def != null && def.getSkills() != null && !def.getSkills().isEmpty()) {
            allowed = new HashSet<>(def.getSkills());
            allowed.addAll(common);
        }
        return resolveSkillsForRuntime(common, allowed);
    }

    private Path resolveSkillsForRuntime(Set<String> commonSkills) {
        return resolveSkillsForRuntime(commonSkills, null);
    }

    private Path resolveSkillsForRuntime(Set<String> commonSkills, Set<String> allowedSkills) {
        List<SkillEntity> skills = skillRepo.findAll();
        if (skills.isEmpty()) {
            throw new IllegalStateException("No skills registered in DB — cannot run report without skills");
        }

        try {
            Path tmpDir = Files.createTempDirectory("skills-runtime-");
            int count = 0;
            for (SkillEntity sk : skills) {
                if (!isRunnableSkill(sk, allowedSkills)) {
                    continue;
                }
                if (extractSkill(sk, tmpDir, commonSkills)) {
                    count++;
                }
            }
            if (count == 0) {
                throw new IllegalStateException("Failed to download any skills from MinIO — cannot run report");
            }
            log.info("Downloaded {} skills from MinIO to {} for runtime (commonSkills={})", count, tmpDir,
                    commonSkills);
            return tmpDir;
        } catch (IllegalStateException e) {
            throw e;
        } catch (IOException e) {
            // 边界兜底：临时目录创建（IO）失败，统一包装为 IllegalStateException
            throw new IllegalStateException("Failed to download skills from MinIO: " + e.getMessage(), e);
        }
    }

    /**
     * 判断技能是否需要下载：仅已发布，且（allowedSkills 为 null 或已声明）。
     *
     * @param sk 技能实体。
     * @param allowedSkills 允许的技能名（null=全部，向后兼容）。
     * @return 需要下载返回 true。
     */
    private static boolean isRunnableSkill(SkillEntity sk, Set<String> allowedSkills) {
        if (!"published".equals(sk.getStatus())) {
            return false;
        }
        // 只下载该 agent 声明的 skill（allowedSkills=null=全部，向后兼容）
        return allowedSkills == null || allowedSkills.contains(sk.getName());
    }

    /**
     * 下载并解压单个技能到运行时临时目录，失败仅告警跳过。
     *
     * @param sk 技能实体。
     * @param tmpDir 运行时临时目录。
     * @param commonSkills 公共技能集合（分流到 common/）。
     * @return 成功解压返回 true。
     */
    private boolean extractSkill(SkillEntity sk, Path tmpDir, Set<String> commonSkills) {
        try {
            String objName = sk.getName() + ".zip";
            Path zipPath = tmpDir.resolve(objName);
            try (InputStream is = minio.getObject(GetObjectArgs.builder()
                    .bucket(minioBucket).object(objName).build())) {
                Files.copy(is, zipPath, StandardCopyOption.REPLACE_EXISTING);
            }
            // 公共 skill 分流到 common/（协调层用），章节 skill 平铺（SkillLoader 转 template）
            boolean isCommon = commonSkills.contains(sk.getName());
            Path skillDir = isCommon ? tmpDir.resolve("common").resolve(sk.getName()) : tmpDir.resolve(sk.getName());
            Files.createDirectories(skillDir);
            unzipInto(zipPath, skillDir);
            Files.deleteIfExists(zipPath);
            return true;
        } catch (IOException | MinioException | InvalidKeyException | NoSuchAlgorithmException e) {
            // 边界兜底：MinIO 下载（MinIO/IO/鉴权）+ 解压（IO），单技能失败跳过继续
            log.warn("Failed to download skill {}: {}", sk.getName(), e.getMessage());
            return false;
        }
    }

    /**
     * 解压 zip 到目标目录（目录项仅建目录，文件项落到其父目录）。
     *
     * @param zipPath zip 文件路径。
     * @param skillDir 目标目录。
     * @throws IOException 读取或写入失败。
     */
    private static void unzipInto(Path zipPath, Path skillDir) throws IOException {
        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(zipPath))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                Path outPath = skillDir.resolve(entry.getName());
                if (entry.isDirectory()) {
                    Files.createDirectories(outPath);
                } else {
                    Files.createDirectories(outPath.getParent());
                    Files.copy(zis, outPath, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private Path resolveLocalSkillsDir() {
        Path skillsDir = Path.of("skills");
        if (!Files.isDirectory(skillsDir)) {
            skillsDir = Path.of("../skills");
        }
        if (!Files.isDirectory(skillsDir)) {
            skillsDir = Path.of("../../skills");
        }
        return skillsDir;
    }

    /** 构建/发布失败（服务端故障，供 Controller 精确捕获并映射 500）。 */
    public static class AgentOperationException extends RuntimeException {
        public AgentOperationException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}