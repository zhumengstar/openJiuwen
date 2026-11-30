/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import com.openjiuwen.service.spec.spi.ServeOrchestrator;
import com.openjiuwen.swarm.common.session.SessionMetadata;
import com.openjiuwen.swarm.common.session.SessionStore;
import com.openjiuwen.swarm.server.runtime.agent_adapter.SlashCommandParsers.CommandIntent;
import com.openjiuwen.swarm.server.runtime.agent_adapter.SlashCommandParsers.CommandType;
import com.openjiuwen.swarm.server.runtime.agent_adapter.UserTurn.UserTurnRec;
import com.openjiuwen.swarm.server.runtime.evolution.EvolutionWorkflowException;
import com.openjiuwen.swarm.server.runtime.evolution.EvolutionWorkflowService;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/** Authorized side-effect boundary for commands parsed from one {@link UserTurnRec}. */
public final class SlashCommandService {
    private final SessionStore sessionStore;
    private final ServeOrchestrator orchestrator;
    private final ContextCompactor compactor;
    private final EvolutionWorkflowService evolutionService;
    private final CommandAuthorizer authorizer;

    public SlashCommandService(SessionStore sessionStore, ServeOrchestrator orchestrator,
                               ContextCompactor compactor,
                               EvolutionWorkflowService evolutionService,
                               CommandAuthorizer authorizer) {
        if (sessionStore == null || compactor == null || authorizer == null) {
            throw new IllegalArgumentException("sessionStore, compactor, and authorizer are required");
        }
        this.sessionStore = sessionStore;
        this.orchestrator = orchestrator;
        this.compactor = compactor;
        this.evolutionService = evolutionService;
        this.authorizer = authorizer;
    }

    /** Execute a parsed control command. Prompt commands return {@code handled=false}. */
    public CommandResult execute(CommandRequest request) {
        if (request == null || request.turn() == null) {
            return CommandResult.failure("INVALID_ARGUMENT", "turn is required");
        }
        UserTurnRec turn = request.turn();
        CommandIntent intent = turn.commandIntent();
        if (intent.type() == CommandType.NONE || intent.type() == CommandType.SKILLS_USE
                || intent.type() == CommandType.STATUSLINE_PROMPT) {
            return CommandResult.notHandled();
        }
        if (!intent.valid()) {
            return CommandResult.failure(intent.errorCode(), intent.errorMessage());
        }
        AuthorizationDecision authorization = authorizer.authorize(request, intent);
        if (authorization == null || !authorization.allowed()) {
            return CommandResult.failure("COMMAND_FORBIDDEN",
                    authorization == null ? "Command is not authorized" : authorization.reason());
        }
        try {
            return switch (intent.type()) {
                case REWIND -> rewind(turn, intent);
                case COMPACT -> compact(turn, intent);
                case EVOLUTION -> evolution(request, intent);
                default -> CommandResult.notHandled();
            };
        } catch (EvolutionWorkflowException error) {
            return CommandResult.failure(error.code(), error.getMessage());
        } catch (AgentAdapterException error) {
            return CommandResult.failure(error.code(), error.getMessage());
        } catch (IllegalArgumentException error) {
            return CommandResult.failure("INVALID_ARGUMENT", safe(error.getMessage()));
        } catch (IllegalStateException error) {
            return CommandResult.failure("COMMAND_CONFLICT", safe(error.getMessage()));
        } catch (Exception error) {
            return CommandResult.failure("COMMAND_FAILED", safe(error.getMessage()));
        }
    }

    private CommandResult rewind(UserTurnRec turn, CommandIntent intent) {
        SessionMetadata metadata = ownedSession(turn);
        int turns = ((Number) intent.options().get("turns")).intValue();
        int remaining = sessionStore.rewind(metadata.sessionId(), turns);
        if (orchestrator != null) {
            orchestrator.resetConversation(metadata.sessionId());
        }
        return CommandResult.success(Map.of("session_id", metadata.sessionId(),
                "rewound_turns", turns, "remaining_records", remaining));
    }

    private CommandResult compact(UserTurnRec turn, CommandIntent intent) throws Exception {
        SessionMetadata metadata = ownedSession(turn);
        Map<String, Object> result = compactor.compact(metadata.sessionId(), intent.options());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("session_id", metadata.sessionId());
        if (result != null) {
            payload.putAll(result);
        }
        return CommandResult.success(payload);
    }

    private CommandResult evolution(CommandRequest request, CommandIntent intent) {
        if (evolutionService == null) {
            return CommandResult.failure("EVOLUTION_SERVICE_UNAVAILABLE", "Evolution service is not configured");
        }
        UserTurnRec turn = request.turn();
        ownedSession(turn);
        String query = String.valueOf(intent.options().get("query"));
        EvolutionSlash.EvolutionSlashContext context = new EvolutionSlash.EvolutionSlashContext(
                turn.mode(), turn.sessionId(), turn.projectDir(), true, turn.language(), null);
        Map<String, Object> result = EvolutionSlash.handleEvolutionSlashCommand(query, context,
                evolutionService, request.idempotencyToken());
        if ("error".equals(result.get("result_type"))) {
            return CommandResult.failure(String.valueOf(result.getOrDefault("code", "EVOLUTION_FAILED")),
                    String.valueOf(result.getOrDefault("output", "Evolution command failed")));
        }
        return CommandResult.success(result);
    }

    private SessionMetadata ownedSession(UserTurnRec turn) {
        if (turn.sessionId().isBlank()) {
            throw new IllegalArgumentException("sessionId is required");
        }
        SessionMetadata metadata = sessionStore.get(turn.sessionId())
                .orElseThrow(() -> new IllegalArgumentException("Session not found"));
        Object principal = turn.permissionContext().get("principal");
        if (principal != null && !String.valueOf(principal).isBlank()
                && !metadata.userId().isBlank()
                && !metadata.userId().equals(String.valueOf(principal))) {
            throw new IllegalStateException("Session belongs to another principal");
        }
        return metadata;
    }

    private static String safe(String value) {
        return value == null || value.isBlank() ? "Command failed" : value;
    }

    /** Caller identity, immutable turn, and retry token used by command execution. */
    public record CommandRequest(UserTurnRec turn, String actor, String idempotencyToken) {
        public CommandRequest {
            actor = actor == null ? "" : actor.strip();
            idempotencyToken = idempotencyToken == null ? "" : idempotencyToken.strip();
        }
    }

    /** Stable command result envelope. */
    public record CommandResult(boolean handled, boolean success, String code,
                                String message, Map<String, Object> payload) {
        public CommandResult {
            code = code == null ? "" : code;
            message = message == null ? "" : message;
            payload = payload == null ? Map.of() : Map.copyOf(payload);
        }

        public static CommandResult notHandled() {
            return new CommandResult(false, false, "", "", Map.of());
        }

        public static CommandResult success(Map<String, Object> payload) {
            return new CommandResult(true, true, "", "", payload);
        }

        public static CommandResult failure(String code, String message) {
            return new CommandResult(true, false, code, message, Map.of());
        }
    }

    /** Explicit authorization policy supplied by the authenticated ingress. */
    @FunctionalInterface
    public interface CommandAuthorizer {
        AuthorizationDecision authorize(CommandRequest request, CommandIntent intent);

        /** Default policy backed by scopes in the immutable permission context. */
        static CommandAuthorizer permissionScopes() {
            return (request, intent) -> {
                Object scopesValue = request.turn().permissionContext().get("scopes");
                if (!(scopesValue instanceof Collection<?> scopes)) {
                    return AuthorizationDecision.deny("Command permission scopes are missing");
                }
                String required = "command:" + intent.name();
                boolean allowed = scopes.stream().map(String::valueOf)
                        .anyMatch(scope -> "command:*".equals(scope) || required.equals(scope));
                return allowed ? AuthorizationDecision.allow()
                        : AuthorizationDecision.deny("Missing permission scope: " + required);
            };
        }
    }

    public record AuthorizationDecision(boolean allowed, String reason) {
        public AuthorizationDecision {
            reason = reason == null ? "" : reason;
        }

        public static AuthorizationDecision allow() {
            return new AuthorizationDecision(true, "");
        }

        public static AuthorizationDecision deny(String reason) {
            return new AuthorizationDecision(false, reason);
        }
    }

    /** Runtime-specific compaction seam until Agent Runtime exposes it on ServeOrchestrator. */
    @FunctionalInterface
    public interface ContextCompactor {
        Map<String, Object> compact(String sessionId, Map<String, Object> options) throws Exception;

        static ContextCompactor unavailable() {
            return (sessionId, options) -> {
                throw new AgentAdapterException("CAPABILITY_NOT_AVAILABLE",
                        "Agent Runtime Java does not expose context compaction yet");
            };
        }
    }
}
