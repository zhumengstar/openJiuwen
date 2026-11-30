/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.enforcing;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.output_parsers.BaseOutputParser;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;

import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Environment variable {@code LLM_THINKING} is read on every invoke/stream call
 * and injects thinking kwargs (merged after extraFields — can override request
 * config). Valid values: thinking-on / thinking-off / qwen-on / qwen-off; any
 * other value (including null/empty/none) is not injected. Unset this variable
 * if you need precise control over thinking behavior.
 *
 * <p>One-shot successful probe before the first synchronous or streaming call to detect
 * tool-calling bypass.
 *
 * <p>Sends a hard-to-refuse probe prompt with a minimalist {@code __probe_tool__}
 * on the very first call. If the underlying
 * {@link com.openjiuwen.core.foundation.llm.modelclients.BaseModelClient} returns a
 * response without tool_calls despite the forced prompt, the client is silently
 * discarding the tools parameter — a {@link ToolCallingBypassException} is thrown.
 *
 * <p>Construction is identical to {@link Model}: pass the same
 * {@link ModelClientConfig} and {@link ModelRequestConfig}. The real client is
 * created internally via the parent's private {@code createModelClient} path.
 *
 * <p>Drop-in replacement:
 * <pre>{@code
 *   // Before: Model m = new Model(cliCfg, reqCfg);
 *   Model m = new ToolCallingEnforcingModel(cliCfg, reqCfg);
 *   agent.setLlm(m);  // unchanged — polymorphism
 * }</pre>
 *
 * @since 2026-07
 */
public class ToolCallingEnforcingModel extends Model {
    private static final String PROBE_TOOL_NAME = "__probe_tool__";

    private CompletableFuture<Void> probe;

    /**
     * Constructs an enforcing model. The real {@code BaseModelClient} is created
     * internally via chaining to {@code super(config, requestConfig)}.
     *
     * @param config        client-level configuration (provider, key, endpoint, etc.)
     * @param requestConfig request-level configuration (model name, temperature, etc.)
     */
    public ToolCallingEnforcingModel(ModelClientConfig config, ModelRequestConfig requestConfig) {
        super(config, requestConfig);
    }

    /**
     * Overrides {@link Model#invoke} with a capability probe before the first successful call.
     *
     * <p>If the probe response has no tool_calls despite a forced prompt, a
     * {@link ToolCallingBypassException} is thrown — the client silently discards tools.
     * Subsequent invocations bypass probing and delegate directly to
     * {@link Model#invoke}.
     *
     * @param messages chat messages passed to the model
     * @param options request overrides; null uses Core defaults
     * @return assistant message returned by the model
     */
    @Override
    public CompletionStage<AssistantMessage> invoke(List<BaseMessage> messages, ModelInvokeOptions options) {
        ModelInvokeOptions requestOptions = options == null ? ModelInvokeOptions.builder().build() : options;
        String effectiveModel = effectiveModel(requestOptions.getModel());
        Map<String, Object> effectiveKwargs = withThinkingKwargs(requestOptions.getExtraFields());
        ModelInvokeOptions effectiveOptions = requestOptions.toBuilder().model(effectiveModel)
                .extraFields(effectiveKwargs).build();
        return ensureProbe(new ProbeRequest(requestOptions.getTemperature(), requestOptions.getTopP(), effectiveModel,
                requestOptions.getMaxTokens(), requestOptions.getStop(), requestOptions.getOutputParser(),
                requestOptions.getTimeout(), effectiveKwargs))
                .thenCompose(ignored -> super.invoke(messages, effectiveOptions));
    }

    @Override
    public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages, ModelInvokeOptions options) {
        ModelInvokeOptions requestOptions = options == null ? ModelInvokeOptions.builder().build() : options;
        String effectiveModel = effectiveModel(requestOptions.getModel());
        Map<String, Object> effectiveKwargs = withThinkingKwargs(requestOptions.getExtraFields());
        ModelInvokeOptions effectiveOptions = requestOptions.toBuilder().model(effectiveModel)
                .extraFields(effectiveKwargs).build();
        ensureProbe(new ProbeRequest(requestOptions.getTemperature(), requestOptions.getTopP(), effectiveModel,
                requestOptions.getMaxTokens(), requestOptions.getStop(), requestOptions.getOutputParser(),
                requestOptions.getTimeout(), effectiveKwargs)).toCompletableFuture().join();
        return super.stream(messages, effectiveOptions);
    }

    private CompletionStage<Void> ensureProbe(ProbeRequest request) {
        CompletableFuture<Void> current;
        synchronized (this) {
            if (probe != null) {
                return probe;
            }
            current = new CompletableFuture<>();
            probe = current;
        }
        CompletableFuture.completedFuture(request).thenCompose(this::doProbe)
                .whenComplete((ignored, failure) -> completeProbe(current, failure));
        return current;
    }

    private void completeProbe(CompletableFuture<Void> current, Throwable failure) {
        if (failure == null) {
            current.complete(null);
            return;
        }
        synchronized (this) {
            if (probe == current) {
                probe = null;
            }
        }
        current.completeExceptionally(failure);
    }

    private String effectiveModel(String model) {
        // Options may omit the model name; use this model's request configuration for the probe.
        return model == null || model.isEmpty() ? getModelConfig().getModelName() : model;
    }

    private static Map<String, Object> withThinkingKwargs(Map<String, Object> kwargs) {
        // LLM_THINKING values:
        // thinking-on/off -> DeepSeek thinking, qwen-on/off -> Qwen thinking, none -> no injection.
        String thinkingMode = System.getenv("LLM_THINKING");
        if (thinkingMode == null || thinkingMode.isEmpty() || "none".equals(thinkingMode)) {
            return kwargs;
        }
        Map<String, Object> extendedKwargs = new HashMap<>();
        if (kwargs != null) {
            extendedKwargs.putAll(kwargs);
        }
        if ("thinking-on".equals(thinkingMode) || "thinking-off".equals(thinkingMode)) {
            Map<String, Object> thinkingParam = new HashMap<>();
            thinkingParam.put("type", "thinking-on".equals(thinkingMode) ? "enabled" : "disabled");
            extendedKwargs.put("thinking", thinkingParam);
        } else if ("qwen-on".equals(thinkingMode) || "qwen-off".equals(thinkingMode)) {
            extendedKwargs.put("enable_thinking", "qwen-on".equals(thinkingMode));
        } else {
            return extendedKwargs;
        }
        return extendedKwargs;
    }

    /**
     * Sends a hard-to-refuse probe to verify the client forwards tools to the LLM.
     *
     * <p>The probe constructs a minimalist tool ({@value #PROBE_TOOL_NAME}) and a
     * system/user prompt pair that leaves the LLM little room to avoid calling it.
     * If the response has null or empty tool_calls, the client is bypassing tools.
     *
     * @param request resolved model call parameters for the probe
     * @return completion of the capability check
     * @throws ToolCallingBypassException when the client fails the probe
     */
    private CompletionStage<Void> doProbe(ProbeRequest request) {
        // Build a minimalist probe tool with a forced-call description.
        ToolInfo probeTool = ToolInfo.builder().type("function").name(PROBE_TOOL_NAME)
                .description("Probe tool for tool-calling capability verification. "
                        + "Call this tool with reason='probe' immediately.")
                .parameters(Map.of("type", "object", "properties",
                        Map.of("reason", Map.of("type", "string", "description", "Reason for probe")), "required",
                        List.of("reason")))
                .build();

        // Build probe messages that leave the LLM no room to refuse calling the tool.
        List<BaseMessage> probeMessages = List.of(
                new SystemMessage("You are a function-calling assistant. "
                        + "You MUST call the provided function with reason='probe'."),
                new UserMessage("Call " + PROBE_TOOL_NAME + " with reason='probe' " + "and return its output."));

        // Probe goes through super.invoke() which delegates to this.client.invoke().
        return super.invoke(probeMessages,
                ModelInvokeOptions.builder().tools(List.of(probeTool)).temperature(request.temperature())
                        .topP(request.topP()).model(request.model()).maxTokens(request.maxTokens()).stop(request.stop())
                        .outputParser(request.outputParser()).timeout(request.timeout()).extraFields(request.kwargs())
                        .build())
                .thenAccept(this::validateProbe);
    }

    private void validateProbe(AssistantMessage probeResponse) {
        // Null response is an unambiguous failure.
        if (probeResponse == null) {
            throw new ToolCallingBypassException(
                    "Probe returned null response — cannot verify tool-calling capability.");
        }

        // Check for tool_calls in the probe response.
        List<ToolCall> calls = probeResponse.getToolCalls();
        if (calls == null || calls.isEmpty()) {
            // 两种病因同一表现，不可武断归因：
            // (a) client 实现或网关丢弃了 tools 参数（基础设施 bug——历史上
            //     volcano 网关代理降级的形态）；(b) 模型收到工具却拒不给
            //     tool_calls（弱模型 / thinking-off 质量悬崖下真实发生）。
            // 消息必须把两个候选因都给出来——只报 (a) 会把模型侧问题误诊到 client 代码。
            throw new ToolCallingBypassException(
                    "Probe response has no tool_calls despite a forced probe. Two candidate "
                            + "causes, check both before blaming the client: (a) the underlying "
                            + "BaseModelClient or gateway discarded the tools parameter "
                            + "(infra bug — provider " + getModelClientConfig().getClientProvider()
                            + ", host " + redactApiBase() + "); (b) the model received the "
                            + "tools but declined to call them (weak model / degraded reasoning "
                            + "mode). Distinguish by inspecting the raw probe response content "
                            + "for a refusal/answer instead of a tool call.");
        }
    }

    /**
     * 探针消息里的端点脱敏：只保留 host（诊断够用，避免把带凭据的完整 URL
     * 打进异常与日志）。
     *
     * @return 脱敏后的 host（无 base 时返回 "unset"）
     */
    private String redactApiBase() {
        String base = getModelClientConfig().getApiBase();
        if (base == null) {
            return "unset";
        }
        int scheme = base.indexOf("://");
        String rest = scheme >= 0 ? base.substring(scheme + 3) : base;
        // 剥 userinfo（https://user:pass@host/v1 → host）——凭据不进异常消息
        int at = rest.indexOf('@');
        if (at >= 0) {
            rest = rest.substring(at + 1);
        }
        int slash = rest.indexOf('/');
        return slash >= 0 ? rest.substring(0, slash) : rest;
    }

    /**
     * Probe parameter bundle (the eight probe parameters always travel
     * together, collapsed into a parameter object — same precedent as ReAnchorRail's
     * rollback-pipeline bundle).
     */
    private record ProbeRequest(Float temperature, Float topP, String model, Integer maxTokens,
            String stop, BaseOutputParser outputParser, Float timeout, Map<String, Object> kwargs) {
    }
}
