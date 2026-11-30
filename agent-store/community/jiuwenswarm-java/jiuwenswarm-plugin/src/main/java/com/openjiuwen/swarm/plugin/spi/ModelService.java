/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.spi;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;

import java.util.Collection;

/**
 * Public SPI for the model capability.
 *
 * <p>The Cordis service slot {@code model} is bound to an
 * implementation of this interface at runtime by
 * {@link com.openjiuwen.swarm.plugin.host.PluginHost}. Consumers
 * (notably {@code SwarmAgentFactory.buildModel}) resolve the service
 * and call {@link #build(ResolvedLlmConfig)} to obtain a configured
 * {@link Model}, which is then handed to
 * {@code HarnessFactory.createDeepAgent}.
 *
 * <p>This interface deliberately does not add new provider semantics
 * or stream handling — those belong to {@code agent-core-java}. The
 * contract mirrors {@code SwarmAgentFactory.buildModel} byte for byte
 * so the existing flow contract tests cover it without modification.
 *
 * @since 0.2.5
 */
public interface ModelService {

    /**
     * Returns {@code true} when at least one model provider is reachable.
     * Mirrors {@code com.openjiuwen.swarm.common.ModelConfiguration#isConfigured()}
     * so the existing {@code ModelConfiguredCondition} semantics remain valid.
     */
    boolean isConfigured();

    /**
     * Builds a {@link Model} from the resolved LLM configuration.
     *
     * <p>Behaviour is equivalent to {@code SwarmAgentFactory.buildModel}:
     * {@code DefaultModelClientFactories.ensureRegistered()} runs first,
     * the provider name from {@link ResolvedLlmConfig#getProvider()}
     * selects either a Cordis slot factory (when present) or the upstream
     * {@code Model.FACTORY_REGISTRY} entry, and
     * {@code ModelClientConfig}/{@code ModelRequestConfig} are constructed
     * with {@code temperature=null}/{@code topP=null} so the provider's
     * defaults are honored (Python 0.2.5 contract).
     */
    Model build(ResolvedLlmConfig config);

    /**
     * Returns the names of providers currently available through the
     * Cordis slots. Used by health checks and configuration UIs. Must
     * not surface API keys; only the public provider names.
     */
    Collection<String> availableProviders();
}