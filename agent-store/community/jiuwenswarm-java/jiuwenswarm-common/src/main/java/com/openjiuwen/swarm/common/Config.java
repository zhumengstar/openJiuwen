/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.net.URL;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import com.openjiuwen.swarm.common.security.CryptoProviders;
import com.openjiuwen.swarm.common.KvCacheAffinityConfig.AffinityValidationResult;

/**
 * User configuration ({@code config.yaml}) reader and writer, mirroring
 * {@code jiuwenswarm/common/config.py}.
 *
 * <p>Loads and dumps YAML via SnakeYAML, applies {@code ${VAR:-default}}
 * environment variable substitution, optional crypto-provider decryption of
 * {@code api_key}/{@code token} values, and three-way template deep-merge. All
 * CRUD helpers operate on a single global config file resolved by
 * {@link Paths#getConfigFile()}.
 *
 * <p>SnakeYAML does not preserve source comments when rewriting the file.
 * Ordered mappings ({@link LinkedHashMap}) keep key order stable across loads
 * and dumps.
 *
 * @since 0.2.0
 */
public final class Config {
    private Config() {
    }

    private static final Logger LOG = LoggerFactory.getLogger(Config.class);

    private static final Pattern ENV_PATTERN = Pattern.compile("\\$\\{([^:}]+)(?::-([^}]*))?\\}");

    private static final Set<String> VALID_PERM_LEVEL = new HashSet<>(Arrays.asList("allow", "ask", "deny"));
    private static final Set<String> VALID_RULE_SEVERITY = new HashSet<>(Arrays.asList("LOW", "MEDIUM", "HIGH", "CRITICAL"));
    private static final Set<String> RULE_MUTABLE_KEYS = new HashSet<>(Arrays.asList("tools", "pattern", "severity", "action", "description", "match_type"));

    /**
     * Keep progressive tool search enabled by default for existing user workspaces
     * whose config.yaml predates this switch.
     */
    private static final boolean DEFAULT_PROGRESSIVE_TOOL_ENABLED = true;

    private static final Set<String> ALLOWED_EXTERNAL_CLI_AGENTS = new HashSet<>(Arrays.asList("claude", "codex"));

    private static final String[] SWARMFLOW_ENABLED_CONFIG_PATH = {"modes", "team", "jiuwen_team", "enable_swarmflow"};
    private static final String[] SWARMFLOW_BUDGET_CONFIG_PATH = {"modes", "team", "jiuwen_team", "swarmflow_budget"};
    private static final boolean DEFAULT_SWARMFLOW_ENABLED = false;
    private static final String EXTERNAL_CLI_PUBLISH_URL_FRONT_KEY = "external_cli_publish_url";
    private static final String[] EXTERNAL_CLI_AGENTS_CONFIG_PATH = {"modes", "team", "jiuwen_team", "external_cli_agents"};
    private static final String[] EXTERNAL_TRANSPORT_CONFIG_PATH = {"modes", "team", "jiuwen_team", "external_transport"};

    // Legacy agent submode memory keys migrated by migrateConfigFromTemplate.
    private static final List<String> LEGACY_AGENT_SUBMODE_KEYS = Arrays.asList("plan", "fast", "agent.plan", "agent.fast");

    /**
     * Parsed YAML per file path, keyed on the file's identity so an edit — by this
     * process or any other — invalidates it. Only the parse is cached; reading and
     * parsing config.yaml costs ~11 ms while everything downstream of it (env
     * resolution, normalization) costs ~0.3 ms, and {@code getConfig} sits on
     * every request path. Deliberately not caching past the parse keeps env var
     * changes taking effect immediately, so this needs no explicit invalidation hook.
     *
     * <p>Maps {@code path string → long[]{mtime_ns, size} → parsed Map}.
     */
    private static final ConcurrentHashMap<String, ParseCacheEntry> YAML_PARSE_CACHE = new ConcurrentHashMap<>();

    private record ParseCacheEntry(long mtimeNs, long size, Map<String, Object> data) {
        boolean matches(long otherMtime, long otherSize) {
            return mtimeNs == otherMtime && size == otherSize;
        }
    }

    /**
     * Process-local reentrancy guard for {@link #updateConfig}. Like Python's
     * {@code threading.Lock}, a reentrant call from the same thread would deadlock
     * because the cross-process {@link FileLock} is not reentrant; mutators must
     * not invoke any function that re-enters {@link #updateConfig}.
     */
    private static final Object CONFIG_WRITE_LOCK = new Object();

    // ---------- env-var substitution ----------

    /**
     * Recursively resolve {@code ${VAR:-default}} substitutions in any value.
     *
     * @param value string / map / list / other
     * @return resolved value
     */
    @SuppressWarnings("unchecked")
    public static Object resolveEnvVars(Object value) {
        if (value instanceof String s) {
            return resolveEnvVarsString(s);
        }
        if (value instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                out.put(String.valueOf(e.getKey()), resolveEnvVars(e.getValue()));
            }
            return out;
        }
        if (value instanceof List<?> l) {
            List<Object> out = new ArrayList<>(l.size());
            for (Object item : l) {
                out.add(resolveEnvVars(item));
            }
            return out;
        }
        return value;
    }

    private static String resolveEnvVarsString(String value) {
        Matcher m = ENV_PATTERN.matcher(value);
        if (!m.find()) {
            return value;
        }
        StringBuffer sb = new StringBuffer();
        m.reset();
        while (m.find()) {
            String varName = m.group(1);
            String def = m.group(2);
            String current = System.getenv(varName);
            boolean needDecrypt = current != null && !current.isEmpty()
                    && (varName.toLowerCase().contains("api_key") || varName.toLowerCase().contains("token"));
            if (needDecrypt && CryptoProviders.getCryptoProvider() != null) {
                try {
                    current = CryptoProviders.getCryptoProvider().decrypt(current);
                } catch (Exception ignored) {
                    // best-effort decrypt; fall through with raw value
                }
            }
            String replacement;
            if (def != null) {
                replacement = (current == null || current.isEmpty()) ? def : current;
            } else {
                replacement = current != null ? current : "";
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    // ---------- normalize ----------

    @SuppressWarnings("unchecked")
    private static void normalizeConfig(Map<String, Object> config) {
        if (config == null) {
            return;
        }
        Object modelsObj = config.get("models");
        if (modelsObj instanceof Map<?, ?> models) {
            for (Object entryVal : models.values()) {
                if (entryVal instanceof Map<?, ?> entry) {
                    Object mccObj = entry.get("model_client_config");
                    if (mccObj instanceof Map<?, ?> mcc && mcc.containsKey("custom_headers")) {
                        ((Map<String, Object>) mcc).put("custom_headers",
                                parseCustomHeaders(mcc.get("custom_headers")));
                    }
                }
            }
        }
        Object reactObj = config.get("react");
        if (reactObj instanceof Map<?, ?> react) {
            Object mccObj = react.get("model_client_config");
            if (mccObj instanceof Map<?, ?> mcc && mcc.containsKey("custom_headers")) {
                ((Map<String, Object>) mcc).put("custom_headers",
                        parseCustomHeaders(mcc.get("custom_headers")));
            }
        }
        Object kvSectionObj = config.get("kv_cache_affinity_config");
        if (kvSectionObj instanceof Map<?, ?> kvSection
                && Boolean.TRUE.equals(kvSection.get("enable_kv_cache_affinity"))
                && Boolean.TRUE.equals(kvSection.get("enable_kv_cache_release"))) {
            // Conflict normalization only: the two features cannot both be
            // active. Provider capability is per-model at request time.
            ((Map<String, Object>) kvSection).put("enable_kv_cache_affinity", false);
        }
        // send_file default: when web/feishu/xiaoyi top-level send_file_allowed
        // is missing, default to true.
        Object channelsObj = config.get("channels");
        Map<String, Object> channels = channelsObj instanceof Map<?, ?> m
                ? (Map<String, Object>) (Map<String, ?>) m
                : new LinkedHashMap<>();
        for (String ch : new String[]{"web", "feishu", "xiaoyi"}) {
            Object chConfObj = channels.get(ch);
            Map<String, Object> chConf;
            if (chConfObj instanceof Map<?, ?> chm) {
                chConf = (Map<String, Object>) (Map<String, ?>) chm;
            } else {
                chConf = new LinkedHashMap<>();
                channels.put(ch, chConf);
            }
            if (chConf.get("send_file_allowed") == null) {
                chConf.put("send_file_allowed", true);
            }
        }
        if (!(channelsObj instanceof Map)) {
            config.put("channels", channels);
        }
    }

    // ---------- parse cache / atomic write infrastructure ----------

    /**
     * Return the identity a cached parse of this file is keyed on.
     *
     * @param filepath YAML file to stamp
     * @return {@code long[]{mtime_ns, size}}, or {@code null} when the file cannot be stat'd
     */
    private static long[] yamlFileStamp(Path filepath) {
        try {
            java.nio.file.attribute.BasicFileAttributes attrs =
                    Files.readAttributes(filepath, java.nio.file.attribute.BasicFileAttributes.class);
            return new long[]{attrs.lastModifiedTime().toMillis() * 1_000_000, attrs.size()};
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Read YAML with retry on parse error (handles cross-process write races).
     * Parse result is cached per file identity (mtime + size); callers mutate the
     * returned map in place ({@link #normalizeConfig} does), so both cache hits
     * and writes deep-copy the data so each caller gets an independent copy.
     *
     * @param filepath    YAML file to read
     * @param maxAttempts max parse attempts on YAML error
     * @return parsed map; empty map when file is empty
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> readWithRetry(Path filepath, int maxAttempts) {
        long[] stamp = yamlFileStamp(filepath);
        String cacheKey = filepath.toString();
        if (stamp != null) {
            ParseCacheEntry cached = YAML_PARSE_CACHE.get(cacheKey);
            if (cached != null && cached.matches(stamp[0], stamp[1])) {
                return (Map<String, Object>) deepCopy(cached.data());
            }
        }

        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            try (InputStream in = openConfigStream(filepath)) {
                Yaml yaml = newYaml();
                Object loaded = yaml.load(in);
                Map<String, Object> parsed = loaded instanceof Map<?, ?>
                        ? new LinkedHashMap<>((Map<String, Object>) (Map<String, ?>) loaded)
                        : new LinkedHashMap<>();
                if (stamp != null) {
                    YAML_PARSE_CACHE.put(cacheKey, new ParseCacheEntry(
                            stamp[0], stamp[1], (Map<String, Object>) deepCopy(parsed)));
                }
                return parsed;
            } catch (org.yaml.snakeyaml.error.YAMLException yamlEx) {
                if (attempt < maxAttempts - 1) {
                    try {
                        Thread.sleep(50L * (attempt + 1));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new SwarmException("Interrupted while retrying YAML parse " + filepath, ie);
                    }
                    continue;
                }
                throw new SwarmException("Failed to parse YAML " + filepath, yamlEx);
            } catch (IOException e) {
                throw new SwarmException("Failed to read " + filepath, e);
            }
        }
        return new LinkedHashMap<>();
    }

    private static Map<String, Object> readWithRetry(Path filepath) {
        return readWithRetry(filepath, 3);
    }

    /**
     * Open the config stream: prefer the workspace file (Mode A), fall back to the classpath
     * {@code /config.yaml} template (Mode B, mirroring Python's pre-init package-resource read).
     *
     * @param cf the resolved workspace config path (may not yet exist)
     * @return an open InputStream; never null (throws if neither source is available)
     * @throws IOException if both sources fail
     */
    private static InputStream openConfigStream(Path cf) throws IOException {
        if (Files.isRegularFile(cf)) {
            return Files.newInputStream(cf);
        }
        // Mode B: workspace not initialized — read the bundled template from the classpath.
        InputStream cp = Config.class.getResourceAsStream("/config.yaml");
        if (cp != null) {
            return cp;
        }
        throw new IOException("config not found at " + cf + " and no /config.yaml on classpath");
    }

    /**
     * Atomically replace {@code dst} with {@code src} via {@link Files#move},
     * retrying on Windows when the destination is locked by another process.
     *
     * @param src         temporary file holding the new content
     * @param dst         destination file
     * @param maxAttempts total attempts (including the first), minimum 1
     */
    private static void atomicReplace(Path src, Path dst, int maxAttempts) {
        int attempts = Math.max(1, maxAttempts);
        for (int attempt = 0; attempt < attempts; attempt++) {
            try {
                Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                return;
            } catch (IOException e) {
                if (attempt == attempts - 1) {
                    throw new SwarmException("Failed to atomic-replace " + dst, e);
                }
                try {
                    Thread.sleep(2L * (attempt + 1));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new SwarmException("Interrupted during atomic replace retry", ie);
                }
            }
        }
    }

    /** Lock file path follows the current config path (mirrors {@code _config_lock_path}). */
    private static Path configLockPath(Path configPath) {
        return configPath.resolveSibling(configPath.getFileName().toString().replaceFirst("\\.ya?ml$", "") + ".lock");
    }

    /**
     * Cross-process mutex read-modify-write of config.yaml.
     *
     * <p>{@link FileLock} prevents cross-process concurrency (AgentServer + Gateway
     * writing simultaneously); {@link #CONFIG_WRITE_LOCK} prevents same-process
     * multi-threading. The entire load → mutate → dump is an atomic critical section.
     *
     * <p><b>Warning:</b> both lock layers are non-reentrant. The {@code mutator}
     * must not call any function that re-enters {@link #updateConfig}
     * ({@link #ensureDefaultsListInConfig}, {@link #updateDefaultModelsInConfig},
     * etc.) or the same-process lock will deadlock. To read display data after a
     * write, issue a separate call after {@code updateConfig} returns (the lock is
     * released by then, so it is safe).
     *
     * @param mutator receives the loaded YAML map and returns the new map
     * @return the new data map
     */
    public static Map<String, Object> updateConfig(Function<Map<String, Object>, Map<String, Object>> mutator) {
        return updateConfig(mutator, 10.0);
    }

    /**
     * Cross-process mutex read-modify-write with explicit lock timeout (seconds).
     */
    public static Map<String, Object> updateConfig(Function<Map<String, Object>, Map<String, Object>> mutator, double lockTimeoutSeconds) {
        Path cf = Paths.getConfigFile();
        Path lockPath = configLockPath(cf);
        synchronized (CONFIG_WRITE_LOCK) {
            try {
                Files.createDirectories(lockPath.getParent());
            } catch (IOException e) {
                throw new SwarmException("Failed to create config dir for lock " + lockPath, e);
            }
            long deadline = System.currentTimeMillis() + (long) (lockTimeoutSeconds * 1000);
            while (true) {
                try (FileChannel ch = FileChannel.open(lockPath,
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                        StandardOpenOption.READ)) {
                    FileLock lock = null;
                    try {
                        // Try non-blocking; fall back to blocking with remaining timeout.
                        lock = ch.tryLock();
                        if (lock == null) {
                            long remaining = deadline - System.currentTimeMillis();
                            if (remaining <= 0) {
                                throw new SwarmException("Could not acquire config lock " + lockPath + " within " + lockTimeoutSeconds + "s");
                            }
                            lock = ch.lock();
                        }
                        Map<String, Object> data = loadYamlRoundTrip(cf);
                        if (data == null) {
                            data = new LinkedHashMap<>();
                        }
                        Map<String, Object> newData = mutator.apply(data);
                        if (newData == null) {
                            return data;
                        }
                        dumpYamlRoundTrip(cf, newData);
                        return newData;
                    } finally {
                        if (lock != null && lock.isValid()) {
                            try {
                                lock.release();
                            } catch (IOException ignored) {
                                // best-effort release
                            }
                        }
                    }
                } catch (IOException e) {
                    if (System.currentTimeMillis() >= deadline) {
                        throw new SwarmException("Failed to acquire config lock " + lockPath, e);
                    }
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new SwarmException("Interrupted while waiting for config lock", ie);
                    }
                }
            }
        }
    }

    /** Functional interface mirroring a Python mutator closure. */
    @FunctionalInterface
    public interface ConfigMutator {
        Map<String, Object> mutate(Map<String, Object> data);
    }

    // ---------- load / dump ----------

    /** Load the resolved config file with env substitution and normalization applied. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> getConfig() {
        Path cf = Paths.getConfigFile();
        Map<String, Object> configBase = readWithRetry(cf);
        configBase = (Map<String, Object>) resolveEnvVars(configBase);
        normalizeConfig(configBase);
        return configBase;
    }

    /** Read raw config without env substitution (for partial updates). */
    public static Map<String, Object> getConfigRaw() {
        Path cf = Paths.getConfigFile();
        return readWithRetry(cf);
    }

    /** Validate the persisted KVC invariant after a config write. */
    public static AffinityValidationResult validatePersistedKvCacheAffinity() {
        Map<String, Object> raw = getConfigRaw();
        @SuppressWarnings("unchecked")
        Map<String, Object> resolved = (Map<String, Object>) resolveEnvVars(raw);
        return KvCacheAffinityConfig.validateAffinityInvariant(resolved);
    }

    /** Return the effective default provider (mirrors {@code get_default_model_provider}). */
    public static String getDefaultModelProvider(Map<String, Object> config) {
        return KvCacheAffinityConfig.getDefaultModelProvider(config);
    }

    /** Write config back to the resolved file (preserves key order, atomic write). */
    public static void setConfig(Map<String, Object> config) {
        Path cf = Paths.getConfigFile();
        dumpYamlRoundTrip(cf, config);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadYamlRoundTrip(Path configPath) {
        if (!Files.exists(configPath)) {
            return new LinkedHashMap<>();
        }
        return readWithRetry(configPath);
    }

    /**
     * Atomic write via temp file + {@link #atomicReplace} (mirrors
     * {@code _dump_yaml_round_trip} in Python).
     */
    private static void dumpYamlRoundTrip(Path configPath, Map<String, Object> data) {
        Path tmp = configPath.resolveSibling(
                configPath.getFileName().toString().replaceFirst("\\.ya?ml$", "")
                        + "." + UUID.randomUUID().toString().replace("-", "") + ".yaml.tmp");
        try (Writer w = Files.newBufferedWriter(tmp)) {
            newYaml().dump(data, w);
            atomicReplace(tmp, configPath, 10);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // best-effort cleanup
            }
            throw new SwarmException("Failed to dump " + configPath, e);
        } catch (RuntimeException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // best-effort cleanup
            }
            throw e;
        }
    }

    private static Yaml newYaml() {
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setIndent(2);
        // SnakeYAML requires indicator indent < mapping indent; Python's
        // ruamel indent(mapping=2, sequence=4, offset=2) places list dashes
        // at column 2, which SnakeYAML approximates with indicator indent 0
        // (dashes flush-left within the parent block).
        options.setIndicatorIndent(0);
        options.setWidth(4096);
        options.setPrettyFlow(false);
        return new Yaml(options);
    }

    // ---------- heartbeat / channel / browser / updater ----------

    /** Update only the {@code heartbeat} section. */
    public static void updateHeartbeatInConfig(Map<String, Object> payload) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> hb = asMap(data.computeIfAbsent("heartbeat", k -> new LinkedHashMap<>()));
        if (payload.containsKey("every")) hb.put("every", payload.get("every"));
        if (payload.containsKey("target")) hb.put("target", payload.get("target"));
        if (payload.containsKey("active_hours")) hb.put("active_hours", payload.get("active_hours"));
        dumpYamlRoundTrip(cf, data);
    }

    /** Update {@code channels[channelId]} merging keys. */
    public static void updateChannelInConfig(String channelId, Map<String, Object> conf) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> channels = asMap(data.computeIfAbsent("channels", k -> new LinkedHashMap<>()));
        Map<String, Object> section = asMap(channels.computeIfAbsent(channelId, k -> new LinkedHashMap<>()));
        section.putAll(conf);
        dumpYamlRoundTrip(cf, data);
    }

    /**
     * Update {@code channels[channelId][subsectionId]}; if {@code conf} is a
     * {@link Map} it is merged (partial update), otherwise the subsection is
     * replaced wholesale (for lists and other non-dict types).
     */
    @SuppressWarnings("unchecked")
    public static void updateChannelSubsectionInConfig(String channelId, String subsectionId, Object conf) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object channelsObj = data.get("channels");
        Map<String, Object> channels;
        if (channelsObj instanceof Map<?, ?>) {
            channels = castStringMap((Map<?, ?>) channelsObj);
        } else {
            channels = new LinkedHashMap<>();
        }
        Object sectionObj = channels.get(channelId);
        Map<String, Object> section;
        if (sectionObj instanceof Map<?, ?>) {
            section = castStringMap((Map<?, ?>) sectionObj);
        } else {
            section = new LinkedHashMap<>();
        }
        if (conf instanceof Map<?, ?>) {
            // Merge (partial update)
            Object subsectionObj = section.get(subsectionId);
            Map<String, Object> subsection;
            if (subsectionObj instanceof Map<?, ?>) {
                subsection = castStringMap((Map<?, ?>) subsectionObj);
            } else {
                subsection = new LinkedHashMap<>();
            }
            Map<String, Object> confMap = (Map<String, Object>) (Map<String, ?>) conf;
            for (Map.Entry<String, Object> e : confMap.entrySet()) {
                subsection.put(e.getKey(), e.getValue());
            }
            section.put(subsectionId, subsection);
        } else {
            // Wholesale replacement (lists, scalars)
            section.put(subsectionId, conf);
        }
        channels.put(channelId, section);
        data.put("channels", channels);
        dumpYamlRoundTrip(cf, data);
    }

    /** Backward-compatible overload for dict-merge subsection update. */
    public static void updateChannelSubsectionInConfig(String channelId, String subsectionId, Map<String, Object> conf) {
        updateChannelSubsectionInConfig(channelId, subsectionId, (Object) conf);
    }

    /** Update top-level {@code preferred_language}. */
    public static void updatePreferredLanguageInConfig(String lang) {
        String normalized = normalizeLang(lang);
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        data.put("preferred_language", normalized);
        dumpYamlRoundTrip(cf, data);
    }

    /** Write {@code preferred_language} into a specific config.yaml path (for init). */
    public static void setPreferredLanguageInConfigFile(Path configPath, String lang) {
        lang = normalizeLang(lang);
        if (!Files.exists(configPath)) {
            return;
        }
        Map<String, Object> data = loadYamlRoundTrip(configPath);
        data.put("preferred_language", lang);
        dumpYamlRoundTrip(configPath, data);
    }

    /** Update {@code browser} section merging keys. */
    public static void updateBrowserInConfig(Map<String, Object> updates) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> section = asMap(data.computeIfAbsent("browser", k -> new LinkedHashMap<>()));
        section.putAll(updates);
        dumpYamlRoundTrip(cf, data);
    }

    /**
     * Read the {@code react.context_engine_config.enabled} switch (WebUI
     * context-compression toggle). Absent section or key means disabled: the
     * single-agent path installs no compressor and the Team rail keeps its
     * own default-true semantics only when the section states it.
     *
     * @param config resolved config map, {@code null} loads current config
     * @return whether context compression is explicitly enabled
     * @since 0.2.5
     */
    public static boolean isContextCompressionEnabled(Map<String, Object> config) {
        Map<String, Object> effective = config == null ? getConfig() : config;
        Map<String, Object> react = asMap(effective.get("react"));
        Map<String, Object> cec = asMap(react.get("context_engine_config"));
        return Boolean.TRUE.equals(cec.get("enabled"));
    }

    /** Update {@code react.context_engine_config.enabled}. */
    public static void updateContextEngineEnabledInConfig(boolean value) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> react = asMap(data.computeIfAbsent("react", k -> new LinkedHashMap<>()));
        Map<String, Object> cec = asMap(react.computeIfAbsent("context_engine_config", k -> new LinkedHashMap<>()));
        cec.put("enabled", value);
        dumpYamlRoundTrip(cf, data);
    }

    /**
     * Update the application-level {@code kv_cache_affinity_config.enable_kv_cache_affinity}
     * switch and remove the legacy {@code react.kv_cache_affinity_config} copy
     * (mirrors Python {@code update_kv_cache_affinity_enabled_in_config}).
     */
    public static void updateKvCacheAffinityEnabledInConfig(boolean value) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> kvc = asMap(data.computeIfAbsent("kv_cache_affinity_config",
                k -> new LinkedHashMap<>()));
        kvc.put("enable_kv_cache_affinity", value);
        removeLegacyReactKvCacheSection(data);
        dumpYamlRoundTrip(cf, data);
    }

    /**
     * Update {@code kv_cache_affinity_config.enable_kv_cache_release}.
     * When enabling release, affinity is forced {@code false} (mutual exclusion).
     */
    public static void updateKvCacheReleaseEnabledInConfig(boolean value) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> kvc = asMap(data.computeIfAbsent("kv_cache_affinity_config",
                k -> new LinkedHashMap<>()));
        kvc.put("enable_kv_cache_release", value);
        if (value) {
            kvc.put("enable_kv_cache_affinity", false);
        }
        removeLegacyReactKvCacheSection(data);
        dumpYamlRoundTrip(cf, data);
    }

    /** Drop the former ReAct-local KVC section after a canonical write. */
    private static void removeLegacyReactKvCacheSection(Map<String, Object> data) {
        Object reactObj = data.get("react");
        if (reactObj instanceof Map<?, ?> react) {
            ((Map<String, Object>) (Map<?, ?>) react).remove("kv_cache_affinity_config");
        }
    }

    /** Deep-merge a patch into a target dict (mirrors {@code _merge_config_dict}). */
    @SuppressWarnings("unchecked")
    private static void mergeConfigDict(Map<String, Object> target, Map<String, Object> patch) {
        for (Map.Entry<String, Object> e : patch.entrySet()) {
            String key = e.getKey();
            Object value = e.getValue();
            if (value instanceof Map<?, ?>) {
                Object childObj = target.get(key);
                Map<String, Object> child;
                if (childObj instanceof Map<?, ?>) {
                    child = (Map<String, Object>) (Map<String, ?>) childObj;
                } else {
                    child = new LinkedHashMap<>();
                    target.put(key, child);
                }
                mergeConfigDict(child, (Map<String, Object>) (Map<String, ?>) value);
            } else {
                target.put(key, value);
            }
        }
    }

    // ---------- evolution / progressive tool / auto_memory ----------

    /** Return the canonical {@code react.evolution} mapping. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> getEvolutionConfig(Map<String, Object> config) {
        if (config == null) {
            return new LinkedHashMap<>();
        }
        Object reactObj = config.get("react");
        if (!(reactObj instanceof Map<?, ?>)) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> react = (Map<String, Object>) (Map<String, ?>) reactObj;
        Object evolutionObj = react.get("evolution");
        return evolutionObj instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
    }

    /** Return the canonical {@code react.evolution.skill_evolution} switch. */
    public static boolean getSkillEvolutionEnabled(Map<String, Object> config) {
        return Boolean.TRUE.equals(getEvolutionConfig(config).get("skill_evolution"));
    }

    /** Return whether the ProgressiveToolRail is enabled. */
    public static boolean getProgressiveToolEnabled(Map<String, Object> config) {
        if (config == null) {
            return DEFAULT_PROGRESSIVE_TOOL_ENABLED;
        }
        Object value = config.getOrDefault("progressive_tool_enabled", DEFAULT_PROGRESSIVE_TOOL_ENABLED);
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s) {
            String t = s.trim().toLowerCase();
            return "1".equals(t) || "true".equals(t) || "yes".equals(t) || "on".equals(t) || "enabled".equals(t);
        }
        return Boolean.TRUE.equals(value);
    }

    /** Return canonical {@code react.evolution.auto_save} without disk/env reads. */
    public static boolean getEvolutionAutoSaveEnabled(Map<String, Object> config) {
        return Boolean.TRUE.equals(getEvolutionConfig(config).get("auto_save"));
    }

    /** Atomically update the canonical evolution capability switch. */
    public static void updateSkillEvolutionEnabledInConfig(boolean enabled) {
        updateConfig(data -> {
            Object reactObj = data.get("react");
            Map<String, Object> react;
            if (reactObj instanceof Map<?, ?>) {
                react = castStringMap((Map<?, ?>) reactObj);
            } else {
                react = new LinkedHashMap<>();
                data.put("react", react);
            }
            Object evolutionObj = react.get("evolution");
            Map<String, Object> evolution;
            if (evolutionObj instanceof Map<?, ?>) {
                evolution = castStringMap((Map<?, ?>) evolutionObj);
            } else {
                evolution = new LinkedHashMap<>();
                react.put("evolution", evolution);
            }
            evolution.put("skill_evolution", enabled);
            return data;
        });
    }

    /** Set auto-memory enabled status in config. */
    public static void setAutoMemoryEnabled(boolean enabled) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        data.put("auto_memory_enabled", enabled);
        dumpYamlRoundTrip(cf, data);
    }

    // ---------- symphony / skill_retrieval / auto_recap / setup_guide ----------
    // ---------- enable_free_models / proactive_recommendation / a2ui ----------

    /** Update {@code symphony} section (merge). */
    @SuppressWarnings("unchecked")
    public static void updateSymphonyInConfig(Map<String, Object> updates) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object symphonyObj = data.get("symphony");
        Map<String, Object> symphony;
        if (symphonyObj instanceof Map<?, ?>) {
            symphony = castStringMap((Map<?, ?>) symphonyObj);
        } else {
            symphony = new LinkedHashMap<>();
        }
        mergeConfigDict(symphony, updates);
        data.put("symphony", symphony);
        dumpYamlRoundTrip(cf, data);
    }

    /** Update {@code symphony.skill_retrieval} section (merge). */
    @SuppressWarnings("unchecked")
    public static void updateSkillRetrievalInConfig(Map<String, Object> updates) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object symphonyObj = data.get("symphony");
        Map<String, Object> symphony;
        if (symphonyObj instanceof Map<?, ?>) {
            symphony = castStringMap((Map<?, ?>) symphonyObj);
        } else {
            symphony = new LinkedHashMap<>();
        }
        Object sectionObj = symphony.get("skill_retrieval");
        Map<String, Object> section;
        if (sectionObj instanceof Map<?, ?>) {
            section = castStringMap((Map<?, ?>) sectionObj);
        } else {
            section = new LinkedHashMap<>();
        }
        mergeConfigDict(section, updates);
        symphony.put("skill_retrieval", section);
        data.put("symphony", symphony);
        dumpYamlRoundTrip(cf, data);
    }

    /** Update {@code auto_recap.enabled}. */
    public static void updateAutoRecapEnabledInConfig(boolean value) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> autoRecap = asMap(data.computeIfAbsent("auto_recap", k -> new LinkedHashMap<>()));
        autoRecap.put("enabled", value);
        dumpYamlRoundTrip(cf, data);
    }

    /** Atomically update {@code setup_guide.enabled}. */
    public static void updateSetupGuideEnabledInConfig(boolean value) {
        updateConfig(data -> {
            Object sectionObj = data.get("setup_guide");
            Map<String, Object> section;
            if (sectionObj instanceof Map<?, ?>) {
                section = castStringMap((Map<?, ?>) sectionObj);
            } else {
                section = new LinkedHashMap<>();
            }
            section.put("enabled", value);
            data.put("setup_guide", section);
            return data;
        });
    }

    /** Atomically update {@code models.enable_free_models}. */
    public static void updateEnableFreeModelsInConfig(boolean value) {
        updateConfig(data -> {
            Object sectionObj = data.get("models");
            Map<String, Object> section;
            if (sectionObj instanceof Map<?, ?>) {
                section = castStringMap((Map<?, ?>) sectionObj);
            } else {
                section = new LinkedHashMap<>();
            }
            section.put("enable_free_models", value);
            data.put("models", section);
            return data;
        });
    }

    /** Atomically update {@code trajectory_ui.enabled}. */
    public static void updateTrajectoryUiEnabledInConfig(boolean value) {
        updateConfig(data -> {
            Object sectionObj = data.get("trajectory_ui");
            Map<String, Object> section;
            if (sectionObj instanceof Map<?, ?>) {
                section = castStringMap((Map<?, ?>) sectionObj);
            } else {
                section = new LinkedHashMap<>();
            }
            section.put("enabled", value);
            data.put("trajectory_ui", section);
            return data;
        });
    }

    /**
     * Media-generation frontend keys persisted at the config.yaml top level
     * (video-generation and image-generation slots).
     */
    public static final Set<String> MEDIA_GENERATION_CONFIG_KEYS = Set.of(
            "video_gen_provider", "video_gen_protocol", "video_gen_api_base", "video_gen_api_key",
            "video_gen_model", "video_gen_context_window_tokens", "video_gen_enabled",
            "visual_gen_provider", "visual_gen_protocol", "visual_gen_api_base", "visual_gen_api_key",
            "visual_gen_model", "visual_gen_context_window_tokens", "visual_gen_enabled");

    /**
     * Atomically update the media-generation model slots saved from the WebUI
     * settings page.
     *
     * <p>Values land as top-level config.yaml keys. The frontend key
     * {@code <slot>_model} is additionally written as {@code <slot>_model_name}
     * to mirror the {@code VIDEO_GEN_MODEL_NAME} / {@code VISUAL_GEN_MODEL_NAME}
     * environment contract the designer media configuration reads.</p>
     *
     * @param values slot key to value pairs; unknown keys and null values are
     *               ignored
     */
    public static void updateMediaGenerationConfig(Map<String, String> values) {
        if (values == null || values.isEmpty()) {
            return;
        }
        updateConfig(data -> {
            for (Map.Entry<String, String> entry : values.entrySet()) {
                String key = entry.getKey();
                String value = entry.getValue();
                if (!MEDIA_GENERATION_CONFIG_KEYS.contains(key) || value == null) {
                    continue;
                }
                if (key.endsWith("_enabled")) {
                    data.put(key, Boolean.parseBoolean(value));
                } else {
                    data.put(key, value);
                }
                if (key.endsWith("_model")) {
                    data.put(key + "_name", value);
                }
            }
            return data;
        });
    }

    /**
     * Effective value of one media-generation setting: the environment
     * variable wins over the persisted config.yaml top-level key, matching the
     * designer media-configuration precedence.
     *
     * @param key     frontend key from {@link #MEDIA_GENERATION_CONFIG_KEYS}
     * @param envName environment variable name for the key
     * @return effective value, never null
     */
    public static String mediaGenerationSetting(String key, String envName) {
        String envValue = envName == null ? null : System.getenv(envName);
        if (envValue != null && !envValue.isBlank()) {
            return envValue.strip();
        }
        Map<String, Object> raw = getConfigRaw();
        Object value = raw.get(key);
        if (value == null && key.endsWith("_model")) {
            value = raw.get(key + "_name");
        }
        return value == null ? "" : String.valueOf(value).strip();
    }

    /** Update {@code proactive_recommendation} section (merge). */
    @SuppressWarnings("unchecked")
    public static void updateProactiveRecommendationInConfig(Map<String, Object> updates) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object sectionObj = data.get("proactive_recommendation");
        Map<String, Object> section;
        if (sectionObj instanceof Map<?, ?>) {
            section = castStringMap((Map<?, ?>) sectionObj);
        } else {
            section = new LinkedHashMap<>();
        }
        mergeConfigDict(section, updates);
        data.put("proactive_recommendation", section);
        dumpYamlRoundTrip(cf, data);
    }

    /** Update {@code a2ui} section (merge, non-deep). */
    @SuppressWarnings("unchecked")
    public static void updateA2uiInConfig(Map<String, Object> updates) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object sectionObj = data.get("a2ui");
        Map<String, Object> section;
        if (sectionObj instanceof Map<?, ?>) {
            section = castStringMap((Map<?, ?>) sectionObj);
        } else {
            section = new LinkedHashMap<>();
        }
        for (Map.Entry<String, Object> e : updates.entrySet()) {
            section.put(e.getKey(), e.getValue());
        }
        data.put("a2ui", section);
        dumpYamlRoundTrip(cf, data);
    }

    // ---------- swarmflow / external_cli_agents / subagents ----------

    /** Ensure a nested config object exists at the given path; returns the leaf parent. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> ensureConfigObject(Map<String, Object> parent, String key, String path) {
        Object value = parent.get(key);
        if (value == null) {
            value = new LinkedHashMap<>();
            parent.put(key, value);
        }
        if (!(value instanceof Map<?, ?>)) {
            throw new IllegalArgumentException(path + " config must be an object");
        }
        return (Map<String, Object>) (Map<String, ?>) value;
    }

    /** Navigate a dotted path, creating intermediate maps; returns the leaf parent. */
    private static Map<String, Object> navigateToParent(Map<String, Object> data, String[] path) {
        Map<String, Object> current = data;
        List<String> pathSoFar = new ArrayList<>();
        for (String segment : Arrays.copyOf(path, path.length - 1)) {
            pathSoFar.add(segment);
            current = ensureConfigObject(current, segment, String.join(".", pathSoFar));
        }
        return current;
    }

    /** Update {@code modes.team.jiuwen_team.enable_swarmflow}. */
    public static void updateSwarmflowEnabledInConfig(boolean enabled) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> parent = navigateToParent(data, SWARMFLOW_ENABLED_CONFIG_PATH);
        parent.put(SWARMFLOW_ENABLED_CONFIG_PATH[SWARMFLOW_ENABLED_CONFIG_PATH.length - 1], enabled);
        dumpYamlRoundTrip(cf, data);
    }

    /** Update {@code modes.team.jiuwen_team.swarmflow_budget} (empty/"none" removes it). */
    public static void updateSwarmflowBudgetInConfig(String budget) {
        boolean clearBudget = budget == null || budget.isEmpty()
                || "none".equalsIgnoreCase(budget.trim())
                || "null".equalsIgnoreCase(budget.trim());
        Path cf = Paths.getConfigFile();
        if (clearBudget) {
            Map<String, Object> data = loadYamlRoundTrip(cf);
            Object current = data;
            for (String segment : Arrays.copyOf(SWARMFLOW_BUDGET_CONFIG_PATH, SWARMFLOW_BUDGET_CONFIG_PATH.length - 1)) {
                if (!(current instanceof Map<?, ?>) || !((Map<?, ?>) current).containsKey(segment)) {
                    return; // path doesn't exist, nothing to clear
                }
                current = ((Map<?, ?>) current).get(segment);
            }
            if (current instanceof Map<?, ?> m) {
                ((Map<Object, Object>) m).remove(SWARMFLOW_BUDGET_CONFIG_PATH[SWARMFLOW_BUDGET_CONFIG_PATH.length - 1]);
            }
            dumpYamlRoundTrip(cf, data);
            return;
        }
        int value;
        try {
            value = Integer.parseInt(budget.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("swarmflow_budget must be a positive integer, got " + budget);
        }
        if (value <= 0) {
            throw new IllegalArgumentException("swarmflow_budget must be a positive integer, got " + value);
        }
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> parent = navigateToParent(data, SWARMFLOW_BUDGET_CONFIG_PATH);
        parent.put(SWARMFLOW_BUDGET_CONFIG_PATH[SWARMFLOW_BUDGET_CONFIG_PATH.length - 1], value);
        dumpYamlRoundTrip(cf, data);
    }

    /**
     * Normalize a raw external CLI agents value into a list of
     * {@code {cli_agent: "..."}} maps; dedupes and validates against
     * {@link #ALLOWED_EXTERNAL_CLI_AGENTS}.
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, String>> normalizeExternalCliAgents(Object value, String fieldName) {
        if (value == null || "".equals(value)) {
            return new ArrayList<>();
        }
        if (!(value instanceof List<?>)) {
            throw new IllegalArgumentException(fieldName + " must be an array");
        }
        List<Map<String, String>> normalized = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int index = 0;
        for (Object item : (List<?>) value) {
            String cliAgent;
            if (item instanceof String s) {
                cliAgent = s.trim();
            } else if (item instanceof Map<?, ?> m) {
                Object cliAgentObj = m.get("cli_agent");
                cliAgent = cliAgentObj == null ? "" : String.valueOf(cliAgentObj).trim();
            } else {
                throw new IllegalArgumentException(fieldName + "[" + index + "] must be an object or string");
            }
            if (cliAgent.isEmpty()) {
                index++;
                continue;
            }
            if (!ALLOWED_EXTERNAL_CLI_AGENTS.contains(cliAgent)) {
                List<String> sorted = new ArrayList<>(ALLOWED_EXTERNAL_CLI_AGENTS);
                Collections.sort(sorted);
                throw new IllegalArgumentException(fieldName + "[" + index + "].cli_agent must be one of: " + String.join(", ", sorted));
            }
            if (seen.contains(cliAgent)) {
                index++;
                continue;
            }
            seen.add(cliAgent);
            Map<String, String> normalizedItem = new LinkedHashMap<>();
            normalizedItem.put("cli_agent", cliAgent);
            if (item instanceof Map<?, ?> im) {
                Object cliPathObj = im.get("cli_path");
                String cliPath = cliPathObj == null ? "" : String.valueOf(cliPathObj).trim();
                Object codexBinObj = im.get("codex_bin");
                String legacyCodexBin = codexBinObj == null ? "" : String.valueOf(codexBinObj).trim();
                if (!cliPath.isEmpty()) {
                    normalizedItem.put("cli_path", cliPath);
                } else if ("codex".equals(cliAgent) && !legacyCodexBin.isEmpty()) {
                    normalizedItem.put("cli_path", legacyCodexBin);
                }
            }
            normalized.add(normalizedItem);
            index++;
        }
        return normalized;
    }

    /** Update external CLI agent switches for the default team. */
    @SuppressWarnings("unchecked")
    public static void updateExternalCliAgentsInConfig(List<Object> agents, String publishUrl) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> parent = navigateToParent(data, EXTERNAL_CLI_AGENTS_CONFIG_PATH);

        List<Map<String, String>> normalizedAgents = normalizeExternalCliAgents(agents, "external_cli_agents");
        if (!normalizedAgents.isEmpty()) {
            parent.put(EXTERNAL_CLI_AGENTS_CONFIG_PATH[EXTERNAL_CLI_AGENTS_CONFIG_PATH.length - 1], normalizedAgents);
        } else {
            parent.remove(EXTERNAL_CLI_AGENTS_CONFIG_PATH[EXTERNAL_CLI_AGENTS_CONFIG_PATH.length - 1]);
        }

        boolean hasCodex = normalizedAgents.stream().anyMatch(item -> "codex".equals(item.get("cli_agent")));
        String transportKey = EXTERNAL_TRANSPORT_CONFIG_PATH[EXTERNAL_TRANSPORT_CONFIG_PATH.length - 1];
        if (hasCodex) {
            Object extTransportObj = parent.get(transportKey);
            Map<String, Object> extTransport;
            if (extTransportObj instanceof Map<?, ?>) {
                extTransport = castStringMap((Map<?, ?>) extTransportObj);
            } else {
                extTransport = new LinkedHashMap<>();
            }
            String transportType = extTransport.get("type") == null
                    ? "" : String.valueOf(extTransport.get("type")).trim();
            Object paramsObj = extTransport.get("params");
            Map<String, Object> params = paramsObj instanceof Map<?, ?> p ? castStringMap(p) : new LinkedHashMap<>();
            if (!transportType.isEmpty() && !"hybrid".equals(transportType)) {
                throw new IllegalArgumentException("external_cli_agents includes codex but external_transport.type must be hybrid");
            }
            if (!params.containsKey("external_publish_url") || params.get("external_publish_url") == null
                    || String.valueOf(params.get("external_publish_url")).isEmpty()) {
                String url = publishUrl == null ? "" : publishUrl.trim();
                if (url.isEmpty()) {
                    throw new IllegalArgumentException("external_cli_agents includes codex but external_cli_publish_url is empty");
                }
                params.put("external_publish_url", url);
            }
            extTransport.put("type", "hybrid");
            extTransport.put("params", params);
            parent.put(transportKey, extTransport);
        } else {
            parent.remove(transportKey);
        }
        dumpYamlRoundTrip(cf, data);
    }

    /** Upsert a subagent in {@code react.subagents.<name>}. */
    @SuppressWarnings("unchecked")
    public static void upsertSubagentInConfig(String name, boolean enabled) {
        String target = name == null ? "" : name.trim();
        if (target.isEmpty()) {
            throw new IllegalArgumentException("subagent name is required");
        }
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object reactObj = data.get("react");
        Map<String, Object> react;
        if (reactObj instanceof Map<?, ?>) {
            react = castStringMap((Map<?, ?>) reactObj);
        } else {
            react = new LinkedHashMap<>();
            data.put("react", react);
        }
        Object subagentsObj = react.get("subagents");
        Map<String, Object> subagents;
        if (subagentsObj instanceof Map<?, ?>) {
            subagents = castStringMap((Map<?, ?>) subagentsObj);
        } else {
            subagents = new LinkedHashMap<>();
            react.put("subagents", subagents);
        }
        Object entryObj = subagents.get(target);
        Map<String, Object> entry;
        if (entryObj instanceof Map<?, ?>) {
            entry = castStringMap((Map<?, ?>) entryObj);
        } else {
            entry = new LinkedHashMap<>();
        }
        entry.put("enabled", enabled);
        subagents.put(target, entry);
        react.put("subagents", subagents);
        data.put("react", react);
        dumpYamlRoundTrip(cf, data);
    }

    /** Remove a subagent from {@code react.subagents.<name>}; returns {@code true} if found. */
    @SuppressWarnings("unchecked")
    public static boolean removeSubagentFromConfig(String name) {
        String target = name == null ? "" : name.trim();
        if (target.isEmpty()) {
            throw new IllegalArgumentException("subagent name is required");
        }
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object reactObj = data.get("react");
        if (!(reactObj instanceof Map<?, ?>)) {
            return false;
        }
        Map<String, Object> react = castStringMap((Map<?, ?>) reactObj);
        Object subagentsObj = react.get("subagents");
        if (!(subagentsObj instanceof Map<?, ?>)) {
            return false;
        }
        Map<String, Object> subagents = castStringMap((Map<?, ?>) subagentsObj);
        if (!subagents.containsKey(target)) {
            return false;
        }
        subagents.remove(target);
        react.put("subagents", subagents);
        data.put("react", react);
        dumpYamlRoundTrip(cf, data);
        return true;
    }

    // ---------- channel app / xiaoyi runtime ----------

    /** Convert a string value to a plain YAML scalar (no-op in Java; mirrors {@code _as_plain_yaml_str}). */
    private static Object asPlainYamlStr(Object value) {
        return value;
    }

    /**
     * Update {@code channels.xiaoyi} runtime identity, syncing {@code push_id}
     * to the matching {@code apps[]} entry when present.
     */
    @SuppressWarnings("unchecked")
    public static void updateXiaoyiRuntimeInConfig(Map<String, Object> conf, String apiId, String agentId) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object channelsObj = data.get("channels");
        Map<String, Object> channels;
        if (channelsObj instanceof Map<?, ?>) {
            channels = castStringMap((Map<?, ?>) channelsObj);
        } else {
            channels = new LinkedHashMap<>();
        }
        Object sectionObj = channels.get("xiaoyi");
        Map<String, Object> section;
        if (sectionObj instanceof Map<?, ?>) {
            section = castStringMap((Map<?, ?>) sectionObj);
        } else {
            section = new LinkedHashMap<>();
        }
        for (Map.Entry<String, Object> e : conf.entrySet()) {
            section.put(e.getKey(), asPlainYamlStr(e.getValue()));
        }
        channels.put("xiaoyi", section);
        data.put("channels", channels);

        Object pushIdObj = conf.get("push_id");
        if (pushIdObj != null) {
            String plainPushId = String.valueOf(pushIdObj);
            Object appsObj = section.get("apps");
            if (appsObj instanceof List<?> apps && !apps.isEmpty()) {
                Map<String, Object> target = null;
                String apiIdStr = apiId == null ? "" : apiId.trim();
                String agentIdStr = agentId == null ? "" : agentId.trim();
                if (!apiIdStr.isEmpty()) {
                    for (Object app : apps) {
                        if (app instanceof Map<?, ?> am) {
                            Object appIdVal = am.get("api_id");
                            String appIdStr = appIdVal == null ? "" : String.valueOf(appIdVal).trim();
                            if (appIdStr.equals(apiIdStr)) {
                                target = castStringMap(am);
                                break;
                            }
                        }
                    }
                }
                if (target == null && !agentIdStr.isEmpty()) {
                    for (Object app : apps) {
                        if (app instanceof Map<?, ?> am) {
                            Object agentIdVal = am.get("agent_id");
                            String agIdStr = agentIdVal == null ? "" : String.valueOf(agentIdVal).trim();
                            if (agIdStr.equals(agentIdStr)) {
                                target = castStringMap(am);
                                break;
                            }
                        }
                    }
                }
                if (target == null) {
                    for (Object app : apps) {
                        if (app instanceof Map<?, ?> am && Boolean.TRUE.equals(am.get("is_default"))) {
                            target = castStringMap(am);
                            break;
                        }
                    }
                }
                if (target == null && apps.size() == 1 && apps.get(0) instanceof Map<?, ?>) {
                    target = castStringMap((Map<?, ?>) apps.get(0));
                }
                if (target != null) {
                    target.put("push_id", asPlainYamlStr(plainPushId));
                }
            }
        }
        dumpYamlRoundTrip(cf, data);
    }

    /**
     * Replace {@code channels[channelId][subsectionId]} and clean up old fields
     * not in {@code keepKeys} in one IO.
     */
    @SuppressWarnings("unchecked")
    public static void replaceChannelSubsectionWithCleanup(String channelId, String subsectionId, Object conf, Set<String> keepKeys) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object channelsObj = data.get("channels");
        Map<String, Object> channels;
        if (channelsObj instanceof Map<?, ?>) {
            channels = castStringMap((Map<?, ?>) channelsObj);
        } else {
            channels = new LinkedHashMap<>();
        }
        Object sectionObj = channels.get(channelId);
        Map<String, Object> section;
        if (sectionObj instanceof Map<?, ?>) {
            section = castStringMap((Map<?, ?>) sectionObj);
        } else {
            section = new LinkedHashMap<>();
        }
        section.put(subsectionId, conf);
        section.keySet().removeIf(k -> !keepKeys.contains(k));
        channels.put(channelId, section);
        data.put("channels", channels);
        dumpYamlRoundTrip(cf, data);
    }

    /**
     * Update a field in a specific app entry in {@code channels[channelId].apps}.
     *
     * @return {@code true} if a matching app was found and updated
     */
    @SuppressWarnings("unchecked")
    public static boolean updateChannelAppField(String channelId, String appIdentifier, Map<String, Object> fieldValues, String appIdKey) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object appsObj = data.get("channels");
        Map<String, Object> channels = appsObj instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
        Object chObj = channels.get(channelId);
        Map<String, Object> channel = chObj instanceof Map<?, ?> m2 ? castStringMap(m2) : new LinkedHashMap<>();
        Object appsListObj = channel.get("apps");
        if (!(appsListObj instanceof List<?> apps)) {
            return false;
        }
        for (Object appObj : apps) {
            if (!(appObj instanceof Map<?, ?>)) {
                continue;
            }
            Map<String, Object> app = castStringMap((Map<?, ?>) appObj);
            if (app.get(appIdKey) != null && app.get(appIdKey).equals(appIdentifier)) {
                app.putAll(fieldValues);
                dumpYamlRoundTrip(cf, data);
                return true;
            }
        }
        return false;
    }

    /** Update {@code permissions.enabled}. */
    public static void updatePermissionsEnabledInConfig(boolean value) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> perm = asMap(data.computeIfAbsent("permissions", k -> new LinkedHashMap<>()));
        perm.put("enabled", value);
        dumpYamlRoundTrip(cf, data);
    }

    /** Update {@code updater} section merging keys. */
    public static void updateUpdaterInConfig(Map<String, Object> updates) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> section = asMap(data.computeIfAbsent("updater", k -> new LinkedHashMap<>()));
        section.putAll(updates);
        dumpYamlRoundTrip(cf, data);
    }

    // ---------- memory modes ----------

    /** Update {@code modes.claw.<mode>.memory.enabled}. */
    public static void updateMemoryEnabledInConfig(String mode, boolean value) {
        updateMemoryInModesConfig(mode, "enabled", value);
    }

    /** Update {@code modes.claw.<mode>.memory.is_proactive}. */
    public static void updateProactiveMemoryInConfig(String mode, boolean value) {
        updateMemoryInModesConfig(mode, "is_proactive", value);
    }

    private static void updateMemoryInModesConfig(String mode, String item, boolean value) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> modes = asMap(data.computeIfAbsent("modes", k -> new LinkedHashMap<>()));
        Map<String, Object> claw = asMap(modes.computeIfAbsent("claw", k -> new LinkedHashMap<>()));
        Map<String, Object> modeSection = asMap(claw.computeIfAbsent(mode, k -> new LinkedHashMap<>()));
        Map<String, Object> mem = asMap(modeSection.computeIfAbsent("memory", k -> new LinkedHashMap<>()));
        mem.put(item, value);
        dumpYamlRoundTrip(cf, data);
    }

    // ---------- permissions owner scopes ----------

    /** Read {@code permissions.owner_scopes} and {@code deny_guidance_message}. */
    public static Map<String, Object> getPermissionsOwnerScopes() {
        Map<String, Object> cfg = getConfig();
        Map<String, Object> perm = asMap(cfg.get("permissions"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("owner_scopes", perm.getOrDefault("owner_scopes", new LinkedHashMap<>()));
        out.put("deny_guidance_message", perm.getOrDefault("deny_guidance_message", ""));
        return out;
    }

    /** Update {@code permissions.owner_scopes} (and optional deny message). */
    public static void updatePermissionsOwnerScopesInConfig(Map<String, Object> ownerScopes, String denyGuidanceMessage) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> perm = asMap(data.computeIfAbsent("permissions", k -> new LinkedHashMap<>()));
        perm.put("owner_scopes", ownerScopes);
        if (denyGuidanceMessage != null) {
            perm.put("deny_guidance_message", denyGuidanceMessage);
        }
        dumpYamlRoundTrip(cf, data);
    }

    /** Read {@code permissions.deny_guidance_message}. */
    public static String getPermissionsDenyGuidance() {
        Map<String, Object> cfg = getConfig();
        Map<String, Object> perm = asMap(cfg.get("permissions"));
        return String.valueOf(perm.getOrDefault("deny_guidance_message", ""));
    }

    /** Update {@code permissions.deny_guidance_message}. */
    public static void updatePermissionsDenyGuidanceInConfig(String msg) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> perm = asMap(data.computeIfAbsent("permissions", k -> new LinkedHashMap<>()));
        perm.put("deny_guidance_message", msg);
        dumpYamlRoundTrip(cf, data);
    }

    // ---------- permissions tools ----------

    /** Return {@code permissions.tools} (raw structure, possibly legacy dict). */
    public static Map<String, Object> getPermissionsTools() {
        Map<String, Object> cfg = getConfig();
        Map<String, Object> perm = asMap(cfg.get("permissions"));
        Object tools = perm.get("tools");
        Map<String, Object> out = new LinkedHashMap<>();
        if (tools instanceof Map<?, ?> m) {
            out.put("tools", new LinkedHashMap<>(castStringMap(m)));
        } else {
            out.put("tools", new LinkedHashMap<>());
        }
        return out;
    }

    /** Replace the entire {@code permissions.tools} table. */
    public static void replacePermissionsToolsInConfig(Object tools) {
        Map<String, String> normalized = validateToolsMap(tools);
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> perm = asMap(data.computeIfAbsent("permissions", k -> new LinkedHashMap<>()));
        perm.put("tools", normalized);
        dumpYamlRoundTrip(cf, data);
    }

    /** Merge a single tool level into {@code permissions.tools}; returns the full updated map. */
    public static Map<String, Object> updatePermissionsToolInConfig(String toolName, Object level) {
        String name = String.valueOf(toolName).trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("tool name must be non-empty");
        }
        Map<String, String> piece = validateToolsMap(newLinkedHashMap(name, level));
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> perm = asMap(data.computeIfAbsent("permissions", k -> new LinkedHashMap<>()));
        Map<String, Object> existing = perm.get("tools") instanceof Map<?, ?> m
                ? new LinkedHashMap<>(castStringMap(m))
                : new LinkedHashMap<>();
        existing.put(name, piece.get(name));
        perm.put("tools", existing);
        dumpYamlRoundTrip(cf, data);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tools", existing);
        return out;
    }

    /** Remove a tool key; returns {@code true} if it existed. */
    public static boolean deletePermissionsToolInConfig(String toolName) {
        String name = String.valueOf(toolName).trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("tool name must be non-empty");
        }
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object permObj = data.get("permissions");
        if (!(permObj instanceof Map<?, ?>)) {
            return false;
        }
        Map<String, Object> perm = asMap(permObj);
        Object toolsObj = perm.get("tools");
        if (!(toolsObj instanceof Map<?, ?>)) {
            return false;
        }
        Map<String, Object> tools = new LinkedHashMap<>(castStringMap((Map<?, ?>) toolsObj));
        String keyToDrop = null;
        for (String k : tools.keySet()) {
            if (k.trim().equals(name)) {
                keyToDrop = k;
                break;
            }
        }
        if (keyToDrop == null) {
            return false;
        }
        tools.remove(keyToDrop);
        perm.put("tools", tools);
        dumpYamlRoundTrip(cf, data);
        return true;
    }

    private static Map<String, String> validateToolsMap(Object tools) {
        if (!(tools instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("tools must be an object");
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : ((Map<?, ?>) tools).entrySet()) {
            String name = String.valueOf(e.getKey()).trim();
            if (name.isEmpty()) {
                throw new IllegalArgumentException("tool name must be non-empty");
            }
            Object v = e.getValue();
            String level;
            if (v instanceof Map<?, ?> vm && vm.get("*") instanceof String) {
                level = String.valueOf(vm.get("*")).trim().toLowerCase();
            } else if (v instanceof String s) {
                level = s.trim().toLowerCase();
            } else {
                throw new IllegalArgumentException("tools[" + name + "]: value must be allow|ask|deny or object {'*': level}");
            }
            if (!VALID_PERM_LEVEL.contains(level)) {
                throw new IllegalArgumentException("tools[" + name + "]: invalid level " + level);
            }
            out.put(name, level);
        }
        return out;
    }

    // ---------- permissions rules ----------

    /** Return {@code permissions.rules} list (dict entries only). */
    public static Map<String, Object> getPermissionsRules() {
        Map<String, Object> cfg = getConfig();
        Map<String, Object> perm = asMap(cfg.get("permissions"));
        List<Object> out = new ArrayList<>();
        Object rules = perm.get("rules");
        if (rules instanceof List<?> list) {
            for (Object r : list) {
                if (r instanceof Map<?, ?>) {
                    out.add(r);
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rules", out);
        return result;
    }

    /** Return {@code permissions.approval_overrides} list (dict entries only). */
    public static Map<String, Object> getPermissionsApprovalOverrides() {
        Map<String, Object> cfg = getConfig();
        Map<String, Object> perm = asMap(cfg.get("permissions"));
        List<Object> out = new ArrayList<>();
        Object raw = perm.get("approval_overrides");
        if (raw instanceof List<?> list) {
            for (Object x : list) {
                if (x instanceof Map<?, ?>) {
                    out.add(x);
                }
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("approval_overrides", out);
        return result;
    }

    /** Append a {@code permissions.rules} entry; returns the stored rule. */
    public static Map<String, Object> createPermissionsRuleInConfig(Map<String, Object> rule) {
        if (rule == null) {
            throw new IllegalArgumentException("rule must be an object");
        }
        String rid = strOrEmpty(rule.get("id")).trim();
        if (rid.isEmpty()) {
            rid = "ui_rule_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        }
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("id", rid);
        for (String key : RULE_MUTABLE_KEYS) {
            if (rule.containsKey(key) && rule.get(key) != null) {
                stored.put(key, rule.get(key));
            }
        }
        if (!stored.containsKey("tools") || !stored.containsKey("pattern")) {
            throw new IllegalArgumentException("tools and pattern are required");
        }
        stored.put("tools", normalizeRuleTools(stored.get("tools")));
        stored.put("pattern", String.valueOf(stored.get("pattern")).trim());
        if (stored.get("tools") == null || ((List<?>) stored.get("tools")).isEmpty()) {
            throw new IllegalArgumentException("tools must be a non-empty list");
        }
        if (String.valueOf(stored.get("pattern")).isEmpty()) {
            throw new IllegalArgumentException("pattern must be non-empty");
        }
        normalizeRuleSeverityAction(stored);

        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> perm = asMap(data.computeIfAbsent("permissions", k -> new LinkedHashMap<>()));
        List<Object> rules = perm.get("rules") instanceof List<?> l ? new ArrayList<>(l) : new ArrayList<>();
        for (Object r : rules) {
            if (r instanceof Map<?, ?> rm && String.valueOf(getOrDefault(rm, "id", "")).trim().equals(rid)) {
                throw new IllegalArgumentException("rule id already exists: " + rid);
            }
        }
        rules.add(stored);
        perm.put("rules", rules);
        dumpYamlRoundTrip(cf, data);
        return stored;
    }

    /** Patch a single rule by id. */
    public static Map<String, Object> updatePermissionsRuleInConfig(String ruleId, Map<String, Object> patch) {
        String rid = String.valueOf(ruleId == null ? "" : ruleId).trim();
        if (rid.isEmpty()) {
            throw new IllegalArgumentException("id is required");
        }
        if (patch == null) {
            throw new IllegalArgumentException("patch must be an object");
        }
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> perm = asMap(data.computeIfAbsent("permissions", k -> new LinkedHashMap<>()));
        List<Object> rules = perm.get("rules") instanceof List<?> l ? new ArrayList<>(l) : new ArrayList<>();
        int idx = -1;
        for (int i = 0; i < rules.size(); i++) {
            Object r = rules.get(i);
            if (r instanceof Map<?, ?> rm && String.valueOf(getOrDefault(rm, "id", "")).trim().equals(rid)) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            throw new IllegalArgumentException("rule not found: " + rid);
        }
        Map<String, Object> merged = new LinkedHashMap<>(castStringMap((Map<?, ?>) rules.get(idx)));
        for (Map.Entry<String, Object> e : patch.entrySet()) {
            String k = e.getKey();
            if ("id".equals(k) || !RULE_MUTABLE_KEYS.contains(k)) {
                continue;
            }
            if (e.getValue() == null) {
                merged.remove(k);
            } else {
                merged.put(k, e.getValue());
            }
        }
        merged.put("id", rid);
        if (merged.containsKey("tools")) {
            merged.put("tools", normalizeRuleTools(merged.get("tools")));
        }
        if (merged.containsKey("pattern")) {
            merged.put("pattern", String.valueOf(merged.get("pattern")).trim());
        }
        if (merged.get("tools") == null || ((List<?>) merged.get("tools")).isEmpty()) {
            throw new IllegalArgumentException("tools must be a non-empty list");
        }
        if (String.valueOf(merged.get("pattern")).isEmpty()) {
            throw new IllegalArgumentException("pattern must be non-empty");
        }
        normalizeRuleSeverityAction(merged);
        rules.set(idx, merged);
        perm.put("rules", rules);
        dumpYamlRoundTrip(cf, data);
        return merged;
    }

    /** Delete a rule by id; returns {@code true} if found. */
    public static boolean deletePermissionsRuleInConfig(String ruleId) {
        String rid = String.valueOf(ruleId == null ? "" : ruleId).trim();
        if (rid.isEmpty()) {
            throw new IllegalArgumentException("id is required");
        }
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object permObj = data.get("permissions");
        if (!(permObj instanceof Map<?, ?>)) {
            return false;
        }
        Map<String, Object> perm = asMap(permObj);
        Object rulesObj = perm.get("rules");
        if (!(rulesObj instanceof List<?>)) {
            return false;
        }
        List<Object> rules = new ArrayList<>((List<?>) rulesObj);
        int before = rules.size();
        rules.removeIf(r -> r instanceof Map<?, ?> rm
                && String.valueOf(getOrDefault(rm, "id", "")).trim().equals(rid));
        if (rules.size() == before) {
            return false;
        }
        perm.put("rules", rules);
        dumpYamlRoundTrip(cf, data);
        return true;
    }

    /** Delete an approval override by id; returns {@code true} if found. */
    public static boolean deletePermissionsApprovalOverrideInConfig(String overrideId) {
        String oid = String.valueOf(overrideId == null ? "" : overrideId).trim();
        if (oid.isEmpty()) {
            throw new IllegalArgumentException("id is required");
        }
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object permObj = data.get("permissions");
        if (!(permObj instanceof Map<?, ?>)) {
            return false;
        }
        Map<String, Object> perm = asMap(permObj);
        Object ovObj = perm.get("approval_overrides");
        if (!(ovObj instanceof List<?>)) {
            return false;
        }
        List<Object> ov = new ArrayList<>((List<?>) ovObj);
        int before = ov.size();
        ov.removeIf(x -> x instanceof Map<?, ?> xm
                && String.valueOf(getOrDefault(xm, "id", "")).trim().equals(oid));
        if (ov.size() == before) {
            return false;
        }
        perm.put("approval_overrides", ov);
        dumpYamlRoundTrip(cf, data);
        return true;
    }

    private static List<String> normalizeRuleTools(Object raw) {
        if (raw instanceof String s) {
            String t = s.trim();
            return t.isEmpty() ? new ArrayList<>() : new ArrayList<>(List.of(t));
        }
        if (raw instanceof List<?> l) {
            List<String> out = new ArrayList<>();
            for (Object x : l) {
                if (x instanceof String xs) {
                    String t = xs.trim();
                    if (!t.isEmpty()) {
                        out.add(t);
                    }
                }
            }
            return out;
        }
        throw new IllegalArgumentException("tools must be a string or array of strings");
    }

    private static void normalizeRuleSeverityAction(Map<String, Object> rule) {
        if (rule.containsKey("severity")) {
            String sev = String.valueOf(rule.get("severity")).trim().toUpperCase();
            if (!VALID_RULE_SEVERITY.contains(sev)) {
                throw new IllegalArgumentException("invalid severity " + sev);
            }
            rule.put("severity", sev);
        }
        if (rule.containsKey("action")) {
            String act = String.valueOf(rule.get("action")).trim().toLowerCase();
            if (!VALID_PERM_LEVEL.contains(act)) {
                throw new IllegalArgumentException("invalid action " + act);
            }
            rule.put("action", act);
        }
    }

    // ---------- custom headers ----------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseCustomHeaders(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Map<?, ?> m) {
            return new LinkedHashMap<>(castStringMap(m));
        }
        if (!(value instanceof String s)) {
            return null;
        }
        if (s.trim().isEmpty()) {
            return null;
        }
        try {
            Object parsed = Json.MAPPER.readValue(s, Object.class);
            if (parsed instanceof Map<?, ?> m) {
                return new LinkedHashMap<>(castStringMap(m));
            }
            LOG.warn("custom_headers must be a JSON object, got: {}", parsed == null ? "null" : parsed.getClass().getSimpleName());
            return null;
        } catch (Exception e) {
            LOG.warn("custom_headers JSON parse failed: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Public accessor for {@link #parseCustomHeaders} — used by gateway im_pipeline to
     * build LLM {@code ModelClientConfig.customHeaders} from env/config values.
     *
     * @param value raw value (null, JSON string, or Map)
     * @return parsed headers map, or {@code null} when empty/invalid
     * @since 0.2.0
     */
    public static Map<String, Object> parseCustomHeadersPublic(Object value) {
        return parseCustomHeaders(value);
    }

    // ---------- models ----------

    /**
     * Get the default models list, env-resolved and api_key decrypted.
     *
     * <p>Priority: {@code models.defaults} (list) > {@code models.default} (single) > env fallback.
     * When {@code models.defaults} is present, AgentOS backup models from
     * {@code models.agentos} are appended as extra entries with
     * {@code is_default=false} (so they never grab the main conversation).
     *
     * @param config resolved config map, or {@code null} to load fresh
     * @return list of model entries
     */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> getDefaultModels(Map<String, Object> config) {
        if (config == null) {
            config = getConfig();
        }
        Object modelsObj = config.get("models");
        Map<String, Object> models = modelsObj instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();

        // New format: defaults list
        Object defaults = models.get("defaults");
        if (defaults instanceof List<?> l && !l.isEmpty()) {
            List<Map<String, Object>> entries = decryptModelEntries(deepCopyList(l));
            // AgentOS backup models: appended as extra entries, is_default=false,
            // with _source="agentos" injected into model_config_obj so downstream
            // can identify them. Only included when model_name is non-empty.
            Object agentosRaw = models.get("agentos");
            List<?> agentosList = agentosRaw instanceof List<?> al ? al : new ArrayList<>();
            for (Object block : agentosList) {
                if (!(block instanceof Map<?, ?>)) {
                    continue;
                }
                Map<String, Object> agentosBlock = castStringMap((Map<?, ?>) block);
                Object mccObj = agentosBlock.get("model_client_config");
                if (!(mccObj instanceof Map<?, ?> mcc) || mcc.get("model_name") == null
                        || String.valueOf(mcc.get("model_name")).isEmpty()) {
                    continue;
                }
                Map<String, Object> agentosEntry = (Map<String, Object>) deepCopy(agentosBlock);
                agentosEntry.put("is_default", false);
                Object mcoObj = agentosEntry.get("model_config_obj");
                Map<String, Object> mco;
                if (mcoObj instanceof Map<?, ?>) {
                    mco = castStringMap((Map<?, ?>) mcoObj);
                } else {
                    mco = new LinkedHashMap<>();
                }
                mco.put("_source", "agentos");
                agentosEntry.put("model_config_obj", mco);
                entries.add(agentosEntry);
            }
            return entries;
        }
        // Old format: single default object → wrap as list
        Object single = models.get("default");
        if (single instanceof Map<?, ?>) {
            return decryptModelEntries(new ArrayList<>(List.of(new LinkedHashMap<>(castStringMap((Map<?, ?>) single)))));
        }
        // Fallback: build from env vars
        Map<String, Object> entry = new LinkedHashMap<>();
        Map<String, Object> mcc = new LinkedHashMap<>();
        mcc.put("api_base", System.getenv().getOrDefault("API_BASE", ""));
        mcc.put("api_key", System.getenv().getOrDefault("API_KEY", ""));
        mcc.put("model_name", System.getenv().getOrDefault("MODEL_NAME", ""));
        mcc.put("client_provider", System.getenv().getOrDefault("MODEL_PROVIDER", ""));
        mcc.put("custom_headers", parseCustomHeaders(System.getenv().getOrDefault("CUSTOM_HEADERS", null)));
        mcc.put("timeout", 1800);
        mcc.put("verify_ssl", false);
        entry.put("model_client_config", mcc);
        entry.put("model_config_obj", newLinkedHashMap("temperature", 0.95));
        String alias = System.getenv().getOrDefault("MODEL_ALIAS", "");
        if (!alias.isEmpty()) {
            entry.put("alias", alias);
        }
        return new ArrayList<>(List.of(entry));
    }

    /** Write the default models list into {@code models.defaults}. */
    public static void updateDefaultModelsInConfig(List<Map<String, Object>> modelsList) {
        updateConfig(data -> {
            Object modelsObj = data.get("models");
            Map<String, Object> models;
            if (modelsObj instanceof Map<?, ?>) {
                models = castStringMap((Map<?, ?>) modelsObj);
            } else {
                models = new LinkedHashMap<>();
            }
            models.put("defaults", modelsList);
            models.remove("default");
            data.put("models", models);
            return data;
        });
    }

    /**
     * Update only the default model provider in config.yaml.
     *
     * <p>Returns {@code true} when a persisted model entry was changed. The
     * default entry is the first with {@code is_default: true}; if none is
     * marked, the first {@code models.defaults} entry is used. Does not rewrite
     * non-default models or agent-specific bindings.
     *
     * @param provider target provider string
     * @return {@code true} if a model entry was changed
     */
    @SuppressWarnings("unchecked")
    public static boolean updateDefaultModelProviderInConfig(String provider) {
        String normalizedProvider = provider == null ? "" : provider.trim();
        if (normalizedProvider.isEmpty()) {
            return false;
        }
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object modelsObj = data.get("models");
        if (!(modelsObj instanceof Map<?, ?>)) {
            return false;
        }
        Map<String, Object> models = castStringMap((Map<?, ?>) modelsObj);
        Object defaultsObj = models.get("defaults");
        if (defaultsObj instanceof List<?> defaults && !defaults.isEmpty()) {
            List<Object> defaultsList = (List<Object>) defaults;
            boolean changed = KvCacheAffinityConfig.setDefaultModelProviderInEntries(
                    defaultsList, normalizedProvider);
            if (changed) {
                models.put("defaults", defaultsList);
                data.put("models", models);
                dumpYamlRoundTrip(cf, data);
            }
            return changed;
        }
        Object defaultEntryObj = models.get("default");
        if (defaultEntryObj instanceof Map<?, ?> defaultEntry) {
            Map<String, Object> entry = castStringMap((Map<?, ?>) defaultEntry);
            Object mccObj = entry.get("model_client_config");
            Map<String, Object> mcc;
            if (mccObj instanceof Map<?, ?>) {
                mcc = castStringMap((Map<?, ?>) mccObj);
            } else {
                mcc = new LinkedHashMap<>();
                entry.put("model_client_config", mcc);
            }
            Object current = mcc.get("client_provider");
            if (normalizedProvider.equals(current == null ? "" : String.valueOf(current))) {
                return false;
            }
            mcc.put("client_provider", normalizedProvider);
            entry.put("model_client_config", mcc);
            models.put("default", entry);
            data.put("models", models);
            dumpYamlRoundTrip(cf, data);
            return true;
        }
        return false;
    }

    /** Ensure {@code models.defaults} list exists, migrating from {@code models.default} if needed. */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> ensureDefaultsListInConfig() {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> models = data.get("models") instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
        Object defaults = models.get("defaults");
        if (defaults instanceof List<?> l && !l.isEmpty()) {
            return (List<Map<String, Object>>) (List<?>) l;
        }
        Object defaultEntry = models.get("default");
        List<Map<String, Object>> defaultsList;
        if (defaultEntry instanceof Map<?, ?> dm) {
            Map<String, Object> entry = new LinkedHashMap<>(castStringMap(dm));
            if (!entry.containsKey("is_default")) {
                entry.put("is_default", true);
            }
            defaultsList = new ArrayList<>(List.of(entry));
        } else {
            Map<String, Object> entry = new LinkedHashMap<>();
            Map<String, Object> mcc = new LinkedHashMap<>();
            mcc.put("api_base", "${API_BASE}");
            mcc.put("api_key", "${API_KEY}");
            mcc.put("model_name", "${MODEL_NAME}");
            mcc.put("client_provider", "${MODEL_PROVIDER}");
            entry.put("model_client_config", mcc);
            entry.put("model_config_obj", newLinkedHashMap("temperature", 0.95));
            entry.put("is_default", true);
            defaultsList = new ArrayList<>(List.of(entry));
        }
        models.put("defaults", defaultsList);
        models.remove("default");
        data.put("models", models);
        dumpYamlRoundTrip(cf, data);
        return defaultsList;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> decryptModelEntries(List<?> entries) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object entryObj : entries) {
            if (entryObj instanceof Map<?, ?>) {
                result.add(deepCopyMap((Map<String, Object>) castStringMap((Map<?, ?>) entryObj)));
            }
        }
        for (Map<String, Object> entry : result) {
            Object mccObj = entry.get("model_client_config");
            if (mccObj instanceof Map<?, ?>) {
                Map<String, Object> mcc = castStringMap((Map<?, ?>) mccObj);
                Object apiKey = mcc.get("api_key");
                if (apiKey != null && !String.valueOf(apiKey).isEmpty()
                        && CryptoProviders.getCryptoProvider() != null) {
                    try {
                        mcc.put("api_key", CryptoProviders.getCryptoProvider().decrypt(String.valueOf(apiKey)));
                    } catch (Exception ignored) {
                        // best-effort decrypt
                    }
                }
                if (mcc.containsKey("custom_headers")) {
                    mcc.put("custom_headers", parseCustomHeaders(mcc.get("custom_headers")));
                }
                entry.put("model_client_config", mcc);
            }
        }
        return inferIsDefault(result);
    }

    private static List<Map<String, Object>> inferIsDefault(List<Map<String, Object>> entries) {
        LinkedHashMap<String, List<Integer>> groups = new LinkedHashMap<>();
        for (int i = 0; i < entries.size(); i++) {
            Object mccObj = entries.get(i).get("model_client_config");
            String name = "";
            if (mccObj instanceof Map<?, ?> mcc) {
                name = String.valueOf(getOrDefault(mcc, "model_name", ""));
            }
            groups.computeIfAbsent(name, k -> new ArrayList<>()).add(i);
        }
        for (Map.Entry<String, List<Integer>> e : groups.entrySet()) {
            List<Integer> indices = e.getValue();
            if (indices.size() == 1) {
                entries.get(indices.get(0)).put("is_default", true);
                continue;
            }
            boolean hasExplicit = false;
            for (int idx : indices) {
                if (Boolean.TRUE.equals(entries.get(idx).get("is_default"))) {
                    hasExplicit = true;
                    break;
                }
            }
            if (hasExplicit) {
                boolean firstTrue = true;
                for (int idx : indices) {
                    if (Boolean.TRUE.equals(entries.get(idx).get("is_default")) && firstTrue) {
                        entries.get(idx).put("is_default", true);
                        firstTrue = false;
                    } else {
                        entries.get(idx).put("is_default", false);
                    }
                }
            } else {
                for (int j = 0; j < indices.size(); j++) {
                    entries.get(indices.get(j)).put("is_default", j == 0);
                }
            }
        }
        return entries;
    }

    /**
     * Get selectable model display names.
     *
     * <p>Consistent with the web UI: allows the same {@code model_name} to appear
     * multiple times (different {@code api_key}/{@code api_base} = different config).
     * Priority is alias > model_name after env resolution.
     */
    @SuppressWarnings("unchecked")
    public static List<String> getModelNames() {
        Map<String, Object> data = getConfigRaw();
        Object modelsObj = data.get("models");
        Map<String, Object> models = modelsObj instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
        Object defaults = models.get("defaults");
        if (defaults instanceof List<?> l && !l.isEmpty()) {
            List<String> names = new ArrayList<>();
            Map<String, Integer> nameCount = new LinkedHashMap<>();
            for (Object o : l) {
                if (!(o instanceof Map<?, ?> entry)) continue;
                Object mccObj = entry.get("model_client_config");
                String modelName = "";
                if (mccObj instanceof Map<?, ?> mcc) {
                    Object mn = mcc.get("model_name");
                    modelName = mn == null ? "" : String.valueOf(mn);
                }
                Object aliasObj = entry.get("alias");
                String alias = aliasObj == null ? "" : String.valueOf(aliasObj);
                String resolvedAlias = alias.isEmpty() ? "" : String.valueOf(resolveEnvVars(alias));
                String resolvedName = modelName.isEmpty() ? "" : String.valueOf(resolveEnvVars(modelName));
                String display = !resolvedAlias.isEmpty() ? resolvedAlias : resolvedName;
                if (!display.isEmpty()) {
                    int count = nameCount.getOrDefault(display, 0) + 1;
                    nameCount.put(display, count);
                    names.add(display);
                }
            }
            return names;
        }
        Set<String> skip = new HashSet<>(Arrays.asList("default", "defaults"));
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Object> e : models.entrySet()) {
            if (e.getValue() instanceof Map<?, ?> && !skip.contains(e.getKey())) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    /** Add or update a model entry under {@code models.<name>}. */
    public static void addOrUpdateModelInConfig(String name, Map<String, Object> modelConfig) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> models = asMap(data.computeIfAbsent("models", k -> new LinkedHashMap<>()));
        if (!models.containsKey(name)) {
            models.put(name, modelConfig);
        } else {
            Map<String, Object> existing = castStringMap((Map<?, ?>) models.get(name));
            for (Map.Entry<String, Object> e : modelConfig.entrySet()) {
                if (e.getValue() == null && existing.containsKey(e.getKey())) {
                    existing.remove(e.getKey());
                } else {
                    existing.put(e.getKey(), e.getValue());
                }
            }
        }
        dumpYamlRoundTrip(cf, data);
    }

    /** Get a raw model entry by name (or alias), optionally by index. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> getModelConfig(String name, Integer index) {
        Map<String, Object> data = getConfigRaw();
        Object modelsObj = data.get("models");
        Map<String, Object> models = modelsObj instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
        Object defaultsObj = models.get("defaults");
        if (defaultsObj instanceof List<?> defaultsList) {
            // Python tracks (original_list_index, entry) so the `index` parameter selects by
            // position in the ORIGINAL defaults list, not in the filtered matches subset.
            List<int[]> origIndices = new ArrayList<>();
            List<Map<String, Object>> matches = new ArrayList<>();
            for (int i = 0; i < defaultsList.size(); i++) {
                Object o = defaultsList.get(i);
                if (!(o instanceof Map<?, ?> entry)) continue;
                Object mccObj = entry.get("model_client_config");
                if (mccObj instanceof Map<?, ?> mcc) {
                    String entryName = String.valueOf(getOrDefault(mcc, "model_name", ""));
                    if (String.valueOf(resolveEnvVars(entryName)).equals(name)) {
                        origIndices.add(new int[]{i});
                        matches.add(castStringMap(entry));
                    }
                }
            }
            if (matches.isEmpty()) {
                for (Object o : defaultsList) {
                    if (!(o instanceof Map<?, ?> entry)) continue;
                    String alias = String.valueOf(getOrDefault(entry, "alias", ""));
                    if (!alias.isEmpty() && String.valueOf(resolveEnvVars(alias)).equals(name)) {
                        return castStringMap(entry);
                    }
                }
                return models.containsKey(name) ? castStringMap((Map<?, ?>) models.get(name)) : null;
            }
            if (index != null) {
                // Compare index against the ORIGINAL defaults-list position (Python `pos`).
                for (int j = 0; j < origIndices.size(); j++) {
                    if (origIndices.get(j)[0] == index) return matches.get(j);
                }
                return null;
            }
            for (Map<String, Object> entry : matches) {
                if (Boolean.TRUE.equals(entry.get("is_default"))) {
                    return entry;
                }
            }
            return matches.get(0);
        }
        return models.containsKey(name) ? castStringMap((Map<?, ?>) models.get(name)) : null;
    }

    // ---------- teams ----------

    /**
     * Replace {@code modes.team} using the frontend team-editor payload,
     * keeping legacy top-level {@code team} intact for backward compatibility.
     */
    public static void replaceTeamsInConfig(Map<String, Object> frontPayload) {
        if (frontPayload == null) {
            throw new IllegalArgumentException("payload must be an object");
        }
        Map<String, Object> teamMapping = buildModesTeamMapping(frontPayload);
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object modesObj = data.get("modes");
        Map<String, Object> modes = modesObj instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
        modes.put("team", teamMapping);
        data.put("modes", modes);
        dumpYamlRoundTrip(cf, data);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> buildModesTeamMapping(Map<String, Object> frontPayload) {
        Object agentsRawObj = frontPayload.get("agents");
        if (!(agentsRawObj instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("agents must be an object");
        }
        Map<String, Object> agentsRaw = castStringMap((Map<?, ?>) agentsRawObj);
        Object teamsRawObj = frontPayload.get("team");
        if (!(teamsRawObj instanceof List<?> teamsRaw) || teamsRaw.isEmpty()) {
            throw new IllegalArgumentException("team must be a non-empty array");
        }
        Map<String, Object> teamMapping = new LinkedHashMap<>();
        Set<String> seenTeamNames = new HashSet<>();
        for (int teamIndex = 0; teamIndex < teamsRaw.size(); teamIndex++) {
            Object teamItem = teamsRaw.get(teamIndex);
            if (!(teamItem instanceof Map<?, ?>)) {
                throw new IllegalArgumentException("team[" + teamIndex + "] must be an object");
            }
            Map<String, Object> teamRaw = castStringMap((Map<?, ?>) teamItem);
            String teamName = requireNonEmptyString(teamRaw.get("team_name"), "team[" + teamIndex + "].team_name");
            if (seenTeamNames.contains(teamName)) {
                throw new IllegalArgumentException("duplicate team_name: " + teamName);
            }
            seenTeamNames.add(teamName);

            Map<String, Object> transformedTeam = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : teamRaw.entrySet()) {
                String key = e.getKey();
                if (!"leader".equals(key) && !"teammate".equals(key) && !"predefined_members".equals(key)) {
                    transformedTeam.put(key, e.getValue());
                }
            }
            transformedTeam.put("team_name", teamName);

            Object leaderRawObj = teamRaw.get("leader");
            if (!(leaderRawObj instanceof Map<?, ?>)) {
                throw new IllegalArgumentException("team[" + teamIndex + "].leader must be an object");
            }
            Map<String, Object> leaderRaw = castStringMap((Map<?, ?>) leaderRawObj);
            Map<String, Object> leaderOut = new LinkedHashMap<>();
            for (String key : Arrays.asList("member_name", "display_name", "persona")) {
                if (leaderRaw.containsKey(key)) leaderOut.put(key, leaderRaw.get(key));
            }
            transformedTeam.put("leader", leaderOut);
            Map<String, Object> leaderAgentSpec = resolveFrontTeamAgentSpec(agentsRaw,
                    leaderRaw.get("agent_key"), "team[" + teamIndex + "].leader.agent_key");

            Object teammateRawObj = teamRaw.get("teammate");
            Map<String, Object> teammateAgentSpec = null;
            if (teammateRawObj != null) {
                if (!(teammateRawObj instanceof Map<?, ?>)) {
                    throw new IllegalArgumentException("team[" + teamIndex + "].teammate must be an object");
                }
                Map<String, Object> teammateRaw = castStringMap((Map<?, ?>) teammateRawObj);
                Map<String, Object> teammateOut = new LinkedHashMap<>();
                for (String key : Arrays.asList("member_name", "display_name", "persona", "prompt_hint")) {
                    if (teammateRaw.containsKey(key)) teammateOut.put(key, teammateRaw.get(key));
                }
                transformedTeam.put("teammate", teammateOut);
                teammateAgentSpec = resolveFrontTeamAgentSpec(agentsRaw,
                        teammateRaw.get("agent_key"), "team[" + teamIndex + "].teammate.agent_key");
            }

            Object predefinedRawObj = teamRaw.getOrDefault("predefined_members", new ArrayList<>());
            if (predefinedRawObj == null) predefinedRawObj = new ArrayList<>();
            if (!(predefinedRawObj instanceof List<?>)) {
                throw new IllegalArgumentException("team[" + teamIndex + "].predefined_members must be an array");
            }
            List<?> predefinedMembersRaw = (List<?>) predefinedRawObj;

            List<Map<String, Object>> transformedMembers = new ArrayList<>();
            Map<String, Object> transformedAgents = new LinkedHashMap<>();
            transformedAgents.put("leader", leaderAgentSpec);
            Set<String> seenMemberNames = new HashSet<>();
            for (int memberIndex = 0; memberIndex < predefinedMembersRaw.size(); memberIndex++) {
                Object memberItem = predefinedMembersRaw.get(memberIndex);
                if (!(memberItem instanceof Map<?, ?>)) {
                    throw new IllegalArgumentException("team[" + teamIndex + "].predefined_members[" + memberIndex + "] must be an object");
                }
                Map<String, Object> member = castStringMap((Map<?, ?>) memberItem);
                String memberName = requireNonEmptyString(member.get("member_name"),
                        "team[" + teamIndex + "].predefined_members[" + memberIndex + "].member_name");
                if (seenMemberNames.contains(memberName)) {
                    throw new IllegalArgumentException("duplicate member_name in team[" + teamIndex + "]: " + memberName);
                }
                seenMemberNames.add(memberName);
                Map<String, Object> transformedMember = new LinkedHashMap<>();
                for (String key : Arrays.asList("member_name", "display_name", "role_type", "persona", "prompt_hint")) {
                    if (member.containsKey(key)) transformedMember.put(key, member.get(key));
                }
                transformedMember.put("member_name", memberName);
                transformedMembers.add(transformedMember);
                Map<String, Object> memberAgentSpec = resolveFrontTeamAgentSpec(agentsRaw,
                        member.get("agent_key"),
                        "team[" + teamIndex + "].predefined_members[" + memberIndex + "].agent_key");
                transformedAgents.put(memberName, memberAgentSpec);
            }
            if (!transformedMembers.isEmpty()) {
                transformedTeam.put("predefined_members", transformedMembers);
            }
            if (teammateAgentSpec != null) {
                transformedAgents.put("teammate", deepCopyMap(teammateAgentSpec));
            }
            transformedTeam.put("agents", transformedAgents);
            teamMapping.put(teamName, transformedTeam);
        }
        return teamMapping;
    }

    private static Map<String, Object> resolveFrontTeamAgentSpec(Map<String, Object> agentsRaw, Object agentKey, String fieldName) {
        String resolvedKey = requireNonEmptyString(agentKey, fieldName);
        if (!agentsRaw.containsKey(resolvedKey)) {
            throw new IllegalArgumentException(fieldName + " references unknown agent_key: " + resolvedKey);
        }
        return transformFrontTeamAgentSpec(resolvedKey, agentsRaw.get(resolvedKey));
    }

    /**
     * Build the front-team agent registry by resolving and transforming each
     * agent spec. Mirrors Python {@code _build_front_agent_registry}.
     */
    private static Map<String, Object> buildFrontAgentRegistry(Map<String, Object> frontPayload) {
        Object agentsRawObj = frontPayload.get("agents");
        if (!(agentsRawObj instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("agents must be an object");
        }
        Map<String, Object> agentsRaw = castStringMap((Map<?, ?>) agentsRawObj);
        Map<String, Object> registry = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : agentsRaw.entrySet()) {
            String agentKey = entry.getKey();
            String resolvedKey = requireNonEmptyString(agentKey, "agents." + agentKey);
            registry.put(resolvedKey, transformFrontTeamAgentSpec(resolvedKey, entry.getValue()));
        }
        return registry;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> transformFrontTeamAgentSpec(String agentKey, Object agentRawObj) {
        if (!(agentRawObj instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("agents." + agentKey + " must be an object");
        }
        Map<String, Object> agentConfig = castStringMap((Map<?, ?>) agentRawObj);
        Map<String, Object> transformed = new LinkedHashMap<>();
        if (agentConfig.containsKey("model")) {
            Object modelRawObj = agentConfig.get("model");
            if (!(modelRawObj instanceof Map<?, ?>)) {
                throw new IllegalArgumentException("agents." + agentKey + ".model must be an object");
            }
            Map<String, Object> transformedModel = transformFrontTeamModelConfig(castStringMap((Map<?, ?>) modelRawObj));
            if (!transformedModel.isEmpty()) {
                transformed.put("model", transformedModel);
            }
        }
        for (String field : Arrays.asList("skills", "workspace", "max_iterations", "completion_timeout")) {
            if (agentConfig.containsKey(field)) {
                transformed.put(field, deepCopy(agentConfig.get(field)));
            }
        }
        return transformed;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> transformFrontTeamModelConfig(Map<String, Object> modelRaw) {
        Map<String, Object> modelClientConfig = new LinkedHashMap<>();
        Map<String, Object> modelRequestConfig = new LinkedHashMap<>();

        Object modelValue = modelRaw.get("model");
        if (modelValue instanceof String ms && ms.contains("#")) {
            int sep = ms.lastIndexOf('#');
            String modelNamePart = ms.substring(0, sep);
            String indexPart = ms.substring(sep + 1);
            Integer targetIndex = null;
            try {
                targetIndex = Integer.parseInt(indexPart);
            } catch (NumberFormatException ignored) {
                // leave null
            }
            if (targetIndex != null) {
                Object defaultsObj = getConfigRaw().getOrDefault("models", new LinkedHashMap<>());
                if (defaultsObj instanceof Map<?, ?> modelsMap) {
                    Object defaultsListObj = ((Map<?, ?>) modelsMap).get("defaults");
                    if (defaultsListObj instanceof List<?> defaultsList
                            && targetIndex >= 0 && targetIndex < defaultsList.size()) {
                        Object entryObj = defaultsList.get(targetIndex);
                        if (entryObj instanceof Map<?, ?> entry) {
                            Object mccObj = entry.get("model_client_config");
                            if (mccObj instanceof Map<?, ?> mcc) {
                                for (Map.Entry<String, Object> e : castStringMap(mcc).entrySet()) {
                                    if (!"model_name".equals(e.getKey()) && e.getValue() != null) {
                                        modelClientConfig.put(e.getKey(), e.getValue());
                                    }
                                }
                                modelRequestConfig.put("model",
                                        String.valueOf(resolveEnvVars(String.valueOf(getOrDefault(mcc, "model_name", modelNamePart)))));
                            }
                            Object mcoObj = entry.get("model_config_obj");
                            if (mcoObj instanceof Map<?, ?> mco) {
                                modelRequestConfig.putAll(castStringMap(mco));
                            }
                        }
                    }
                }
            }
        }

        if (modelRaw.containsKey("provider") && modelRaw.get("provider") != null) {
            modelClientConfig.put("client_provider", modelRaw.get("provider"));
        }
        if (modelRaw.containsKey("api_base") && modelRaw.get("api_base") != null) {
            modelClientConfig.put("api_base", modelRaw.get("api_base"));
        }
        if (modelRaw.containsKey("api_key") && modelRaw.get("api_key") != null) {
            modelClientConfig.put("api_key", modelRaw.get("api_key"));
        }
        if (modelRaw.containsKey("model") && modelRaw.get("model") != null) {
            Object rawModel = modelRaw.get("model");
            if (rawModel instanceof String rms && rms.contains("#")) {
                modelRequestConfig.put("model", rms.substring(0, rms.lastIndexOf('#')));
            } else {
                modelRequestConfig.put("model", rawModel);
            }
        }

        Map<String, Object> transformed = new LinkedHashMap<>();
        if (!modelClientConfig.isEmpty()) {
            modelClientConfig.putIfAbsent("timeout", 1800);
            modelClientConfig.putIfAbsent("verify_ssl", false);
            modelClientConfig.putIfAbsent("custom_headers", new LinkedHashMap<>());
            transformed.put("model_client_config", modelClientConfig);
        }
        if (!modelRequestConfig.isEmpty()) {
            transformed.put("model_request_config", modelRequestConfig);
        }
        return transformed;
    }

    // ---------- MCP servers ----------

    /** Read {@code mcp.servers} (raw structure). */
    public static List<Map<String, Object>> getMcpServers() {
        Map<String, Object> data = getConfigRaw();
        Object mcpObj = data.get("mcp");
        if (!(mcpObj instanceof Map<?, ?>)) {
            return new ArrayList<>();
        }
        Object serversObj = ((Map<?, ?>) mcpObj).get("servers");
        if (!(serversObj instanceof List<?> servers)) {
            return new ArrayList<>();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : servers) {
            if (item instanceof Map<?, ?>) {
                out.add(castStringMap((Map<?, ?>) item));
            }
        }
        return out;
    }

    /** Upsert an MCP server entry; returns (entry, created). */
    public static McpUpsertResult upsertMcpServerInConfig(Map<String, Object> server) {
        String name = String.valueOf(server.getOrDefault("name", "")).trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("MCP server name is required");
        }
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object mcpObj = data.get("mcp");
        Map<String, Object> mcpCfg = mcpObj instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
        Object serversObj = mcpCfg.get("servers");
        List<Map<String, Object>> servers = serversObj instanceof List<?> l
                ? new ArrayList<>((List<Map<String, Object>>) (List<?>) l)
                : new ArrayList<>();
        mcpCfg.put("servers", servers);
        data.put("mcp", mcpCfg);

        boolean created = true;
        for (int i = 0; i < servers.size(); i++) {
            Map<String, Object> item = servers.get(i);
            if (!name.equals(String.valueOf(item.getOrDefault("name", "")).trim())) {
                continue;
            }
            servers.set(i, server);
            created = false;
            break;
        }
        if (created) {
            servers.add(server);
        }
        dumpYamlRoundTrip(cf, data);
        return new McpUpsertResult(server, created);
    }

    /** Result record for {@link #upsertMcpServerInConfig(Map)}. */
    public record McpUpsertResult(Map<String, Object> entry, boolean created) {
    }

    /** Toggle the {@code enabled} flag of an MCP server; returns the updated entry. */
    public static Map<String, Object> setMcpServerEnabledInConfig(String name, boolean enabled) {
        String target = String.valueOf(name == null ? "" : name).trim();
        if (target.isEmpty()) {
            throw new IllegalArgumentException("MCP server name is required");
        }
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object mcpObj = data.get("mcp");
        if (!(mcpObj instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("MCP server '" + target + "' not found");
        }
        Map<String, Object> mcpCfg = castStringMap((Map<?, ?>) mcpObj);
        Object serversObj = mcpCfg.get("servers");
        if (!(serversObj instanceof List<?>)) {
            throw new IllegalArgumentException("MCP server '" + target + "' not found");
        }
        @SuppressWarnings("unchecked")
        List<Object> serversList = (List<Object>) serversObj;
        for (int i = 0; i < serversList.size(); i++) {
            Object item = serversList.get(i);
            if (!(item instanceof Map<?, ?>)) continue;
            Map<String, Object> m = castStringMap((Map<?, ?>) item);
            if (target.equals(String.valueOf(m.getOrDefault("name", "")).trim())) {
                m.put("enabled", enabled);
                // castStringMap returned a copy; write the mutated copy back into the
                // servers list so dumpYamlRoundTrip persists the change (Python mutates
                // the live dict entry directly).
                serversList.set(i, m);
                dumpYamlRoundTrip(cf, data);
                return m;
            }
        }
        throw new IllegalArgumentException("MCP server '" + target + "' not found");
    }

    /** Read a single MCP server by name (raw). */
    public static Map<String, Object> getMcpServerConfig(String name) {
        String target = String.valueOf(name == null ? "" : name).trim();
        if (target.isEmpty()) {
            return null;
        }
        for (Map<String, Object> item : getMcpServers()) {
            if (target.equals(String.valueOf(item.getOrDefault("name", "")).trim())) {
                return item;
            }
        }
        return null;
    }

    /** Remove an MCP server; returns the removed entry. */
    public static Map<String, Object> removeMcpServerInConfig(String name) {
        String target = String.valueOf(name == null ? "" : name).trim();
        if (target.isEmpty()) {
            throw new IllegalArgumentException("MCP server name is required");
        }
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object mcpObj = data.get("mcp");
        if (!(mcpObj instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("MCP server '" + target + "' not found");
        }
        Map<String, Object> mcpCfg = castStringMap((Map<?, ?>) mcpObj);
        Object serversObj = mcpCfg.get("servers");
        if (!(serversObj instanceof List<?> servers)) {
            throw new IllegalArgumentException("MCP server '" + target + "' not found");
        }
        List<Object> newList = new ArrayList<>();
        Map<String, Object> removed = null;
        for (Object item : servers) {
            if (!(item instanceof Map<?, ?>)) {
                // Preserve non-map entries as-is (Python leaves them untouched).
                newList.add(item);
                continue;
            }
            Map<String, Object> m = castStringMap((Map<?, ?>) item);
            if (removed == null && target.equals(String.valueOf(m.getOrDefault("name", "")).trim())) {
                removed = m;
            } else {
                newList.add(m);
            }
        }
        if (removed == null) {
            throw new IllegalArgumentException("MCP server '" + target + "' not found");
        }
        // castStringMap returned a copy of the mcp map; write the updated servers
        // list back into the copy AND replace data["mcp"] with the copy so that
        // dumpYamlRoundTrip persists the change (Python mutates the live dict).
        mcpCfg.put("servers", newList);
        data.put("mcp", mcpCfg);
        dumpYamlRoundTrip(cf, data);
        return removed;
    }

    // ---------- memory forbidden ----------

    /** Update {@code memory.forbidden_memory_definition.enabled}. */
    public static void updateMemoryForbiddenEnabledInConfig(boolean value) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> mem = asMap(data.computeIfAbsent("memory", k -> new LinkedHashMap<>()));
        Map<String, Object> fmd = asMap(mem.computeIfAbsent("forbidden_memory_definition", k -> new LinkedHashMap<>()));
        fmd.put("enabled", value);
        dumpYamlRoundTrip(cf, data);
    }

    /** Update {@code memory.forbidden_memory_definition.description} (merge). */
    @SuppressWarnings("unchecked")
    public static void updateMemoryForbiddenDescriptionInConfig(Map<String, String> description) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> mem = asMap(data.computeIfAbsent("memory", k -> new LinkedHashMap<>()));
        Map<String, Object> fmd = asMap(mem.computeIfAbsent("forbidden_memory_definition", k -> new LinkedHashMap<>()));
        Map<String, Object> descSection = asMap(fmd.computeIfAbsent("description", k -> new LinkedHashMap<>()));
        Map<String, Object> merged = new LinkedHashMap<>(descSection);
        merged.putAll(description);
        fmd.put("description", merged);
        dumpYamlRoundTrip(cf, data);
    }

    /** Update {@code memory.forbidden_memory_definition} (merge; description merges sub-keys). */
    @SuppressWarnings("unchecked")
    public static void updateMemoryForbiddenInConfig(Map<String, Object> updates) {
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Map<String, Object> mem = asMap(data.computeIfAbsent("memory", k -> new LinkedHashMap<>()));
        Map<String, Object> section = asMap(mem.computeIfAbsent("forbidden_memory_definition", k -> new LinkedHashMap<>()));
        for (Map.Entry<String, Object> e : updates.entrySet()) {
            if ("description".equals(e.getKey()) && e.getValue() instanceof Map<?, ?> v
                    && section.get("description") instanceof Map<?, ?> existing) {
                Map<String, Object> merged = new LinkedHashMap<>(castStringMap(existing));
                merged.putAll(castStringMap(v));
                section.put("description", merged);
            } else {
                section.put(e.getKey(), e.getValue());
            }
        }
        dumpYamlRoundTrip(cf, data);
    }

    // ---------- template migration ----------

    /**
     * Merge template defaults into user config, preserving user-only keys.
     *
     * <p>A template is a sample document, not a schema: keys that only exist in
     * the user config (for example the WebUI-persisted {@code video_gen_*} /
     * {@code visual_gen_*} slots) must survive every workspace bootstrap, matching
     * Python {@code _deep_merge(prune=False)}.</p>
     */
    private static Map<String, Object> deepMerge(Map<String, Object> template, Map<String, Object> user, int depth) {
        if (depth >= 4) {
            return user;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : template.entrySet()) {
            String key = e.getKey();
            Object templateValue = e.getValue();
            if (!user.containsKey(key)) {
                result.put(key, deepCopy(templateValue));
            } else if (templateValue instanceof Map<?, ?> tv && user.get(key) instanceof Map<?, ?> uv) {
                result.put(key, deepMerge(castStringMap(tv), castStringMap(uv), depth + 1));
            } else {
                result.put(key, deepCopy(user.get(key)));
            }
        }
        for (Map.Entry<String, Object> e : user.entrySet()) {
            if (!template.containsKey(e.getKey())) {
                result.put(e.getKey(), deepCopy(e.getValue()));
            }
        }
        return result;
    }

    /**
     * Migrate legacy {@code modes.agent.plan/fast} submode memory config into the
     * merged {@code modes.agent.memory.enabled}. Must run before {@link #deepMerge}
     * so the legacy sub-nodes are carried forward instead of silently dropped.
     */
    @SuppressWarnings("unchecked")
    private static void migrateLegacyAgentSubmodeMemory(Map<String, Object> userData) {
        Object modesObj = userData.get("modes");
        if (!(modesObj instanceof Map<?, ?>)) {
            return;
        }
        Map<String, Object> modes = castStringMap((Map<?, ?>) modesObj);
        Object agentNodeObj = modes.get("agent");
        if (!(agentNodeObj instanceof Map<?, ?>)) {
            return;
        }
        Map<String, Object> agentNode = castStringMap((Map<?, ?>) agentNodeObj);

        List<Boolean> legacyEnabledValues = new ArrayList<>();
        for (String key : LEGACY_AGENT_SUBMODE_KEYS) {
            Object subNodeObj = agentNode.get(key);
            if (subNodeObj instanceof Map<?, ?> subNode) {
                Object subMemoryObj = ((Map<?, ?>) subNode).get("memory");
                if (subMemoryObj instanceof Map<?, ?> subMemory && ((Map<?, ?>) subMemory).containsKey("enabled")) {
                    legacyEnabledValues.add(Boolean.TRUE.equals(((Map<?, ?>) subMemory).get("enabled")));
                }
            }
        }

        if (legacyEnabledValues.isEmpty()) {
            return;
        }

        Object flatMemoryObj = agentNode.get("memory");
        Map<String, Object> flatMemory;
        if (flatMemoryObj instanceof Map<?, ?>) {
            flatMemory = castStringMap((Map<?, ?>) flatMemoryObj);
        } else {
            flatMemory = new LinkedHashMap<>();
        }
        if (!flatMemory.containsKey("enabled")) {
            // all() semantics: true only if every legacy value was true
            flatMemory.put("enabled", legacyEnabledValues.stream().allMatch(b -> b));
        }
        agentNode.put("memory", flatMemory);
        modes.put("agent", agentNode);
        userData.put("modes", modes);
    }

    /**
     * Sync user config with template structure, preserving user values.
     *
     * <p>Three-way merge: Add (new template fields), Keep (user values for fields
     * in template), Remove (deprecated fields not in template). Also runs the
     * legacy {@code plan/fast} submode memory migration before the deep merge.
     *
     * @param templatePath    path to template config.yaml (may be {@code null} for classpath)
     * @param userConfigPath  path to user config.yaml
     * @return {@code true} if migration was performed
     */
    public static boolean migrateConfigFromTemplate(Path templatePath, Path userConfigPath) {
        // templatePath may be null when the template ships inside a JAR (not a file: URL).
        // In that case the caller (WorkspaceBootstrap) has already copied the classpath resource
        // to the destination; skip the filesystem-template merge rather than NPE on Files.exists(null).
        if (templatePath == null || !Files.isRegularFile(templatePath)) {
            return false;
        }
        if (!Files.exists(userConfigPath)) {
            return false;
        }
        Map<String, Object> templateData = loadYamlRoundTrip(templatePath);
        Map<String, Object> userData = loadYamlRoundTrip(userConfigPath);
        if (templateData.isEmpty()) {
            return false;
        }
        // Structural migration: plan/fast submode memory → merged modes.agent.memory.
        // Must run before deepMerge so legacy sub-nodes are migrated, not dropped.
        migrateLegacyAgentSubmodeMemory(userData);
        Map<String, Object> merged = deepMerge(templateData, userData, 0);
        if (merged.isEmpty()) {
            return false;
        }
        if (!merged.equals(userData)) {
            dumpYamlRoundTrip(userConfigPath, merged);
            return true;
        }
        return false;
    }

    // ---------- sandbox runtime config ----------

    private static final Map<String, Object> SANDBOX_RUNTIME_DEFAULTS;
    private static final List<String> SANDBOX_RUNTIME_KEYS;

    static {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("enabled", false);
        d.put("excluded_commands", new ArrayList<>());
        Map<String, Object> filesDefault = new LinkedHashMap<>();
        filesDefault.put("allow", new ArrayList<>());
        filesDefault.put("deny", new ArrayList<>());
        d.put("files", filesDefault);
        d.put("idle_ttl_seconds", null);
        d.put("idle_check_interval", null);
        d.put("fallback_on_failure", false);
        SANDBOX_RUNTIME_DEFAULTS = Collections.unmodifiableMap(d);
        SANDBOX_RUNTIME_KEYS = new ArrayList<>(d.keySet());
    }

    private static final List<String> VALID_PRESERVE_FILE_SHARING_MODES = Collections.singletonList("mount");
    private static final String DEFAULT_PRESERVE_FILE_SHARING_MODE = "mount";

    private static final List<String> VALID_SANDBOX_STARTUP_MODES = Arrays.asList("internal", "external");
    private static final String DEFAULT_SANDBOX_STARTUP_MODE = "internal";
    private static final String DEFAULT_SANDBOX_POLICY_FILE = "code-agent-policy.yaml";

    private static final List<String> VALID_YUANRONG_EXECUTORS = Arrays.asList("default", "docker");
    private static final String DEFAULT_YUANRONG_EXECUTOR = "docker";
    private static final String DEFAULT_YUANRONG_URL = "http://yuanrong.local";
    private static final List<String> YUANRONG_ENDPOINT_OPTIONAL_KEYS = Arrays.asList(
            "image", "workdir", "mounts", "cpu", "cpu_limit", "memory", "mem_limit", "rootfs");

    /**
     * Normalize a YAML/JSON idle value to an {@code Integer} (or {@code null}).
     *
     * @param value    the raw value
     * @param field    field name for error messages
     * @param allowZero if {@code true}, {@code 0} is kept (else {@code <=0} → {@code null})
     * @return normalized {@code Integer} or {@code null}
     */
    static Integer coerceOptionalPositiveInt(Object value, String field, boolean allowZero) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean) {
            // bool is not a valid number; reject silently like Python.
            throw new IllegalArgumentException(field + " must be a number, not a boolean");
        }
        int number;
        if (value instanceof Number n) {
            number = n.intValue();
        } else {
            String text = String.valueOf(value).trim();
            if (text.isEmpty()) {
                return null;
            }
            try {
                number = Integer.parseInt(text);
            } catch (NumberFormatException nfe) {
                try {
                    number = (int) Double.parseDouble(text);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException(
                            field + " must parse as an integer of seconds, got " + value);
                }
            }
        }
        if (!allowZero && number <= 0) {
            return null;
        }
        return number;
    }

    /**
     * Fill sandbox runtime default fields; returns the normalized map (no disk write).
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> ensureSandboxRuntimeShape(Object runtime) {
        // Start from a deep copy of the defaults so each call is independent.
        Map<String, Object> out = (Map<String, Object>) deepCopy(SANDBOX_RUNTIME_DEFAULTS);
        if (!(runtime instanceof Map<?, ?>)) {
            return out;
        }
        Map<String, Object> rt = (Map<String, Object>) (Map<String, ?>) runtime;
        if (rt.containsKey("enabled")) {
            out.put("enabled", Boolean.TRUE.equals(rt.get("enabled")));
        }
        if (rt.containsKey("fallback_on_failure")) {
            out.put("fallback_on_failure", Boolean.TRUE.equals(rt.get("fallback_on_failure")));
        }
        Object rawExcluded = rt.get("excluded_commands");
        if (rawExcluded instanceof List<?> excl) {
            List<String> list = new ArrayList<>();
            for (Object p : excl) {
                String s = String.valueOf(p);
                if (!s.trim().isEmpty()) {
                    list.add(s);
                }
            }
            out.put("excluded_commands", list);
        }
        Object filesObj = rt.get("files");
        if (filesObj instanceof Map<?, ?> files) {
            Object allow = files.get("allow");
            Object deny = files.get("deny");
            Map<String, Object> filesOut = new LinkedHashMap<>();
            filesOut.put("allow", allow instanceof List<?> al ? new ArrayList<>(al) : new ArrayList<>());
            filesOut.put("deny", deny instanceof List<?> dn ? new ArrayList<>(dn) : new ArrayList<>());
            out.put("files", filesOut);
        }
        if (rt.containsKey("idle_ttl_seconds")) {
            out.put("idle_ttl_seconds", coerceOptionalPositiveInt(
                    rt.get("idle_ttl_seconds"), "sandbox.idle_ttl_seconds", false));
        }
        if (rt.containsKey("idle_check_interval")) {
            out.put("idle_check_interval", coerceOptionalPositiveInt(
                    rt.get("idle_check_interval"), "sandbox.idle_check_interval", false));
        }
        return out;
    }

    /** Return sandbox runtime current content (with defaults filled). */
    public static Map<String, Object> getSandboxRuntime() {
        Map<String, Object> cfg = getConfig();
        Object sandboxObj = cfg.get("sandbox");
        if (!(sandboxObj instanceof Map<?, ?>)) {
            return ensureSandboxRuntimeShape(null);
        }
        Map<String, Object> sandbox = castStringMap((Map<?, ?>) sandboxObj);
        Map<String, Object> raw = new LinkedHashMap<>();
        for (String key : SANDBOX_RUNTIME_KEYS) {
            if (sandbox.containsKey(key)) {
                raw.put(key, sandbox.get(key));
            }
        }
        return ensureSandboxRuntimeShape(raw);
    }

    /**
     * Normalize {@code sandbox.preserve_file_sharing_mode}.
     *
     * @param value raw value
     * @return {@code "mount"} or {@code null} (meaning "not configured")
     */
    static String normalizePreserveFileSharingMode(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim().toLowerCase();
        if (text.isEmpty()) {
            return null;
        }
        if (!VALID_PRESERVE_FILE_SHARING_MODES.contains(text)) {
            throw new IllegalArgumentException(
                    "sandbox.preserve_file_sharing_mode must be one of "
                            + VALID_PRESERVE_FILE_SHARING_MODES + ", got " + value);
        }
        return text;
    }

    /** Normalize {@code sandbox.executor}; invalid or empty falls back to {@code docker}. */
    static String normalizeYuanrongExecutor(Object value) {
        String text = value == null ? "" : String.valueOf(value).trim().toLowerCase();
        if (!VALID_YUANRONG_EXECUTORS.contains(text)) {
            return DEFAULT_YUANRONG_EXECUTOR;
        }
        return text;
    }

    /** Normalize {@code sandbox.startup_mode}; invalid or empty falls back to {@code internal}. */
    static String normalizeSandboxStartupMode(Object value) {
        String text = value == null ? "" : String.valueOf(value).trim().toLowerCase();
        if (!VALID_SANDBOX_STARTUP_MODES.contains(text)) {
            return DEFAULT_SANDBOX_STARTUP_MODE;
        }
        return text;
    }

    /** Return {@code sandbox.startup_mode} (defaults to {@code internal}). */
    public static String getSandboxStartupMode() {
        Map<String, Object> cfg = getConfig();
        Object sandboxObj = cfg.get("sandbox");
        Map<String, Object> sandbox = sandboxObj instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
        return normalizeSandboxStartupMode(sandbox.get("startup_mode"));
    }

    /**
     * Like {@link #getSandboxStartupMode()} but only returns the explicit
     * valid value written in config.yaml; missing/empty/invalid returns {@code null}.
     */
    public static String getSandboxStartupModeExplicit() {
        Map<String, Object> cfg = getConfig();
        Object sandboxObj = cfg.get("sandbox");
        Map<String, Object> sandbox = sandboxObj instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
        Object raw = sandbox.get("startup_mode");
        if (!(raw instanceof String)) {
            return null;
        }
        String text = ((String) raw).trim().toLowerCase();
        if (!VALID_SANDBOX_STARTUP_MODES.contains(text)) {
            return null;
        }
        return text;
    }

    /** Write {@code sandbox.startup_mode} to config.yaml; returns normalized value. */
    public static String updateSandboxStartupMode(String mode) {
        String normalized = normalizeSandboxStartupMode(mode);
        String rawInput = mode == null ? "" : mode.trim().toLowerCase();
        if (!VALID_SANDBOX_STARTUP_MODES.contains(rawInput)) {
            throw new IllegalArgumentException(
                    "startup_mode must be one of " + VALID_SANDBOX_STARTUP_MODES + ", got " + mode);
        }
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object sandboxObj = data.get("sandbox");
        Map<String, Object> sandbox = sandboxObj instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
        sandbox.put("startup_mode", normalized);
        data.put("sandbox", sandbox);
        dumpYamlRoundTrip(cf, data);
        return normalized;
    }

    /**
     * {@code true} when the parameter should be interpreted as a filename under
     * {@code jiuwenbox/configs/}. No path separators → bare filename.
     */
    private static boolean looksLikeBareFilename(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        if (value.contains("/") || value.contains("\\")) {
            return false;
        }
        Path p = Path.of(value);
        try {
            p = p.toAbsolutePath();
            // toAbsolutePath on a bare filename resolves to CWD; a bare filename
            // is still bare (no separator in the input). The check is redundant
            // after the separator guard, but mirrors Python's is_absolute() test.
        } catch (Exception ignored) {
            // invalid path chars; treat as bare
        }
        return !p.isAbsolute() || (value.indexOf('/') < 0 && value.indexOf('\\') < 0);
    }

    /**
     * Probe for a {@code jiuwenbox/configs/} directory. Java does not have an
     * equivalent of Python's {@code import jiuwenbox}; we scan the workspace
     * tree and the classpath resource root.
     */
    private static Path jiuwenboxConfigsDir() {
        // Try classpath resource /configs or /config
        URL cpUrl = Config.class.getClassLoader().getResource("config.yaml");
        if (cpUrl != null && "file".equals(cpUrl.getProtocol())) {
            try {
                Path resourcesDir = Path.of(cpUrl.toURI()).getParent();
                Path candidate1 = resourcesDir.resolve("jiuwenbox").resolve("src").resolve("jiuwenbox").resolve("configs");
                Path candidate2 = resourcesDir.resolve("jiuwenbox").resolve("configs");
                if (Files.isDirectory(candidate1)) {
                    return candidate1;
                }
                if (Files.isDirectory(candidate2)) {
                    return candidate2;
                }
            } catch (Exception ignored) {
                // fall through
            }
        }
        // Best-effort: scan workspace for jiuwenbox/configs
        Path workspace = Paths.getUserWorkspaceDir();
        Path[] candidates = {
                workspace.resolve("jiuwenbox").resolve("src").resolve("jiuwenbox").resolve("configs"),
                workspace.resolve("jiuwenbox").resolve("configs"),
        };
        for (Path c : candidates) {
            if (Files.isDirectory(c)) {
                return c;
            }
        }
        return null;
    }

    /**
     * Resolve {@code sandbox.policy_file} to a host absolute path.
     *
     * @param value raw policy file string (or null)
     * @return resolved absolute path, or {@code null} when not configurable
     */
    public static Path resolveSandboxPolicyPath(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        String text = value.trim();
        if (text.isEmpty()) {
            return null;
        }
        // Expand ~ and $VAR
        text = expandUser(expandVars(text));
        if (looksLikeBareFilename(text)) {
            Path configsDir = jiuwenboxConfigsDir();
            if (configsDir == null) {
                return null;
            }
            return configsDir.resolve(text).toAbsolutePath().normalize();
        }
        return Path.of(text).toAbsolutePath().normalize();
    }

    /** Return {@code sandbox.policy_file} raw string (empty when not configured). */
    public static String getSandboxPolicyFile() {
        Map<String, Object> cfg = getConfig();
        Object sandboxObj = cfg.get("sandbox");
        Map<String, Object> sandbox = sandboxObj instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
        Object pf = sandbox.get("policy_file");
        return pf == null ? "" : String.valueOf(pf).trim();
    }

    /**
     * Return {@code sandbox.policy_file} resolved absolute path; falls back to
     * {@code code-agent-policy.yaml} when not configured.
     */
    public static Path getSandboxPolicyPath() {
        String raw = getSandboxPolicyFile();
        if (raw.isEmpty()) {
            raw = DEFAULT_SANDBOX_POLICY_FILE;
        }
        return resolveSandboxPolicyPath(raw);
    }

    /** Write {@code sandbox.policy_file} to config.yaml; returns normalized string. */
    public static String updateSandboxPolicyFile(String value) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("policy_file must be non-empty");
        }
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object sandboxObj = data.get("sandbox");
        Map<String, Object> sandbox = sandboxObj instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
        sandbox.put("policy_file", text);
        data.put("sandbox", sandbox);
        dumpYamlRoundTrip(cf, data);
        return text;
    }

    /**
     * Return {@code sandbox.url} / {@code sandbox.type} / {@code sandbox.preserve_file_sharing_mode}
     * / {@code sandbox.startup_mode} / {@code sandbox.policy_file}, plus yuanrong knobs.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> getSandboxEndpoint() {
        Map<String, Object> cfg = getConfig();
        Object sandboxObj = cfg.get("sandbox");
        Map<String, Object> sandbox = sandboxObj instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
        String mode = normalizePreserveFileSharingMode(sandbox.get("preserve_file_sharing_mode"));
        String sandboxType = sandbox.get("type") == null ? "" : String.valueOf(sandbox.get("type")).trim();
        String url = sandbox.get("url") == null ? "" : String.valueOf(sandbox.get("url")).trim();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("url", url);
        result.put("type", sandboxType);
        result.put("preserve_file_sharing_mode", mode == null ? "" : mode);
        result.put("startup_mode", normalizeSandboxStartupMode(sandbox.get("startup_mode")));
        result.put("policy_file", sandbox.get("policy_file") == null ? "" : String.valueOf(sandbox.get("policy_file")).trim());
        if ("yuanrong".equals(sandboxType)) {
            if (url.isEmpty()) {
                result.put("url", DEFAULT_YUANRONG_URL);
            }
            result.put("executor", normalizeYuanrongExecutor(sandbox.get("executor")));
            for (String key : YUANRONG_ENDPOINT_OPTIONAL_KEYS) {
                if (sandbox.containsKey(key)) {
                    result.put(key, sandbox.get(key));
                }
            }
        }
        return result;
    }

    /**
     * Write {@code sandbox.url} / {@code sandbox.type} and optional knobs to
     * config.yaml; returns the actually-written field set.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> updateSandboxEndpoint(
            String url, String sandboxType,
            String preserveFileSharingMode, String startupMode, String policyFile,
            String executor, String image, String workdir, List<Object> mounts,
            Integer cpu, Integer cpuLimit, Integer memory, Integer memLimit,
            Map<String, Object> rootfs) {
        String urlValue = url == null ? "" : url.trim();
        String typeValue = sandboxType == null ? "" : sandboxType.trim();
        if (urlValue.isEmpty() || typeValue.isEmpty()) {
            throw new IllegalArgumentException("sandbox url and type must be non-empty");
        }
        String modeValue = normalizePreserveFileSharingMode(preserveFileSharingMode);

        String startupValue = null;
        if (startupMode != null) {
            String rawStartup = startupMode.trim().toLowerCase();
            if (!VALID_SANDBOX_STARTUP_MODES.contains(rawStartup)) {
                throw new IllegalArgumentException(
                        "startup_mode must be one of " + VALID_SANDBOX_STARTUP_MODES + ", got " + startupMode);
            }
            startupValue = rawStartup;
        }

        String policyValue = null;
        if (policyFile != null) {
            String policyText = policyFile.trim();
            if (policyText.isEmpty()) {
                throw new IllegalArgumentException("policy_file must be non-empty when provided");
            }
            policyValue = policyText;
        }

        String executorValue = null;
        if (executor != null) {
            executorValue = normalizeYuanrongExecutor(executor);
        }

        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object sandboxObj = data.get("sandbox");
        Map<String, Object> sandbox = sandboxObj instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
        sandbox.put("url", urlValue);
        sandbox.put("type", typeValue);
        if (modeValue != null) {
            sandbox.put("preserve_file_sharing_mode", modeValue);
        }
        if (startupValue != null) {
            sandbox.put("startup_mode", startupValue);
        }
        if (policyValue != null) {
            sandbox.put("policy_file", policyValue);
        }
        if (executorValue != null) {
            sandbox.put("executor", executorValue);
        }

        Map<String, Object> optionalWrites = new LinkedHashMap<>();
        if (image != null) {
            optionalWrites.put("image", image.trim());
        }
        if (workdir != null) {
            optionalWrites.put("workdir", workdir.trim());
        }
        if (mounts != null) {
            optionalWrites.put("mounts", mounts);
        }
        if (cpu != null) {
            optionalWrites.put("cpu", cpu);
        }
        if (cpuLimit != null) {
            optionalWrites.put("cpu_limit", cpuLimit);
        }
        if (memory != null) {
            optionalWrites.put("memory", memory);
        }
        if (memLimit != null) {
            optionalWrites.put("mem_limit", memLimit);
        }
        if (rootfs != null) {
            optionalWrites.put("rootfs", rootfs);
        }
        for (Map.Entry<String, Object> e : optionalWrites.entrySet()) {
            sandbox.put(e.getKey(), e.getValue());
        }
        data.put("sandbox", sandbox);
        dumpYamlRoundTrip(cf, data);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("url", urlValue);
        result.put("type", typeValue);
        if (modeValue != null) {
            result.put("preserve_file_sharing_mode", modeValue);
        }
        if (startupValue != null) {
            result.put("startup_mode", startupValue);
        }
        if (policyValue != null) {
            result.put("policy_file", policyValue);
        }
        if (executorValue != null) {
            result.put("executor", executorValue);
        }
        result.putAll(optionalWrites);
        return result;
    }

    /** Return {@code sandbox.preserve_file_sharing_mode} (or {@code null} when not configured). */
    public static String getSandboxPreserveFileSharingMode() {
        Map<String, Object> cfg = getConfig();
        Object sandboxObj = cfg.get("sandbox");
        Map<String, Object> sandbox = sandboxObj instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
        return normalizePreserveFileSharingMode(sandbox.get("preserve_file_sharing_mode"));
    }

    /** Return the effective {@code preserve_file_sharing_mode} (configured or default {@code mount}). */
    public static String resolvePreserveFileSharingModeDefault() {
        String configured = getSandboxPreserveFileSharingMode();
        return configured != null ? configured : DEFAULT_PRESERVE_FILE_SHARING_MODE;
    }

    /** Write {@code sandbox.preserve_file_sharing_mode}; returns normalized value. */
    public static String updateSandboxPreserveFileSharingMode(String mode) {
        String normalized = normalizePreserveFileSharingMode(mode);
        if (normalized == null) {
            throw new IllegalArgumentException(
                    "preserve_file_sharing_mode must be one of " + VALID_PRESERVE_FILE_SHARING_MODES);
        }
        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object sandboxObj = data.get("sandbox");
        Map<String, Object> sandbox = sandboxObj instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
        sandbox.put("preserve_file_sharing_mode", normalized);
        data.put("sandbox", sandbox);
        dumpYamlRoundTrip(cf, data);
        return normalized;
    }

    /**
     * Merge a patch into sandbox runtime fields, write back to YAML, return the
     * full merged runtime.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> updateSandboxRuntime(Map<String, Object> patch) {
        if (patch == null) {
            throw new IllegalArgumentException("patch must be an object");
        }
        Map<String, Object> current = getSandboxRuntime();
        Map<String, Object> merged = new LinkedHashMap<>((Map<String, Object>) deepCopy(current));

        if (patch.containsKey("enabled")) {
            merged.put("enabled", Boolean.TRUE.equals(patch.get("enabled")));
        }
        if (patch.containsKey("fallback_on_failure")) {
            merged.put("fallback_on_failure", Boolean.TRUE.equals(patch.get("fallback_on_failure")));
        }
        if (patch.containsKey("excluded_commands")) {
            Object value = patch.get("excluded_commands");
            if (!(value instanceof List<?>)) {
                throw new IllegalArgumentException("excluded_commands must be a list");
            }
            List<String> list = new ArrayList<>();
            for (Object p : (List<?>) value) {
                String s = String.valueOf(p);
                if (!s.trim().isEmpty()) {
                    list.add(s);
                }
            }
            merged.put("excluded_commands", list);
        }
        if (patch.containsKey("files")) {
            Object filesObj = patch.get("files");
            if (filesObj == null) {
                filesObj = new LinkedHashMap<>();
            }
            if (!(filesObj instanceof Map<?, ?>)) {
                throw new IllegalArgumentException("files must be an object");
            }
            Map<String, Object> files = castStringMap((Map<?, ?>) filesObj);
            Object allow = files.get("allow");
            Object deny = files.get("deny");
            Map<String, Object> currentFiles = (Map<String, Object>) merged.get("files");
            Map<String, Object> filesOut = new LinkedHashMap<>();
            filesOut.put("allow", allow instanceof List<?> al ? new ArrayList<>(al) : currentFiles.get("allow"));
            filesOut.put("deny", deny instanceof List<?> dn ? new ArrayList<>(dn) : currentFiles.get("deny"));
            merged.put("files", filesOut);
        }
        if (patch.containsKey("idle_ttl_seconds")) {
            merged.put("idle_ttl_seconds", coerceOptionalPositiveInt(
                    patch.get("idle_ttl_seconds"), "sandbox.idle_ttl_seconds", false));
        }
        if (patch.containsKey("idle_check_interval")) {
            merged.put("idle_check_interval", coerceOptionalPositiveInt(
                    patch.get("idle_check_interval"), "sandbox.idle_check_interval", false));
        }

        Path cf = Paths.getConfigFile();
        Map<String, Object> data = loadYamlRoundTrip(cf);
        Object sandboxObj = data.get("sandbox");
        Map<String, Object> sandbox = sandboxObj instanceof Map<?, ?> m ? castStringMap(m) : new LinkedHashMap<>();
        // Write flat runtime fields; refresh the full set each update so YAML shape stays stable.
        for (String key : SANDBOX_RUNTIME_KEYS) {
            sandbox.put(key, merged.get(key));
        }
        data.put("sandbox", sandbox);
        dumpYamlRoundTrip(cf, data);
        return merged;
    }

    // ---------- helpers ----------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        if (o instanceof Map<?, ?> m) {
            return (Map<String, Object>) (Map<String, ?>) m;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castStringMap(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            out.put(String.valueOf(e.getKey()), e.getValue());
        }
        return out;
    }

    private static String strOrEmpty(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static String normalizeLang(String lang) {
        String n = String.valueOf(lang == null ? "zh" : lang).trim().toLowerCase();
        return ("zh".equals(n) || "en".equals(n)) ? n : "zh";
    }

    /** Expand a leading {@code ~} to the user home directory (mirrors {@code os.path.expanduser}). */
    private static String expandUser(String text) {
        if (text == null || text.isEmpty() || text.charAt(0) != '~') {
            return text;
        }
        if (text.length() == 1 || text.charAt(1) == '/' || text.charAt(1) == '\\') {
            return System.getProperty("user.home") + text.substring(1);
        }
        // ~user/ form: not supported on Java; return as-is
        return text;
    }

    /** Expand {@code $VAR} and {@code ${VAR}} references from the environment. */
    private static String expandVars(String text) {
        if (text == null || text.isEmpty() || text.indexOf('$') < 0) {
            return text;
        }
        Matcher m = ENV_PATTERN.matcher(text);
        if (!m.find()) {
            // also support bare $VAR (no braces)
            return expandBareEnvVars(text);
        }
        StringBuffer sb = new StringBuffer();
        m.reset();
        while (m.find()) {
            String varName = m.group(1);
            String def = m.group(2);
            String current = System.getenv(varName);
            String replacement;
            if (def != null) {
                replacement = (current == null || current.isEmpty()) ? def : current;
            } else {
                replacement = current != null ? current : "";
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static final Pattern BARE_ENV_PATTERN = Pattern.compile("\\$([A-Za-z_][A-Za-z0-9_]*)");

    private static String expandBareEnvVars(String text) {
        Matcher m = BARE_ENV_PATTERN.matcher(text);
        if (!m.find()) {
            return text;
        }
        StringBuffer sb = new StringBuffer();
        m.reset();
        while (m.find()) {
            String varName = m.group(1);
            String val = System.getenv(varName);
            m.appendReplacement(sb, Matcher.quoteReplacement(val != null ? val : ""));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String requireNonEmptyString(Object value, String fieldName) {
        String text = String.valueOf(value == null ? "" : value).trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException(fieldName + " must be non-empty");
        }
        return text;
    }

    private static Map<String, Object> newLinkedHashMap(String key, Object value) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(key, value);
        return m;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> deepCopyList(List<?> l) {
        List<Object> out = new ArrayList<>(l.size());
        for (Object o : l) {
            out.add(deepCopy(o));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Object deepCopy(Object o) {
        if (o instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                out.put(String.valueOf(e.getKey()), deepCopy(e.getValue()));
            }
            return out;
        }
        if (o instanceof List<?> l) {
            return deepCopyList(l);
        }
        return o;
    }

    private static Map<String, Object> deepCopyMap(Map<String, Object> m) {
        @SuppressWarnings("unchecked")
        Map<String, Object> out = (Map<String, Object>) deepCopy(m);
        return out;
    }

    /** Get a string-valued key from a wildcard-typed map, defaulting to {@code def}. */
    private static Object getOrDefault(Map<?, ?> m, String key, Object def) {
        Object v = m.get(key);
        return v != null ? v : def;
    }
}
