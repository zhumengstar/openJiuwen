/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.model.openai;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.swarm.plugin.cordis.core.Context;
import com.openjiuwen.swarm.plugin.cordis.core.Disposable;
import com.openjiuwen.swarm.plugin.cordis.core.Plugin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Cordis entry-point plugin for the OpenAI-compatible model capability.
 *
 * <p>Lifecycle (plan §4.3):
 * <ol>
 *   <li>On apply, register the provider's {@link SwarmOpenAiModelClientFactory}
 *   with the upstream {@code Model.FACTORY_REGISTRY} (the static lookup
 *   used by {@code Model.stream}) and provide the same factory under
 *   the Cordis slot {@code model/<provider>} so {@link
 *   com.openjiuwen.swarm.plugin.host.DefaultModelService} can route
 *   requests to it.</li>
 *   <li>On dispose (Fiber dispose effect), the Cordis reflect layer
 *   automatically removes the slot entry. Releasing the static
 *   reference that pins the plugin classloader is handled by the
 *   {@code JarPluginLoader} when the plugin's classloader is closed
 *   (plan §6.1, §5.2).</li>
 * </ol>
 */
public final class JiuwenOpenAiModelPlugin implements Plugin {

    private static final Logger LOG = LoggerFactory.getLogger(JiuwenOpenAiModelPlugin.class);

    private static final String SLOT_PREFIX = "model/";

    @Override
    public void apply(Context ctx, Object config) {
        SwarmOpenAiModelClientFactory factory = new SwarmOpenAiModelClientFactory();
        // Upstream static registry — the canonical resolution source for
        // Model.stream. Cordis-aware code paths consult the slot instead.
        Model.registerFactory(factory);
        String slotName = SLOT_PREFIX + factory.providerName();
        ctx.reflect().provide(slotName, factory, () -> true, ctx);
        // Register a dispose effect so Cordis runs a teardown callback when
        // the plugin fiber is disposed. Avoid reflection on
        // Model.FACTORY_REGISTRY per AGENTS.md's "no implicit reflection" rule.
        ctx.effect(() -> (Disposable<Object>) () -> {
            LOG.info("Disposing model-openai plugin slot {}", slotName);
            return null;
        }, "model-openai.disposed");
        LOG.info("Cordis: JiuwenSwarmOpenAI model plugin activated (slot {})", slotName);
    }

    @Override
    public String name() {
        return "model-jiuwen-openai";
    }

    @Override
    public String[] provide() {
        return new String[]{SLOT_PREFIX + JiuwenSwarmOpenAiCompatibleModelClient.PROVIDER_NAME};
    }
}