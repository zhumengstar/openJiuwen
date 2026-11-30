/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Slash-command parsers for the two evolution-related commands that
 * {@code UserTurn.render} and the {@code /skills} dispatch path depend
 * on.
 *
 * <p>Mirrors two functions in Python's
 * {@code jiuwenswarm/server/runtime/agent_adapter/interface.py}:
 * <ul>
 *   <li>{@code _handle_skills_use_slash_command} ({@code line 636})</li>
 *   <li>{@code _handle_statusline_prompt_command} ({@code line 653})</li>
 * </ul>
 *
 * <p>Both functions are pure (regex parsing + delegation to
 * {@link StatuslineSetupAgent#buildStatuslineSetupDispatch}). They live
 * here so {@link UserTurn} stays immutable and parsing remains separate
 * from the authorized side effects in {@link SlashCommandService}.
 *
 * @since 0.2.5
 */
public final class SlashCommandParsers {

    private static final Logger LOG = LoggerFactory.getLogger(SlashCommandParsers.class);

    /**
     * Matches {@code /skills use <skillName> , <body>}. Mirrors Python's
     * {@code _SKILL_COMMAND_REGEX} (the comma is significant: it
     * separates the skill list from the rest of the user message).
     * Note: the original Python regex uses the {@code (?P<name>...)}
     * syntax; Java's {@code java.util.regex.Pattern} requires
     * {@code (?<name>...)} instead, so the leading {@code P} is dropped.
     * The group names avoid the underscore separator that the
     * Java 17 {@code Pattern} parser rejects inside a group name
     * (different from the Python {@code re} module).
     */
    private static final Pattern SKILL_COMMAND_REGEX = Pattern.compile(
            "^/skills use\\s+(?<skillName>[^,]+)\\s*,\\s*(?<body>.*)$");

    /**
     * Matches {@code /statusline <description>}. Mirrors Python's
     * {@code _STATUSLINE_PROMPT_REGEX}.
     */
    private static final Pattern STATUSLINE_PROMPT_REGEX = Pattern.compile(
            "^/statusline\\s+(?<description>.+)$");

    /**
     * Known {@code /statusline} subcommands the TUI front end already
     * handles locally — we must not interpret those as a prompt
     * description.
     */
    public static final Set<String> STATUSLINE_KNOWN_SUBCOMMANDS = Set.of(
            "set", "padding", "clear", "help", "json", "get");

    private SlashCommandParsers() {
    }

    /** Side-effect-free classification of one slash command. */
    public enum CommandType {
        NONE,
        SKILLS_USE,
        STATUSLINE_PROMPT,
        REWIND,
        COMPACT,
        EVOLUTION
    }

    /** Immutable command intent passed from parsing to an authorized executor. */
    public record CommandIntent(CommandType type, String name, List<String> arguments,
                                Map<String, Object> options, boolean valid,
                                String errorCode, String errorMessage) {
        public CommandIntent {
            type = type == null ? CommandType.NONE : type;
            name = name == null ? "" : name;
            arguments = arguments == null ? List.of() : List.copyOf(arguments);
            options = options == null ? Map.of() : Map.copyOf(options);
            errorCode = errorCode == null ? "" : errorCode;
            errorMessage = errorMessage == null ? "" : errorMessage;
        }

        public static CommandIntent none() {
            return new CommandIntent(CommandType.NONE, "", List.of(), Map.of(), true, "", "");
        }
    }

    /** Parse supported agent-side commands without performing any I/O. */
    public static CommandIntent parse(Object content) {
        if (!(content instanceof String query) || query.isBlank()) {
            return CommandIntent.none();
        }
        String stripped = query.strip();
        SkillsUseResult skills = handleSkillsUseSlashCommand(stripped);
        if (!skills.skillList().isEmpty()) {
            return valid(CommandType.SKILLS_USE, "skills_use", skills.skillList(),
                    Map.of("remaining_query", skills.remainingQuery()));
        }
        StatuslinePromptResult statusline = handleStatuslinePromptCommand(stripped);
        if (!statusline.dispatchPrompt().isEmpty()) {
            return valid(CommandType.STATUSLINE_PROMPT, "statusline", List.of(statusline.description()),
                    Map.of("dispatch_prompt", statusline.dispatchPrompt()));
        }
        if (stripped.equals("/rewind") || stripped.startsWith("/rewind ")) {
            String argument = stripped.substring("/rewind".length()).strip();
            try {
                int turns = argument.isEmpty() ? 1 : Integer.parseInt(argument);
                if (turns <= 0) {
                    return invalid(CommandType.REWIND, "rewind", "INVALID_ARGUMENT",
                            "rewind turns must be positive");
                }
                return valid(CommandType.REWIND, "rewind", List.of(String.valueOf(turns)),
                        Map.of("turns", turns));
            } catch (NumberFormatException error) {
                return invalid(CommandType.REWIND, "rewind", "INVALID_ARGUMENT",
                        "rewind turns must be a positive integer");
            }
        }
        if (stripped.equals("/compact") || stripped.startsWith("/compact ")) {
            String strategy = stripped.substring("/compact".length()).strip();
            return valid(CommandType.COMPACT, "compact",
                    strategy.isEmpty() ? List.of() : List.of(strategy),
                    strategy.isEmpty() ? Map.of() : Map.of("strategy", strategy));
        }
        String evolution = EvolutionSlash.commandName(stripped);
        if (evolution != null) {
            String suffix = stripped.substring(("/" + evolution).length()).strip();
            List<String> arguments = suffix.isEmpty() ? List.of() : List.of(suffix.split("\\s+"));
            return valid(CommandType.EVOLUTION, evolution, arguments, Map.of("query", stripped));
        }
        return CommandIntent.none();
    }

    private static CommandIntent valid(CommandType type, String name, List<String> arguments,
                                       Map<String, Object> options) {
        return new CommandIntent(type, name, arguments, new LinkedHashMap<>(options), true, "", "");
    }

    private static CommandIntent invalid(CommandType type, String name, String code, String message) {
        return new CommandIntent(type, name, List.of(), Map.of(), false, code, message);
    }

    /**
     * Best-effort result for the {@code /skills use} dispatch.
     * Mirrors Python's {@code (skill_list, new_query)} tuple.
     */
    public record SkillsUseResult(List<String> skillList, String remainingQuery) {
    }

    /**
     * Handle the {@code /skills use} slash command. Returns the parsed
     * skill list and the remaining user query (everything after the
     * comma). When the input is not a {@code /skills use} command the
     * result carries the original query unchanged and an empty list.
     */
    public static SkillsUseResult handleSkillsUseSlashCommand(String query) {
        if (query == null) {
            return new SkillsUseResult(Collections.emptyList(), "");
        }
        String stripped = query.strip();
        if (!stripped.startsWith("/skills use")) {
            return new SkillsUseResult(Collections.emptyList(), query);
        }
        Matcher m = SKILL_COMMAND_REGEX.matcher(stripped);
        if (m.matches()) {
            return new SkillsUseResult(
                    List.of(m.group("skillName").trim()),
                    m.group("body"));
        }
        LOG.warn("Couldn't parse command: {}", stripped);
        return new SkillsUseResult(Collections.emptyList(), query);
    }

    /**
     * Best-effort result for the {@code /statusline <prompt>} dispatch.
     * Mirrors Python's {@code (dispatch_prompt, description)} tuple.
     */
    public record StatuslinePromptResult(String dispatchPrompt, String description) {
    }

    /**
     * Handle the {@code /statusline <prompt>} slash command.
     *
     * <p>Mirrors Python's {@code _handle_statusline_prompt_command}:
     * returns the dispatch instruction that asks the parent agent to
     * invoke the {@code statusline-setup} subagent, plus the description
     * extracted from the user message. When the input is not a
     * {@code /statusline} command, or when the first word is one of the
     * known TUI-handled subcommands, returns {@code ("", query)} and the
     * caller should not dispatch a subagent.
     */
    public static StatuslinePromptResult handleStatuslinePromptCommand(String query) {
        if (query == null) {
            return new StatuslinePromptResult("", "");
        }
        String stripped = query.strip();
        if (!stripped.startsWith("/statusline")) {
            return new StatuslinePromptResult("", query);
        }
        Matcher m = STATUSLINE_PROMPT_REGEX.matcher(stripped);
        if (m.matches()) {
            String description = m.group("description").strip();
            // Known TUI subcommands are handled locally and must NOT be
            // dispatched as prompts.
            if (!description.isEmpty()) {
                String firstWord = description.split("\\s+", 2)[0];
                if (STATUSLINE_KNOWN_SUBCOMMANDS.contains(firstWord)) {
                    return new StatuslinePromptResult("", query);
                }
                String dispatch = StatuslineSetupAgent.buildStatuslineSetupDispatch(description);
                return new StatuslinePromptResult(dispatch, description);
            }
        }
        // /statusline with no argument: TUI front end already handles help
        // locally; nothing to dispatch.
        return new StatuslinePromptResult("", query);
    }
}
