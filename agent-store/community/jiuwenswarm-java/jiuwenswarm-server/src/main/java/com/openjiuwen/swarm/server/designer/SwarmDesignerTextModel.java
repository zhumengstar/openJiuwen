/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.designer;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.swarm.server.designer.director.DesignerTextModelPort;
import com.openjiuwen.swarm.server.designer.execution.DesignerNodeException;
import com.openjiuwen.swarm.common.ModelConfiguration;
import com.openjiuwen.swarm.common.ModelConfiguration.ModelProfile;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;

/**
 * Swarm model adapter for the core director chain.
 *
 * @since 2026-11-06
 */
public final class SwarmDesignerTextModel implements DesignerTextModelPort {

    private static final Logger LOG = LoggerFactory.getLogger(SwarmDesignerTextModel.class);

    private final String selector;

    /**
     * Create the adapter.
     *
     * @param selector canonical model name or alias; blank selects the active model
     */
    public SwarmDesignerTextModel(String selector) {
        this.selector = selector == null ? "" : selector;
    }

    @Override
    public String generate(String systemPrompt, String userPrompt, int maxTokens) {
        ModelProfile profile = ModelConfiguration.resolve(selector)
                .orElseThrow(() -> new DesignerNodeException("no configured model for designer chain"));
        LOG.info("Designer model call start: selector={}, model={}, provider={}, promptChars={}, "
                        + "systemChars={}, maxTokens={}", selector, profile.modelName(),
                profile.provider(), userPrompt.length(), systemPrompt.length(), maxTokens);
        long startedAt = System.nanoTime();
        Model model = new Model(ModelClientConfig.builder()
                .clientProvider("OpenAI")
                .apiKey(profile.apiKey())
                .apiBase(profile.apiBase())
                .timeout(profile.timeout().toSeconds())
                .verifySsl(profile.verifySsl())
                .build(), ModelRequestConfig.builder()
                .modelName(profile.modelName())
                .build());
        try {
            AssistantMessage message = model.invoke(
                    List.of(new SystemMessage(systemPrompt), new UserMessage(userPrompt)),
                    List.of(), 0.3f, null, maxTokens, null, null, null, null, Map.of());
            String content = message.getContentAsString();
            if (content == null || content.isBlank()) {
                throw new DesignerNodeException("designer model returned empty content");
            }
            long durationMs = (System.nanoTime() - startedAt) / 1_000_000L;
            LOG.info("Designer model call done: model={}, responseChars={}, durationMs={}",
                    profile.modelName(), content.length(), durationMs);
            return content;
        } catch (CompletionException ex) {
            LOG.warn("Designer model call failed: model={}, error={}", profile.modelName(),
                    safeMessage(ex));
            throw new DesignerNodeException("designer model call failed: " + safeMessage(ex), ex);
        }
    }

    private static String safeMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return current.getMessage() == null ? current.getClass().getSimpleName()
                : current.getMessage();
    }
}
