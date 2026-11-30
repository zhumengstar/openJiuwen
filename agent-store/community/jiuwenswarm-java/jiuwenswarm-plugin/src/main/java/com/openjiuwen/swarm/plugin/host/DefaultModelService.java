/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.host;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.Model.ModelClientFactory;
import com.openjiuwen.core.foundation.llm.modelclients.DefaultModelClientFactories;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;
import com.openjiuwen.swarm.common.KvCacheAffinityConfig;
import com.openjiuwen.swarm.common.ModelConfiguration;
import com.openjiuwen.swarm.plugin.cordis.core.Context;
import com.openjiuwen.swarm.plugin.cordis.core.Plugin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import com.openjiuwen.swarm.plugin.spi.ModelService;

/**
 * Cordis-aware {@link ModelService} implementation.
 *
 * <p>Strategy (plan §4.5 + §4.6):
 * <ol>
 *   <li>If a Cordis plugin has provided a {@code model/<provider>} slot
 *   matching the profile's provider, hand the Cordis factory to
 *   {@code Model}'s static registry and use it. The Cordis slot is the
 *   source of truth for "available providers" and is what new JARs
 *   contribute to.</li>
 *   <li>Otherwise fall back to the historical upstream
 *   {@code Model.FACTORY_REGISTRY} entry installed by
 *   {@link DefaultModelClientFactories#ensureRegistered()}. This
 *   preserves the existing OpenAI / DashScope / etc. providers without
 *   forcing every stock provider to ship as a plugin in this release.</li>
 * </ol>
 *
 * <p>The {@link Plugin} lifecycle is handled through Cordis effects:
 * the plugin's {@code apply} runs in the loader's root context, so
 * slots it {@code ctx.reflect().provide("model/<name>", factory, ...)}
 * are visible here without any explicit cache or registration map on
 * our side.
 */
public final class DefaultModelService implements ModelService, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(DefaultModelService.class);

    /** Cordis service slot for the model capability itself. */
    public static final String SERVICE_SLOT = "model";

    private final Context ctx;
    private final Supplier<ModelClientFactory> hostFactoryProvider;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /**
     * Construct the service.
     *
     * @param ctx the Cordis root context whose reflective layer tracks plugin slots
     * @param hostFactoryProvider supplies the legacy "JiuwenSwarmOpenAI" factory when
     *                            no Cordis plugin has claimed the {@code model/<name>}
     *                            slot. The default provider is
     *                            {@code SwarmOpenAiCompatibleModelClient}'s factory;
     *                            this argument exists so tests can swap it.
     */
    public DefaultModelService(Context ctx, Supplier<ModelClientFactory> hostFactoryProvider) {
        this.ctx = Objects.requireNonNull(ctx, "ctx");
        this.hostFactoryProvider = Objects.requireNonNull(hostFactoryProvider, "hostFactoryProvider");
    }

    @Override
    public boolean isConfigured() {
        return ModelConfiguration.isConfigured();
    }

    @Override
    public Model build(ResolvedLlmConfig config) {
        Objects.requireNonNull(config, "config");
        if (closed.get()) {
            throw new IllegalStateException("DefaultModelService is closed");
        }
        DefaultModelClientFactories.ensureRegistered();
        ModelClientFactory factory = selectFactory(config.getProvider());
        Model.registerFactory(factory);
        // Route to the factory we actually selected: Model resolves its client by
        // clientProvider name, so this must be the selected factory's providerName()
        // (not the profile's raw provider string). Otherwise a profile with the
        // default provider "OpenAI" would resolve to the upstream stock client and
        // silently lose the Swarm wire contracts (sampling-parameter stripping and
        // the MiniMax reasoning_split extension) that the selected factory carries.
        ModelClientConfig clientConfig = ModelClientConfig.builder()
                .clientProvider(factory.providerName())
                .apiKey(config.getApiKey())
                .apiBase(config.getApiBase())
                .timeout(config.getTimeout().toMillis() / 1000.0D)
                .verifySsl(config.isSslVerify())
                .extraFields(affinityExtraFields(config.getProvider()))
                .build();
        // agent-core-java 0.1.15+ ModelRequestConfig.temperature/topP are primitives;
        // omitting them keeps the provider sampling defaults (parity with Python path).
        ModelRequestConfig requestConfig = ModelRequestConfig.builder()
                .modelName(config.getModelName())
                .build();
        return new Model(clientConfig, requestConfig);
    }

    /**
     * Declare the Ascend affinity capability on the wire client, mirroring
     * {@code SwarmAgentFactory}'s legacy-path injection: agent-core's model
     * client keeps {@code agent_hint} encoding off unless the client config
     * carries {@code extensions.kv_cache.mode=affinity}.
     *
     * @param provider resolved model provider
     * @return extra fields declaring the capability, or an empty map
     */
    private static Map<String, Object> affinityExtraFields(String provider) {
        return KvCacheAffinityConfig.isAscendAffinityProvider(provider)
                ? Map.of("extensions", Map.of("kv_cache", Map.of("mode", "affinity")))
                : Map.of();
    }

    @Override
    public Collection<String> availableProviders() {
        // Cordis-side slot enumeration: walk the root context's reflect store
        // for keys matching "model/*". We avoid exposing plugin internals —
        // only the slot suffix is returned.
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        for (String key : ctx.reflect().props.keySet()) {
            if (key.startsWith("model/")) {
                names.add(key.substring("model/".length()));
            }
        }
        return Collections.unmodifiableSet(names);
    }

    /**
     * Resolve which factory should handle the request, in priority order:
     * <ol>
     *   <li>the Cordis slot named {@code model/<provider>} (exact match for the
     *   profile's provider name — lets a plugin claim any provider, including
     *   {@code OpenAI});</li>
     *   <li>the bundled Swarm plugin slot {@code model/JiuwenSwarmOpenAI} — the
     *   plugin JAR carries the Python-0.2.5 wire contracts (sampling-parameter
     *   stripping, MiniMax reasoning_split), so it is preferred over the host
     *   legacy factory whenever it is loaded;</li>
     *   <li>the host legacy factory (compile-time fallback for environments
     *   where the plugin JAR is absent).</li>
     * </ol>
     */
    private ModelClientFactory selectFactory(String provider) {
        if (provider != null && !provider.isBlank()) {
            String slotName = "model/" + provider;
            Object slot = ctx.get(slotName, false);
            if (slot instanceof ModelClientFactory cordisFactory) {
                LOG.info("Cordis: Routing provider '{}' through Cordis slot {}", provider, slotName);
                return cordisFactory;
            }
        }
        Object swarmSlot = ctx.get("model/JiuwenSwarmOpenAI", false);
        if (swarmSlot instanceof ModelClientFactory bundledFactory) {
            LOG.info("Cordis: Routing provider '{}' through bundled Swarm plugin slot "
                    + "model/JiuwenSwarmOpenAI", provider);
            return bundledFactory;
        }
        ModelClientFactory legacy = hostFactoryProvider.get();
        LOG.info("Cordis: Routing provider '{}' through legacy host factory {}",
                provider, legacy.providerName());
        return legacy;
    }

    /**
     * Lookup a Cordis-provided factory by slot name. Returns
     * {@link Optional#empty()} if the slot is not registered. Public so
     * tests can verify the slot was provided.
     */
    public Optional<ModelClientFactory> cordisFactoryFor(String provider) {
        if (provider == null || provider.isBlank()) return Optional.empty();
        Object slot = ctx.get("model/" + provider, false);
        return slot instanceof ModelClientFactory f ? Optional.of(f) : Optional.empty();
    }

    @Override
    public void close() {
        closed.set(true);
    }
}
