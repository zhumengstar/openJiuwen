/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.message_handler.command_parser;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Parses inbound control-message text into a {@link ParsedChannelControl}.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.gateway.message_handler.command_parser.slash_command} module: the
 * {@code parse_channel_control_text(text)} and {@code is_control_like_for_im_batching(text)} functions plus the
 * valid-line and control-message-text constant sets.
 *
 * @since 0.2.0
 */
public final class SlashCommandParser {

    private SlashCommandParser() {
    }

    private static String stringOrEmpty(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    /** Set of valid {@code "/mode <sub>"} lines (e.g. {@code "/mode agent.plan"}). */
    public static final Set<String> VALID_MODE_LINES = buildValidModeLines();

    /** Tuple of all valid mode subcommand values (mirrors Python {@code VALID_MODE_SUBCOMMANDS}). */
    public static final List<String> VALID_MODE_SUBCOMMANDS =
            Arrays.stream(ModeSubcommand.values()).map(ModeSubcommand::value).toList();

    /** Set of valid {@code "/switch <sub>"} lines (e.g. {@code "/switch fast"}). */
    public static final Set<String> VALID_SWITCH_LINES = buildValidSwitchLines();

    /** Tuple of all valid switch subcommand values (mirrors Python {@code VALID_SWITCH_SUBCOMMANDS}). */
    public static final List<String> VALID_SWITCH_SUBCOMMANDS =
            Arrays.stream(SwitchSubcommand.values()).map(SwitchSubcommand::value).toList();

    /** Set of all control-message texts that {@code is_control_like_for_im_batching} matches exactly. */
    public static final Set<String> CONTROL_MESSAGE_TEXTS = buildControlMessageTexts();

    /** Session-ref regex: {@code team_<name>_session_<id>}. */
    private static final Pattern SESSION_REF_RE = Pattern.compile("^team_[\\w-]+_session_[\\w-]+$");

    /** Max length for /review and /security-review args (reject beyond this). */
    private static final int PR_ARG_MAX_LEN = 2048;

    private static Set<String> buildValidModeLines() {
        Set<String> s = new HashSet<>();
        for (ModeSubcommand sub : ModeSubcommand.values()) {
            s.add(GatewaySlashCommand.MODE.value() + " " + sub.value());
        }
        return Set.copyOf(s);
    }

    private static Set<String> buildValidSwitchLines() {
        Set<String> s = new HashSet<>();
        for (SwitchSubcommand sub : SwitchSubcommand.values()) {
            s.add(GatewaySlashCommand.SWITCH.value() + " " + sub.value());
        }
        return Set.copyOf(s);
    }

    private static Set<String> buildControlMessageTexts() {
        Set<String> s = new HashSet<>();
        s.add(GatewaySlashCommand.NEW_SESSION.value());
        s.addAll(VALID_MODE_LINES);
        s.addAll(VALID_SWITCH_LINES);
        s.add(GatewaySlashCommand.SKILLS_LIST.value());
        s.add(GatewaySlashCommand.BRANCH.value());
        s.add(GatewaySlashCommand.REWIND.value());
        s.add(GatewaySlashCommand.JOIN.value());
        s.add(GatewaySlashCommand.EXIT.value());
        return Set.copyOf(s);
    }

    /**
     * Sanitize /review or /security-review args: pass-through; reject unsafe control chars or excessive length.
     *
     * @param arg raw arg string
     * @return sanitized arg, empty string, or {@code null} if invalid
     */
    private static String sanitizePrArg(String arg) {
        if (arg == null || arg.isEmpty()) {
            return "";
        }
        if (arg.length() > PR_ARG_MAX_LEN) {
            return null;
        }
        for (int i = 0; i < arg.length(); i++) {
            if (arg.charAt(i) < 32) {
                return null;
            }
        }
        return arg;
    }

    /**
     * Parse a control-message text into a {@link ParsedChannelControl}.
     *
     * <p>Mirrors Python's {@code parse_channel_control_text(text)}. Returns {@link ParsedControlAction#NONE} when
     * the text is blank or contains a newline (multi-line text is never a control message).
     *
     * @param text raw text
     * @return parsed control action
     * @since 0.2.0
     */
    public static ParsedChannelControl parseChannelControlText(String text) {
        if (text == null || text.isEmpty() || text.contains("\n")) {
            return ParsedChannelControl.none();
        }
        String t = text.trim();
        String normalized = t.toLowerCase();
        // 1. /new_session
        if (t.equals(GatewaySlashCommand.NEW_SESSION.value())) {
            return new ParsedChannelControl(ParsedControlAction.NEW_SESSION_OK, null, null, null, null, null);
        }
        if (t.startsWith(GatewaySlashCommand.NEW_SESSION.value())) {
            return new ParsedChannelControl(ParsedControlAction.NEW_SESSION_BAD, null, null, null, null, null);
        }
        // 2. /skills list
        if (normalized.equals(GatewaySlashCommand.SKILLS_LIST.value())) {
            return new ParsedChannelControl(ParsedControlAction.SKILLS_OK, null, null, null, null, null);
        }
        // 3. /mode <valid-sub>
        if (VALID_MODE_LINES.contains(t)) {
            String sub = t.substring(t.indexOf(' ') + 1);
            return new ParsedChannelControl(ParsedControlAction.MODE_OK, sub, null, null, null, null);
        }
        // 4. /switch <valid-sub>
        if (VALID_SWITCH_LINES.contains(t)) {
            String sub = t.substring(t.indexOf(' ') + 1);
            return new ParsedChannelControl(ParsedControlAction.SWITCH_OK, null, sub, null, null, null);
        }
        // 5. /mode <invalid-sub>
        if (t.startsWith(GatewaySlashCommand.MODE.value())) {
            return new ParsedChannelControl(ParsedControlAction.MODE_BAD, null, null, null, null, null);
        }
        // 6. /switch <invalid-sub>
        if (t.startsWith(GatewaySlashCommand.SWITCH.value())) {
            return new ParsedChannelControl(ParsedControlAction.SWITCH_BAD, null, null, null, null, null);
        }
        // 7. /branch [name]
        if (t.equals(GatewaySlashCommand.BRANCH.value())) {
            return new ParsedChannelControl(ParsedControlAction.BRANCH_OK, null, null, "", null, null);
        }
        if (t.startsWith(GatewaySlashCommand.BRANCH.value() + " ")) {
            String name = t.substring(t.indexOf(' ') + 1);
            return new ParsedChannelControl(ParsedControlAction.BRANCH_OK, null, null, name, null, null);
        }
        // 8. /rewind
        if (t.equals(GatewaySlashCommand.REWIND.value())) {
            return new ParsedChannelControl(ParsedControlAction.REWIND_BAD, null, null, null, null, null);
        }
        if (t.equals("/rewind cancel")) {
            return new ParsedChannelControl(ParsedControlAction.REWIND_CANCEL, null, null, null, null, null);
        }
        if (t.startsWith("/rewind confirm ")) {
            String rest = t.substring("/rewind confirm ".length()).trim();
            try {
                int turn = Integer.parseInt(rest);
                if (turn < 1) {
                    return new ParsedChannelControl(ParsedControlAction.REWIND_BAD, null, null, null, null, null);
                }
                return new ParsedChannelControl(ParsedControlAction.REWIND_CONFIRM, null, null, null, null, turn);
            } catch (NumberFormatException e) {
                return new ParsedChannelControl(ParsedControlAction.REWIND_BAD, null, null, null, null, null);
            }
        }
        if (t.startsWith(GatewaySlashCommand.REWIND.value() + " ")) {
            String rest = t.substring(t.indexOf(' ') + 1).trim();
            try {
                int turn = Integer.parseInt(rest);
                if (turn < 1) {
                    return new ParsedChannelControl(ParsedControlAction.REWIND_BAD, null, null, null, null, null);
                }
                return new ParsedChannelControl(ParsedControlAction.REWIND_OK, null, null, null, turn, null);
            } catch (NumberFormatException e) {
                return new ParsedChannelControl(ParsedControlAction.REWIND_BAD, null, null, null, null, null);
            }
        }
        // 9. /security-review [args]
        if (t.equals(GatewaySlashCommand.SECURITY_REVIEW.value())) {
            return new ParsedChannelControl(ParsedControlAction.SECURITY_REVIEW_OK, null, null, null, null, null,
                    null, "", null, null);
        }
        if (t.startsWith(GatewaySlashCommand.SECURITY_REVIEW.value() + " ")) {
            String arg = t.substring(GatewaySlashCommand.SECURITY_REVIEW.value().length()).trim();
            if (arg.isEmpty()) {
                return new ParsedChannelControl(ParsedControlAction.SECURITY_REVIEW_OK, null, null, null, null, null,
                        null, "", null, null);
            }
            String sanitized = sanitizePrArg(arg);
            if (sanitized == null) {
                return new ParsedChannelControl(ParsedControlAction.SECURITY_REVIEW_BAD, null, null, null, null, null);
            }
            return new ParsedChannelControl(ParsedControlAction.SECURITY_REVIEW_OK, null, null, null, null, null,
                    null, sanitized, null, null);
        }
        // 10. /review [args]
        if (t.equals(GatewaySlashCommand.REVIEW.value())) {
            return new ParsedChannelControl(ParsedControlAction.REVIEW_OK, null, null, null, null, null,
                    "", null, null, null);
        }
        if (t.startsWith(GatewaySlashCommand.REVIEW.value() + " ")) {
            String arg = t.substring(GatewaySlashCommand.REVIEW.value().length()).trim();
            if (arg.isEmpty()) {
                return new ParsedChannelControl(ParsedControlAction.REVIEW_OK, null, null, null, null, null,
                        "", null, null, null);
            }
            String sanitized = sanitizePrArg(arg);
            if (sanitized == null) {
                return new ParsedChannelControl(ParsedControlAction.REVIEW_BAD, null, null, null, null, null);
            }
            return new ParsedChannelControl(ParsedControlAction.REVIEW_OK, null, null, null, null, null,
                    sanitized, null, null, null);
        }
        // 11. /join team_<name>_session_<id> as <member_name>
        if (t.startsWith(GatewaySlashCommand.JOIN.value())) {
            String[] parts = t.split("\\s+");
            if (parts.length == 4
                    && parts[0].equals(GatewaySlashCommand.JOIN.value())
                    && parts[2].equals("as")) {
                String sessionRef = parts[1];
                String memberName = parts[3];
                if (SESSION_REF_RE.matcher(sessionRef).matches()) {
                    return new ParsedChannelControl(ParsedControlAction.JOIN_OK, null, null, null, null, null,
                            null, null, sessionRef, memberName);
                }
            }
            return new ParsedChannelControl(ParsedControlAction.JOIN_BAD, null, null, null, null, null);
        }
        // 12. /exit [session_ref]
        if (t.startsWith(GatewaySlashCommand.EXIT.value())) {
            String[] parts = t.split("\\s+");
            if (parts.length == 1 && parts[0].equals(GatewaySlashCommand.EXIT.value())) {
                // /exit without session_ref
                return new ParsedChannelControl(ParsedControlAction.EXIT_OK, null, null, null, null, null);
            }
            if (parts.length == 2 && parts[0].equals(GatewaySlashCommand.EXIT.value())) {
                String sessionRef = parts[1];
                if (SESSION_REF_RE.matcher(sessionRef).matches()) {
                    return new ParsedChannelControl(ParsedControlAction.EXIT_OK, null, null, null, null, null,
                            null, null, sessionRef, null);
                }
            }
            return new ParsedChannelControl(ParsedControlAction.EXIT_BAD, null, null, null, null, null);
        }
        return ParsedChannelControl.none();
    }

    /**
     * Heuristic: whether the text looks like a control message for IM-batching purposes.
     *
     * <p>Mirrors Python's {@code is_control_like_for_im_batching(text)}. Returns {@code false} for empty or
     * multi-line text. Returns {@code true} if the text is in {@link #CONTROL_MESSAGE_TEXTS}, or matches
     * {@code /skills list}, or starts with one of the known control-command prefixes.
     *
     * @param text raw text
     * @return whether the text looks like a control message
     * @since 0.2.0
     */
    public static boolean isControlLikeForImBatching(String text) {
        if (text == null || text.isEmpty() || text.contains("\n")) {
            return false;
        }
        String t = text.trim();
        String normalized = t.toLowerCase();
        if (CONTROL_MESSAGE_TEXTS.contains(t)) {
            return true;
        }
        if (normalized.equals(GatewaySlashCommand.SKILLS_LIST.value())) {
            return true;
        }
        return t.startsWith("/mode ") || t.startsWith("/switch ") || t.startsWith("/switch")
                || t.startsWith("/new_session") || t.startsWith("/branch") || t.startsWith("/rewind")
                || t.startsWith("/review") || t.startsWith("/security-review")
                || t.startsWith("/join") || t.startsWith("/exit");
    }

    /**
     * Format a {@code skills.list} response payload as a multi-line notice string.
     *
     * <p>Mirrors Python's {@code format_skills_list_for_notice(payload, max_items=50)}.
     *
     * @param payload response payload (nullable)
     * @param maxItems max items to render
     * @return formatted notice string
     * @since 0.2.0
     */
    @SuppressWarnings("unchecked")
    public static String formatSkillsListForNotice(Map<String, Object> payload, int maxItems) {
        if (payload == null) {
            return "暂无技能数据。";
        }
        Object err = payload.get("error");
        if (err instanceof String s && !s.isEmpty()) {
            return "获取技能列表失败: " + s;
        }
        Object skillsObj = payload.get("skills");
        if (!(skillsObj instanceof List<?> skills) || skills.isEmpty()) {
            return "当前无可用技能。";
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (Object item : skills) {
            if (count >= maxItems) {
                sb.append("\n... (共 ").append(skills.size()).append(" 个技能，已显示前 ").append(maxItems).append(" 个)");
                break;
            }
            if (item instanceof Map<?, ?> m) {
                String name = stringOrEmpty(m.get("name"));
                String desc = stringOrEmpty(m.get("desc"));
                String src = stringOrEmpty(m.get("src"));
                if (desc.length() > 200) {
                    desc = desc.substring(0, 200) + "…";
                }
                sb.append("- ").append(name);
                if (!desc.isEmpty()) {
                    sb.append(": ").append(desc);
                }
                if (!src.isEmpty()) {
                    sb.append(" [").append(src).append("]");
                }
                sb.append("\n");
            }
            count++;
        }
        return sb.toString().trim();
    }

    /**
     * First-batch slash-command registry (mirrors Python's {@code FIRST_BATCH_REGISTRY}).
     *
     * @since 0.2.0
     */
    public static final List<SlashCommandEntry> FIRST_BATCH_REGISTRY = List.of(
            new SlashCommandEntry("new_session", "/new_session", "gateway", null, "受控通道重置 session_id；由 MessageHandler 拦截，不转发 Agent 对话。"),
            new SlashCommandEntry("mode", "/mode agent|code|team|agent.plan|agent.fast|code.plan|code.normal|code.team|team.plan|team.plan.normal|team.plan.code",
                    "gateway", null, "受控通道切换模式"),
            new SlashCommandEntry("switch", "/switch plan|fast|normal|team", "gateway", null, "快速切换执行策略"),
            new SlashCommandEntry("skills", "/skills list", "gateway", "skills.list", "列出可用技能"),
            new SlashCommandEntry("resume", "/resume", "client", "command.resume", "恢复上次会话"),
            new SlashCommandEntry("workspace_dir", "/workspace_dir [get|set <path>|clear]", "client", null,
                    "查看/设置/清除 workspace 目录"),
            new SlashCommandEntry("branch", "/branch [name]", "gateway", "session.fork", "分支当前会话"),
            new SlashCommandEntry("rewind", "/rewind <turn_number>", "gateway", "session.rewind", "回溯会话到指定轮次"),
            new SlashCommandEntry("recap", "/recap", "client", "command.recap", "回顾当前会话"),
            new SlashCommandEntry("review", "/review [args]", "gateway", null, "受控通道代码审查：args 透传注入 prompt"),
            new SlashCommandEntry("security-review", "/security-review [args]", "gateway", null,
                    "受控通道安全审查：args 透传注入 prompt"),
            new SlashCommandEntry("goal", "/goal [set <objective>|pause|resume|clear]", "client", "command.goal",
                    "TUI session-level persistent goal management"));

    /**
     * Immutable slash-command entry (mirrors Python's {@code SlashCommandEntry} frozen dataclass).
     *
     * @since 0.2.0
     */
    public static final class SlashCommandEntry {
        private final String id;
        private final String canonicalText;
        private final String scope;
        private final String reqMethod;
        private final String notes;

        public SlashCommandEntry(String id, String canonicalText, String scope, String reqMethod, String notes) {
            this.id = id;
            this.canonicalText = canonicalText;
            this.scope = scope;
            this.reqMethod = reqMethod;
            this.notes = notes;
        }

        public String getId() {
            return id;
        }

        public String getCanonicalText() {
            return canonicalText;
        }

        public String getScope() {
            return scope;
        }

        public String getReqMethod() {
            return reqMethod;
        }

        public String getNotes() {
            return notes;
        }
    }
}
