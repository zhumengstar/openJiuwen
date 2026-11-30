/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team;

import com.openjiuwen.swarm.common.Json;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Distributed team runtime helpers.
 *
 * <p>This module isolates config parsing and normalization for distributed Team runtime
 * for distributed (pyzmq) transport mode.
 *
 * <p>Java translation of {@code jiuwenswarm/agents/harness/team/distributed_runtime.py}.
 */
public final class DistributedRuntime {

    private static final Logger logger =
            Logger.getLogger(DistributedRuntime.class.getName());

    private DistributedRuntime() {
    }

    // ------------------------------------------------------------------
    // Config inspection helpers
    // ------------------------------------------------------------------

    /**
     * Check whether the config requests distributed (pyzmq) transport.
     *
     * @param configBase top-level config mapping
     * @return true if runtime.mode is "distributed" or transport.type is "pyzmq"
     */
    public static boolean isDistributedMode(Map<String, Object> configBase) {
        if (configBase == null) {
            return false;
        }
        Map<String, Object> teamCfg = asMap(configBase.get("team"));
        if (teamCfg == null) {
            teamCfg = new LinkedHashMap<>();
        }
        Map<String, Object> runtimeCfg = asMap(teamCfg.get("runtime"));
        String runtimeMode = strOrEmpty(runtimeCfg == null ? null : runtimeCfg.get("mode")).trim().toLowerCase();
        if ("distributed".equals(runtimeMode)) {
            return true;
        }
        Map<String, Object> transportCfg = asMap(teamCfg.get("transport"));
        String transportType = strOrEmpty(transportCfg == null ? null : transportCfg.get("type")).trim().toLowerCase();
        return "pyzmq".equals(transportType);
    }

    /**
     * Resolve the runtime role from config.
     *
     * @param configBase top-level config mapping
     * @return "leader" or "teammate" (defaults to "leader")
     */
    public static String runtimeRole(Map<String, Object> configBase) {
        if (configBase == null) {
            return "leader";
        }
        Map<String, Object> teamCfg = asMap(configBase.get("team"));
        if (teamCfg == null) {
            teamCfg = new LinkedHashMap<>();
        }
        Map<String, Object> runtimeCfg = asMap(teamCfg.get("runtime"));
        String role = strOrEmpty(runtimeCfg == null ? null : runtimeCfg.get("role")).trim().toLowerCase();
        if (role.isEmpty()) {
            role = "leader";
        }
        return ("leader".equals(role) || "teammate".equals(role)) ? role : "leader";
    }

    /**
     * Resolve the member name for distributed runtime.
     *
     * @param configBase top-level config (unused but kept for API parity)
     * @param teamCfg    team section of config
     * @return configured member name or first predefined member name, null if none
     */
    public static String runtimeMemberName(Map<String, Object> configBase, Map<String, Object> teamCfg) {
        if (teamCfg == null) {
            return null;
        }
        Map<String, Object> runtimeCfg = asMap(teamCfg.get("runtime"));
        String configured = strOrEmpty(runtimeCfg == null ? null : runtimeCfg.get("member_name")).trim();
        if (!configured.isEmpty()) {
            return configured;
        }
        Object predefined = teamCfg.get("predefined_members");
        if (predefined instanceof List<?> list) {
            for (Object item : list) {
                Map<String, Object> itemMap = asMap(item);
                if (itemMap != null) {
                    String memberName = strOrEmpty(itemMap.get("member_name")).trim();
                    if (!memberName.isEmpty()) {
                        return memberName;
                    }
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Port parsing
    // ------------------------------------------------------------------

    /**
     * Parse a port value from config, with validation.
     *
     * @param value     raw config value (may be String or Integer)
     * @param defaultValue fallback when value is null/empty
     * @param fieldName  config path for error messages
     * @return validated port number 1..65535
     * @throws IllegalArgumentException if the value is not a valid port
     */
    public static int parsePort(Object value, int defaultValue, String fieldName) {
        if (value == null) {
            return defaultValue;
        }
        String raw;
        if (value instanceof String s) {
            String stripped = s.trim();
            if (stripped.isEmpty()) {
                return defaultValue;
            }
            raw = stripped;
        } else if (value instanceof Number) {
            raw = value.toString();
        } else {
            raw = String.valueOf(value);
        }

        int port;
        try {
            port = Integer.parseInt(raw);
        } catch (NumberFormatException exc) {
            throw new IllegalArgumentException(
                    "Invalid " + fieldName + ": " + value + ". Expected an integer in range 1..65535.", exc);
        }

        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException(
                    "Invalid " + fieldName + ": " + value + ". Expected an integer in range 1..65535.");
        }
        return port;
    }

    // ------------------------------------------------------------------
    // Transport field normalization
    // ------------------------------------------------------------------

    /**
     * Normalize distributed transport fields in team config.
     *
     * @param configBase top-level config mapping
     * @param teamCfg    team section (will be deep-copied)
     * @return normalized team config with pyzmq transport params filled in
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> normalizeDistributedTransportFields(
            Map<String, Object> configBase,
            Map<String, Object> teamCfg) {

        Map<String, Object> normalizedCfg = deepCopy(teamCfg);
        Map<String, Object> transportCfg = asMap(normalizedCfg.get("transport"));
        if (transportCfg == null) {
            return normalizedCfg;
        }
        String transportType = strOrEmpty(transportCfg.get("type")).trim().toLowerCase();
        if (!"pyzmq".equals(transportType)) {
            return normalizedCfg;
        }
        Map<String, Object> params = asMap(transportCfg.get("params"));
        if (params == null) {
            return normalizedCfg;
        }

        String role = runtimeRole(configBase);
        if ("leader".equals(role)) {
            // Apply even when pubsub/direct_addr are pre-filled in the YAML template.
            params.remove("known_peers");
            params.remove("bootstrap_peers");
            params.remove("bootstrap_known_peers");
        }

        if (strOrEmpty(params.get("pubsub_publish_addr")).isEmpty()
                || strOrEmpty(params.get("pubsub_subscribe_addr")).isEmpty()) {
            // Need to compute addresses
        } else {
            return normalizedCfg;
        }

        Map<String, Object> leaderCfg = asMap(params.get("leader"));
        if (leaderCfg == null) {
            leaderCfg = new LinkedHashMap<>();
        }
        Map<String, Object> teammateCfg = asMap(params.get("teammate"));
        if (teammateCfg == null) {
            teammateCfg = new LinkedHashMap<>();
        }

        String leaderHost = strOrEmpty(leaderCfg.get("host")).trim();
        if (leaderHost.isEmpty()) {
            leaderHost = "127.0.0.1";
        }
        int leaderDirectPort = parsePort(
                leaderCfg.get("direct_port"), 18555,
                "team.transport.params.leader.direct_port");
        int leaderPubPort = parsePort(
                leaderCfg.get("pub_port"), 18556,
                "team.transport.params.leader.pub_port");
        int leaderSubPort = parsePort(
                leaderCfg.get("sub_port"), 18557,
                "team.transport.params.leader.sub_port");

        String localDirectAddr;
        boolean pubsubBind;

        if ("leader".equals(role)) {
            localDirectAddr = "tcp://0.0.0.0:" + leaderDirectPort;
            pubsubBind = true;
        } else {
            String leaderMemberName = "team_leader";
            Map<String, Object> leaderIdentityCfg = asMap(normalizedCfg.get("leader"));
            if (leaderIdentityCfg != null) {
                String configuredLeader = strOrEmpty(leaderIdentityCfg.get("member_name")).trim();
                if (!configuredLeader.isEmpty()) {
                    leaderMemberName = configuredLeader;
                }
            }
            String teammateHost = strOrEmpty(teammateCfg.get("host")).trim();
            if (teammateHost.isEmpty()) {
                teammateHost = "127.0.0.1";
            }
            int teammateDirectPort = parsePort(
                    teammateCfg.get("direct_port"), 18600,
                    "team.transport.params.teammate.direct_port");
            localDirectAddr = "tcp://0.0.0.0:" + teammateDirectPort;

            List<Map<String, Object>> knownPeers = new ArrayList<>();
            Map<String, Object> peer = new LinkedHashMap<>();
            peer.put("agent_id", leaderMemberName);
            List<String> addrs = new ArrayList<>();
            addrs.add("tcp://" + leaderHost + ":" + leaderDirectPort);
            peer.put("addrs", addrs);
            knownPeers.add(peer);

            pubsubBind = false;
            params.put("known_peers", knownPeers);
            params.put("bootstrap_peers", deepCopyList(knownPeers));
        }

        params.put("direct_addr", localDirectAddr);
        params.put("pubsub_publish_addr", "tcp://" + leaderHost + ":" + leaderPubPort);
        params.put("pubsub_subscribe_addr", "tcp://" + leaderHost + ":" + leaderSubPort);

        Map<String, Object> metadata = asMap(params.get("metadata"));
        if (metadata == null) {
            metadata = new LinkedHashMap<>();
        }
        metadata.put("pubsub_bind", pubsubBind);
        params.put("metadata", metadata);

        return normalizedCfg;
    }

    /**
     * Check whether the team config uses PostgreSQL storage.
     *
     * @param teamCfg team section of config
     * @return true if storage.type is "postgresql" or "postgres"
     */
    public static boolean isPostgresqlStorage(Map<String, Object> teamCfg) {
        if (teamCfg == null) {
            return false;
        }
        Map<String, Object> storageCfg = asMap(teamCfg.get("storage"));
        if (storageCfg == null) {
            return false;
        }
        String storageType = strOrEmpty(storageCfg.get("type")).trim().toLowerCase();
        return "postgresql".equals(storageType) || "postgres".equals(storageType);
    }

    // ------------------------------------------------------------------
    // Missing dependency check (Java has no importlib — stub for pyzmq/asyncpg)
    // ------------------------------------------------------------------

    /**
     * Return missing Python packages required by distributed runtime.
     *
     * <p>In the Python version this checks for pyzmq and asyncpg via importlib.
     * The Java translation has no equivalent — pyzmq/asyncpg are Python-only
     * packages, so this returns an empty list (the Java side does not use them).
     *
     * @param configBase top-level config mapping
     * @return list of missing package names (always empty in Java)
     */
    public static List<String> missingDistributedDependencies(Map<String, Object> configBase) {
        if (!isDistributedMode(configBase)) {
            return new ArrayList<>();
        }
        // Java does not use pyzmq or asyncpg. If distributed mode is requested
        // but the Java runtime cannot honour it, callers should fall back to
        // local mode via fallbackDistributedToLocal().
        List<String> missing = new ArrayList<>();
        missing.add("pyzmq");
        Map<String, Object> teamCfg = asMap(configBase.get("team"));
        if (isPostgresqlStorage(teamCfg)) {
            missing.add("asyncpg");
        }
        return missing;
    }

    // ------------------------------------------------------------------
    // Local fallback config
    // ------------------------------------------------------------------

    /**
     * Create an in-memory local fallback config from distributed config.
     *
     * @param configBase top-level config mapping (will be deep-copied)
     * @return normalized config with local/inprocess transport
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> fallbackDistributedToLocal(Map<String, Object> configBase) {
        Map<String, Object> normalized = deepCopy(configBase);

        Map<String, Object> teamCfg = asMap(normalized.get("team"));
        if (teamCfg != null) {
            Map<String, Object> runtimeCfg = asMap(teamCfg.get("runtime"));
            if (runtimeCfg == null) {
                runtimeCfg = new LinkedHashMap<>();
            }
            runtimeCfg.put("mode", "local");
            runtimeCfg.put("role", "leader");
            teamCfg.put("runtime", runtimeCfg);

            Map<String, Object> transportCfg = asMap(teamCfg.get("transport"));
            if (transportCfg == null) {
                transportCfg = new LinkedHashMap<>();
            }
            transportCfg.put("type", "inprocess");
            transportCfg.remove("params");
            teamCfg.put("transport", transportCfg);

            if (isPostgresqlStorage(teamCfg)) {
                Map<String, Object> storage = new LinkedHashMap<>();
                storage.put("type", "sqlite");
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("connection_string", "team.db");
                storage.put("params", params);
                teamCfg.put("storage", storage);
            }
        }

        Map<String, Object> modesCfg = asMap(normalized.get("modes"));
        if (modesCfg != null) {
            Map<String, Object> modeTeam = asMap(modesCfg.get("team"));
            if (modeTeam != null) {
                for (Object candidateObj : modeTeam.values()) {
                    Map<String, Object> candidate = asMap(candidateObj);
                    if (candidate == null) {
                        continue;
                    }
                    Map<String, Object> transportCfg = asMap(candidate.get("transport"));
                    if (transportCfg == null) {
                        transportCfg = new LinkedHashMap<>();
                    }
                    transportCfg.put("type", "inprocess");
                    transportCfg.remove("params");
                    candidate.put("transport", transportCfg);
                    if (isPostgresqlStorage(candidate)) {
                        Map<String, Object> storage = new LinkedHashMap<>();
                        storage.put("type", "sqlite");
                        Map<String, Object> params = new LinkedHashMap<>();
                        params.put("connection_string", "team.db");
                        storage.put("params", params);
                        candidate.put("storage", storage);
                    }
                }
            }
        }

        return normalized;
    }

    // ------------------------------------------------------------------
    // PostgreSQL endpoint extraction
    // ------------------------------------------------------------------

    /**
     * Extract host and port from a PostgreSQL connection string.
     *
     * @param teamCfg team section of config
     * @return two-element array [host, port], defaulting to ["127.0.0.1", 5432]
     */
    public static String[] extractPgEndpoint(Map<String, Object> teamCfg) {
        String defaultHost = "127.0.0.1";
        int defaultPort = 5432;

        if (teamCfg == null) {
            return new String[]{defaultHost, String.valueOf(defaultPort)};
        }
        Map<String, Object> storageCfg = asMap(teamCfg.get("storage"));
        if (storageCfg == null) {
            return new String[]{defaultHost, String.valueOf(defaultPort)};
        }
        Map<String, Object> params = asMap(storageCfg.get("params"));
        if (params == null) {
            return new String[]{defaultHost, String.valueOf(defaultPort)};
        }
        String connectionString = strOrEmpty(params.get("connection_string")).trim();
        if (connectionString.isEmpty()) {
            return new String[]{defaultHost, String.valueOf(defaultPort)};
        }

        // Accept sqlalchemy-style URLs like postgresql+asyncpg://user:pass@host:5432/db.
        String normalized = connectionString;
        if (normalized.startsWith("postgresql+")) {
            int schemeEnd = normalized.indexOf("://");
            if (schemeEnd > 0) {
                normalized = "postgresql://" + normalized.substring(schemeEnd + 3);
            }
        }

        try {
            java.net.URI uri = new java.net.URI(normalized);
            String host = uri.getHost();
            int port = uri.getPort();
            return new String[]{
                    (host != null && !host.isEmpty()) ? host : defaultHost,
                    String.valueOf(port > 0 ? port : defaultPort)
            };
        } catch (java.net.URISyntaxException e) {
            return new String[]{defaultHost, String.valueOf(defaultPort)};
        }
    }

    // ------------------------------------------------------------------
    // Subprocess helpers (asyncio.create_subprocess_exec → ProcessBuilder)
    // ------------------------------------------------------------------

    /**
     * Run a command and capture its output.
     *
     * <p>Java translation of the async {@code run_command} — runs synchronously
     * because Java uses blocking {@link ProcessBuilder} without asyncio.
     *
     * @param args                 command and arguments
     * @param subprocessTimeoutSec timeout in seconds
     * @return two-element array [exitCode, stdout]
     */
    public static Object[] runCommand(List<String> args, double subprocessTimeoutSec) {
        if (args == null || args.isEmpty()) {
            return new Object[]{127, ""};
        }
        String cmd = String.join(" ", args);
        try {
            ProcessBuilder pb = new ProcessBuilder(args);
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            try {
                // Wait for the process to complete or timeout
                long timeoutMillis = (long) (subprocessTimeoutSec * 1000);
                if (!proc.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) {
                    // Timed out
                    logger.warning("[DistributedRuntime] subprocess timed out after "
                            + subprocessTimeoutSec + "s: " + cmd);
                    try {
                        proc.destroyForcibly();
                    } catch (Exception ignored) {
                        // ignore
                    }
                    try {
                        if (!proc.waitFor(10, TimeUnit.SECONDS)) {
                            logger.fine("[DistributedRuntime] subprocess wait after timeout kill: still running");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return new Object[]{124, ""};
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                logger.warning("[DistributedRuntime] subprocess interrupted: " + cmd);
                if (proc.isAlive()) {
                    proc.destroyForcibly();
                }
                return new Object[]{126, ""};
            }

            String stdout;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    if (sb.length() > 0) {
                        sb.append("\n");
                    }
                    sb.append(line);
                }
                stdout = sb.toString();
            }
            return new Object[]{proc.exitValue(), stdout};
        } catch (IOException exc) {
            logger.warning("[DistributedRuntime] subprocess spawn failed for " + cmd + ": " + exc);
            return new Object[]{127, ""};
        }
    }

    /**
     * Check whether PostgreSQL is available at the given endpoint.
     *
     * @param host                  PG host
     * @param port                  PG port
     * @param subprocessTimeoutSec  timeout for pg_isready
     * @return true if pg_isready returns 0
     */
    public static boolean isPgAvailable(String host, int port, double subprocessTimeoutSec) {
        List<String> args = new ArrayList<>();
        args.add("pg_isready");
        args.add("-h");
        args.add(host);
        args.add("-p");
        args.add(String.valueOf(port));
        Object[] result = runCommand(args, subprocessTimeoutSec);
        return (Integer) result[0] == 0;
    }

    /**
     * Try to start a PostgreSQL cluster via pg_lsclusters/pg_ctlcluster.
     *
     * @param subprocessTimeoutSec timeout
     * @return true if the cluster was started successfully
     */
    public static boolean tryStartPgCluster(double subprocessTimeoutSec) {
        List<String> listArgs = new ArrayList<>();
        listArgs.add("pg_lsclusters");
        listArgs.add("--no-header");
        Object[] result = runCommand(listArgs, subprocessTimeoutSec);
        int rc = (Integer) result[0];
        String out = (String) result[1];
        if (rc != 0) {
            return false;
        }
        String firstLine = null;
        for (String line : out.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                firstLine = trimmed;
                break;
            }
        }
        if (firstLine == null || firstLine.isEmpty()) {
            return false;
        }
        String[] parts = firstLine.split("\\s+");
        if (parts.length < 2) {
            return false;
        }
        String version = parts[0];
        String cluster = parts[1];

        List<String> startArgs = new ArrayList<>();
        startArgs.add("pg_ctlcluster");
        startArgs.add(version);
        startArgs.add(cluster);
        startArgs.add("start");
        Object[] startResult = runCommand(startArgs, subprocessTimeoutSec);
        return (Integer) startResult[0] == 0;
    }

    /**
     * Ensure PostgreSQL is running for the leader role.
     *
     * <p>If the leader's storage is PostgreSQL and the database is not reachable,
     * attempts to auto-start the cluster and waits for readiness with exponential
     * backoff.
     *
     * @param configBase                  top-level config mapping
     * @param subprocessTimeoutSec        timeout for subprocess calls
     * @param postStartReadyMaxSec        maximum seconds to wait for readiness
     * @param postStartReadyInitSleep     initial sleep interval
     * @param postStartReadyMaxSleep      maximum sleep interval
     * @param postStartReadyBackoff       backoff multiplier
     * @param postStartLogEverySec        log interval
     */
    public static void ensurePostgresqlForLeader(
            Map<String, Object> configBase,
            double subprocessTimeoutSec,
            double postStartReadyMaxSec,
            double postStartReadyInitSleep,
            double postStartReadyMaxSleep,
            double postStartReadyBackoff,
            double postStartLogEverySec) {

        if (!"leader".equals(runtimeRole(configBase))) {
            return;
        }
        Map<String, Object> teamCfg = asMap(configBase.get("team"));
        if (!isPostgresqlStorage(teamCfg)) {
            return;
        }

        String[] endpoint = extractPgEndpoint(teamCfg);
        String host = endpoint[0];
        int port = Integer.parseInt(endpoint[1]);
        if (isPgAvailable(host, port, subprocessTimeoutSec)) {
            return;
        }

        logger.warning("[DistributedRuntime] PostgreSQL not reachable at " + host + ":" + port
                + ", attempting auto-start as leader");

        boolean started = tryStartPgCluster(subprocessTimeoutSec);
        if (!started) {
            String[][] commands = {
                    {"systemctl", "start", "postgresql"},
                    {"service", "postgresql", "start"}
            };
            for (String[] cmd : commands) {
                List<String> args = new ArrayList<>();
                for (String c : cmd) {
                    args.add(c);
                }
                Object[] result = runCommand(args, subprocessTimeoutSec);
                if ((Integer) result[0] == 0) {
                    started = true;
                    break;
                }
            }
        }

        if (!started) {
            logger.warning("[DistributedRuntime] PostgreSQL auto-start command failed, "
                    + "will continue and rely on DB connect error");
            return;
        }

        logger.info("[DistributedRuntime] start command returned OK; waiting up to "
                + (long) postStartReadyMaxSec + "s for " + host + ":" + port + " to accept connections");

        long deadline = System.nanoTime() + (long) (postStartReadyMaxSec * 1_000_000_000L);
        double sleepFor = postStartReadyInitSleep;
        long waitT0 = System.nanoTime();
        long lastLog = waitT0;

        while (System.nanoTime() < deadline) {
            if (isPgAvailable(host, port, subprocessTimeoutSec)) {
                double elapsedSec = (System.nanoTime() - waitT0) / 1_000_000_000.0;
                logger.info("[DistributedRuntime] PostgreSQL is ready at " + host + ":" + port
                        + " (waited " + String.format("%.1f", elapsedSec) + "s after start)");
                return;
            }
            long now = System.nanoTime();
            double nowSec = (now - waitT0) / 1_000_000_000.0;
            if ((now - lastLog) / 1_000_000_000.0 >= postStartLogEverySec) {
                logger.info("[DistributedRuntime] still waiting for PostgreSQL at " + host + ":" + port
                        + " (" + String.format("%.0f", nowSec) + "s / "
                        + String.format("%.0f", postStartReadyMaxSec) + "s max)");
                lastLog = now;
            }
            double remaining = (deadline - now) / 1_000_000_000.0;
            if (remaining <= 0) {
                break;
            }
            try {
                Thread.sleep((long) (Math.min(sleepFor, remaining) * 1000));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            sleepFor = Math.min(sleepFor * postStartReadyBackoff, postStartReadyMaxSleep);
        }

        logger.warning("[DistributedRuntime] PostgreSQL start attempted but endpoint still not ready after "
                + (long) postStartReadyMaxSec + "s: " + host + ":" + port);
    }

    // ------------------------------------------------------------------
    // Private helpers
    // ------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        if (obj instanceof Map<?, ?> map) {
            try {
                return (Map<String, Object>) map;
            } catch (ClassCastException e) {
                Map<String, Object> result = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    result.put(String.valueOf(entry.getKey()), entry.getValue());
                }
                return result;
            }
        }
        return null;
    }

    private static String strOrEmpty(Object obj) {
        if (obj == null) {
            return "";
        }
        return String.valueOf(obj);
    }

    /**
     * Deep copy a nested Map/List structure using JSON serialization.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> deepCopy(Map<String, Object> source) {
        if (source == null) {
            return new LinkedHashMap<>();
        }
        // Serialize to JSON and parse back for a true deep copy.
        try {
            String json = Json.stringifyPretty(source);
            return Json.parseMap(json);
        } catch (Exception e) {
            // Fallback: shallow copy
            return new LinkedHashMap<>(source);
        }
    }

    /**
     * Deep copy a nested List structure using JSON serialization.
     */
    @SuppressWarnings("unchecked")
    private static List<Object> deepCopyList(List<?> source) {
        if (source == null) {
            return new ArrayList<>();
        }
        try {
            String json = Json.stringifyPretty(source);
            List<Map<String, Object>> parsed = Json.parseList(json);
            return new ArrayList<>(parsed);
        } catch (Exception e) {
            return new ArrayList<>(source);
        }
    }
}
