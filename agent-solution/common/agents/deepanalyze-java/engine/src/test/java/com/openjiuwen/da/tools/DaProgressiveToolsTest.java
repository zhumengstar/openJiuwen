/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.agents.reactrails.toolkit.ProgressiveVisibilityRail;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.session.AgentSessionApi;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DaProgressiveTools：search_tools 按名称与描述检索，load_tools 把工具写进会话可见集（core ProgressiveToolRail 读取）。
 */
class DaProgressiveToolsTest {
    private static final Map<String, ToolCard> TOOLS = tools(
            card("pubchem_query", "查询 PubChem 化合物信息"),
            card("wikipedia", "搜索维基百科条目"),
            card("scholar_search", "搜索学术论文（Semantic Scholar）"),
            card("search_tools", "meta"),
            card("load_tools", "meta"));

    @Test
    void search_matchesNameOrDescription_namesRankFirst_metaToolsExcluded() {
        List<Map<String, Object>> found = DaProgressiveTools.search(TOOLS, "搜索", 10, 1);
        List<Map<String, Object>> byName = DaProgressiveTools.search(TOOLS, "scholar 论文", 10, 1);

        assertThat(found).extracting(match -> match.get("name")).containsExactly("scholar_search", "wikipedia");
        assertThat(byName).extracting(match -> match.get("name")).containsExactly("scholar_search");
        assertThat(DaProgressiveTools.search(TOOLS, "tools", 10, 1)).isEmpty();
    }

    @Test
    void search_detailLevelAddsParameters() {
        Map<String, Object> level2 = DaProgressiveTools.search(TOOLS, "pubchem", 5, 2).get(0);
        Map<String, Object> level3 = DaProgressiveTools.search(TOOLS, "pubchem", 5, 3).get(0);

        assertThat(level2).containsEntry("parameters", List.of("query")).containsEntry("required", List.of("query"));
        assertThat(level3).containsKey("input_schema");
    }

    @Test
    void load_appendsToSessionVisibleSet_unknownAndMetaReported() {
        AgentSessionApi session = mock(AgentSessionApi.class);
        when(session.getState(DaProgressiveTools.VISIBLE_TOOLS_KEY)).thenReturn(List.of("wikipedia"));

        Map<String, Object> result = DaProgressiveTools.load(TOOLS, session,
                List.of("pubchem_query", "no_such_tool", "load_tools"), false, 12);

        assertThat(result.get("loaded")).isEqualTo(List.of("pubchem_query"));
        assertThat(result.get("not_found")).isEqualTo(List.of("no_such_tool", "load_tools"));
        verify(session).updateState(
                Map.of(DaProgressiveTools.VISIBLE_TOOLS_KEY, List.of("wikipedia", "pubchem_query")));
    }

    @Test
    void load_replaceAndCapKeepNewest() {
        AgentSessionApi session = mock(AgentSessionApi.class);
        when(session.getState(DaProgressiveTools.VISIBLE_TOOLS_KEY)).thenReturn(List.of("wikipedia"));

        Map<String, Object> replaced = DaProgressiveTools.load(TOOLS, session, List.of("pubchem_query"), true, 12);
        Map<String, Object> capped = DaProgressiveTools.load(TOOLS, session,
                List.of("pubchem_query", "scholar_search"), false, 2);

        assertThat(replaced.get("visible_tools")).isEqualTo(List.of("pubchem_query"));
        assertThat(capped.get("visible_tools")).isEqualTo(List.of("pubchem_query", "scholar_search"));
        assertThatThrownBy(() -> DaProgressiveTools.load(TOOLS, null, List.of("wikipedia"), false, 12))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void searchOutput_requiresQuery_capsLimit() {
        Map<String, Object> missing = DaProgressiveTools.searchOutput(TOOLS, Map.of());
        Map<String, Object> found = DaProgressiveTools.searchOutput(TOOLS, Map.of("query", "搜索", "limit", 1));

        assertThat(missing).containsEntry("error", "query is required");
        assertThat(found).containsEntry("count", 1);
        assertThat(String.valueOf(found.get("next_step"))).contains("load_tools");
    }

    @Test
    void candidates_keepOnlyToolsOfferedToThisSession() {
        AgentSessionApi session = mock(AgentSessionApi.class);
        when(session.getState(ProgressiveVisibilityRail.CANDIDATES_KEY)).thenReturn(List.of("wikipedia"));

        assertThat(DaProgressiveTools.candidates(TOOLS, session)).containsOnlyKeys("wikipedia");
        assertThat(DaProgressiveTools.candidates(TOOLS, null)).isSameAs(TOOLS);
    }

    private static ToolCard card(final String name, final String description) {
        return ToolCard.builder().id(name).name(name).description(description)
                .inputParams(Map.of("type", "object", "properties", Map.of("query", Map.of("type", "string")),
                        "required", List.of("query")))
                .build();
    }

    private static Map<String, ToolCard> tools(final ToolCard... cards) {
        Map<String, ToolCard> map = new LinkedHashMap<>();
        for (ToolCard card : cards) {
            map.put(card.getName(), card);
        }
        return map;
    }
}
