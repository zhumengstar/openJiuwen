/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.plugin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.openjiuwen.core.common.utils.IsolatedActions;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.core.foundation.tool.mcp.McpToolCard;
import com.openjiuwen.core.foundation.tool.mcp.client.StdioClient;
import com.openjiuwen.da.config.DaProperties;
import com.openjiuwen.da.tools.ToolArgs;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.tools.ToolOutput;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/**
 * 插件 JS 工具的固定快照与 stdio 运行时属主。
 *
 * @since 0.1.4
 */
public final class DaPluginTools implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaPluginTools.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String HOST_RESOURCE = "/plugin-runtime/tool-host.mjs";
    private static final float DISCONNECT_TIMEOUT_SECONDS = 5.0f;
    private static final AtomicInteger SERVER_SEQUENCE = new AtomicInteger();

    private final List<PluginStartup> startups;
    private final List<Tool> tools;
    private volatile boolean isClosed;

    private DaPluginTools(List<PluginStartup> startups) {
        this.startups = List.copyOf(startups);
        this.tools = startups.stream().flatMap(startup -> startup.tools.stream()).toList();
    }

    /**
     * 创建不含运行时的空工具集。
     *
     * @return 空工具集
     */
    public static DaPluginTools none() {
        return new DaPluginTools(List.of());
    }

    /**
     * 启动插件工具宿主并发现固定工具快照。
     *
     * @param definitions 插件工具模块定义
     * @param properties 插件运行时配置
     * @return 插件工具集
     */
    public static DaPluginTools start(List<DaPluginLoader.ToolDefinition> definitions,
            DaProperties.Plugins properties) {
        if (definitions.isEmpty()) {
            return none();
        }
        List<PluginStartup> startups = new ArrayList<>();
        for (List<DaPluginLoader.ToolDefinition> pluginDefinitions : groupByPlugin(definitions).values()) {
            startPlugin(pluginDefinitions, properties).ifPresent(startups::add);
        }
        return new DaPluginTools(startups);
    }

    /**
     * 将固定工具快照挂载到一个 Agent 实例。
     *
     * @param agent 目标 Agent
     */
    public void attach(DeepAgent agent) {
        if (isClosed) {
            LOGGER.warn("plugin tools attach skipped because runtime is closed");
            return;
        }
        for (Tool tool : tools) {
            IsolatedActions.runIsolated(() -> agent.registerHarnessTool(tool)).ifPresent(error ->
                    LOGGER.warn("plugin tool registration skipped tool={} cause={}",
                            tool.getCard().getName(), error.getMessage()));
        }
    }

    /**
     * 关闭全部插件宿主并清理临时文件。
     */
    @Override
    public void close() {
        if (isClosed) {
            return;
        }
        isClosed = true;
        for (PluginStartup startup : startups) {
            startup.close();
        }
    }

    int toolCount() {
        return tools.size();
    }

    private static Map<String, List<DaPluginLoader.ToolDefinition>> groupByPlugin(
            List<DaPluginLoader.ToolDefinition> definitions) {
        Map<String, List<DaPluginLoader.ToolDefinition>> grouped = new LinkedHashMap<>();
        for (DaPluginLoader.ToolDefinition definition : definitions) {
            String key = definition.pluginName() + "\n" + definition.pluginRoot();
            grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(definition);
        }
        return grouped;
    }

    private static Optional<PluginStartup> startPlugin(List<DaPluginLoader.ToolDefinition> definitions,
            DaProperties.Plugins properties) {
        PluginStartup startup = new PluginStartup();
        Optional<Throwable> failure = IsolatedActions.runIsolated(() -> {
            startup.start(definitions, properties);
            return null;
        });
        if (failure.isPresent()) {
            startup.close();
            LOGGER.warn("plugin tool runtime degraded plugin={} cause={}",
                    definitions.get(0).pluginName(), failure.get().getMessage());
            return Optional.empty();
        }
        return Optional.of(startup);
    }

    private static LocalFunction toolAdapter(StdioClient client, McpToolCard card, float timeout) {
        card.setId(card.getName());
        return new LocalFunction(card,
                (LocalFunction.ContextFunction) (inputs, kwargs) -> invokeTool(
                        client, card.getName(), inputs, timeout));
    }

    private static Object invokeTool(StdioClient client, String name, Map<String, Object> inputs, float timeout) {
        AtomicReference<Object> outcome = new AtomicReference<>();
        Optional<Throwable> failure = IsolatedActions.runIsolated(() -> {
            Object raw = client.callTool(name, inputs, timeout);
            outcome.set(ToolOutput.success(parseResult(raw)));
            return null;
        });
        if (failure.isPresent()) {
            return ToolArgs.fail("Plugin tool " + name + " failed: " + failure.get().getMessage());
        }
        Object result = outcome.get();
        return result == null ? ToolArgs.fail("Plugin tool returned no result") : result;
    }

    private static Object parseResult(Object raw) {
        if (raw instanceof String text) {
            try {
                Object value = MAPPER.readValue(text, Object.class);
                return value == null ? NullNode.getInstance() : value;
            } catch (IOException ex) {
                return text;
            }
        }
        return raw == null ? NullNode.getInstance() : raw;
    }

    private static McpServerConfig serverConfig(List<DaPluginLoader.ToolDefinition> definitions,
            DaProperties.Plugins properties, Path hostFile, Path specFile) throws IOException {
        DaPluginLoader.ToolDefinition first = definitions.get(0);
        String executable = runtimeExecutable(properties);
        String serverId = "da-plugin-" + SERVER_SEQUENCE.incrementAndGet();
        Map<String, Object> params = Map.of("command", executable,
                "args", List.of(hostFile.toString(), specFile.toString()),
                "cwd", first.pluginRoot().toString());
        return McpServerConfig.builder().serverId(serverId).serverName("da-plugin-" + first.pluginName())
                .serverPath(executable).clientType("stdio").params(params)
                .connectTimeoutSeconds((double) properties.getStartupTimeoutSeconds())
                .callTimeoutSeconds((double) properties.getToolTimeoutSeconds())
                .build();
    }

    private static String runtimeExecutable(DaProperties.Plugins properties) throws IOException {
        String configured = properties.getRuntimeExecutable().isBlank() ? "node" : properties.getRuntimeExecutable();
        Path configuredPath = Path.of(configured);
        if (configuredPath.isAbsolute() || configuredPath.getNameCount() > 1) {
            return configuredPath.toRealPath().toString();
        }
        String path = System.getenv("PATH");
        if (path == null) {
            return configured;
        }
        boolean isWindows = System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win");
        List<String> names = isWindows ? List.of(configured + ".exe", configured) : List.of(configured);
        for (String directory : path.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))) {
            for (String name : names) {
                Path candidate = Path.of(directory).resolve(name);
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    return candidate.toRealPath().toString();
                }
            }
        }
        return configured;
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static final class PluginStartup {
        private final List<Tool> tools = new ArrayList<>();
        private StdioClient client;
        private Path temporaryDirectory;

        private void start(List<DaPluginLoader.ToolDefinition> definitions, DaProperties.Plugins properties)
                throws Exception {
            temporaryDirectory = Files.createTempDirectory("da-plugin-tools-");
            Path hostFile = temporaryDirectory.resolve("tool-host.mjs");
            extractHost(hostFile);
            Path specFile = temporaryDirectory.resolve("runtime-spec.json");
            writeSpec(specFile, definitions);
            client = new StdioClient(serverConfig(definitions, properties, hostFile, specFile));
            float startupTimeout = properties.getStartupTimeoutSeconds();
            if (!client.connect(0, startupTimeout)) {
                throw new IOException("Plugin runtime connection failed");
            }
            discoverTools(properties.getToolTimeoutSeconds(), startupTimeout);
        }

        private void discoverTools(float toolTimeout, float startupTimeout) throws Exception {
            StdioClient connectedClient = client;
            for (Object item : connectedClient.listTools(startupTimeout)) {
                if (item instanceof McpToolCard card) {
                    tools.add(toolAdapter(connectedClient, card, toolTimeout));
                }
            }
        }

        private void close() {
            if (client != null) {
                IsolatedActions.runIsolated(() -> client.disconnect(DISCONNECT_TIMEOUT_SECONDS)).ifPresent(error ->
                        LOGGER.warn("plugin runtime disconnect failed cause={}", error.getMessage()));
            }
            if (temporaryDirectory != null) {
                IsolatedActions.runIsolated(() -> {
                    deleteRecursively(temporaryDirectory);
                    return null;
                }).ifPresent(error -> LOGGER.warn("plugin runtime temporary cleanup failed cause={}",
                        error.getMessage()));
            }
        }

        private static void extractHost(Path hostFile) throws IOException {
            try (InputStream input = DaPluginTools.class.getResourceAsStream(HOST_RESOURCE)) {
                if (input == null) {
                    throw new IOException("Plugin runtime host resource is missing");
                }
                Files.copy(input, hostFile);
            }
        }

        private static void writeSpec(Path specFile, List<DaPluginLoader.ToolDefinition> definitions)
                throws IOException {
            List<String> modules = definitions.stream().map(definition -> definition.moduleFile().toString()).toList();
            MAPPER.writeValue(specFile.toFile(), Map.of("modules", modules));
        }
    }
}
