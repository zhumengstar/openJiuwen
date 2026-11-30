/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.agent;

import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.context.context.SessionModelContext;
import com.openjiuwen.core.context.processor.compressor.CompressorUtils;
import com.openjiuwen.core.context.processor.compressor.DialogueCompressorConfig;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.rails.context_engineer.ContextProcessorRail;
import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;
import com.openjiuwen.swarm.common.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Assembles the single-agent context-compression rail from the WebUI switch.
 *
 * <p>The Team member path already installs a preset
 * {@link ContextProcessorRail} through
 * {@code TeamRuntimeInheritance.buildContextProcessorRail}; the single-agent
 * path previously installed none, so overlong contexts never compacted. When
 * the {@code context_engine_enabled} switch (persisted as
 * {@code react.context_engine_config.enabled}) is on, the DeepAgent build
 * appends a rail that installs the {@code DialogueCompressor} onto the
 * session's model context. Thresholds default to message-count based
 * compaction and can be overridden per deployment through
 * {@code react.context_engine_config.dialogue_compressor_config}.</p>
 *
 * <p>The compressor's summarization model is resolved by Agent Core from the
 * resource manager; this factory seeds it with the same client and request
 * configuration the session model uses, so the summarizer rides the same
 * provider. The installed rail also observes every model call: it logs the
 * live context size against the configured thresholds and the outcome of
 * each compression round (see {@link ObservingRail}). Failure to assemble
 * the rail is fail-open: the agent builds unchanged and the reason is
 * logged.</p>
 *
 * @since 0.2.5
 */
public final class ContextCompressionRails {

    private static final Logger LOG = LoggerFactory.getLogger(ContextCompressionRails.class);

    /** Agent Core processor key of the dialogue compressor. */
    public static final String DIALOGUE_COMPRESSOR = "DialogueCompressor";

    /** Compression rounds that reached a terminal outcome and are worth reporting once. */
    private static final Set<String> TERMINAL_ROUND_STATUSES = Set.of("completed", "noop", "failed");

    /** Default trigger: compact when the window holds more than this many messages. */
    static final int DEFAULT_MESSAGES_THRESHOLD = 4;

    /** Default recent-message budget preserved by one compaction. */
    static final int DEFAULT_MESSAGES_TO_KEEP = 2;

    /** Default trigger: compact when the window exceeds this many tokens. */
    static final int DEFAULT_TOKENS_THRESHOLD = 4000;

    /** Default summary budget handed to the compression prompt. */
    static final int DEFAULT_COMPRESSION_TARGET_TOKENS = 512;

    private ContextCompressionRails() {
    }

    /**
     * Whether the WebUI context-compression switch is on.
     *
     * @return true when {@code react.context_engine_config.enabled} is true
     */
    public static boolean isEnabled() {
        return isEnabled(null);
    }

    /**
     * Whether the WebUI context-compression switch is on for one config.
     *
     * @param config resolved config map, {@code null} loads current config
     * @return true when enabled
     */
    public static boolean isEnabled(Map<String, Object> config) {
        return Config.isContextCompressionEnabled(config);
    }

    /**
     * Build the single-agent compression rail, or {@code null} when the
     * switch is off.
     *
     * @param modelConfig resolved session model configuration, may be
     *                    {@code null} to let Agent Core resolve the model
     * @return the rail to append to the DeepAgent rails, or {@code null}
     */
    public static ContextProcessorRail buildSingleAgentRail(ResolvedLlmConfig modelConfig) {
        return buildSingleAgentRail(modelConfig, null);
    }

    /**
     * Build the single-agent compression rail for one config, or {@code null}
     * when the switch is off.
     *
     * @param modelConfig resolved session model configuration, may be
     *                    {@code null} to let Agent Core resolve the model
     * @param config      resolved config map, {@code null} loads current config
     * @return the rail to append to the DeepAgent rails, or {@code null}
     */
    public static ContextProcessorRail buildSingleAgentRail(ResolvedLlmConfig modelConfig,
            Map<String, Object> config) {
        Map<String, Object> effective = config == null ? Config.getConfig() : config;
        if (!Config.isContextCompressionEnabled(effective)) {
            return null;
        }
        try {
            DialogueCompressorConfig compressor = compressorConfig(effective, modelConfig);
            ContextEngine.ProcessorSpec spec = new ContextEngine.ProcessorSpec(DIALOGUE_COMPRESSOR, compressor);
            return new ObservingRail(spec, compressor);
        } catch (RuntimeException ex) {
            LOG.warn("Context compression rail assembly failed; agent builds without it: {}",
                    ex.getMessage());
            return null;
        }
    }

    /**
     * Verdict of the current context size against the compressor thresholds,
     * mirroring the trigger checks of Agent Core's {@code DialogueCompressor}
     * ({@code triggerAddMessages}): the message threshold fires above
     * {@code messagesThreshold}; the token threshold is guarded by
     * {@code messagesToKeep} and fires above {@code tokensThreshold}.
     *
     * @param messages          current context message count
     * @param tokens            current context token estimate, counted the
     *                          same way the compressor counts it
     * @param messagesThreshold message-count trigger threshold, may be null
     * @param tokensThreshold   token trigger threshold, may be null
     * @param messagesToKeep    recent-message budget guarding the token check,
     *                          may be null
     * @return human-readable verdict for the per-call observation log
     */
    static String thresholdVerdict(int messages, int tokens, Integer messagesThreshold, Integer tokensThreshold,
            Integer messagesToKeep) {
        if (messagesThreshold != null && messages > messagesThreshold) {
            return "messages threshold exceeded: " + messages + " > " + messagesThreshold;
        }
        boolean tokenCheckAllowed = messagesToKeep == null || messages >= messagesToKeep;
        if (tokenCheckAllowed && tokensThreshold != null && tokens > tokensThreshold) {
            return "tokens threshold exceeded: " + tokens + " > " + tokensThreshold;
        }
        return "below thresholds";
    }

    /**
     * One-line description of a recorded compression round, reusing the
     * summary Agent Core already builds (for example
     * {@code "Compressed 30 -> 4 messages, ~8.2k -> ~1.5k tokens, saved ~6.7k tokens (81.7%)"}).
     *
     * @param state one {@code compressionHistory()} entry, never null
     * @return {@code "<status>: <summary>"} with a metric fallback when the
     *         summary is missing
     */
    static String describeCompressionRound(Map<String, Object> state) {
        String status = state.get("status") instanceof String text ? text : "unknown";
        String summary = state.get("summary") instanceof String text ? text : "";
        String detail = !summary.isBlank() ? summary
                : "(before=" + roundMetricText(state.get("before")) + ", after=" + roundMetricText(state.get("after"))
                        + ")";
        if (state.get("error") instanceof String error && !error.isBlank()) {
            return status + ": " + detail + "; error=" + error;
        }
        return status + ": " + detail;
    }

    /**
     * End time of a recorded compression round in epoch milliseconds, taken
     * from the {@code after} (falling back to {@code before}) metric
     * timestamp Agent Core writes.
     *
     * @param state one {@code compressionHistory()} entry, never null
     * @return epoch milliseconds, or {@code -1} when the entry carries no
     *         parseable timestamp
     */
    static long roundEndedAtMs(Map<String, Object> state) {
        long afterMs = roundMetricTimeMs(state.get("after"));
        return afterMs >= 0 ? afterMs : roundMetricTimeMs(state.get("before"));
    }

    private static String roundMetricText(Object metric) {
        if (!(metric instanceof Map<?, ?> map) || (map.get("messages") == null && map.get("tokens") == null)) {
            return "unknown";
        }
        return "messages=" + map.get("messages") + ", tokens=" + map.get("tokens");
    }

    private static long roundMetricTimeMs(Object metric) {
        if (!(metric instanceof Map<?, ?> map) || !(map.get("time") instanceof String text) || text.isBlank()) {
            return -1L;
        }
        try {
            return OffsetDateTime.parse(text).toInstant().toEpochMilli();
        } catch (DateTimeParseException ex) {
            return -1L;
        }
    }

    /**
     * Resolve the dialogue-compressor configuration: the
     * {@code react.context_engine_config.dialogue_compressor_config} section
     * overrides defaults key by key.
     *
     * @param config      resolved config map, never {@code null}
     * @param modelConfig session model configuration, may be {@code null}
     * @return the compressor configuration, never {@code null}
     */
    static DialogueCompressorConfig compressorConfig(Map<String, Object> config,
            ResolvedLlmConfig modelConfig) {
        Map<String, Object> react = section(config.get("react"));
        Map<String, Object> engine = section(react.get("context_engine_config"));
        Map<String, Object> overrides = section(engine.get("dialogue_compressor_config"));

        DialogueCompressorConfig compressor = new DialogueCompressorConfig();
        compressor.setTokensThreshold(intOr(overrides.get("tokens_threshold"),
                DEFAULT_TOKENS_THRESHOLD));
        compressor.setMessagesThreshold(intOr(overrides.get("messages_threshold"),
                DEFAULT_MESSAGES_THRESHOLD));
        compressor.setMessagesToKeep(intOr(overrides.get("messages_to_keep"),
                DEFAULT_MESSAGES_TO_KEEP));
        compressor.setKeepLastRound(boolOr(overrides.get("keep_last_round"), true));
        compressor.setCompressionTargetTokens(intOr(overrides.get("compression_target_tokens"),
                DEFAULT_COMPRESSION_TARGET_TOKENS));
        if (modelConfig != null) {
            // agent-core's Model rejects a ModelClientConfig without a client
            // provider, and the summarizer must ride the same registered client
            // factory as the session model, so mirror SwarmAgentFactory.buildModel.
            SwarmAgentFactory.ensureSwarmModelProviderRegistered();
            compressor.setModelClient(ModelClientConfig.builder()
                    .clientProvider(SwarmOpenAiCompatibleModelClient.PROVIDER_NAME)
                    .apiKey(modelConfig.getApiKey())
                    .apiBase(modelConfig.getApiBase())
                    .timeout(modelConfig.getTimeout().toMillis() / 1000.0D)
                    .verifySsl(modelConfig.isSslVerify())
                    .build());
            compressor.setModel(ModelRequestConfig.builder()
                    .modelName(modelConfig.getModelName())
                    .build());
        }
        ModelClientConfig client = compressor.getModelClient();
        ModelRequestConfig request = compressor.getModel();
        LOG.info("DialogueCompressor config: messagesThreshold={}, tokensThreshold={}, messagesToKeep={}, "
                        + "keepLastRound={}, compressionTargetTokens={}, customCompressionPrompt={}, "
                        + "modelName={}, clientProvider={}, apiBase={}, timeout={}s, verifySsl={}, apiKey={}",
                compressor.getMessagesThreshold(),
                compressor.getTokensThreshold(),
                compressor.getMessagesToKeep(),
                compressor.isKeepLastRound(),
                compressor.getCompressionTargetTokens(),
                compressor.getCustomCompressionPrompt() == null ? "null" : "len="
                        + compressor.getCustomCompressionPrompt().length(),
                request == null ? "null" : request.getModelName(),
                client == null ? "null" : client.getClientProvider(),
                client == null ? "null" : client.getApiBase(),
                client == null ? "null" : client.getTimeout(),
                client == null ? "null" : client.isVerifySsl(),
                client == null || client.getApiKey() == null || client.getApiKey().isEmpty()
                        ? "not-configured" : "configured");
        return compressor;
    }

    /**
     * Compression rail with per-model-call context observation.
     *
     * <p>On every model call it logs the live context size (message count
     * and token estimate, counted the same way the compressor counts) against
     * the configured thresholds, plus every {@code DialogueCompressor} round
     * that finished since the previous model call, so the server log answers
     * "how long is the context now" and "did compression trigger" without
     * parsing the session stream. Agent Core itself logs the trigger moment
     * on the {@code context_engine} logger; this rail adds the per-call size
     * and the per-round outcome.</p>
     */
    static final class ObservingRail extends ContextProcessorRail {

        private final Integer messagesThreshold;
        private final Integer tokensThreshold;
        private final Integer messagesToKeep;

        /** Wall-clock lower bound (exclusive) for compression rounds still to report. */
        private volatile long reportedUntilMs;

        ObservingRail(ContextEngine.ProcessorSpec spec, DialogueCompressorConfig compressor) {
            super(List.of(spec), true, null);
            this.messagesThreshold = compressor.getMessagesThreshold();
            this.tokensThreshold = compressor.getTokensThreshold();
            this.messagesToKeep = compressor.getMessagesToKeep();
            this.reportedUntilMs = System.currentTimeMillis();
        }

        @Override
        public void beforeModelCall(AgentCallbackContext context) {
            long previousObservedAt = reportedUntilMs;
            reportedUntilMs = System.currentTimeMillis();
            try {
                reportNewCompressionRounds(context, previousObservedAt);
                reportContextSize(context);
            } catch (RuntimeException ex) {
                // Observation is fail-open: a diagnostics failure must never break the model call.
                LOG.debug("[context-compression] observation skipped: {}", ex.getMessage());
            }
            super.beforeModelCall(context);
        }

        private void reportNewCompressionRounds(AgentCallbackContext context, long previousObservedAt) {
            if (!(context.getContext() instanceof SessionModelContext sessionContext)) {
                return;
            }
            for (Map<String, Object> state : sessionContext.compressionHistory()) {
                if (!TERMINAL_ROUND_STATUSES.contains(state.get("status"))
                        || !DIALOGUE_COMPRESSOR.equals(state.get("processor"))
                        || roundEndedAtMs(state) <= previousObservedAt) {
                    continue;
                }
                LOG.info("[context-compression] DialogueCompressor {}", describeCompressionRound(state));
            }
        }

        private void reportContextSize(AgentCallbackContext context) {
            if (!(context.getContext() instanceof ModelContext modelContext)) {
                return;
            }
            List<BaseMessage> messages = modelContext.getMessages();
            int size = messages == null ? 0 : messages.size();
            int tokens = CompressorUtils.countMessagesTokens(messages, modelContext.tokenCounter(),
                    DIALOGUE_COMPRESSOR);
            LOG.info("[context-compression] context before model call: messages={}, tokens={}; "
                            + "thresholds: messages={}, tokens={}, keep={}; {}",
                    size, tokens, messagesThreshold, tokensThreshold, messagesToKeep,
                    thresholdVerdict(size, tokens, messagesThreshold, tokensThreshold, messagesToKeep));
        }
    }

    private static Map<String, Object> section(Object value) {
        return value instanceof Map<?, ?> map ? castStringMap(map) : Map.of();
    }

    private static Map<String, Object> castStringMap(Map<?, ?> map) {
        java.util.LinkedHashMap<String, Object> out = new java.util.LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            out.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return out;
    }

    private static int intOr(Object value, int fallback) {
        return value instanceof Number number ? number.intValue() : fallback;
    }

    private static boolean boolOr(Object value, boolean fallback) {
        return value instanceof Boolean bool ? bool : fallback;
    }
}
