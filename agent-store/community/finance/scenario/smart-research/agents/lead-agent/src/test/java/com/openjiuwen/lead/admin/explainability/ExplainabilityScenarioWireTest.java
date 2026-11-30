/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.explainability;

import com.openjiuwen.framework.derivation.DerivationAnalyzer;
import com.openjiuwen.lead.admin.agentbuilder.AgentBuilderService;
import com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionEntity;
import com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionRepository;
import com.openjiuwen.lead.admin.outline.OutlineService;
import com.openjiuwen.lead.conversation.ConversationService;
import com.openjiuwen.mvp.runtime.structure.FrozenStructure;
import com.openjiuwen.mvp.runtime.structure.OutlineNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 四场景推导图接线（2026-10-14 推导图补齐自由写作+投价）红绿锁——mock 协作者 +
 * 真 SkillLoader/真 DerivationAnalyzer 全链，锁两条新链的端到端形状：
 *
 * <ul>
 *   <li><b>IVR（投价）</b>：依赖边 def.workflow.nodes[].dependsOn 优先（多形态兼容：
 *       draft_ 节点 id / 裸 skill 名 / chN 直写），无可解析声明时标准七章形回落静态表
 *       （pipeline.schema.yaml dependencies 权威值）；结论章=ch1 倒金字塔</li>
 *   <li><b>FREE（自由写作）</b>：章结构在会话级 L3 冻结骨架（def template.sections 恒空）——
 *       specsOf/depsOf 与真启动单一真源，按「伪 skill 名」逐章合成 schema
 *       （consulting-analysis-chN，防全章真名同名互相覆盖），末章为根；retrieve 非章节点
 *       过滤后再下发</li>
 * </ul>
 *
 * <p>构造范式对齐 OrchestratorControllerOutlineDerivationTest（mock 协作者）+
 * SkillLoaderTest（@TempDir 每 skill 一目录，PASS 档无 frontmatter 时目录名即 skill 名）。
 * 栏位拉取走 DdSourceFieldsFetcher → WebCitationProvider 静态空库 → 空 Map（零 DB 依赖）。
 */
class ExplainabilityScenarioWireTest {
    @TempDir
    Path skillsDir;

    // ══════════ 脚手架 ══════════

    private static AgentDefinitionEntity entityOf(String agentId, String definitionJson) {
        AgentDefinitionEntity e = new AgentDefinitionEntity();
        e.setAgentId(agentId);
        e.setAgentName("场景接线测试");
        e.setDefinitionJson(definitionJson);
        return e;
    }

    /**
     * 控制器装配：repo 精确命中 + skillsDir 直返（真 SkillLoader 加载）+ 会话/大纲 mock。 
     *
     * @param entity 实体。
     * @param convSvc 会话服务。
     * @param outlineSvc 大纲服务。
     * @return 返回处理结果。
     */
    private ExplainabilityController controllerOf(AgentDefinitionEntity entity,
            ConversationService convSvc, OutlineService outlineSvc) {
        AgentDefinitionRepository repo = mock(AgentDefinitionRepository.class);
        when(repo.findByAgentId(entity.getAgentId())).thenReturn(Optional.of(entity));
        when(repo.findFirstByAgentIdStartingWithOrderByUpdatedAtDesc(anyString()))
            .thenReturn(Optional.empty());
        AgentBuilderService abs = mock(AgentBuilderService.class);
        when(abs.resolveSkillsForRuntime(any())).thenReturn(skillsDir);
        return new ExplainabilityController(repo, abs, convSvc, outlineSvc);
    }

    /**
     * 最小 skill 目录：SKILL.md（PASS 档目录名即 skill 名）+ 单节 schema（min_total_words 出链）。
     *  节号键必须引号——裸 {@code 1.1:} 会被 snakeyaml 解析成 Double 键。 
     *
     * @param name 名称。
     * @param chapterName 章节名称。
     * @param sectionId 章节ID。
     * @param sectionTitle 章节标题。
     * @throws Exception 异常。
     */
    private void minSkill(String name, String chapterName, String sectionId, String sectionTitle)
            throws Exception {
        Path d = skillsDir.resolve(name);
        Files.createDirectories(d);
        Files.writeString(d.resolve("SKILL.md"), name + " 写作指令正文");
        Files.writeString(d.resolve("skill.schema.yaml"),
            "chapter_name: " + chapterName + "\n"
            + "min_total_words: 100\n"
            + "sections:\n"
            + "  \"" + sectionId + "\":\n    title: " + sectionTitle + "\n");
    }

    private static Map<String, Object> chapterMsg(String phase, String content) {
        return Map.of("phase", phase, "content", content);
    }

    private static DerivationAnalyzer.ChapterMeta metaOf(DerivationAnalyzer.DerivationGraph g,
            String chapterId) {
        return g.chapters().stream()
            .filter(c -> chapterId.equals(c.chapterId())).findFirst().orElse(null);
    }

    private static OutlineNode chapter(String id, String title, String... kps) {
        OutlineNode n = new OutlineNode();
        n.setId(id);
        n.setTitle(title);
        n.setSelected(true);
        n.setKeyPoints(List.of(kps));
        return n;
    }

    private static OutlineNode sub(String title) {
        OutlineNode n = new OutlineNode();
        n.setTitle(title);
        n.setSelected(true);
        return n;
    }

    // ══════════ IVR（投价）══════════

    /**
     * 7 章投价 def 骨架（skill 目录/sections/skills 三件齐，章号=sections 位次）；
     *  workflow 由调用方拼装（null=不带 workflow，测静态表回落）。 
     *
     * @param workflowJson 工作流JSON。
     * @return 返回处理结果。
     * @throws Exception 异常。
     */
    private String ivrDefJson(String workflowJson) throws Exception {
        String[][] ch = {
            {"conclusion", "第一章 结论"},
            {"earnings", "第二章 盈利预测"},
            {"valuation", "第三章 估值分析"},
            {"industry", "第四章 行业分析"},
            {"company", "第五章 公司分析"},
            {"fundraising", "第六章 募投分析"},
            {"risk", "第七章 风险因素"}};
        StringBuilder skills = new StringBuilder();
        StringBuilder sections = new StringBuilder();
        for (int i = 0; i < ch.length; i++) {
            String skill = "ivr-chapter-" + ch[i][0];
            minSkill(skill, ch[i][1], (i + 1) + ".1", ch[i][1] + "要点");
            if (i > 0) {
                skills.append(',');
                sections.append(',');
            }
            skills.append('"').append(skill).append('"');
            sections.append("{\"name\":\"").append(ch[i][1])
                .append("\",\"workflowNodeId\":\"draft_").append(skill).append("\"}");
        }
        return "{\"agentId\":\"report_ivr_1\",\"skills\":[" + skills + "],"
            + "\"template\":{\"sections\":[" + sections + "]}"
            + (workflowJson == null ? "" : ",\"workflow\":" + workflowJson) + "}";
    }

    /**
     * 7 章正文（章号键 chapter_chN，与 DdSectionBodyParser 编号标题路径对齐）。 
     *
     * @return 返回处理结果。
     */
    private static List<Map<String, Object>> ivrBodies() {
        return List.of(
            chapterMsg("chapter_ch1", "### 1.1 核心结论\n给予增持评级。"),
            chapterMsg("chapter_ch2", "### 2.1 盈利预测\n营收稳步增长。"),
            chapterMsg("chapter_ch3", "### 3.1 估值分析\n估值合理偏低。"),
            chapterMsg("chapter_ch4", "### 4.1 行业分析\n行业景气上行。"),
            chapterMsg("chapter_ch5", "### 5.1 公司分析\n龙头地位稳固。"),
            chapterMsg("chapter_ch6", "### 6.1 募投分析\n募投项目可行。"),
            chapterMsg("chapter_ch7", "### 7.1 风险因素\n关注需求波动。"));
    }

    @Test
    void ivr_defDeclaresDependencies_multiFormResolvesToChapterEdges() throws Exception {
        // 上游对齐形态：ch6←[ch4,ch5]、ch2/ch3←ch6、ch7←[ch2,ch3]（draft_ 节点 id 形）；
        // 结论章 ch1 用 chN 直写形（多形态兼容）；retrieve 非章节点剔除
        String wf = "{\"nodes\":["
            + "{\"id\":\"retrieve\",\"type\":\"retrieve\"},"
            + "{\"id\":\"draft_ivr-chapter-fundraising\",\"type\":\"draft\",\"skill\":\"ivr-chapter-fundraising\","
            + "\"dependsOn\":[\"retrieve\",\"draft_ivr-chapter-industry\",\"draft_ivr-chapter-company\"]},"
            + "{\"id\":\"draft_ivr-chapter-earnings\",\"type\":\"draft\",\"skill\":\"ivr-chapter-earnings\","
            + "\"dependsOn\":[\"draft_ivr-chapter-fundraising\"]},"
            + "{\"id\":\"draft_ivr-chapter-valuation\",\"type\":\"draft\",\"skill\":\"ivr-chapter-valuation\","
            + "\"dependsOn\":[\"ivr-chapter-fundraising\"]},"
            + "{\"id\":\"draft_ivr-chapter-risk\",\"type\":\"draft\",\"skill\":\"ivr-chapter-risk\","
            + "\"dependsOn\":[\"draft_ivr-chapter-earnings\",\"draft_ivr-chapter-valuation\"]},"
            + "{\"id\":\"draft_ivr-chapter-conclusion\",\"type\":\"draft\",\"skill\":\"ivr-chapter-conclusion\","
            + "\"dependsOn\":[\"ch2\",\"ch3\",\"ch4\",\"ch5\",\"ch6\",\"ch7\"]}]}";
        ConversationService convSvc = mock(ConversationService.class);
        when(convSvc.getMessages("sess-ivr-1")).thenReturn(ivrBodies());
        Map<String, Object> resp = controllerOf(entityOf("report_ivr_1", ivrDefJson(wf)),
                convSvc, mock(OutlineService.class))
            .explainability("sess-ivr-1", "report_ivr_1", "sess-ivr-1");

        assertEquals(true, resp.get("ok"), String.valueOf(resp.get("reason")));
        assertEquals("ivr", resp.get("scenario"));
        DerivationAnalyzer.DerivationGraph g = resp.get("graph") instanceof DerivationAnalyzer.DerivationGraph graph
            ? graph : fail("graph 非 DerivationGraph: " + resp.get("graph"));
        assertEquals(7, g.chapters().size(), "7 skill 各出链 → 7 章元数据");
        assertEquals(List.of("ch4", "ch5"), metaOf(g, "ch6").dependsOn(), "draft_ 节点 id 形 + retrieve 剔除");
        assertEquals(List.of("ch6"), metaOf(g, "ch2").dependsOn(), "draft_ 节点 id 形");
        assertEquals(List.of("ch6"), metaOf(g, "ch3").dependsOn(), "裸 skill 名形（dependsOn 无前缀直写 skill）");
        assertEquals(List.of("ch2", "ch3"), metaOf(g, "ch7").dependsOn());
        assertEquals(List.of("ch2", "ch3", "ch4", "ch5", "ch6", "ch7"),
            metaOf(g, "ch1").dependsOn(), "结论章 chN 直写形，聚合全部前置");
        assertNull(metaOf(g, "ch4").dependsOn(), "行业章无声明 → 无边（宁缺毋错）");
        // 结论章=ch1 倒金字塔：栏位 1.1 从正文重建
        assertEquals("rebuilt", g.conclusion().basedOn());
        assertTrue(String.valueOf(g.conclusion().node().v()).contains("给予增持评级"),
            "结论取 ch1 正文 1.1 栏位值: " + g.conclusion().node().v());
    }

    @Test
    void ivrNoDeclFallsBackStaticTable() throws Exception {
        // 无 workflow 声明 → 可解析章间依赖为空 → skillToChapter.size()==7 才切静态兜底表
        ConversationService convSvc = mock(ConversationService.class);
        when(convSvc.getMessages("sess-ivr-2")).thenReturn(ivrBodies());
        Map<String, Object> resp = controllerOf(entityOf("report_ivr_1", ivrDefJson(null)),
                convSvc, mock(OutlineService.class))
            .explainability("sess-ivr-2", "report_ivr_1", "sess-ivr-2");

        assertEquals(true, resp.get("ok"), String.valueOf(resp.get("reason")));
        assertEquals("ivr", resp.get("scenario"));
        DerivationAnalyzer.DerivationGraph g = resp.get("graph") instanceof DerivationAnalyzer.DerivationGraph graph
            ? graph : fail("graph 非 DerivationGraph: " + resp.get("graph"));
        assertEquals(List.of("ch4", "ch5"), metaOf(g, "ch6").dependsOn(), "静态表：募投←[行业,公司]");
        assertEquals(List.of("ch6"), metaOf(g, "ch2").dependsOn(), "静态表：盈利←募投");
        assertEquals(List.of("ch2", "ch3"), metaOf(g, "ch7").dependsOn(), "静态表：风险←[盈利,估值]");
        assertEquals(List.of("ch2", "ch3", "ch4", "ch5", "ch6", "ch7"),
            metaOf(g, "ch1").dependsOn(), "静态表：结论←全部前置");
        assertNull(metaOf(g, "ch4").dependsOn(), "行业/公司章无依赖不进表");
    }

    // ══════════ FREE（自由写作）══════════

    @Test
    void freeWritingL3PseudoSkillRemap() {
        // L3 冻结骨架 4 章三态依赖 + 末章 2 小节：
        //   ch1 null→[retrieve]、ch2 []→[retrieve]、ch3 [ch1,ch2]→[ch1,ch2]、ch4 null→[ch3]
        OutlineNode c1 = chapter("ch1", "第一章 行业概况", "政策", "规模");
        OutlineNode c2 = chapter("ch2", "第二章 竞争格局", "份额", "壁垒");
        c2.setDependsOn(List.of());
        OutlineNode c3 = chapter("ch3", "第三章 财务分析", "营收", "利润");
        c3.setDependsOn(List.of("ch1", "ch2"));
        OutlineNode c4 = chapter("ch4", "第四章 投资建议与风险提示", "建议", "风险");
        c4.setChildren(List.of(sub("投资建议"), sub("风险提示")));
        FrozenStructure frozen = new FrozenStructure();
        frozen.setChapters(List.of(c1, c2, c3, c4));
        OutlineService outlineSvc = mock(OutlineService.class);
        when(outlineSvc.getFrozen("sess-free-1")).thenReturn(Optional.of(frozen));

        ConversationService convSvc = mock(ConversationService.class);
        when(convSvc.getMessages("sess-free-1")).thenReturn(List.of(
            chapterMsg("chapter_ch4", "### 4.1 投资建议\n建议增持。\n### 4.2 风险提示\n注意回撤风险。")));

        // def：freeWriting:true + template.sections 恒空 + skills=[consulting-analysis]
        // （章结构全在会话级 L3，不在 def）
        String json = "{\"agentId\":\"report_free_1\",\"freeWriting\":true,"
            + "\"skills\":[\"consulting-analysis\"],"
            + "\"template\":{\"sections\":[]}}";
        // ticketNo=thread.id 即会话 id（前端约定），与 sessionId 同键
        Map<String, Object> resp = controllerOf(entityOf("report_free_1", json),
                convSvc, outlineSvc)
            .explainability("sess-free-1", "report_free_1", "sess-free-1");

        assertEquals(true, resp.get("ok"), String.valueOf(resp.get("reason")));
        assertEquals("free", resp.get("scenario"));
        DerivationAnalyzer.DerivationGraph g = resp.get("graph") instanceof DerivationAnalyzer.DerivationGraph graph
            ? graph : fail("graph 非 DerivationGraph: " + resp.get("graph"));
        // 伪 skill 名逐章合成（全章真名同为 consulting-analysis 会互相覆盖）
        assertEquals(4, g.chapters().size(), "L3 4 章 → 4 章元数据");
        assertEquals("consulting-analysis-ch1", metaOf(g, "ch1").skillName());
        assertEquals("consulting-analysis-ch4", metaOf(g, "ch4").skillName());
        // depsOf 重映射（与运行时 DAG 单一真源）+ retrieve 过滤后下发
        assertEquals(List.of("ch1", "ch2"), metaOf(g, "ch3").dependsOn(), "声明依赖 → 重映射章边");
        assertEquals(List.of("ch3"), metaOf(g, "ch4").dependsOn(), "null 依赖 → prev 链");
        assertNull(metaOf(g, "ch1").dependsOn(), "首章只有 retrieve（非章节点）→ 滤空无边");
        assertNull(metaOf(g, "ch2").dependsOn(), "显式空依赖同上");
        // 末章为根：结论标签=末章标题，取值=末章小节正文
        assertEquals("rebuilt", g.conclusion().basedOn());
        assertEquals("第四章 投资建议与风险提示", g.conclusion().node().k());
        assertTrue(String.valueOf(g.conclusion().node().v()).contains("建议增持"),
            "结论取末章 4.1 小节正文: " + g.conclusion().node().v());
    }

    @Test
    void freeWriting_noFrozenOutline_failSoftFallback() {
        // 存量老会话（L3 落库前）/未确认大纲：ok=false + reason，前端回落事件流
        String json = "{\"agentId\":\"report_free_1\",\"freeWriting\":true,"
            + "\"skills\":[\"consulting-analysis\"],"
            + "\"template\":{\"sections\":[]}}";
        OutlineService outlineSvc = mock(OutlineService.class);
        when(outlineSvc.getFrozen("sess-old-1")).thenReturn(Optional.empty());
        Map<String, Object> resp = controllerOf(entityOf("report_free_1", json),
                mock(ConversationService.class), outlineSvc)
            .explainability("sess-old-1", "report_free_1", "sess-old-1");

        assertEquals(false, resp.get("ok"));
        assertTrue(String.valueOf(resp.get("reason")).contains("冻结大纲"),
            "fail-soft 原因可读: " + resp.get("reason"));
    }
}
