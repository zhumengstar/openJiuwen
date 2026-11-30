/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

import com.alibaba.nacos.api.ai.AiService;
import com.alibaba.nacos.api.ai.listener.AbstractNacosAgentCardListener;
import com.alibaba.nacos.api.ai.listener.NacosAgentCardEvent;
import com.alibaba.nacos.api.ai.model.a2a.AgentCard;
import com.alibaba.nacos.api.ai.model.a2a.AgentCardDetailInfo;
import com.alibaba.nacos.api.ai.model.a2a.AgentEndpoint;
import com.alibaba.nacos.api.ai.model.a2a.AgentInterface;
import com.alibaba.nacos.api.config.ConfigService;
import com.alibaba.nacos.api.config.listener.Listener;
import com.alibaba.nacos.api.exception.NacosException;

import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * In-memory Nacos double for backend unit tests: a real config map (publish
 * / get / remove / listener bookkeeping) and a Mockito AI service capturing
 * card releases and endpoint registrations. No server connection involved.
 *
 * @since 0.1.0 (2026)
 */
final class InMemoryNacos {
    final AiService aiService = Mockito.mock(AiService.class);

    final ConfigService configService = Mockito.mock(ConfigService.class);

    /** dataId → content, the authoritative config plane. */
    final Map<String, String> configs = new HashMap<>();

    /** dataId → attached listeners (subscription bookkeeping assertions). */
    final Map<String, List<Listener>> listeners = new HashMap<>();

    /** Released cards in call order. */
    final List<AgentCard> releasedCards = new ArrayList<>();

    /** name → registered endpoints in call order. */
    final Map<String, List<AgentEndpoint>> registeredEndpoints = new LinkedHashMap<>();

    /** name → registered endpoints that are still live. */
    final Map<String, List<AgentEndpoint>> liveEndpoints = new HashMap<>();

    /** Cards answered by subscribeAgentCard (the SERVICE discovery view). */
    final Map<String, AgentCardDetailInfo> discoverableCards = new HashMap<>();

    /** name → the card subscriber registered by the code under test. */
    private final Map<String, AbstractNacosAgentCardListener> cardListeners = new HashMap<>();

    private InMemoryNacos() {
        stubConfig();
        stubAi();
    }

    static InMemoryNacos create() {
        return new InMemoryNacos();
    }

    NacosNamespaceClients clients() {
        return NacosNamespaceClients.from(
                namespace -> new NacosNamespaceClients.ScopedClients(aiService, configService));
    }

    /**
     * Publishes one endpoint registration (simulating the naming side).
     *
     * @param card the published card detail keyed by its agent name
     */
    void markLive(AgentCardDetailInfo card) {
        discoverableCards.put(card.getName(), card);
    }

    /**
     * Simulates the server pushing the current discovery view of one agent to
     * its subscriber — the same channel the real server uses to converge the
     * consumer-side card snapshot.
     *
     * @param agentName the Nacos agent key
     */
    void pushCard(String agentName) {
        pushCard(agentName, discoverableCards.get(agentName));
    }

    /**
     * Simulates the server pushing an arbitrary payload to one agent's
     * subscriber — the cross-namespace pollution shape where the notifier
     * dispatches a foreign-tenant card to a same-name listener.
     *
     * @param agentName the Nacos agent key
     * @param payload the (possibly foreign) card carried by the event
     */
    void pushCard(String agentName, AgentCardDetailInfo payload) {
        AbstractNacosAgentCardListener listener = cardListeners.get(agentName);
        if (listener != null && payload != null) {
            listener.onEvent(new NacosAgentCardEvent(payload));
        }
    }

    private void stubConfig() throws AssertionError {
        try {
            Mockito.when(configService.publishConfig(Mockito.anyString(), Mockito.anyString(), Mockito.anyString()))
                    .thenAnswer(invocation -> {
                        configs.put(invocation.getArgument(0), invocation.getArgument(2));
                        return true;
                    });
            Mockito.when(configService.getConfig(Mockito.anyString(), Mockito.anyString(), Mockito.anyLong()))
                    .thenAnswer(invocation -> configs.get(invocation.getArgument(0)));
            Mockito.when(configService.removeConfig(Mockito.anyString(), Mockito.anyString()))
                    .thenAnswer(invocation -> configs.remove(invocation.getArgument(0)) != null);
            Mockito.doAnswer(invocation -> {
                listeners.computeIfAbsent(invocation.getArgument(0), ignored -> new ArrayList<>())
                        .add(invocation.getArgument(2));
                return null;
            }).when(configService).addListener(Mockito.anyString(), Mockito.anyString(), Mockito.any(Listener.class));
            Mockito.doAnswer(invocation -> {
                List<Listener> attached = listeners.get(invocation.getArgument(0));
                if (attached != null) {
                    attached.remove(invocation.getArgument(2));
                }
                return null;
            }).when(configService).removeListener(Mockito.anyString(), Mockito.anyString(), Mockito.any());
        } catch (NacosException neverThrown) {
            throw new AssertionError("config service stubbing cannot throw", neverThrown);
        }
    }

    private void stubAi() throws AssertionError {
        try {
            Mockito.doAnswer(invocation -> {
                releasedCards.add(invocation.getArgument(0));
                return null;
            }).when(aiService).releaseAgentCard(Mockito.any(), Mockito.anyString(), Mockito.anyBoolean());

            Mockito.doAnswer(invocation -> {
                String agentName = invocation.getArgument(0);
                AgentEndpoint endpoint = invocation.getArgument(1);
                registeredEndpoints.computeIfAbsent(agentName, ignored -> new ArrayList<>()).add(endpoint);
                liveEndpoints.computeIfAbsent(agentName, ignored -> new ArrayList<>()).add(endpoint);
                return null;
            }).when(aiService).registerAgentEndpoint(Mockito.anyString(), Mockito.any(AgentEndpoint.class));

            Mockito.doAnswer(invocation -> {
                String agentName = invocation.getArgument(0);
                Collection<AgentEndpoint> batch = invocation.getArgument(1);
                registeredEndpoints.computeIfAbsent(agentName, ignored -> new ArrayList<>()).addAll(batch);
                liveEndpoints.computeIfAbsent(agentName, ignored -> new ArrayList<>()).addAll(batch);
                return null;
            }).when(aiService).registerAgentEndpoint(Mockito.anyString(), Mockito.anyCollection());

            Mockito.doAnswer(invocation -> {
                String agentName = invocation.getArgument(0);
                AgentEndpoint endpoint = invocation.getArgument(1);
                List<AgentEndpoint> live = liveEndpoints.get(agentName);
                if (live != null) {
                    live.removeIf(candidate -> candidate.getAddress().equals(endpoint.getAddress())
                            && candidate.getPort() == endpoint.getPort());
                }
                return null;
            }).when(aiService).deregisterAgentEndpoint(Mockito.anyString(), Mockito.any(AgentEndpoint.class));

            Mockito.doAnswer(invocation -> {
                cardListeners.put(invocation.getArgument(0), invocation.getArgument(2));
                return discoverableCards.get(invocation.getArgument(0));
            }).when(aiService).subscribeAgentCard(Mockito.anyString(), Mockito.anyString(), Mockito.any());

            Mockito.when(aiService.getAgentCard(Mockito.anyString()))
                    .thenAnswer(invocation -> discoverableCards.get(invocation.getArgument(0)));
        } catch (NacosException neverThrown) {
            throw new AssertionError("ai service stubbing cannot throw", neverThrown);
        }
    }

    /**
     * Builds a SERVICE-view card with one routable interface per URL.
     *
     * @param name the card name
     * @param version the card business version
     * @param protocolVersion the interface protocol version
     * @param urls the routable interface URLs
     * @return the card detail info
     */
    static AgentCardDetailInfo serviceCard(String name, String version, String protocolVersion, String... urls) {
        AgentCardDetailInfo card = new AgentCardDetailInfo();
        card.setName(name);
        card.setVersion(version);
        List<AgentInterface> interfaces = new ArrayList<>();
        for (String url : urls) {
            AgentInterface iface = new AgentInterface();
            iface.setUrl(url);
            iface.setProtocolVersion(protocolVersion);
            interfaces.add(iface);
        }
        card.setSupportedInterfaces(interfaces);
        return card;
    }

    /**
     * Returns the still-live endpoint addresses of one agent.
     *
     * @param agentName the Nacos agent key
     * @return the live {@code address:port} strings
     */
    List<String> liveAddresses(String agentName) {
        return liveEndpoints.getOrDefault(agentName, List.of()).stream()
                .map(endpoint -> endpoint.getAddress() + ":" + endpoint.getPort())
                .collect(Collectors.toList());
    }
}
