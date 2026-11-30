/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.context.context.SessionModelContext;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.context.schema.ContextEngineConfig;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;

import com.openjiuwen.swarm.agents.harness.common.prompt.UserPromptBuilder;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Compatibility tests for {@link MultimodalImageRail} against the Python 0.2.5
 * {@code rails/multimodal_image_rail.py} behavior: enabled injection puts
 * {@code image_url} content parts on the latest user message for each model call
 * while persisted history stays text-only; disabled stripping removes image blocks
 * from the model context.
 */
class MultimodalImageRailTest {

    private static final String ONE_PX_PNG_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==";

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("enabled: injects image_url parts into the model-call messages of the latest user turn")
    void injectsRequestImageFilesIntoModelCallMessages() throws Exception {
        Path stored = tempDir.resolve("photo.png");
        Files.write(stored, Base64.getDecoder().decode(ONE_PX_PNG_BASE64));
        ModelContext context = contextWith(new UserMessage("earlier question"), new UserMessage("这张图是什么？"));
        ModelCallInputs inputs = modelCallInputs(context);
        AgentCallbackContext ctx = callbackContext(context, inputs, requestMessages(stored.toString()));

        new MultimodalImageRail(true).beforeModelCall(ctx);

        Object latestContent = latestUserContent(inputs.getMessages());
        assertThat(latestContent).isInstanceOf(List.class);
        List<?> parts = (List<?>) latestContent;
        assertThat(parts).hasSize(2);

        assertThat(parts.get(0)).isInstanceOf(Map.class);
        Map<?, ?> textPart = (Map<?, ?>) parts.get(0);
        assertThat(textPart.get("type")).isEqualTo("text");
        assertThat(String.valueOf(textPart.get("text"))).contains("这张图是什么？");

        assertThat(parts.get(1)).isInstanceOf(Map.class);
        Map<?, ?> imagePart = (Map<?, ?>) parts.get(1);
        assertThat(imagePart.get("type")).isEqualTo("image_url");
        assertThat(imagePart.get("image_url")).isInstanceOf(Map.class);
        Object url = ((Map<?, ?>) imagePart.get("image_url")).get("url");
        assertThat(String.valueOf(url)).startsWith("data:image/jpeg;base64,");
    }

    @Test
    @DisplayName("enabled: injection is transient — persisted context messages stay text-only")
    void injectionDoesNotMutatePersistedContext() throws Exception {
        Path stored = tempDir.resolve("photo.png");
        Files.write(stored, Base64.getDecoder().decode(ONE_PX_PNG_BASE64));
        UserMessage persistedTurn = new UserMessage("这张图是什么？");
        ModelContext context = contextWith(persistedTurn);
        ModelCallInputs inputs = modelCallInputs(context);
        AgentCallbackContext ctx = callbackContext(context, inputs, requestMessages(stored.toString()));

        new MultimodalImageRail(true).beforeModelCall(ctx);

        assertThat(persistedTurn.getContent()).isEqualTo("这张图是什么？");
        assertThat(context.getMessages().get(0).getContent()).isEqualTo("这张图是什么？");
    }

    @Test
    @DisplayName("enabled: no request image files leaves the model-call messages unchanged")
    void leavesMessagesUnchangedWithoutImageFiles() {
        ModelContext context = contextWith(new UserMessage("plain question"));
        ModelCallInputs inputs = modelCallInputs(context);
        AgentCallbackContext ctx = callbackContext(context, inputs, List.of());

        new MultimodalImageRail(true).beforeModelCall(ctx);

        assertThat(latestUserContent(inputs.getMessages())).isEqualTo("plain question");
    }

    @Test
    @DisplayName("enabled: only the latest request user turn's attachments are honored")
    void ignoresAttachmentsOnEarlierUserTurns() {
        ModelContext context = contextWith(new UserMessage("current question"));
        ModelCallInputs inputs = modelCallInputs(context);
        Map<String, Object> earlierTurn = new LinkedHashMap<>();
        earlierTurn.put("role", "user");
        earlierTurn.put("content", "earlier");
        earlierTurn.put("metadata", Map.of(UserPromptBuilder.MULTIMODAL_IMAGE_FILES_METADATA_KEY,
                List.of(Map.of("type", "image", "path", "C:/nowhere/a.png", "mime_type", "image/png"))));
        AgentCallbackContext ctx = callbackContext(context, inputs, List.of(earlierTurn));

        new MultimodalImageRail(true).beforeModelCall(ctx);

        assertThat(latestUserContent(inputs.getMessages())).isEqualTo("current question");
    }

    @Test
    @DisplayName("disabled: strips image content blocks from the model context")
    void stripsImageContentBlocksWhenDisabled() {
        UserMessage withImage = new UserMessage();
        withImage.setContent(List.of(
                Map.of("type", "text", "text", "看图"),
                Map.of("type", "image_url", "image_url", Map.of("url", "data:image/png;base64,AAAA"))));
        ModelContext context = contextWith(withImage);
        ModelCallInputs inputs = modelCallInputs(context);
        AgentCallbackContext ctx = callbackContext(context, inputs, List.of());

        new MultimodalImageRail(false).beforeModelCall(ctx);

        assertThat(context.getMessages().get(0).getContent()).isEqualTo("看图");
        assertThat(latestUserContent(inputs.getMessages())).isEqualTo("看图");
    }

    @Test
    @DisplayName("disabled: image-only content collapses to the omitted placeholder")
    void imageOnlyContentCollapsesToPlaceholderWhenDisabled() {
        UserMessage imageOnly = new UserMessage();
        imageOnly.setContent(List.of(
                Map.of("type", "image_url", "image_url", Map.of("url", "data:image/png;base64,AAAA"))));
        ModelContext context = contextWith(imageOnly);

        new MultimodalImageRail(false).beforeModelCall(callbackContext(context,
                new ModelCallInputs(), List.of()));

        assertThat(context.getMessages().get(0).getContent())
                .isEqualTo(UserPromptBuilder.IMAGE_CONTENT_OMITTED);
    }

    @Test
    @DisplayName("harness contract: setupSingleRail reflection discovers the init(DeepAgent) signature")
    void initIsDiscoverableByHarnessReflection() throws Exception {
        assertThat(MultimodalImageRail.class.getMethod("init",
                com.openjiuwen.harness.deep_agent.DeepAgent.class)).isNotNull();
    }

    @Test
    @DisplayName("enablement: the deep agent config flag controls injection vs strip")
    void configFlagControlsInjection() throws Exception {
        Path stored = tempDir.resolve("photo.png");
        Files.write(stored, Base64.getDecoder().decode(ONE_PX_PNG_BASE64));
        MultimodalImageRail rail = new MultimodalImageRail();
        rail.init(new StubDeepAgent(true));
        // BaseAgent.registerRail re-inits the rail with the inner ReActAgent after the
        // harness bind; the deep-agent-derived flag must survive that overwrite.
        rail.init(new Object());

        ModelContext context = contextWith(new UserMessage("这张图是什么？"));
        ModelCallInputs inputs = modelCallInputs(context);
        rail.beforeModelCall(callbackContext(context, inputs, requestMessages(stored.toString())));

        assertThat(latestUserContent(inputs.getMessages())).isInstanceOf(List.class);
    }

    @Test
    @DisplayName("enablement: an explicitly disabled config keeps image blocks out of model calls")
    void disabledConfigFlagSkipsInjection() throws Exception {
        Path stored = tempDir.resolve("photo.png");
        Files.write(stored, Base64.getDecoder().decode(ONE_PX_PNG_BASE64));
        MultimodalImageRail rail = new MultimodalImageRail();
        rail.init(new StubDeepAgent(false));

        ModelContext context = contextWith(new UserMessage("这张图是什么？"));
        ModelCallInputs inputs = modelCallInputs(context);
        rail.beforeModelCall(callbackContext(context, inputs, requestMessages(stored.toString())));

        assertThat(latestUserContent(inputs.getMessages())).isEqualTo("这张图是什么？");
    }

    /** Minimal agent stub exposing {@code deepConfig()} the way the harness DeepAgent does. */
    static final class StubDeepAgent {
        private final com.openjiuwen.harness.schema.config.DeepAgentConfig config =
                new com.openjiuwen.harness.schema.config.DeepAgentConfig();

        StubDeepAgent(boolean enableImageMultimodal) {
            config.setEnableReadImageMultimodal(enableImageMultimodal);
        }

        public com.openjiuwen.harness.schema.config.DeepAgentConfig deepConfig() {
            return config;
        }
    }

    private static ModelContext contextWith(BaseMessage... messages) {
        SessionModelContext context = new SessionModelContext("ctx-1", "sess-1", new ContextEngineConfig());
        for (BaseMessage message : messages) {
            context.addMessages(message).toCompletableFuture().join();
        }
        return context;
    }

    private static ModelCallInputs modelCallInputs(ModelContext context) {
        ModelCallInputs inputs = new ModelCallInputs();
        inputs.setModelContext(context);
        inputs.setMessages(new ArrayList<>(context.getMessages()));
        return inputs;
    }

    private static AgentCallbackContext callbackContext(ModelContext context, ModelCallInputs inputs,
            List<Object> requestMessages) {
        AgentCallbackContext ctx = new AgentCallbackContext();
        ctx.setContext(context);
        ctx.setInputs(inputs);
        ctx.getExtra().put("messages", requestMessages);
        return ctx;
    }

    /**
     * Build the invoke-extras {@code messages} payload as the server adapter attaches
     * it: the latest user message carries the stored image-file records in metadata.
     */
    private static List<Object> requestMessages(String storedPath) {
        Map<String, Object> imageFile = new LinkedHashMap<>();
        imageFile.put("type", "image");
        imageFile.put("filename", "photo.png");
        imageFile.put("path", storedPath);
        imageFile.put("mime_type", "image/png");

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(UserPromptBuilder.MULTIMODAL_IMAGE_FILES_METADATA_KEY, List.of(imageFile));

        Map<String, Object> turn = new LinkedHashMap<>();
        turn.put("role", "user");
        turn.put("content", "这张图是什么？");
        turn.put("metadata", metadata);
        return new ArrayList<>(List.of(turn));
    }

    private static Object latestUserContent(List<Object> messages) {
        for (int index = messages.size() - 1; index >= 0; index--) {
            Object message = messages.get(index);
            if (message instanceof AssistantMessage) {
                continue;
            }
            if (message instanceof BaseMessage base && "user".equals(base.getRole())) {
                return base.getContent();
            }
            if (message instanceof Map<?, ?> map && "user".equals(map.get("role"))) {
                return map.get("content");
            }
        }
        return null;
    }
}
