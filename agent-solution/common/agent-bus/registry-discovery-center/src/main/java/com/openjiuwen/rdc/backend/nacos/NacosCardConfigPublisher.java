/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

import com.alibaba.nacos.api.ai.constant.AiConstants;
import com.alibaba.nacos.api.ai.model.a2a.AgentCard;
import com.alibaba.nacos.api.ai.model.a2a.AgentInterface;
import com.alibaba.nacos.api.exception.NacosException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.rdc.core.RegistryApiException;

import java.util.ArrayList;
import java.util.List;

/**
 * A1 card-face publisher of the nacos backend (FEAT-048 L2 §3.5): releases
 * the submitted agent card through the official AI service
 * ({@code releaseAgentCard}, config semantics — the same card publishing and
 * version semantics the agent-registry-nacos client uses), so the broader
 * Nacos ecosystem keeps discovering the card while the unified API serves
 * its own byte-exact snapshot from {@link RdcMetaConfigStore}.
 *
 * <p>Instance-bound URLs are scrubbed to the non-routable placeholder before
 * release — live routing is endpoint-registry business, never a card
 * address.
 *
 * @since 0.1.0 (2026)
 */
public class NacosCardConfigPublisher {
    /**
     * Version filled into blank card versions before release; the endpoint face
     * reuses it so both faces stay version-aligned (shared with the adapter).
     */
    static final String DEFAULT_CAPABILITY_VERSION = "0.0.0";

    // Runtime cards carry A2A-SDK fields (securityRequirements, signatures, ...) the
    // bundled Nacos model does not know; the release face projects only known fields
    // while D2 keeps the byte-exact rawJson, so unknown fields are ignored here.
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private static final String DEFAULT_PROTOCOL_VERSION = "1.0";

    private static final String DEFAULT_TRANSPORT = "JSONRPC";

    private final NacosNamespaceClients clients;

    /**
     * Builds the publisher over the per-tenant client supplier.
     *
     * @param clients the tenant-scoped Nacos clients
     */
    public NacosCardConfigPublisher(NacosNamespaceClients clients) {
        this.clients = clients;
    }

    /**
     * Releases the card for the agent (SERVICE registration type, set as
     * latest version).
     *
     * @param tenantId tenant
     * @param agentId agent (the card name invariant)
     * @param rawCardJson the original agent card JSON
     * @throws RegistryApiException INVALID_ARGUMENT when the card JSON cannot
     *         be parsed
     */
    public void publish(String tenantId, String agentId, String rawCardJson) {
        AgentCard card;
        try {
            card = MAPPER.readValue(rawCardJson, AgentCard.class);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw RegistryApiException.invalidArgument("agentCardJson is not a valid agent card: "
                    + e.getMessage());
        }
        ensureNameAndCapabilityVersion(card, agentId);
        ensureReleasableInterfaces(card, agentId);
        NacosCardRouting.scrubInstanceBoundUrls(card);
        try {
            clients.forTenant(tenantId).aiService()
                    .releaseAgentCard(card, AiConstants.A2a.A2A_ENDPOINT_TYPE_SERVICE, true);
        } catch (NacosException e) {
            throw new IllegalStateException("Nacos agent card release failed for agentId=" + agentId, e);
        }
    }

    /**
     * Fills blank identity/version only; the card name must already equal the
     * agentId (unified A1 invariant, validated upstream and re-checked here).
     *
     * @param card parsed card
     * @param agentId registry identity
     */
    private static void ensureNameAndCapabilityVersion(AgentCard card, String agentId) {
        String displayName = card.getName();
        if (displayName == null || displayName.isBlank()) {
            card.setName(agentId);
        }
        if (displayName != null && !displayName.isBlank() && !displayName.equals(agentId)) {
            throw RegistryApiException.invalidArgument("card name '" + displayName
                    + "' must equal the registered agentId '" + agentId + "'");
        }
        if (card.getVersion() == null || card.getVersion().isBlank()) {
            // Card.version is capability/business version — never fill from contractVersion.
            card.setVersion(DEFAULT_CAPABILITY_VERSION);
        }
    }

    /**
     * Completes the released card to the A2A face the Nacos server validates:
     * every kept interface carries url + protocolBinding + protocolVersion,
     * and a url-only card gains one synthesized interface. The D2 snapshot
     * keeps the submitted rawJson — this normalization applies to the release
     * face only.
     *
     * @param card parsed card
     * @param agentId registry identity
     * @throws RegistryApiException INVALID_ARGUMENT when neither interfaces nor
     *         url are present (the server would reject the release)
     */
    private static void ensureReleasableInterfaces(AgentCard card, String agentId) {
        List<AgentInterface> kept = new ArrayList<>();
        if (card.getSupportedInterfaces() != null) {
            for (AgentInterface each : card.getSupportedInterfaces()) {
                if (each == null || each.getUrl() == null || each.getUrl().isBlank()) {
                    continue;
                }
                if (each.getProtocolBinding() == null || each.getProtocolBinding().isBlank()) {
                    each.setProtocolBinding(DEFAULT_TRANSPORT);
                }
                if (each.getProtocolVersion() == null || each.getProtocolVersion().isBlank()) {
                    each.setProtocolVersion(defaultProtocolVersion(card));
                }
                kept.add(each);
            }
        }
        if (kept.isEmpty() && card.getUrl() != null && !card.getUrl().isBlank()) {
            AgentInterface preferred = new AgentInterface();
            preferred.setUrl(card.getUrl());
            preferred.setProtocolBinding(DEFAULT_TRANSPORT);
            preferred.setProtocolVersion(defaultProtocolVersion(card));
            preferred.setTransport(DEFAULT_TRANSPORT);
            kept.add(preferred);
            card.setPreferredTransport(DEFAULT_TRANSPORT);
        }
        if (kept.isEmpty()) {
            throw RegistryApiException.invalidArgument("agentCardJson must carry supportedInterfaces or url "
                    + "to be releasable: " + agentId);
        }
        card.setSupportedInterfaces(kept);
        if (card.getProtocolVersion() == null || card.getProtocolVersion().isBlank()) {
            card.setProtocolVersion(defaultProtocolVersion(card));
        }
    }

    private static String defaultProtocolVersion(AgentCard card) {
        return card.getProtocolVersion() == null || card.getProtocolVersion().isBlank()
                ? DEFAULT_PROTOCOL_VERSION : card.getProtocolVersion();
    }
}
