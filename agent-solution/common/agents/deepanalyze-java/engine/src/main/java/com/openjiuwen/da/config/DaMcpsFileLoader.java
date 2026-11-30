/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Map;

/**
 * mcps yaml 文件装载器——工具组联调的管道形态（工具组清单的宿主侧补充通道）。
 *
 * <p>文件格式（与 {@code deepanalyze.mcps} spring properties 同构，yaml 文件形态
 * 便于工具组随 spec 交付一起提交配置）：</p>
 * <pre>
 * mcps:
 *   - server-id: kb-search-openapi
 *     server-path: classpath:tools/openapi/tool-platform.engine.json
 *     client-type: openapi-da
 * </pre>
 *
 * <p>真实通道注记：服务化工具（带会话/租户/KB 作用域四上下文头）的正式交付通道是
 * {@code deepanalyze.tool-services}（DaServiceTools 消费），mcps 文件面为补充；
 * OpenAPI 形态建议走 {@code openapi-da}（宿主 Header 感知客户端）。</p>
 *
 * <p>装载后与 spring properties 的 {@code deepanalyze.mcps} 列表<b>合并</b>
 * （spring 优先，文件补充——spring 是运维面权威，文件是工具组交付面）。</p>
 *
 * @since 0.1.3
 */
public final class DaMcpsFileLoader {
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private DaMcpsFileLoader() {
    }

    /**
     * 从 yaml 文件装载 McpServerConfig 列表。
     *
     * @param location classpath: 或 file: 前缀路径（或裸路径=filesystem）
     * @return 配置列表（文件缺失或空=空列表，不炸——文件是可选叠加）
     */
    public static List<McpServerConfig> load(final String location) {
        if (location == null || location.isBlank()) {
            return List.of();
        }
        Optional<String> yaml = read(location);
        if (yaml.isEmpty()) {
            return List.of();
        }
        try {
            Map<String, Object> root = YAML.readValue(yaml.get(), new TypeReference<Map<String, Object>>() {
            });
            if (!(root.get("mcps") instanceof List<?> entries)) {
                return List.of();
            }
            List<McpServerConfig> configs = new ArrayList<>(entries.size());
            for (Object entry : entries) {
                if (entry instanceof Map<?, ?> map) {
                    McpServerConfig.Builder builder = McpServerConfig.builder();
                    if (map.get("server-id") instanceof String sid && !sid.isBlank()) {
                        builder.serverId(sid);
                    }
                    if (map.get("server-name") instanceof String sn && !sn.isBlank()) {
                        builder.serverName(sn);
                    }
                    if (map.get("server-path") instanceof String sp && !sp.isBlank()) {
                        builder.serverPath(sp);
                    }
                    if (map.get("client-type") instanceof String ct && !ct.isBlank()) {
                        builder.clientType(ct);
                    }
                    if (map.get("connect-timeout-seconds") instanceof Number n) {
                        builder.connectTimeoutSeconds(Double.valueOf(n.doubleValue()));
                    }
                    configs.add(builder.build());
                }
            }
            return List.copyOf(configs);
        } catch (IOException ex) {
            throw new IllegalStateException("mcps file not parseable: " + location
                    + " reason=" + ex.getMessage(), ex);
        }
    }

    private static Optional<String> read(final String location) {
        try {
            if (location.startsWith("classpath:")) {
                String path = location.substring("classpath:".length());
                // 前导 / 必须：无前导 / 时 getResourceAsStream 是相对本类的包路径（实测踩坑）
                String absolute = path.startsWith("/") ? path : "/" + path;
                try (InputStream in = DaMcpsFileLoader.class.getResourceAsStream(absolute)) {
                    return in == null ? Optional.empty()
                            : Optional.of(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                }
            }
            Path file = Path.of(location.startsWith("file:") ? location.substring(5) : location);
            return Files.isRegularFile(file) ? Optional.of(Files.readString(file)) : Optional.empty();
        } catch (IOException ex) {
            throw new IllegalStateException("mcps file read failed: " + location
                    + " reason=" + ex.getMessage(), ex);
        }
    }
}
