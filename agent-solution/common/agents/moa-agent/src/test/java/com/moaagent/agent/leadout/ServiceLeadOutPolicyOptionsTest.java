/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.leadout.skill.LeadOutModelContext;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * ServiceLeadOutPolicyOptionsTest
 *
 * @since 2026-10-06
 */
class ServiceLeadOutPolicyOptionsTest {
    private final CandidateCard query = card("query", CandidateCard.Risk.LOW, CandidateCard.Kind.AGENT);
    private final CandidateCard combo = card("combo", CandidateCard.Risk.HIGH, CandidateCard.Kind.AGENT);
    private final CandidateCard tool = card("tool", CandidateCard.Risk.LOW, CandidateCard.Kind.TOOL);
    private final ServiceLeadOutContext context = new ServiceLeadOutContext("sid", "办理", "todo", "办理", "query",
            "查询", "{}", List.of(), List.of("query"), List.of(query, combo, tool), Map.of(), "", "moa");
    private final ServiceLeadOut result = new ServiceLeadOut(ServiceLeadOut.SCHEMA, "L2", null,
            List.of(item("query"), item("combo"), item("combo"), item("tool"), item("missing")));

    @Test
    void defaultsContinueToRejectRepeatAndHighRiskSuggestions() {
        assertThat(ServiceLeadOutPolicy.filter(result, context).items()).isEmpty();
    }

    @Test
    void catalogWhitelistKeepsRiskAndRejectsInvalidEntries() {
        var options = new ServiceLeadOutPolicy.Options(List.of("combo", "tool", "missing"), List.of("query"));
        var output = ServiceLeadOutPolicy.filter(result, context, options);
        assertThat(output.items()).extracting(ServiceLeadOutItem::capabilityId).containsExactly("query", "combo");
        assertThat(output.items().get(1).risk()).isEqualTo("HIGH");
        assertThat(combo.risk()).isEqualTo(CandidateCard.Risk.HIGH);
    }

    @Test
    void modelReceivesOnlyExplicitlyAuthorizedHighRiskSuggestions() {
        var defaults = new LeadOutModelContext(List.of(), List.of(), ignored -> Map.of(), 64000).project(context);
        var configured = new LeadOutModelContext(List.of(), List.of(), ignored -> Map.of(), 64000,
                new ServiceLeadOutPolicy.Options(List.of("combo"), List.of())).project(context);
        assertThat(defaults).doesNotContain("combo");
        assertThat(configured).contains("combo").doesNotContain("\"id\":\"tool\"");
    }

    @Test
    void foreignTargetsRequireSourceL2PermissionAndParentCatalogApproval() {
        var offer = new ServiceLeadOut(ServiceLeadOut.SCHEMA, "SKILL", null, List.of(item("foreign"), item("missing")));
        var source = new ServiceLeadOutContext("sid", "办理", "todo", "办理", "query", "查询", "{}",
                List.of(), List.of(), List.of(query), Map.of(), "", "L2");
        var allow = new ServiceLeadOutPolicy.Options(List.of(), List.of(), List.of("foreign"));
        assertThat(ServiceLeadOutPolicy.filter(offer, source, allow).items())
                .extracting(ServiceLeadOutItem::capabilityId).containsExactly("foreign");
        var parent = new ServiceLeadOutContext("sid", "办理", "todo", "办理", "query", "查询", "{}",
                List.of(), List.of(), List.of(query), Map.of(), "", "L1");
        assertThat(ServiceLeadOutPolicy.filter(offer, parent, allow).items()).isEmpty();
        var withCatalog = new ServiceLeadOutContext("sid", "办理", "todo", "办理", "query", "查询", "{}",
                List.of(), List.of(), List.of(query, card("foreign", CandidateCard.Risk.LOW, CandidateCard.Kind.AGENT)),
                Map.of(), "", "L1");
        assertThat(ServiceLeadOutPolicy.filter(offer, withCatalog).items())
                .extracting(ServiceLeadOutItem::capabilityId).containsExactly("foreign");
    }

    @Test
    void customInputContractDoesNotGetWrappedOrExpandedByTheFramework() {
        var custom = new LeadOutModelContext(ignored -> Map.of("evidence", Map.of("changed", true)), 1024);
        assertThat(custom.project(context)).isEqualTo("{\"evidence\":{\"changed\":true}}");
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                new LeadOutModelContext(ignored -> Map.of("large", "x".repeat(1024)), 1024).project(context))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static ServiceLeadOutItem item(String id) {
        return new ServiceLeadOutItem(id, "", "建议", "BUTTON", "LOW");
    }
    private static CandidateCard card(String id, CandidateCard.Risk risk, CandidateCard.Kind kind) {
        return new CandidateCard(id, id, id, List.of(), List.of(), "adapter", id, risk, null, kind);
    }
}
