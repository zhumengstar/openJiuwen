/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.acp_chat;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.swarm.common.Config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Tool: forward a prompt to an external ACP agent (stdio) configured in config.yaml.
 *
 * <p>Java translation of Python
 * {@code jiuwenswarm/agents/harness/common/tools/acp_chat/tool.py}.
 *
 * <p><b>Async → sync:</b> Python declared {@code acp_chat} and the helper
 * functions {@code async def}; the Java tool method is synchronous. Per-profile
 * locking uses a {@link ReentrantLock} (the Python {@code asyncio.Lock} only
 * serializes coroutines within one event-loop thread; a plain mutex is the
 * faithful synchronous equivalent).
 *
 * <p><b>Deferred dependency (risk decision 6):</b> the ACP stdio client
 * ({@code jiuwenswarm.acp.stdio_client.AcpStdioClient}) is an independent SDK
 * whose Java translation is deferred. {@link AcpStdioClient} is a stub
 * interface whose methods log a warning and return {@code null}/{@code false}.
 * Until the real client is available, {@link #acpChat} always returns an
 * error string explaining the client is unavailable.
 *
 * @since 0.2.5
 */
public final class AcpChatTool {

    private static final Logger LOG = LoggerFactory.getLogger(AcpChatTool.class);

    private AcpChatTool() {
    }

    /** Per-profile client cache (mirrors Python's module-level {@code _clients}). */
    private static final Map<String, AcpStdioClient> CLIENTS = new ConcurrentHashMap<>();

    /** Per-profile locks (mirrors Python's module-level {@code _locks}). */
    private static final Map<String, ReentrantLock> LOCKS = new ConcurrentHashMap<>();

    /**
     * Get (or lazily create) the per-profile lock (mirrors Python's {@code _profile_lock}).
     *
     * @param name the profile name
     * @return the lock for that profile
     */
    private static ReentrantLock profileLock(String name) {
        return LOCKS.computeIfAbsent(name, k -> new ReentrantLock());
    }

    /**
     * Load an {@code acp_agents.<agent>} profile from config.yaml.
     *
     * <p>Mirrors Python's {@code _load_profile}. The profile must be a dict
     * under the top-level {@code acp_agents} mapping.
     *
     * @param agent the profile key
     * @return the profile spec map
     * @throws IllegalArgumentException if the profile is missing or malformed
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadProfile(String agent) {
        Map<String, Object> cfg = Config.getConfig();
        Object agentsObj = cfg.get("acp_agents");
        if (!(agentsObj instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("config has no acp_agents mapping");
        }
        Map<String, Object> agents = (Map<String, Object>) (Map<String, ?>) agentsObj;
        Object spec = agents.get(String.valueOf(agent).trim());
        if (!(spec instanceof Map<?, ?>)) {
            throw new IllegalArgumentException(
                    "unknown acp_agents profile '" + agent + "'; define it under acp_agents in config.yaml");
        }
        return (Map<String, Object>) (Map<String, ?>) spec;
    }

    /**
     * Close and remove a profile client without holding the profile lock
     * (mirrors Python's {@code _close_profile_unlocked}).
     *
     * @param profile the profile name
     */
    private static void closeProfileUnlocked(String profile) {
        AcpStdioClient client = CLIENTS.remove(profile);
        if (client != null) {
            try {
                client.close();
            } catch (Exception exc) {
                LOG.warn("[acp_chat] close profile={} failed: {}", profile, exc.getMessage());
            }
        }
    }

    /**
     * Get an existing connected client for the profile, or create a new one.
     *
     * <p>Mirrors Python's {@code _get_or_create_client}. When {@code newSession}
     * is true the existing client (if any) is closed first; a fresh subprocess
     * + ACP session is then started.
     *
     * <p><b>Deferred:</b> the {@link AcpStdioClient} is a stub, so this method
     * always returns a stubbed client whose {@link AcpStdioClient#isConnected()}
     * reports {@code false}. The caller will surface an error.
     *
     * @param profile    the profile name
     * @param newSession whether to restart the subprocess/session
     * @return the (stubbed) client
     * @throws IllegalArgumentException if the profile spec is invalid
     */
    private static AcpStdioClient getOrCreateClient(String profile, boolean newSession) {
        Map<String, Object> spec = loadProfile(profile);

        if (newSession) {
            closeProfileUnlocked(profile);
        }

        AcpStdioClient existing = CLIENTS.get(profile);
        if (existing != null) {
            if (existing.isConnected()) {
                return existing;
            }
            closeProfileUnlocked(profile);
        }

        String command = strOrEmpty(spec.get("command")).trim();
        if (command.isEmpty()) {
            throw new IllegalArgumentException("acp_agents profile needs non-empty command");
        }

        List<String> args = new ArrayList<>();
        Object rawArgs = spec.get("args");
        if (rawArgs == null) {
            // no args
        } else if (rawArgs instanceof List<?> list) {
            for (Object x : list) {
                args.add(String.valueOf(x));
            }
        } else {
            throw new IllegalArgumentException("acp_agents.args must be a list of strings");
        }

        String cwd = null;
        Object rawCwd = spec.get("cwd");
        if (rawCwd instanceof String s) {
            String trimmed = s.trim();
            cwd = trimmed.isEmpty() ? null : trimmed;
        }

        Map<String, Object> env = null;
        Object rawEnv = spec.get("env");
        if (rawEnv != null) {
            if (!(rawEnv instanceof Map<?, ?>)) {
                throw new IllegalArgumentException("acp_agents.env must be a map of strings");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> envMap = (Map<String, Object>) (Map<String, ?>) rawEnv;
            env = envMap;
        }

        // TODO: ACP stdio client SDK is deferred (risk decision 6).
        // AcpStdioClient is a stub; connect()/chat() log warnings and return
        // null/false. When the real SDK lands, replace AcpStdioClient with the
        // real implementation and this call path works unchanged.
        AcpStdioClient client = new AcpStdioClient(command, args, cwd, env);
        client.connect();
        CLIENTS.put(profile, client);
        return client;
    }

    /**
     * Send a user message to an external ACP-compatible agent subprocess.
     *
     * <p>Mirrors Python's {@code @tool acp_chat}. Annotated with
     * {@link ToolDefinition} so the agent runner can register it via
     * {@code AnnotatedToolFactory.scan}.
     *
     * <p><b>Deferred:</b> because {@link AcpStdioClient} is a stub, this method
     * returns an error string explaining the external ACP agent is unavailable.
     *
     * @param agent      the profile key under {@code acp_agents}
     * @param message    the prompt text
     * @param newSession whether to restart the subprocess/ACP session
     * @return the agent response, or an {@code [ERROR] ...} string on failure
     */
    @ToolDefinition(
            name = "acp_chat",
            description = "Send a user message to an external ACP-compatible agent subprocess defined in "
                    + "config.yaml under acp_agents.<name> (command + args). Use for Codex CLI, Gemini CLI, "
                    + "or any other stdio ACP agent. Parameter agent is the profile key, message is the prompt. "
                    + "Set new_session=true to restart the subprocess and ACP session for that profile."
    )
    public static String acpChat(String agent, String message, boolean newSession) {
        String profile = agent == null ? "" : agent.trim();
        String text = message == null ? "" : message.trim();
        if (profile.isEmpty()) {
            return "[ERROR] agent (profile name) is required.";
        }
        if (text.isEmpty()) {
            return "[ERROR] message is empty.";
        }

        ReentrantLock lock = profileLock(profile);
        lock.lock();
        try {
            try {
                AcpStdioClient client = getOrCreateClient(profile, newSession);
                String out = client.chat(text);
                return (out == null || out.isEmpty())
                        ? "(empty response from external ACP agent)"
                        : out;
            } catch (Exception exc) {
                LOG.error("[acp_chat] profile={} failed: {}", profile, exc.getMessage(), exc);
                closeProfileUnlocked(profile);
                return "[ERROR] acp_chat failed: " + exc;
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Convenience overload mirroring Python's default {@code new_session=False}.
     *
     * @param agent   the profile key
     * @param message the prompt text
     * @return the agent response, or an error string
     */
    public static String acpChat(String agent, String message) {
        return acpChat(agent, message, false);
    }

    // ==================== helpers ====================

    private static String strOrEmpty(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    // ==================== Deferred SDK stub ====================

    /**
     * Stub interface for the ACP stdio client.
     *
     * <p><b>Deferred (risk decision 6):</b> the real
     * {@code jiuwenswarm.acp.stdio_client.AcpStdioClient} spawns an
     * ACP-compatible agent and exchanges JSON-RPC 2.0 over subprocess stdio.
     * Its Java translation is deferred to a later milestone; this stub logs a
     * warning on each operation and returns {@code null}/{@code false} so the
     * tool compiles and registers, surfacing a clear error to the agent.
     *
     * <p>When the real SDK lands, replace this class (or make it delegate to
     * the real client) — the tool method call path stays unchanged.
     *
     * @since 0.2.5
     */
    public static final class AcpStdioClient {
        private final String command;
        private final List<String> args;
        private final String cwd;
        private final Map<String, Object> env;

        /**
         * Construct a (stubbed) ACP stdio client.
         *
         * @param command the executable command
         * @param args    the command args
         * @param cwd     optional working directory
         * @param env     optional environment overrides
         */
        public AcpStdioClient(String command, List<String> args, String cwd, Map<String, Object> env) {
            this.command = command;
            this.args = args != null ? new ArrayList<>(args) : new ArrayList<>();
            this.cwd = cwd;
            this.env = env != null ? new LinkedHashMap<>(env) : null;
        }

        /**
         * Whether the subprocess is connected.
         *
         * <p><b>Stub:</b> always returns {@code false}.
         *
         * @return {@code false}
         */
        public boolean isConnected() {
            LOG.warn("[AcpStdioClient-STUB] isConnected called (deferred SDK); returning false");
            return false;
        }

        /**
         * Spawn the subprocess and perform the ACP initialize handshake.
         *
         * <p><b>Stub:</b> logs a warning and returns without effect.
         */
        public void connect() {
            // TODO: ACP stdio client SDK is deferred (risk decision 6).
            LOG.warn("[AcpStdioClient-STUB] connect(command={}, args={}, cwd={}) is a no-op "
                    + "(deferred ACP stdio SDK); chat() will return null", command, args, cwd);
        }

        /**
         * Send a prompt and return the agent's textual response.
         *
         * <p><b>Stub:</b> logs a warning and returns {@code null}.
         *
         * @param message the prompt text
         * @return {@code null}
         */
        public String chat(String message) {
            // TODO: ACP stdio client SDK is deferred (risk decision 6).
            LOG.warn("[AcpStdioClient-STUB] chat(message) is a no-op (deferred ACP stdio SDK); returning null");
            return null;
        }

        /**
         * Close the subprocess and release resources.
         *
         * <p><b>Stub:</b> logs a warning and returns without effect.
         */
        public void close() {
            // TODO: ACP stdio client SDK is deferred (risk decision 6).
            LOG.warn("[AcpStdioClient-STUB] close() is a no-op (deferred ACP stdio SDK)");
        }
    }
}
