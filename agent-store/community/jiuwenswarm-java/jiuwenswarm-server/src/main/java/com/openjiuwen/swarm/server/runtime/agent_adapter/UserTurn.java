/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.swarm.common.schema.agent.AgentRequest;
import com.openjiuwen.swarm.server.runtime.a2ui.A2uiIntegration;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One user turn plus the single way it is rendered into an agent prompt.
 *
 * <p>Mirrors Python's {@code jiuwenswarm/server/runtime/agent_adapter/
 * user_turn.py}. Single-agent and team runs share this module so a
 * message reaches every agent in the same envelope. The {@code
 * ResponsePromptRail} tells the model that a user message arrives as
 * a JSON envelope, so anything that hands an agent a bare string is
 * breaking that contract.
 *
 * @since 0.2.5
 */
public final class UserTurn {

    /**
     * {@code inputs} key carrying the UserTurn across the team dispatch
     * boundary. Private to the adapter layer: DeepAgent's
     * {@code _normalize_inputs} reads only {@code query} /
     * {@code conversation_id} / {@code parent_session_id} / {@code run} /
     * {@code raw_query} and ignores it.
     */
    public static final String TEAM_USER_TURN_KEY = "_user_turn";

    /**
     * Channels whose turns are system-driven rather than typed by a
     * person.
     */
    public static final Set<String> SYSTEM_CHANNELS = Set.of("cron", "heartbeat");

    /** Hard-coded Asia/Shanghai timezone matching the Python source. */
    public static final ZoneId ASIA_SHANGHAI = ZoneId.of("Asia/Shanghai");

    /** ISO-like datetime formatter used inside the envelope. */
    private static final DateTimeFormatter ENVELOPE_TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private UserTurn() {
    }

    /**
     * One inbound user message plus the context delivered with it.
     *
     * <p>Fields mirror the Python {@code @dataclass(frozen=True)} 1-to-1.
     * {@code files}/{@code skills} are defensively copied so callers
     * cannot mutate the rail's state.
     */
    public record UserTurnRec(Object text, String channel, String language,
                              Map<String, Object> files, List<String> trustedDirs,
                              List<String> skills, Map<String, Object> metadata,
                              String sessionId, String projectId, String projectDir,
                              String mode, String workMode,
                              Map<String, Object> permissionContext,
                              SlashCommandParsers.CommandIntent commandIntent) {

        public UserTurnRec {
            channel = UserTurn.text(channel);
            language = UserTurn.text(language);
            files = files == null ? Map.of() : Map.copyOf(files);
            trustedDirs = trustedDirs == null ? List.of() : List.copyOf(trustedDirs);
            skills = skills == null ? List.of() : List.copyOf(skills);
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
            sessionId = UserTurn.text(sessionId);
            projectId = UserTurn.text(projectId);
            projectDir = UserTurn.text(projectDir);
            mode = defaultText(mode, "agent");
            workMode = defaultText(workMode, "work");
            permissionContext = permissionContext == null ? Map.of() : Map.copyOf(permissionContext);
            commandIntent = commandIntent == null ? SlashCommandParsers.parse(text) : commandIntent;
        }

        /** Python-compatible constructor retained for existing adapter callers. */
        public UserTurnRec(Object text, String channel, String language,
                           Map<String, Object> files, List<String> trustedDirs,
                           List<String> skills, Map<String, Object> metadata) {
            this(text, channel, language, files, trustedDirs, skills, metadata,
                    "", "", "", "agent", "work", Map.of(), null);
        }

        /** Convenience: keep the rest of the context, swap the text. */
        public UserTurnRec withText(Object text) {
            return new UserTurnRec(text, channel, language, files, trustedDirs, skills, metadata,
                    sessionId, projectId, projectDir, mode, workMode, permissionContext, null);
        }

        public Object text() { return text; }
        public String channel() { return channel; }
        public String language() { return language; }
        public Map<String, Object> files() { return files; }
        public List<String> trustedDirs() { return trustedDirs; }
        public List<String> skills() { return skills; }
        public Map<String, Object> metadata() { return metadata; }

        /**
         * True when the originating channel is system-driven
         * ({@code cron} / {@code heartbeat}). System turns carry no
         * user upload and use a different envelope source/type.
         */
        public boolean isSystem() {
            return SYSTEM_CHANNELS.contains(channel);
        }
    }

    /** Parse an inbound request into the immutable turn boundary. */
    public static UserTurnRec fromRequest(AgentRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("request is required");
        }
        Map<String, Object> params = request.getParams() == null ? Map.of() : request.getParams();
        Object content = params.containsKey("query") ? params.get("query") : params.get("content");
        return new UserTurnRec(content, request.getChannelId(), defaultText(params.get("language"), "zh"),
                map(params.get("files")), strings(params.get("trusted_dirs")), strings(params.get("skills")),
                request.getMetadata(), request.getSessionId(), text(params.get("project_id")),
                text(params.get("project_dir")), defaultText(params.get("mode"), "agent"),
                defaultText(params.get("work_mode"), "work"),
                request.getPermissionContext() == null ? Map.of() : request.getPermissionContext().toDict(), null);
    }

    // ==================== Envelope builders ====================

    /**
     * Assemble the JSON envelope body for the given content. Mirrors
     * Python's {@code UserTurn._build_envelope}. Pure: deterministic for
     * a given clock reading.
     */
    public static Map<String, Object> buildEnvelope(UserTurnRec self, Object content) {
        return buildEnvelope(self, content, Clock.system(ASIA_SHANGHAI));
    }

    static Map<String, Object> buildEnvelope(UserTurnRec self, Object content, Clock clock) {
        boolean isSystem = self.isSystem();
        Instant now = clock.instant();
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("source", isSystem ? "system" : self.channel());
        envelope.put("timezone", "Asia/Shanghai");
        envelope.put("timestamp", ENVELOPE_TS.withZone(ASIA_SHANGHAI).format(now));
        envelope.put("preferred_response_language", self.language());
        envelope.put("content", content);
        envelope.put("type", isSystem ? self.channel() : "user input");
        if (!isSystem) {
            envelope.put("files_updated_by_user", toJson(self.files()));
        }
        List<String> skillsToUse = resolveSkills(self, content);
        if (!skillsToUse.isEmpty()) {
            envelope.put("skills_to_use", skillsToUse);
        }
        if (!self.trustedDirs().isEmpty()) {
            envelope.put("trusted_dirs", toJson(self.trustedDirs()));
        }
        envelope.putAll(senderFields(self));
        return envelope;
    }

    /**
     * Return the {@code chat_type} / {@code sender} fields the
     * channel metadata reports, or an empty map when none.
     */
    public static Map<String, String> senderFields(UserTurnRec self) {
        if (self.metadata().isEmpty()) {
            return Map.of();
        }
        Map<String, String> fields = new LinkedHashMap<>();
        Object chatType = self.metadata().get("chat_type");
        if (chatType == null) {
            chatType = self.metadata().get("im_chat_type");
        }
        String chat = chatType == null ? "" : chatType.toString().trim();
        if (!chat.isEmpty()) {
            fields.put("chat_type", chat);
        }
        Object senderObj = self.metadata().get("sender_name");
        String sender = senderObj == null ? "" : senderObj.toString().trim();
        if (!sender.isEmpty()) {
            fields.put("sender", sender);
        }
        return fields;
    }

    /**
     * Return the interaction-context preamble, or an empty string when
     * the metadata does not report one.
     */
    public static String interactionPrefix(UserTurnRec self) {
        if (self.metadata().isEmpty()) {
            return "";
        }
        Object ctx = self.metadata().get("interaction_context");
        String s = ctx == null ? "" : ctx.toString().trim();
        if (s.isEmpty()) {
            return "";
        }
        return "\n" + s + "\n\n";
    }

    /**
     * Return the sentence that introduces the envelope. Mirrors the
     * Python {@code _lead_in} helper.
     */
    public static String leadIn(String channel, String language) {
        if ("zh".equals(language)) {
            if ("cron".equals(channel)) {
                return "你收到一条消息，对于查询类任务必须输出查询到的内容，不要只回复确认，不要记录到memory：\n";
            }
            return "你收到一条消息：\n";
        }
        if ("cron".equals(channel)) {
            return "You receive a new message. For query tasks, you must output the queried content"
                    + "—don't just reply with confirmation, don't record to memory:\n";
        }
        return "You receive a new message:\n";
    }

    // ==================== render ====================

    /**
     * Render this turn into the prompt an agent receives.
     *
     * <p>The A2UI fast path is attempted first. Ordinary strings and maps are
     * wrapped in the Python-compatible JSON envelope. Interrupt payloads and
     * other typed values pass through unchanged.
     */
    public static Object render(UserTurnRec self) {
        String a2uiPrompt = A2uiIntegration.buildUserPromptIfA2uiEvent(
                self.text(), self.channel(), self.language());
        if (a2uiPrompt != null) {
            return a2uiPrompt;
        }
        if (!(self.text() instanceof String) && !(self.text() instanceof Map<?, ?>)) {
            return self.text();
        }
        Object content = self.text();
        if (content instanceof String stringContent) {
            SlashCommandParsers.StatuslinePromptResult statusline =
                    SlashCommandParsers.handleStatuslinePromptCommand(stringContent);
            if (!statusline.dispatchPrompt().isEmpty()) {
                content = statusline.dispatchPrompt();
            }
        }
        return interactionPrefix(self) + leadIn(self.channel(), self.language())
                + toJson(buildEnvelope(self, content));
    }

    // ==================== Internal helpers ====================

    /**
     * Resolve skill names from the explicit list or by parsing
     * {@code /skills use} out of the text. The explicit list wins.
     */
    static List<String> resolveSkills(UserTurnRec self, Object content) {
        if (!self.skills().isEmpty()) {
            return new ArrayList<>(self.skills());
        }
        if (!(content instanceof String)) {
            return List.of();
        }
        return SlashCommandParsers.handleSkillsUseSlashCommand((String) content).skillList();
    }

    /**
     * Delegate to the migrated {@link SlashCommandParsers}. Kept as a
     * static method on {@code UserTurn} for backward compatibility
     * with callers that used the original translation surface.
     */
    public static SlashCommandParsers.SkillsUseResult parseSkillsUseSlash(String content) {
        return SlashCommandParsers.handleSkillsUseSlashCommand(content);
    }

    /**
     * Delegate to the migrated {@link SlashCommandParsers}. Kept as a
     * static method on {@code UserTurn} for backward compatibility.
     */
    public static SlashCommandParsers.StatuslinePromptResult parseStatuslinePromptCommand(
            String content) {
        return SlashCommandParsers.handleStatuslinePromptCommand(content);
    }

    /**
     * @deprecated Use {@link SlashCommandParsers.SkillsUseResult} directly.
     */
    @Deprecated
    public record SkillsSlashResult(List<String> skills, String stripped) {
        public static SkillsSlashResult empty(String original) {
            return new SkillsSlashResult(List.of(), original);
        }
    }

    /**
     * @deprecated Use {@link SlashCommandParsers.StatuslinePromptResult}
     *             directly.
     */
    @Deprecated
    public record StatuslineSlashResult(String dispatch, String description) {
        public static StatuslineSlashResult empty(String description) {
            return new StatuslineSlashResult(null, description);
        }
    }

    private static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value == null ? Collections.emptyMap() : value);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("User turn cannot be serialized", ex);
        }
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static String defaultText(Object value, String fallback) {
        String normalized = text(value);
        return normalized.isEmpty() ? fallback : normalized;
    }

    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> source)) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, item) -> result.put(String.valueOf(key), item));
        return result;
    }

    private static List<String> strings(Object value) {
        if (!(value instanceof List<?> source)) {
            return List.of();
        }
        return source.stream().map(UserTurn::text).filter(item -> !item.isEmpty()).toList();
    }

    /** Convenience: rewrap into an unmodifiable map for callers. */
    public static Map<String, Object> unmodifiable(Map<String, Object> m) {
        return Collections.unmodifiableMap(new HashMap<>(m));
    }
}
