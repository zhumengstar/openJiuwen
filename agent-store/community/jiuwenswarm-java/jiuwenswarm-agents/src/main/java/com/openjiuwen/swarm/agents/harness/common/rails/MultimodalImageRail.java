/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.harness.rails.DeepAgentRail;

import com.openjiuwen.swarm.agents.harness.common.prompt.UserPromptBuilder;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Prepare image attachments for native multimodal model input.
 *
 * <p>Translates {@code rails/multimodal_image_rail.py::MultimodalImageRail}.
 *
 * <p>When image-multimodal is enabled, the Python version installs a context-window
 * mutator that injects image content parts into the latest user message for every
 * model call, leaving persisted history untouched. Java's {@code ModelContext} has no
 * window-mutator hook, so this rail mutates the per-call {@link ModelCallInputs}
 * messages at {@code before_model_call} instead — the same transient injection point:
 * the runtime rebuilds the call messages from the context window before the rail runs
 * and reads them back after, so the injected parts reach the model without ever being
 * written back to the context.
 *
 * <p>Python binds the request's image files through a {@code ContextVar}; Java
 * carries them from the server adapter on the ServeRequest's latest user-message
 * metadata ({@link UserPromptBuilder#MULTIMODAL_IMAGE_FILES_METADATA_KEY}), which the
 * runtime copies into the agent invoke extras under the {@code messages} key. The
 * {@link UserPromptBuilder#setCurrentMultimodalImageFiles} thread-local remains as a
 * fallback binding for callers that run the agent on the binding thread.
 *
 * @since 0.2.5
 */
public class MultimodalImageRail extends DeepAgentRail {

    private static final Logger LOG = LoggerFactory.getLogger(MultimodalImageRail.class);

    /** Invoke-extras key holding the ServeRequest messages list. */
    private static final String INPUT_MESSAGES_KEY = "messages";

    private Boolean enableImageMultimodal;
    private Object deepAgent;

    public MultimodalImageRail() {
        this(null);
    }

    public MultimodalImageRail(Boolean enableImageMultimodal) {
        this.enableImageMultimodal = enableImageMultimodal;
    }

    @Override
    public int priority() {
        return 75;
    }

    @Override
    public void init(Object agent) {
        if (agent instanceof com.openjiuwen.harness.deep_agent.DeepAgent deepAgent) {
            init(deepAgent);
            return;
        }
        // DeepAgent.setupSingleRail binds this rail to the DeepAgent first, then
        // BaseAgent.registerRail re-inits it with the inner ReActAgent. The
        // multimodal flag lives on the deep-agent config, so keep that reference.
        if (this.deepAgent == null) {
            this.deepAgent = agent;
        }
    }

    /**
     * Deep-agent-typed init hook. The harness resolves rail init by reflection with
     * the {@code init(DeepAgent)} signature ({@code DeepAgent.setupSingleRail}); the
     * {@link #init(Object)} override alone is not discovered, which would leave the
     * agent reference unset and the multimodal flag unread.
     *
     * @param deepAgent owning deep agent
     */
    public void init(com.openjiuwen.harness.deep_agent.DeepAgent deepAgent) {
        this.deepAgent = deepAgent;
    }

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        ModelContext context = ctx.getContext();
        if (context == null) {
            return;
        }
        if (!readImageMultimodalEnabled()) {
            int removed = stripImageContentFromModelContext(context);
            if (removed > 0) {
                LOG.info("Removed {} image content block(s) from chat-model context", removed);
            }
            return;
        }
        injectRequestImageFiles(ctx);
    }

    /**
     * Inject the request's image attachments into the current model call's messages.
     *
     * <p>No-op when the request carries no image files or the inputs are not model-call
     * inputs (for example interrupt/resume bridges). Injection is transient: only the
     * {@link ModelCallInputs} message list is replaced, never the {@link ModelContext}.
     */
    @SuppressWarnings("unchecked")
    private void injectRequestImageFiles(AgentCallbackContext ctx) {
        List<Map<String, Object>> imageFiles = resolveRequestImageFiles(ctx);
        if (imageFiles.isEmpty()) {
            return;
        }
        if (!(ctx.getInputs() instanceof ModelCallInputs inputs)) {
            return;
        }
        Object[] result = UserPromptBuilder.prepareMultimodalImageMessages(
                inputs.getMessages(), imageFiles);
        int injected = (int) result[1];
        if (injected <= 0) {
            return;
        }
        inputs.setMessages((List<Object>) result[0]);
        LOG.info("Injected {} image attachment(s) into the model-call context", injected);
    }

    /**
     * Resolve the image files bound to the current request.
     *
     * <p>Primary source: the {@code messages} invoke extra set by the runtime from the
     * ServeRequest; only the latest user message there carries the adapter-attached
     * records. Fallback: the {@link UserPromptBuilder} thread-local.
     */
    private static List<Map<String, Object>> resolveRequestImageFiles(AgentCallbackContext ctx) {
        Object rawMessages = ctx.getExtra().get(INPUT_MESSAGES_KEY);
        if (rawMessages instanceof List<?> messages) {
            for (int index = messages.size() - 1; index >= 0; index--) {
                Object message = messages.get(index);
                if (!(message instanceof Map<?, ?> messageMap)
                        || !"user".equalsIgnoreCase(String.valueOf(messageMap.get("role")))) {
                    continue;
                }
                List<Map<String, Object>> files =
                        UserPromptBuilder.imageFilesFromMetadata(messageMap.get("metadata"));
                if (!files.isEmpty()) {
                    return files;
                }
                break;
            }
        }
        return UserPromptBuilder.currentMultimodalImageFiles();
    }

    private boolean readImageMultimodalEnabled() {
        if (enableImageMultimodal != null) {
            return enableImageMultimodal;
        }
        Object deepConfig = getAttribute(deepAgent, "deepConfig");
        if (deepConfig == null) {
            deepConfig = getAttribute(deepAgent, "_deep_config");
        }
        if (deepConfig == null) {
            return false;
        }
        Object value = getAttribute(deepConfig, "enableReadImageMultimodal");
        if (value == null) {
            value = getAttribute(deepConfig, "enable_read_image_multimodal");
        }
        if (value instanceof Boolean b) {
            return b;
        }
        return false;
    }

    /**
     * Strip image content blocks from all messages in the model context.
     *
     * @return total number of blocks removed
     */
    static int stripImageContentFromModelContext(ModelContext context) {
        List<BaseMessage> messages = context.getMessages();
        int removedTotal = 0;
        List<BaseMessage> updated = new ArrayList<>();
        boolean changed = false;

        for (BaseMessage message : messages) {
            Object content = message.getContent();
            Object[] result = UserPromptBuilder.stripImageContentBlocks(content);
            Object sanitized = result[0];
            int removed = (int) result[1];
            if (removed > 0) {
                removedTotal += removed;
                message.setContent(sanitized);
                changed = true;
            }
            updated.add(message);
        }

        if (changed) {
            context.setMessages(updated);
        }
        return removedTotal;
    }

    /**
     * Read an attribute by declared field first, then by getter
     * ({@code get*}, {@code is*}, bare name). {@code DeepAgent} exposes its
     * config through {@code deepConfig()} while the field is named
     * {@code config}, so the getter fallback is required to resolve it.
     */
    private static Object getAttribute(Object obj, String name) {
        if (obj == null || name == null) {
            return null;
        }
        try {
            var field = obj.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(obj);
        } catch (NoSuchFieldException e) {
            // fall through to getter
        } catch (IllegalAccessException e) {
            return null;
        }
        String[] methodNames = {
                "get" + Character.toUpperCase(name.charAt(0)) + name.substring(1),
                "is" + Character.toUpperCase(name.charAt(0)) + name.substring(1),
                name};
        for (String methodName : methodNames) {
            try {
                var method = obj.getClass().getMethod(methodName);
                return method.invoke(obj);
            } catch (NoSuchMethodException e) {
                // try next candidate
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }
}
