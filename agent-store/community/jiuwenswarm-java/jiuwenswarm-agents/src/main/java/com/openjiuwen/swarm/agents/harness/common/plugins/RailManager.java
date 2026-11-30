/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.plugins;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Paths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Rail Extension Manager - manages user-defined Rail extensions.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.plugins.rail_manager}.
 *
 * <p>Python uses {@code importlib} for dynamic module loading. Java uses
 * {@link URLClassLoader} to load compiled {@code .class} files from the
 * extension directory. Since extensions are Python {@code .py} files,
 * dynamic loading in Java requires a class file or jar — the {@code loadRailClass}
 * method is stubbed (risk decision 9: dynamic Python code loading has no
 * direct Java equivalent without a scripting engine).
 */
public final class RailManager {

    private static final Logger LOG = LoggerFactory.getLogger(RailManager.class);

    private static volatile RailManager instance;

    private final Path extensionsDir;
    private final Path configFile;
    private Map<String, RailExtension> extensions = new LinkedHashMap<>();
    private final Set<String> registeredRails = new HashSet<>();
    private Object agentInstance;
    private final Map<String, Object> railInstances = new HashMap<>();

    private RailManager() {
        this.extensionsDir = Paths.getAgentWorkspaceDir().resolve("extensions");
        this.configFile = extensionsDir.resolve("extensions_config.json");
        try {
            Files.createDirectories(extensionsDir);
        } catch (IOException e) {
            LOG.warn("[RailManager] Failed to create extensions dir: {}", e.getMessage());
        }
        loadConfig();
        LOG.info("[RailManager] 初始化完成，扩展目录: {}", extensionsDir);
    }

    public static RailManager getInstance() {
        if (instance == null) {
            synchronized (RailManager.class) {
                if (instance == null) {
                    instance = new RailManager();
                }
            }
        }
        return instance;
    }

    // ── RailExtension ───────────────────────────────────────────

    public static final class RailExtension {

        public String name;
        public String className = "CustomRail";
        public boolean enabled = true;
        public String description = "";
        public int priority = 50;

        public RailExtension() {
        }

        public RailExtension(String name, String className, boolean enabled,
                             String description, int priority) {
            this.name = name;
            this.className = className;
            this.enabled = enabled;
            this.description = description;
            this.priority = priority;
        }

        public Map<String, Object> toDict() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("class_name", className);
            m.put("enabled", enabled);
            m.put("description", description);
            m.put("priority", priority);
            return m;
        }

        @SuppressWarnings("unchecked")
        public static RailExtension fromDict(Map<String, Object> data) {
            RailExtension ext = new RailExtension();
            ext.name = String.valueOf(data.get("name"));
            Object cn = data.get("class_name");
            ext.className = cn != null ? String.valueOf(cn) : "CustomRail";
            Object en = data.get("enabled");
            ext.enabled = en == null || Boolean.parseBoolean(String.valueOf(en));
            Object desc = data.get("description");
            ext.description = desc != null ? String.valueOf(desc) : "";
            Object pr = data.get("priority");
            ext.priority = pr instanceof Number n ? n.intValue() : 50;
            return ext;
        }
    }

    // ── Config load/save ────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private void loadConfig() {
        if (!Files.isRegularFile(configFile)) {
            extensions = new LinkedHashMap<>();
            return;
        }
        try {
            String text = Files.readString(configFile, StandardCharsets.UTF_8);
            Map<String, Object> data = Json.parseMap(text);
            if (data == null) {
                extensions = new LinkedHashMap<>();
                return;
            }
            Map<String, RailExtension> loaded = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : data.entrySet()) {
                if (e.getValue() instanceof Map<?, ?> em) {
                    loaded.put(e.getKey(), RailExtension.fromDict((Map<String, Object>) (Map<?, ?>) em));
                }
            }
            extensions = loaded;
            LOG.info("[RailManager] 加载了 {} 个扩展配置", extensions.size());
        } catch (Exception e) {
            LOG.error("[RailManager] 加载配置文件失败: {}", e.getMessage());
            extensions = new LinkedHashMap<>();
        }
    }

    private void saveConfig() {
        try {
            Map<String, Object> data = new LinkedHashMap<>();
            for (Map.Entry<String, RailExtension> e : extensions.entrySet()) {
                data.put(e.getKey(), e.getValue().toDict());
            }
            Files.createDirectories(configFile.getParent());
            Files.writeString(configFile, Json.stringifyPretty(data), StandardCharsets.UTF_8);
            LOG.debug("[RailManager] 保存配置文件成功");
        } catch (Exception e) {
            LOG.error("[RailManager] 保存配置文件失败: {}", e.getMessage());
            throw new RuntimeException(e);
        }
    }

    // ── Public API ──────────────────────────────────────────────

    public List<Map<String, Object>> listExtensions() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (RailExtension ext : extensions.values()) {
            result.add(ext.toDict());
        }
        return result;
    }

    public List<Map<String, Object>> getExtensions() {
        return listExtensions();
    }

    /**
     * Import a new Rail extension (folder structure).
     */
    public Map<String, Object> importExtension(String folderPath) {
        Path sourcePath = Path.of(folderPath);
        if (!Files.isDirectory(sourcePath)) {
            throw new IllegalArgumentException("文件夹不存在或不是目录: " + folderPath);
        }

        String name = sourcePath.getFileName().toString();
        if (!isValidIdentifier(name)) {
            throw new IllegalArgumentException("文件夹名称 '" + name + "' 必须是有效的英文标识符");
        }

        if (extensions.containsKey(name)) {
            throw new IllegalArgumentException("扩展 '" + name + "' 已存在");
        }

        Path pluginFile = sourcePath.resolve("rail.py");
        if (!Files.isRegularFile(pluginFile)) {
            throw new IllegalArgumentException("扩展文件夹必须包含 rail.py 文件");
        }

        try {
            String pluginContent = Files.readString(pluginFile, StandardCharsets.UTF_8);
            validateRailFile(pluginContent, name);
        } catch (IOException e) {
            throw new IllegalArgumentException("rail.py 验证失败", e);
        }

        Path destPath = extensionsDir.resolve(name);
        try {
            if (Files.isDirectory(destPath)) {
                deleteRecursively(destPath);
            }
            copyRecursively(sourcePath, destPath);
            LOG.info("[RailManager] 复制文件夹成功: {} -> {}", sourcePath, destPath);
        } catch (IOException e) {
            LOG.error("[RailManager] 复制文件夹失败: {}", e.getMessage());
            throw new RuntimeException(e);
        }

        String pluginContent;
        try {
            pluginContent = Files.readString(pluginFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            pluginContent = "";
        }
        String className = extractClassName(pluginContent, name);
        String description = extractDescription(pluginContent);
        int priority = extractPriority(pluginContent);

        RailExtension ext = new RailExtension(name, className, false, description, priority);
        extensions.put(name, ext);
        saveConfig();

        LOG.info("[RailManager] 导入扩展成功: {}", name);
        return ext.toDict();
    }

    public boolean deleteExtension(String name) {
        if (!extensions.containsKey(name)) {
            throw new IllegalArgumentException("扩展 '" + name + "' 不存在");
        }
        if (registeredRails.contains(name)) {
            registeredRails.remove(name);
            LOG.info("[RailManager] 扩展 '{}' 从已注册集合中移除", name);
        }
        railInstances.remove(name);

        Path folderPath = extensionsDir.resolve(name);
        if (Files.exists(folderPath)) {
            try {
                deleteRecursively(folderPath);
            } catch (IOException e) {
                LOG.error("[RailManager] 删除文件夹失败: {}", e.getMessage());
                throw new RuntimeException(e);
            }
        }

        extensions.remove(name);
        saveConfig();
        LOG.info("[RailManager] 删除扩展成功: {}", name);
        return true;
    }

    public Map<String, Object> toggleExtension(String name, boolean enabled) {
        RailExtension ext = extensions.get(name);
        if (ext == null) {
            throw new IllegalArgumentException("扩展 '" + name + "' 不存在");
        }
        ext.enabled = enabled;
        saveConfig();
        LOG.info("[RailManager] 切换扩展状态（配置文件）: {} -> {}", name, enabled);
        return ext.toDict();
    }

    public void setAgentInstance(Object agentInstance) {
        this.agentInstance = agentInstance;
        LOG.info("[RailManager] DeepAgent 实例已设置");
    }

    /**
     * Hot-reload rail: register or unregister rail instance based on enabled.
     *
     * <p>Risk decision 9: agent.registerRail/unregisterRail requires the
     * agent-core-java interface. For now, stubbed with a warning log.
     */
    public void hotReloadRail(String name, boolean enabled) {
        RailExtension ext = extensions.get(name);
        if (ext == null) {
            throw new IllegalArgumentException("扩展 '" + name + "' 不存在");
        }
        if (agentInstance == null) {
            throw new IllegalArgumentException("DeepAgent 实例未设置，请先调用 set_agent_instance()");
        }

        if (enabled) {
            if (registeredRails.contains(name)) {
                LOG.warn("[RailManager] 扩展 '{}' 已注册，跳过", name);
                return;
            }
            try {
                Object railInstance = loadRailInstanceWithoutEnabledCheck(name);
                // TODO: Wire agentInstance.registerRail(railInstance)
                registeredRails.add(name);
                LOG.info("[RailManager] 成功注册 rail 扩展: {}", name);
            } catch (Exception e) {
                LOG.error("[RailManager] 注册 rail 扩展失败: {}, 错误: {}", name, e.getMessage());
                throw new RuntimeException(e);
            }
        } else {
            if (!registeredRails.contains(name)) {
                LOG.warn("[RailManager] 扩展 {} 未注册，跳过", name);
                return;
            }
            try {
                Object railInstance = loadRailInstanceWithoutEnabledCheck(name);
                // TODO: Wire agentInstance.unregisterRail(railInstance)
                registeredRails.remove(name);
                LOG.info("[RailManager] 成功注销 rail 扩展: {}", name);
            } catch (Exception e) {
                LOG.error("[RailManager] 注销 rail 扩展失败: {}, 错误: {}", name, e.getMessage());
                throw new RuntimeException(e);
            }
        }
    }

    public boolean isRailRegistered(String name) {
        return registeredRails.contains(name);
    }

    public Set<String> getRegisteredRailNames() {
        return new HashSet<>(registeredRails);
    }

    // ── Rail loading ────────────────────────────────────────────

    public Object loadRailInstance(String name) {
        RailExtension ext = extensions.get(name);
        if (ext == null) {
            throw new IllegalArgumentException("扩展 '" + name + "' 不存在");
        }
        if (!ext.enabled) {
            throw new IllegalArgumentException("扩展 '" + name + "' 未启用");
        }
        return loadRailInstanceImpl(name);
    }

    public Object loadRailInstanceWithoutEnabledCheck(String name) {
        if (!extensions.containsKey(name)) {
            throw new IllegalArgumentException("扩展 '" + name + "' 不存在");
        }
        return loadRailInstanceImpl(name);
    }

    /**
     * Load rail instance (cached: main agent's rail is only instantiated once).
     */
    private Object loadRailInstanceImpl(String name) {
        if (railInstances.containsKey(name)) {
            LOG.debug("[RailManager] 返回缓存的 Rail 实例: {}", name);
            return railInstances.get(name);
        }
        Class<?> railClass = loadRailClass(name);
        try {
            Constructor<?> ctor = railClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object instance = ctor.newInstance();
            railInstances.put(name, instance);
            LOG.info("[RailManager] 加载并缓存 Rail 实例成功: {}", name);
            return instance;
        } catch (Exception e) {
            throw new RuntimeException("Failed to instantiate rail " + name + ": " + e.getMessage(), e);
        }
    }

    /**
     * Create a fresh rail instance for team sub-agent (no cache, new each time).
     */
    public Object createFreshRailInstance(String name) {
        if (!extensions.containsKey(name)) {
            throw new IllegalArgumentException("扩展 '" + name + "' 不存在");
        }
        Class<?> railClass = loadRailClass(name);
        try {
            Constructor<?> ctor = railClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object instance = ctor.newInstance();
            LOG.debug("[RailManager] 创建新 Rail 实例（team 专用）: {}", name);
            return instance;
        } catch (Exception e) {
            throw new RuntimeException("Failed to instantiate rail " + name + ": " + e.getMessage(), e);
        }
    }

    /**
     * Load the Rail class (not instantiated, not cached).
     *
     * <p>Risk decision 9: Python uses {@code importlib} to load {@code .py}
     * files dynamically. Java cannot load Python source. The equivalent in
     * Java requires compiled {@code .class} files or a JAR in the extension
     * directory, loaded via {@link URLClassLoader}. This method loads from
     * {@code <extensions_dir>/<name>/} as a classpath root.
     */
    private Class<?> loadRailClass(String name) {
        RailExtension ext = extensions.get(name);
        Path folderPath = extensionsDir.resolve(name);
        Path classFile = folderPath.resolve(ext.className + ".class");
        if (!Files.isRegularFile(classFile)) {
            throw new IllegalArgumentException(
                    "扩展类文件 '" + name + "/" + ext.className + ".class' 不存在");
        }
        try {
            URL[] urls = {folderPath.toUri().toURL()};
            try (URLClassLoader loader = new URLClassLoader(urls, getClass().getClassLoader())) {
                return loader.loadClass(ext.className);
            }
        } catch (Exception e) {
            LOG.error("[RailManager] 加载 Rail 类失败: {}, 错误: {}", name, e.getMessage());
            throw new RuntimeException("Failed to load rail class " + name + ": " + e.getMessage(), e);
        }
    }

    // ── Validation / extraction ─────────────────────────────────

    private static final Pattern CLASS_PATTERN = Pattern.compile(
            "class\\s+(\\w+Rail)\\s*\\(\\s*(DeepAgentRail|AgentRail)\\s*\\)");
    private static final Pattern DOC_STRING_PATTERN = Pattern.compile(
            "class\\s+\\w+Rail[^:]*:\\s*\"\"\"([^\"]*?)\"\"\"");
    private static final Pattern PRIORITY_PATTERN = Pattern.compile(
            "priority\\s*:\\s*int\\s*=\\s*(\\d+)");

    static void validateRailFile(String fileStr, String name) {
        boolean hasRequiredImport = fileStr.contains("DeepAgentRail") || fileStr.contains("AgentRail");
        if (!hasRequiredImport) {
            throw new IllegalArgumentException("文件必须包含对 DeepAgentRail 或 AgentRail 的导入");
        }
    }

    static String extractClassName(String fileStr, String defaultName) {
        Matcher m = CLASS_PATTERN.matcher(fileStr);
        if (m.find()) {
            return m.group(1);
        }
        return capitalize(defaultName) + "Rail";
    }

    static String extractDescription(String fileStr) {
        Matcher m = DOC_STRING_PATTERN.matcher(fileStr);
        if (m.find()) {
            return m.group(1).strip();
        }
        return "";
    }

    static int extractPriority(String fileStr) {
        Matcher m = PRIORITY_PATTERN.matcher(fileStr);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException e) {
                return 50;
            }
        }
        return 50;
    }

    // ── Utility ──────────────────────────────────────────────────

    private static boolean isValidIdentifier(String s) {
        if (s.isEmpty()) {
            return false;
        }
        if (!Character.isLetter(s.charAt(0)) && s.charAt(0) != '_') {
            return false;
        }
        for (int i = 1; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '_') {
                return false;
            }
        }
        return true;
    }

    private static String capitalize(String s) {
        if (s.isEmpty()) {
            return s;
        }
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (Files.isDirectory(path)) {
            try (Stream<Path> stream = Files.list(path)) {
                for (Path child : stream.toList()) {
                    deleteRecursively(child);
                }
            }
        }
        Files.delete(path);
    }

    private static void copyRecursively(Path source, Path target) throws IOException {
        Files.createDirectories(target);
        try (Stream<Path> stream = Files.list(source)) {
            for (Path child : stream.toList()) {
                Path targetChild = target.resolve(child.getFileName());
                if (Files.isDirectory(child)) {
                    copyRecursively(child, targetChild);
                } else {
                    Files.copy(child, targetChild, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }
}
