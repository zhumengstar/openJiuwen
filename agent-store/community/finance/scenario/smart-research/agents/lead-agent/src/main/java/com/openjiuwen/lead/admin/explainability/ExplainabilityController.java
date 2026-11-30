/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.explainability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.framework.derivation.DerivationSpec;
import com.openjiuwen.framework.derivation.DerivationAnalyzer;
import com.openjiuwen.framework.derivation.TicketFieldFetcher;
import com.openjiuwen.framework.derivation.SectionRef;
import com.openjiuwen.framework.llmjudge.LlmsJudgeStore;
import com.openjiuwen.lead.admin.agentbuilder.AgentBuilderService;
import com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionEntity;
import com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionRepository;
import com.openjiuwen.lead.admin.dd.DdDerivationRules;
import com.openjiuwen.lead.admin.dd.DdRuleExecutor;
import com.openjiuwen.lead.admin.dd.DdSectionBodyParser;
import com.openjiuwen.lead.admin.dd.DdSourceFieldsFetcher;
import com.openjiuwen.lead.admin.outline.OutlineService;
import com.openjiuwen.lead.conversation.ConversationService;
import com.openjiuwen.mvp.ProxyLlmClient;
import com.openjiuwen.mvp.builder.SkillLoader;
import com.openjiuwen.mvp.model.AgentDefinition;
import com.openjiuwen.mvp.model.ReportTemplate;
import com.openjiuwen.mvp.model.WorkflowDefinition;
import com.openjiuwen.mvp.runtime.ReportAgentFactory;
import com.openjiuwen.mvp.runtime.llmjudge.EddConsistencyJudger;
import com.openjiuwen.mvp.runtime.structure.FrozenStructure;
import com.openjiuwen.mvp.runtime.structure.OutlineNode;
import com.openjiuwen.mvp.runtime.tool.EddTicketFetchers;
import com.openjiuwen.mvp.runtime.tool.freewriting.FreeReportStarter;
import com.openjiuwen.framework.llmjudge.LlmsJudgeSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 事后反查可解释性 REST 端点（EDD/尽调/投价/自由写作四场景,产物重建,零新增埋点;2026-09-25 自 EDD
 * 场景遗留路径硬切而来）。
 * 
 * <p>报告生成后，从三份证据反查「内容怎么生成/怎么提取/怎么得出结论」：
 * <ol>
 *   <li><b>skill schema 规则</b>：按 agent-def 的 skills 从 MinIO 下载到临时目录，经
 *       {@link DerivationAnalyzer} 用 {@code SkillLoader} 加载各章场景技能的
 *       sections[].rules（规则即编排逻辑，不脑补）。自由写作（FREE）无逐章 skill——按会话级
 *       L3 冻结骨架合成伪 skill schema（{@code consulting-analysis-chN}），与真启动
 *       {@code buildFreeChapterSchema} 同源</li>
 *   <li><b>工单栏位值</b>：{@code TicketFieldFetcher} 按工单号逐章拉取（平台库 REPORT_DB_URL 或旧名 EDD_DB_URL 已配置真连
 *       DB，未配置回落 mock 联调）</li>
 *   <li><b>报告正文</b>：conversation sessionId 的 chapter_chN 消息正文，经
 *       {@code ReportBodyParser} 按 sid 解析出报告实际产出值（③类判定终值必须取正文，
 *       DB 重拉只能拿码值）</li>
 *   <li><b>LLM 矛盾判定（诚实缺口①）</b>：{@code consistency_note_required} 语义规则（6.22/6.23
 *       「若与客户身份/交易矛盾应注明原因」）该票缺判定时惰性补跑一次并落库 llm_judgement
 *       （经 {@link com.openjiuwen.framework.llmjudge.LlmsJudgeSupport#ensureLlmsFindings}，
 *       与评分惰性补跑同一 helper，
 *       单一真源）；补跑失败/未配平台库（REPORT_DB_* 或 EDD_DB_*）降级为空，不阻塞推导图。
 *       仅 EDD 场景补跑（DD/IVR/FREE 无 judgment 语义栏位，跳过防误导性「未机械评估」清单）</li>
 * </ol>
 * 输出「结论树」：结论章为根，汇入全报告逐条规则的四节点推导链（输入→规则→评估→产出）。
 * 章间依赖边随图下发（IVR=def.workflow dependsOn 优先+静态表兜底；FREE=L3 dependsOn 重映射，
 * 与运行时 DAG 单一真源）。
 * 
 * <p><b>门禁口径</b>（与溯源页签的 db_field 门禁无关）：agent-def 能解析 + 有场景技能
 * 才产出真推导；解析失败/无技能返回 ok=false 与原因，由前端回退旧事件流。自由写作额外要求
 * 会话有 L3 冻结大纲（存量老会话 fail-soft 回落）。
 *
 * @author framework-sdk
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/explainability")
public class ExplainabilityController {
    private static final Logger log = LoggerFactory.getLogger(ExplainabilityController.class);

    /** agent-def JSON 解析（与 AgentDefinition.fromJson 内部同款裸 mapper，但抛 IOException 而非包装运行时异常） */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 惰性补跑失败的一次性留痕旗标（防逐次开图刷屏，对齐 framework-sdk 的 once-log 模式） */
    private static final AtomicBoolean LAZY_JUDGE_FAIL_LOGGED = new AtomicBoolean(false);

    private final AgentDefinitionRepository agentDefRepo;
    private final AgentBuilderService agentBuilderService;
    private final ConversationService conversationService;
    private final OutlineService outlineService;

    public ExplainabilityController(AgentDefinitionRepository agentDefRepo,
                                       AgentBuilderService agentBuilderService,
                                       ConversationService conversationService,
                                       OutlineService outlineService) {
        this.agentDefRepo = agentDefRepo;
        this.agentBuilderService = agentBuilderService;
        this.conversationService = conversationService;
        this.outlineService = outlineService;
    }

    /**
     * 事后反查可解释性推导图。
     *
     * @param ticketNo  工单号（如 00000000000000000000000000000001 / mock 用 TICKET001）
     * @param agentId   智能体 id（读 agent-def 解析 skills/template；不传则从 sessionId 的 agent_type 兜底）
     * @param sessionId 会话 id（可选；有则读 chapter_chN 消息正文，产出节点取报告实际值）
     * @return ok=false 时带 reason（前端回退事件流）；ok=true 时带 graph 推导图
     */
    @GetMapping("/{ticketNo}")
    public Map<String, Object> explainability(
            @PathVariable String ticketNo,
            @RequestParam(required = false) String agentId,
            @RequestParam(required = false) String sessionId) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ticketNo", ticketNo == null ? "" : ticketNo);

        // 1. agentId 兜底：未传则从会话 agent_type 取（前端 thread.agent_type 即基础 id）
        String resolvedAgentId = resolveAgentId(agentId, sessionId);
        resp.put("agentId", resolvedAgentId == null ? "" : resolvedAgentId);

        // 2~3. 解析 agent-def（精确 + 前缀兜底，同溯源页签口径）+ skillsDir（MinIO 下载到临时目录，用后清理）
        AgentDefinition def;
        Path skillsDir;
        try {
            def = loadDefinition(resolvedAgentId);
            skillsDir = resolveSkillsDir(def);
        } catch (IllegalStateException e) {
            // 边界兜底：agent-def 缺失 / JSON 解析失败（Jackson） / 空串等非法入参 / skill 读库（DAO）或下载失败
            resp.put("ok", false);
            resp.put("reason", e.getMessage());
            return resp;
        }
        try {
            return buildGraph(new ExplainRequest(ticketNo, sessionId, resolvedAgentId), resp, def, skillsDir);
        } finally {
            // 只读分析用完即删临时 skill 目录，防 /tmp/skills-runtime-* 堆积（启动兜底清理照旧）
            // G.PRM.07：Files.walk 返回的 Stream 持有目录句柄，改 try-with-resources 确保关闭
            try (java.util.stream.Stream<Path> walk = Files.walk(skillsDir)) {
                walk.sorted(Comparator.reverseOrder()).map(Path::toFile)
                    .forEach(java.io.File::delete);
            } catch (IOException ignored) {
                // 清理失败不影响响应
            }
        }
    }

    /**
     * agentId 兜底：入参未传时从会话 agent_type 取（前端 thread.agent_type 即基础 id）。
     *
     * @param agentId 入参智能体 id（可空）。
     * @param sessionId 会话 id（可空）。
     * @return 兜底后的智能体 id；仍无法确定时为 null。
     */
    private String resolveAgentId(String agentId, String sessionId) {
        if (agentId == null || agentId.isBlank() && sessionId != null && !sessionId.isBlank()) {
            try {
                Object at = conversationService.get(sessionId).map(m -> m.get("agent_type")).orElse(null);
                if (at != null && !String.valueOf(at).isBlank()) {
                    return String.valueOf(at);
                }
            } catch (DataAccessException ignored) {
                // 边界兜底：会话读库（DAO）失败则保持 null，走下方「未找到 agent-def」兜底
            }
        }
        return agentId;
    }

    /**
     * 解析 agent-def：精确 agentId 优先，前缀 agentId_ 最新注册实例兜底。
     *
     * @param agentId 兜底后的智能体 id。
     * @return agent-def。
     */
    private AgentDefinition loadDefinition(String agentId) {
        AgentDefinitionEntity entity = findEntity(agentId).orElseThrow(() ->
            new IllegalStateException("未找到 agent-def（agentId=" + agentId + "），无法反查 skill schema 规则"));
        try {
            return MAPPER.readValue(entity.getDefinitionJson(), AgentDefinition.class);
        } catch (IOException | IllegalArgumentException e) {
            // 边界兜底：agent-def JSON 解析（Jackson）+ 空串等非法入参
            throw new IllegalStateException("agent-def 解析失败: " + e.getMessage(), e);
        }
    }

    /**
     * 运行时 skill 目录（MinIO 下载到临时目录，调用方用后清理）。
     *
     * @param def agent-def。
     * @return skill 临时目录。
     */
    private Path resolveSkillsDir(AgentDefinition def) {
        try {
            return agentBuilderService.resolveSkillsForRuntime(def);
        } catch (DataAccessException | IllegalStateException e) {
            // 边界兜底：skill 元数据读库（DAO）+ 无 skill/下载失败（服务层已包装为 IllegalStateException）
            throw new IllegalStateException("skill 解析失败: " + e.getMessage(), e);
        }
    }

    /**
     * 章正文：conversation chapter_chN 消息（phase 前缀过滤）。
     *
     * @param sessionId 会话 id（可空）。
     * @return phase → 正文（读库失败为空 Map）。
     */
    private Map<String, String> loadChapterContents(String sessionId) {
        Map<String, String> chapterContents = new LinkedHashMap<>();
        if (sessionId == null || sessionId.isBlank()) {
            return chapterContents;
        }
        try {
            for (Map<String, Object> msg : conversationService.getMessages(sessionId)) {
                Object phase = msg.get("phase");
                if (phase == null) {
                    continue;
                }
                String ph = String.valueOf(phase);
                if (!ph.startsWith("chapter_ch")) {
                    continue;
                }
                Object content = msg.get("content");
                if (content == null) {
                    continue;
                }
                chapterContents.put(ph, String.valueOf(content));
            }
        } catch (DataAccessException ignored) {
            // 边界兜底：会话读库（DAO）失败 → chapterContents 空（结论节点会标注 basedOn=unrecorded）
        }
        return chapterContents;
    }

    /**
     * skill schema 加载一次（analyzer 与 llm_judge 惰性补跑共用；加载失败降级空 Map，图仍渲染）。
     *
     * @param skillsDir skill 临时目录。
     * @return skill 名 → schema。
     */
    private static Map<String, Map<String, Object>> loadSchemas(Path skillsDir) {
        try {
            Map<String, Map<String, Object>> loaded = new LinkedHashMap<>();
            for (SkillLoader.SkillInfo info : new SkillLoader(skillsDir).getSkills()) {
                if (info.schema() != null) {
                    loaded.put(info.name(), info.schema());
                }
            }
            return loaded;
        } catch (IOException e) {
            return Map.of();
        }
    }

    /**
     * agent-def 的 template sections（无 template 为空列表）。
     *
     * @param def agent-def。
     * @return 章节列表。
     */
    private static List<ReportTemplate.Section> sectionsOf(AgentDefinition def) {
        ReportTemplate template = def.getTemplate();
        return template == null ? List.of() : template.getSections();
    }

    /**
     * 推导图主体：场景判定 → 章结构/拓扑/规格 → 栏位拉取 → 惰性补跑 → 分析 → 图后处理。
     *
     * @param req 请求上下文（工单号 / 会话 / 兜底后 agentId）。
     * @param resp 响应体（就地写入 ok/scenario/graph 或失败原因）。
     * @param def agent-def。
     * @param skillsDir 运行时 skill 临时目录（调用方负责清理）。
     * @return 响应体。
     */
    private Map<String, Object> buildGraph(ExplainRequest req, Map<String, Object> resp,
                                           AgentDefinition def, Path skillsDir) {
        // 5. skill schema 加载一次（analyzer 与 llm_judge 惰性补跑共用；加载失败降级空 Map，图仍渲染）
        Map<String, Map<String, Object>> loadedSchemas = loadSchemas(skillsDir);
        List<ReportTemplate.Section> sections = sectionsOf(def);

        // 场景分发：DD（due-diligence-*）/ IVR（ivr-chapter-*，投价）/ FREE（freeWriting ∧ 带 sessionId）
        // 三新场景复用同一推导机制（topo + 13 参 spec + DD 拉取器/执行器/正文解析），仅 EDD 走原字面量
        Scenario scenario = detectScenario(def, sections, req.sessionId());

        // FREE 章结构合成（L3 驱动，2026-10-14 推导图补齐）：章结构/依赖/章标题全在会话级 L3 冻结骨架，
        // 存量老会话（L3 落库前）/未确认大纲 fail-soft，前端自然回落事件流
        FreeStructure free = null;
        if (scenario.isFree()) {
            Optional<FreeStructure> synthesized = freeStructure(req.sessionId(), req.agentId(), loadedSchemas);
            if (synthesized.isEmpty()) {
                resp.put("ok", false);
                resp.put("reason", "会话无冻结大纲（自由写作推导图需大纲确认后的会话）");
                return resp;
            }
            free = synthesized.get();
        }
        // lambda 捕获需 effectively-final：FREE 用合成伪 skill schema，其余场景用加载 schema
        Map<String, Map<String, Object>> schemas = free != null ? free.schemas() : loadedSchemas;

        // DD/IVR 规则声明优先（账1，范式 §4.2「平台层零合成」）；FREE 的合成 sections 无内联 rules，
        // 全走内存合成补链（key_points/citation_density）。EDD 分支不碰
        if (scenario.anyNew()) {
            DdDerivationRules.prepareSchemas(schemas);
        }
        DdDerivationRules.DdConclusionTopology topo = resolveTopology(scenario, free, def, sections, schemas);
        DerivationSpec spec = buildSpec(scenario, topo, schemas);

        // 6. 全章合并栏位值（一次拉取，analyzer 经 prefetchedFields 直用 + llm_judge 补跑共用）；
        //    保序映射 Section→SectionRef（analyzer 按位置派生章号，错位则全图偏移）
        List<SectionRef> sectionRefs = free != null ? free.refs() : sections.stream()
            .map(s -> new SectionRef(s.getWorkflowNodeId())).toList();
        TicketFieldFetcher fetcher = fetcherOf(req, scenario);
        List<String> failedFetch = new ArrayList<>();
        Map<String, String> fieldValues = fetchAllFields(req.ticketNo(), sectionRefs, spec, fetcher, failedFetch);

        // 4. 章正文：conversation chapter_chN 消息（G.DCL.02 声明下移至首次使用前紧邻，只读无副作用）
        Map<String, String> chapterContents = loadChapterContents(req.sessionId());

        // 7. 惰性补跑（诚实缺口①）：该票缺 LLM 矛盾判定 → 自动判定一次并落库（与评分补跑同一 helper）
        lazyJudge(req, scenario, chapterContents, schemas, fieldValues);

        // 8. 反查分析（推导机制在 framework-sdk；场景接线在此：结构规格 + 拉取器 + schema provider
        //    + 规则执行器 + 正文段解析器——EDD 全默认零变化，DD/IVR/FREE 注入同一组场景实现）
        DerivationAnalyzer analyzer = buildAnalyzer(scenario, skillsDir, fetcher, schemas, spec);
        DerivationAnalyzer.DerivationGraph graph =
            analyzer.analyze(req.ticketNo(), sectionRefs, chapterContents, fieldValues);

        // 章间依赖随图下发（账3）：schema depends_on_chapters → chapterId 映射进 ChapterMeta.dependsOn
        graph = applyTopologyDeps(graph, topo);
        // 拉取降级诚实标注（Tier-2）：失败章写进 honestNotes（前端泛渲染琥珀条）
        graph = applyFetchNote(graph, failedFetch);

        resp.put("ok", true);
        resp.put("scenario", scenario.label());
        resp.put("graph", graph);
        return resp;
    }

    /**
     * 场景判定（互斥）：DD=due-diligence-*；IVR=ivr-chapter-*；FREE=freeWriting ∧ 带 sessionId，
     * 三者皆否即 EDD。
     *
     * @param def agent-def。
     * @param sections 章节列表。
     * @param sessionId 会话 id。
     * @return 场景标记。
     */
    private Scenario detectScenario(AgentDefinition def, List<ReportTemplate.Section> sections, String sessionId) {
        boolean isDd = isDdDefinition(def, sections);
        boolean isIvr = !isDd && isIvrDefinition(def, sections);
        boolean isFree = !isDd && !isIvr && def.isFreeWriting() && sessionId != null && !sessionId.isBlank();
        return new Scenario(isDd, isIvr, isFree);
    }

    /**
     * FREE 章结构合成：L3 骨架 → specsOf（selected 过滤/按位置重编号/小节展开）→ 合成 schema 按
     * 「伪 skill 名」逐章放（全章真名同为 consulting-analysis 会互相覆盖——analyzer 按
     * schemas.get(skillName) 逐章取），底 schema 取 consulting-analysis 补回章级字段。
     *
     * @param sessionId 会话 id。
     * @param agentId 兜底后的智能体 id（ProxyLlmClient 用）。
     * @param loadedSchemas 已加载 schema（取 consulting-analysis 作底）。
     * @return 合成结果；会话无冻结大纲时为空。
     */
    private Optional<FreeStructure> freeStructure(String sessionId, String agentId,
                                                  Map<String, Map<String, Object>> loadedSchemas) {
        List<OutlineNode> frozenChapters = outlineService.getFrozen(sessionId)
            .map(FrozenStructure::getChapters).orElse(null);
        Map<String, ReportAgentFactory.FreeChapterSpec> specs =
            frozenChapters == null ? Map.of() : FreeReportStarter.specsOf(frozenChapters);
        if (specs.isEmpty()) {
            return Optional.empty();
        }
        Map<String, List<String>> depEdges = freeDepEdges(frozenChapters);
        ReportAgentFactory factory = new ReportAgentFactory(new ProxyLlmClient(agentId));
        Map<String, Object> base = loadedSchemas.get("consulting-analysis");
        Map<String, Map<String, Object>> synth = new LinkedHashMap<>();
        List<SectionRef> refs = new ArrayList<>(specs.size());
        for (Map.Entry<String, ReportAgentFactory.FreeChapterSpec> e : specs.entrySet()) {
            ReportAgentFactory.FreeChapterSpec fc = e.getValue();
            String pseudo = "consulting-analysis-" + e.getKey();
            synth.put(pseudo, factory.buildFreeChapterSchema(fc, fc.chapterTitle(), base));
            refs.add(new SectionRef("draft_" + pseudo));
        }
        return Optional.of(new FreeStructure(freeTopo(specs, depEdges), synth, refs));
    }

    /**
     * FREE 依赖边：depsOf 与运行时 DAG 单一真源（重映射后），过滤 retrieve 非章节点再下发。
     *
     * @param frozenChapters L3 冻结章列表。
     * @return 章 id → 依赖章 id 列表（保序）。
     */
    private static Map<String, List<String>> freeDepEdges(List<OutlineNode> frozenChapters) {
        Map<String, List<String>> depEdges = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : FreeReportStarter.depsOf(frozenChapters).entrySet()) {
            List<String> chapterDeps = new ArrayList<>();
            for (String d : e.getValue()) {
                if (!"retrieve".equals(d)) {
                    chapterDeps.add(d);
                }
            }
            if (!chapterDeps.isEmpty()) {
                depEdges.put(e.getKey(), List.copyOf(chapterDeps));
            }
        }
        return depEdges;
    }

    /**
     * FREE 结论拓扑：结论章=末章为根（自由写作无固定结论章，末章通常承担总结职能且依赖最广；
     * DerivationSpec 六必填字段不可 null）——栏位=末章小节号列表，无小节章用合成单节键「章号.1」
     * （与 buildFreeChapterSchema 的兜底节号同键）。
     *
     * @param specs 章规格（非空）。
     * @param depEdges 章间依赖边。
     * @return 结论拓扑。
     */
    private static DdDerivationRules.DdConclusionTopology freeTopo(
            Map<String, ReportAgentFactory.FreeChapterSpec> specs, Map<String, List<String>> depEdges) {
        ReportAgentFactory.FreeChapterSpec last = null;
        for (ReportAgentFactory.FreeChapterSpec fc : specs.values()) {
            if (last == null || fc.chapterNumber() > last.chapterNumber()) {
                last = fc;
            }
        }
        List<String> conclusionFields = new ArrayList<>();
        for (ReportAgentFactory.SubSection sub : last.subSections()) {
            conclusionFields.add(sub.id());
        }
        if (conclusionFields.isEmpty()) {
            conclusionFields.add(last.chapterNumber() + ".1");
        }
        ReportAgentFactory.SubSection firstSub =
            last.subSections().isEmpty() ? null : last.subSections().get(0);
        return new DdDerivationRules.DdConclusionTopology(last.nodeId(), List.copyOf(conclusionFields),
            last.chapterTitle(),
            firstSub != null ? firstSub.id() + " " + firstSub.title() : last.chapterTitle(),
            depEdges);
    }

    /**
     * 结论拓扑派生：DD=schema 声明派生（账3，首个声明非空 depends_on_chapters 的 DD 章=汇总章，
     * 声明不全 → chapterId=null fail-open 回字面量）；IVR=def.workflow.nodes[].dependsOn 优先
     * （10-13 拍板）+静态表兜底；FREE=上方 L3 合成的 freeTopo（末章为根）。
     *
     * @param scenario 场景标记。
     * @param free FREE 合成结果（非 FREE 为 null）。
     * @param def agent-def。
     * @param sections 章节列表。
     * @param schemas skill schema。
     * @return 结论拓扑；EDD 为 null。
     */
    private static DdDerivationRules.DdConclusionTopology resolveTopology(Scenario scenario, FreeStructure free,
            AgentDefinition def, List<ReportTemplate.Section> sections, Map<String, Map<String, Object>> schemas) {
        if (scenario.isDd()) {
            return DdDerivationRules.resolveConclusionTopology(orderedWorkflowSkillNames(sections),
                "due-diligence-", "ch", schemas);
        }
        if (scenario.isIvr()) {
            return ivrTopology(def, sections);
        }
        // G.MET.06/G.PRM.10：EDD 场景可空语义为 null（见 javadoc 契约），null 判断由调用方
        // buildSpec/applyTopologyDeps 处理；声明+条件赋值中转（return 不带字面量、非单赋值临时量）
        DdDerivationRules.DdConclusionTopology resolved = null;
        if (free != null) {
            resolved = free.topo();
        }
        return resolved;
    }

    /**
     * 结构字符串约定（skill 前缀/workflow 前缀/正文 key 前缀/章节 id 前缀/结论章/结论栏位）：
     * EDD 全链汇单根 ch9；DD 唯一汇总章由 topo 派生；IVR 倒金字塔结论章=ch1（conclusion schema 唯一
     * section 1.1 / pipeline phase5 / phases 序三处互证）；FREE=末章（freeTopo 派生，栏位=末章小节号）。
     *
     * @param scenario 场景标记。
     * @param topo 结论拓扑（EDD 为 null）。
     * @param schemas skill schema。
     * @return 推导规格。
     */
    private static DerivationSpec buildSpec(Scenario scenario, DdDerivationRules.DdConclusionTopology topo,
            Map<String, Map<String, Object>> schemas) {
        // 产出节点整章兜底键（账1 并账 §11#2 配置化）：从 schema 顶层 fallback_section 读（首个非空胜），
        // 未声明回落 "1"=DdSectionBodyParser 兜底块键——章级规则按 "1.1" 取不到段正文时 fired 链
        // 产出节选整章开篇，根治主会话 8/8 卡「（未填写）」（!569）
        String fallback = DdDerivationRules.resolveFallbackSection(schemas, "1");
        if (scenario.isDd()) {
            return ddSpec(topo, fallback);
        }
        if (scenario.isIvr()) {
            return new DerivationSpec("ivr-chapter-", "draft_", "chapter_ch", "ch", "ch1",
                List.of("1.1", "1"), "第一章 结论", "1.1 核心结论",
                "检索来源拉取值", "检索来源拉取值(判定过程未记录)", "报告正文/检索来源均无此栏位值",
                fallback, "结论栏位原文");
        }
        if (scenario.isFree()) {
            return new DerivationSpec("consulting-analysis", "draft_", "chapter_ch", "ch",
                topo.chapterId(), topo.conclusionFields(), topo.conclusionLabel(), topo.conclusionDetailLabel(),
                "检索来源拉取值", "检索来源拉取值(判定过程未记录)", "报告正文/检索来源均无此栏位值",
                fallback, "结论栏位原文");
        }
        return new DerivationSpec("edd-chapter-", "draft_", "chapter_ch",
            "ch", "ch9", List.of("9.4", "9.2"))
            // PR④(2026-09-18) 对私 ch9 起 9.1-9.5 display:false——正文无栏位表，结论落点=
            // 「## 综合结论」六部分叙述段「### 五、结论」；栏位表取不到时 analyzer 按此锚点
            // 从章正文反查（对公旧形状恒走 9.4 栏位表，两模板通吃；2026-09-20 推导图结论
            // 「未读取正文」实锤修复，附送回归锁 DerivationAnalyzerNarrativeConclusionTest）
            .withConclusionNarrativeHeading("五、结论");
    }

    /**
     * DD 推导规格：topo 派生章优先（结论栏位首选 judgment 综合段，次位序号键 "1"=兜底块），
     * 声明不全（chapterId=null）回落字面量 ch5 综合信用风险分析。
     *
     * @param topo 结论拓扑。
     * @param fallback 产出节点整章兜底键。
     * @return 推导规格。
     */
    private static DerivationSpec ddSpec(DdDerivationRules.DdConclusionTopology topo, String fallback) {
        if (topo == null || topo.chapterId() == null) {
            return new DerivationSpec("due-diligence-", "draft_", "chapter_ch", "ch", "ch5",
                List.of("5.4", "1"), "第五章 综合信用风险分析", "5.4 客户分类（综合判断）",
                "检索来源拉取值", "检索来源拉取值(判定过程未记录)", "报告正文/检索来源均无此栏位值",
                fallback, "结论栏位原文");
        }
        return new DerivationSpec("due-diligence-", "draft_", "chapter_ch", "ch",
            topo.chapterId(), topo.conclusionFields(), topo.conclusionLabel(), topo.conclusionDetailLabel(),
            // 数据源标签场景化（S3 非 EDD 零「工单」）：DD 数据源=检索来源，非工单库
            "检索来源拉取值", "检索来源拉取值(判定过程未记录)", "报告正文/检索来源均无此栏位值",
            fallback,
            // 结论回退栏位附列证据键（账4）：DD 的 v1=兜底块整章综合判断正文，非 EDD §9.2
            // 「尽调情况」语义 → 中性键名；EDD 分支 6 参构造取默认「尽调情况原文」零 diff
            "结论栏位原文");
    }

    /**
     * 栏位拉取器：DD/IVR/FREE=检索来源章号分组（无工单号，sessionId 即会话键；FREE 前端
     * ticketNo=thread.id 即会话 id，天然同键）；EDD=工单栏位拉取。
     *
     * @param req 请求上下文。
     * @param scenario 场景标记。
     * @return 栏位拉取器。
     */
    private static TicketFieldFetcher fetcherOf(ExplainRequest req, Scenario scenario) {
        if (scenario.anyNew()) {
            String key = req.sessionId() != null && !req.sessionId().isBlank() ? req.sessionId() : req.ticketNo();
            return new DdSourceFieldsFetcher(key);
        }
        return EddTicketFetchers.defaultFetcher();
    }

    /**
     * 惰性补跑（诚实缺口①）：该票缺 LLM 矛盾判定 → 自动判定一次并落库（与评分补跑同一 helper，
     * 单一真源 llm_judgement；质检规则路径对 llm_judge 恒跳过不落库，非判定入口）。仅 EDD 补跑
     * （DD/IVR/FREE 无 judgment 语义栏位，跳过防误导性「未机械评估」清单）；门控平台库已配置；
     * 补跑失败（LLM 不可用/DB 异常）→ 留痕一次不阻塞图（同质检降级语义）。
     *
     * @param req 请求上下文。
     * @param scenario 场景标记。
     * @param chapterContents 章正文。
     * @param schemas skill schema。
     * @param fieldValues 栏位值。
     */
    private void lazyJudge(ExplainRequest req, Scenario scenario, Map<String, String> chapterContents,
                           Map<String, Map<String, Object>> schemas, Map<String, String> fieldValues) {
        if (scenario.anyNew() || !LlmsJudgeStore.isConfigured() || fieldValues.isEmpty()) {
            return;
        }
        try {
            // sessionId 接线（T3.3 follow-up）：带会话补跑使 llm_judgement.session_id 落值，
            // 评分链按票号读判定不受影响，推导图侧补跑记录可追溯到会话
            LlmsJudgeSupport.ensureLlmsFindings(req.ticketNo(), req.sessionId(), fieldValues, chapterContents,
                schemas, new EddConsistencyJudger(new ProxyLlmClient(req.agentId())));
        } catch (IllegalStateException | IllegalArgumentException e) {
            // 边界兜底：LLM 客户端未配置（IllegalStateException）等运行时失败不阻断推导图，但留痕（一次性）
            if (LAZY_JUDGE_FAIL_LOGGED.compareAndSet(false, true)) {
                log.warn("[explainability] llm_judgement lazy backfill failed (non-blocking, "
                    + "further failures will not be logged again): {}", e.getMessage());
            }
        }
    }

    /**
     * 构造推导分析器：DD/IVR/FREE 注入场景规则执行器 + 段解析器且不读 LLM 判定；EDD 走 SDK 默认。
     *
     * @param scenario 场景标记。
     * @param skillsDir skill 临时目录。
     * @param fetcher 栏位拉取器。
     * @param schemas 已加载 schema（FREE=合成的伪 skill schema）。
     * @param spec 推导规格。
     * @return 推导分析器。
     */
    private static DerivationAnalyzer buildAnalyzer(Scenario scenario, Path skillsDir, TicketFieldFetcher fetcher,
            Map<String, Map<String, Object>> schemas, DerivationSpec spec) {
        if (scenario.anyNew()) {
            // DD/IVR/FREE 无 LLM 矛盾判定语义栏位 → 不读判定（llmFindings 空，诚实清单不误报）；
            // 规则评估读检索来源写作的章正文段（DdRuleExecutor），段解析带序号兜底
            // （DdSectionBodyParser：IVR/FREE 正文编号标题命中 numbered 路径，FREE 无小节章正文由
            // 合成 schema 教写「### 章号.1」标题，同样命中）
            return new DerivationAnalyzer(skillsDir, fetcher, skills -> schemas, spec, null,
                new DdRuleExecutor(), DdSectionBodyParser::parse);
        }
        // C1 第 5 参：LLM 矛盾判定读回（static 工具类不可实例化 → 方法引用）。上一步惰性补跑已落库，
        // 此处只读不重判；未配平台库 / 读回空 → llmFindings 空，honestNotes 保持「未机械评估」
        return new DerivationAnalyzer(skillsDir, fetcher, skills -> schemas, spec,
            LlmsJudgeStore::readByTicketNo);
    }

    /**
     * 章间依赖随图下发（账3）：schema depends_on_chapters → chapterId 映射进 ChapterMeta.dependsOn
     * （@JsonInclude NON_NULL：DD 有值才序列化，EDD/未派生整键省略=图 JSON 与历史零 diff）。
     * 前端绘制策略（拍板）：只画左区目标边（ch1-4→ch5）；ch6-8 并列区数据下发不画线。
     *
     * @param graph 推导图。
     * @param topo 结论拓扑。
     * @return 注入依赖后的推导图。
     */
    private static DerivationAnalyzer.DerivationGraph applyTopologyDeps(
            DerivationAnalyzer.DerivationGraph graph, DdDerivationRules.DdConclusionTopology topo) {
        if (topo == null || topo.dependsOnByChapterId().isEmpty()) {
            return graph;
        }
        List<DerivationAnalyzer.ChapterMeta> depChapters = new ArrayList<>(graph.chapters().size());
        for (DerivationAnalyzer.ChapterMeta cm : graph.chapters()) {
            depChapters.add(new DerivationAnalyzer.ChapterMeta(cm.chNum(), cm.chapterId(), cm.skillName(),
                cm.title(), cm.chainCount(), topo.dependsOnByChapterId().get(cm.chapterId())));
        }
        return new DerivationAnalyzer.DerivationGraph(graph.conclusion(), depChapters, graph.chains(),
            graph.meta(), graph.honestNotes(), graph.llmFindings());
    }

    /**
     * 拉取降级诚实标注（Tier-2）：失败章写进 honestNotes（前端泛渲染琥珀条），读者可区分
     * 「栏位真缺失」vs「拉取失败输入残缺」；零失败时图 JSON 与历史逐位一致（不新增键）。
     *
     * @param graph 推导图。
     * @param failedFetch 拉取失败章号。
     * @return 标注后的推导图。
     */
    private static DerivationAnalyzer.DerivationGraph applyFetchNote(
            DerivationAnalyzer.DerivationGraph graph, List<String> failedFetch) {
        if (failedFetch.isEmpty()) {
            return graph;
        }
        List<Map<String, Object>> notes = graph.honestNotes() == null
            ? new ArrayList<>() : new ArrayList<>(graph.honestNotes());
        notes.add(degradedFetchNote(failedFetch));
        return new DerivationAnalyzer.DerivationGraph(graph.conclusion(), graph.chapters(), graph.chains(),
            graph.meta(), notes, graph.llmFindings());
    }

    /**
     * 场景标记（互斥三选一，全 false 即 EDD）。
     *
     * @param isDd 尽调场景。
     * @param isIvr 投价场景。
     * @param isFree 自由写作场景。
     */
    private record Scenario(boolean isDd, boolean isIvr, boolean isFree) {
        /**
         * 是否 DD/IVR/FREE 新场景。
         *
         * @return 新场景为 true。
         */
        boolean anyNew() {
            return isDd || isIvr || isFree;
        }

        /**
         * 场景标识（dd/ivr/free/edd）。
         *
         * @return 场景标识。
         */
        String label() {
            return isDd ? "dd" : isIvr ? "ivr" : isFree ? "free" : "edd";
        }
    }

    /**
     * FREE 章结构合成结果。
     *
     * @param topo 结论拓扑（末章为根）。
     * @param schemas 伪 skill 名 → schema。
     * @param refs 章引用（draft_consulting-analysis-chN）。
     */
    private record FreeStructure(DdDerivationRules.DdConclusionTopology topo,
                                Map<String, Map<String, Object>> schemas, List<SectionRef> refs) {
    }

    /**
     * 推导图请求上下文（兜底后的 agentId 一并携带，避免下游误用未兜底形参）。
     *
     * @param ticketNo 工单号。
     * @param sessionId 会话 id。
     * @param agentId 兜底后的智能体 id。
     */
    private record ExplainRequest(String ticketNo, String sessionId, String agentId) {
    }

    /**
     * 全章合并栏位值：逐 section 拉取（非场景技能章跳过），与 analyzer 内部拉取循环同口径。
     *  failedChapters 出参收集拉取失败章号（Tier-2 诚实降级：曾 catch ignored 零日志，DB 瞬时抖动
     *  致章栏位无声缺失、completeness 拿残缺输入报瞬态假红且无从诊断——2026-09-21 第二票事故）。 
     *
     * @param ticketNo 工单编号。
     * @param sections 章节列表。
     * @param spec 规格。
     * @param fetcher 抓取器。
     * @param failedChapters 失败章节列表。
     * @return 返回处理结果。
     */
    private Map<String, String> fetchAllFields(String ticketNo, List<SectionRef> sections, DerivationSpec spec,
                                               TicketFieldFetcher fetcher, List<String> failedChapters) {
        Map<String, String> all = new LinkedHashMap<>();
        if (ticketNo == null || ticketNo.isBlank()) {
            return all;
        }
        int chIdx = 0;
        for (SectionRef sec : sections) {
            chIdx++;
            String nodeId = sec.workflowNodeId();
            String skillName = (nodeId != null && nodeId.startsWith(spec.workflowPrefix()))
                ? nodeId.substring(spec.workflowPrefix().length()) : nodeId;
            if (skillName == null || !skillName.startsWith(spec.skillPrefix())) {
                continue;
            }
            String chapter = spec.chapterIdPrefix() + chIdx;
            try {
                Map<String, String> fv = fetcher.fetchFields(ticketNo, chapter);
                if (fv != null) {
                    all.putAll(fv);
                }
            } catch (IllegalStateException | IllegalArgumentException e) {
                // 拉取失败跳过本章（与场景质检口径一致，不阻断），但不再静默：
                // WARN 留痕可诊断 + 记入降级清单，图上诚实标注「拉取失败」区分「栏位真缺失」
                log.warn("[explainability] failed to fetch fields ticket={} {}: {}",
                        ticketNo, chapter, e.toString());
                failedChapters.add(chapter);
            }
        }
        return all;
    }

    /**
     * 拉取降级诚实标注（honestNotes 通道，前端泛渲染 code/label/desc/fields）：
     *  红/缺判定基于残缺输入时明示读者「勿作实锤、重拉核验」，不改判定语义只补可见性。 
     *
     * @param failedChapters 失败章节列表。
     * @return 返回处理结果。
     */
    static Map<String, Object> degradedFetchNote(List<String> failedChapters) {
        Map<String, Object> note = new LinkedHashMap<>();
        note.put("code", "field_fetch_degraded");
        note.put("label", "栏位拉取失败（输入残缺）");
        note.put("desc", "工单库瞬时故障致 " + failedChapters.size()
            + " 章未取到栏位，跨章完整性等报告级判定基于残缺输入——红/缺勿作实锤，重拉（刷新本图）核验。");
        note.put("fields", List.copyOf(failedChapters));
        return note;
    }

    /**
     * sections 顺序的 skill 名（剥 workflow 前缀 "draft_"；非场景章原样保留——拓扑派生按前缀过滤但占章号位）。 
     *
     * @param sections 章节列表。
     * @return 返回有序工作流技能名称列表的结果。
     */
    private static List<String> orderedWorkflowSkillNames(List<ReportTemplate.Section> sections) {
        List<String> out = new ArrayList<>(sections.size());
        for (ReportTemplate.Section s : sections) {
            String nodeId = s.getWorkflowNodeId();
            out.add(nodeId != null && nodeId.startsWith("draft_") ? nodeId.substring("draft_".length()) : nodeId);
        }
        return out;
    }

    /**
     * 精确 agentId 优先，前缀 agentId_ 最新注册实例兜底（编排页能力勾选落在注册实例 id 上）。 
     *
     * @param agentId 智能体ID。
     * @return 返回查找实体的结果。
     */
    private Optional<AgentDefinitionEntity> findEntity(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return Optional.empty();
        }
        AgentDefinitionEntity exact = agentDefRepo.findByAgentId(agentId).orElse(null);
        if (exact != null) {
            return Optional.of(exact);
        }
        return agentDefRepo.findFirstByAgentIdStartingWithOrderByUpdatedAtDesc(agentId + "_");
    }

    // ════════════════════════════════════════════════════════════════
    //  DD（尽调）场景接线：判定 + 规则内存合成
    // ════════════════════════════════════════════════════════════════

    /**
     * DD 场景判定：skills 任一以 due-diligence- 开头，或 workflow 节点 id 前缀兜底（同溯源页签口径）。 
     *
     * @param def 定义。
     * @param sections 章节列表。
     * @return 返回布尔结果。
     */
    private boolean isDdDefinition(AgentDefinition def, List<ReportTemplate.Section> sections) {
        if (def.getSkills() != null) {
            for (String s : def.getSkills()) {
                if (s != null && s.startsWith("due-diligence-")) {
                    return true;
                }
            }
        }
        for (ReportTemplate.Section s : sections) {
            String nodeId = s.getWorkflowNodeId();
            if (nodeId != null && nodeId.startsWith("draft_due-diligence-")) {
                return true;
            }
        }
        return false;
    }

    // ════════════════════════════════════════════════════════════════
    //  IVR（投价）场景接线：判定 + 依赖拓扑（def dependsOn 优先 + 静态表兜底）
    // ════════════════════════════════════════════════════════════════

    /**
     * IVR 场景判定：skills 任一以 ivr-chapter- 开头，或 workflow 节点 id 前缀兜底（同 DD 口径）。 
     *
     * @param def 定义。
     * @param sections 章节列表。
     * @return 返回布尔结果。
     */
    private boolean isIvrDefinition(AgentDefinition def, List<ReportTemplate.Section> sections) {
        if (def.getSkills() != null) {
            for (String s : def.getSkills()) {
                if (s != null && s.startsWith("ivr-chapter-")) {
                    return true;
                }
            }
        }
        for (ReportTemplate.Section s : sections) {
            String nodeId = s.getWorkflowNodeId();
            if (nodeId != null && nodeId.startsWith("draft_ivr-chapter-")) {
                return true;
            }
        }
        return false;
    }

    /**
     * IVR 依赖拓扑（2026-10-14 推导图补齐）。依赖边 <b>def.workflow.nodes[].dependsOn 优先</b>
     * （10-13 拍板：线上投价 def 已按上游编排对齐写入章间依赖，
     * 未重 publish 规避发布硬校验②），无可解析章间依赖时回落 <b>静态表</b>（仅认标准 7 章形，
     * 数据源=投价 pipeline.schema.yaml dependencies 权威值；非标准形无声明即无边，宁缺毋错）。
     * 结论章=ch1（倒金字塔：结论→盈利→估值→行业→公司→募投→风险，conclusion schema 唯一
     * section 1.1 / pipeline phase5 / phases 序三处互证）。
     *
     * @param def 定义。
     * @param sections 章节列表。
     * @return 返回处理结果。
     */
    private static DdDerivationRules.DdConclusionTopology ivrTopology(AgentDefinition def,
            List<ReportTemplate.Section> sections) {
        // skill 名 → 报告章 id（sections 位置派生，与 analyzer 章号口径一致：非场景章也占位）
        Map<String, String> skillToChapter = ivrSkillToChapter(sections);
        Map<String, List<String>> depEdges = new LinkedHashMap<>();
        if (def.getWorkflow() != null && def.getWorkflow().getNodes() != null) {
            for (WorkflowDefinition.Node n : def.getWorkflow().getNodes()) {
                if (n == null || n.getDependsOn() == null || n.getDependsOn().isEmpty()) {
                    continue;
                }
                String own = ivrChapterOfNode(n, skillToChapter).orElse(null);
                if (own == null) {
                    continue;
                }
                List<String> mapped = ivrMappedDeps(n, own, skillToChapter);
                if (!mapped.isEmpty()) {
                    depEdges.put(own, List.copyOf(mapped));
                }
            }
        }
        if (depEdges.isEmpty() && skillToChapter.size() == 7) {
            depEdges = staticIvrDepEdges();
        }
        return new DdDerivationRules.DdConclusionTopology("ch1", List.of("1.1", "1"),
            "第一章 结论", "1.1 核心结论", depEdges);
    }

    /**
     * 报告章列表 → skill 名到章 id 的映射（按 sections 位次派生，非 ivr 场景章也占位，与 analyzer 口径一致）。
     *
     * @param sections 章节列表。
     * @return skill 名 → 章 id（chN）。
     */
    private static Map<String, String> ivrSkillToChapter(List<ReportTemplate.Section> sections) {
        Map<String, String> skillToChapter = new LinkedHashMap<>();
        int chIdx = 0;
        for (ReportTemplate.Section s : sections) {
            chIdx++;
            String nodeId = s.getWorkflowNodeId();
            if (nodeId == null) {
                continue;
            }
            String skill = nodeId.startsWith("draft_") ? nodeId.substring("draft_".length()) : nodeId;
            if (skill.startsWith("ivr-chapter-")) {
                skillToChapter.put(skill, "ch" + chIdx);
            }
        }
        return skillToChapter;
    }

    /**
     * 单个 workflow 节点的上游依赖映射为去重后的章 id 列表（剔除自依赖与不可解析条目）。
     *
     * @param n 节点。
     * @param own 本节点章 id。
     * @param skillToChapter 技能目标章节。
     * @return 去重后的上游章 id 列表（可能为空）。
     */
    private static List<String> ivrMappedDeps(WorkflowDefinition.Node n, String own,
            Map<String, String> skillToChapter) {
        List<String> mapped = new ArrayList<>();
        for (String dep : n.getDependsOn()) {
            String depCh = ivrDepChapter(dep, skillToChapter).orElse(null);
            if (depCh != null && !depCh.equals(own) && !mapped.contains(depCh)) {
                mapped.add(depCh);
            }
        }
        return mapped;
    }

    /**
     * workflow 节点自身的章 id：skill 名优先（skillToChapter 键=skill 名），nodeId 剥 draft_ 前缀兜底。 
     *
     * @param n 参数 n。
     * @param skillToChapter 技能目标章节。
     * @return 返回处理结果。
     */
    private static Optional<String> ivrChapterOfNode(WorkflowDefinition.Node n, Map<String, String> skillToChapter) {
        if (n.getSkill() != null) {
            String bySkill = skillToChapter.get(n.getSkill());
            if (bySkill != null) {
                return Optional.of(bySkill);
            }
        }
        String id = n.getId();
        if (id != null && id.startsWith("draft_")) {
            return Optional.ofNullable(skillToChapter.get(id.substring("draft_".length())));
        }
        return Optional.empty();
    }

    /**
     * 依赖条目 → 章 id：兼容三种书写形态——workflow 节点 id（{@code draft_ivr-chapter-*}，本仓
     * 约定）、裸 skill 名（{@code ivr-chapter-*}）、章 id（{@code chN}，章号在 sections 位次内才认）。
     * retrieve/assemble 等非章节点与不可解析条目剔除（宁缺毋错；全不可解析时上方切静态表兜底）。
     *
     * @param dep 参数 dep。
     * @param skillToChapter 技能目标章节。
     * @return 返回处理结果。
     */
    private static Optional<String> ivrDepChapter(String dep, Map<String, String> skillToChapter) {
        if (dep == null || dep.isBlank()) {
            return Optional.empty();
        }
        String d = dep.trim();
        if (d.startsWith("draft_")) {
            d = d.substring("draft_".length());
        }
        String bySkill = skillToChapter.get(d);
        if (bySkill != null) {
            return Optional.of(bySkill);
        }
        if (d.matches("^ch\\d+$")) {
            try {
                int n = Integer.parseInt(d.substring(2));
                if (n >= 1 && n <= skillToChapter.size()) {
                    return Optional.of("ch" + n);
                }
            } catch (NumberFormatException ignored) {
                // 可忽略：章号数字解析失败按无匹配处理，继续走返回空的兜底
            }
        }
        return Optional.empty();
    }

    /**
     * 投价章间依赖静态兜底表（数据源=投价 pipeline.schema.yaml dependencies 权威值，已亲验 :72-79；
     * 与上游编排定义 investment-value-default.json chapter_pipeline 原值逐字一致，五次提交
     * 从未变过）。ch4=行业/ch5=公司无依赖；ch6=募投←[ch4,ch5]；ch2=盈利←ch6；ch3=估值←ch6；
     * ch7=风险←[ch2,ch3]；ch1=结论←全部前置（ch2..ch7）。
     *
     * @return 返回处理结果。
     */
    private static Map<String, List<String>> staticIvrDepEdges() {
        Map<String, List<String>> m = new LinkedHashMap<>();
        m.put("ch6", List.of("ch4", "ch5"));
        m.put("ch2", List.of("ch6"));
        m.put("ch3", List.of("ch6"));
        m.put("ch7", List.of("ch2", "ch3"));
        m.put("ch1", List.of("ch2", "ch3", "ch4", "ch5", "ch6", "ch7"));
        return m;
    }
    // （DD 规则合成/兜底逻辑已收敛至 com.openjiuwen.lead.admin.dd.DdDerivationRules —— 账1 平移）
}
