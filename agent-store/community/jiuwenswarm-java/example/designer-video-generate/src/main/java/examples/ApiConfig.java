/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package examples;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 为设计器视频生成 demo 读取一份 {@code apiconfig.json}（llm / video 两个槽位）。
 *
 * <p>读取顺序与其它示例的 {@code ExampleApiConfigLoader} 一致：</p>
 * <ol>
 *   <li>{@code -Dopenjiuwen.example.<slot>.config=/abs/path.json}</li>
 *   <li>环境变量 {@code OPENJIUWEN_<SLOT>_API_CONFIG=/abs/path.json}</li>
 *   <li>本模块 classpath 资源 {@code <slot>-apiconfig.json}
 *       （{@code src/main/resources/llm-apiconfig.json} /
 *       {@code video-apiconfig.json}）</li>
 * </ol>
 *
 * <p>作为 IDE 直接运行（资源未拷贝到输出目录）的兜底，最后还会尝试模块相对路径
 * {@code src/main/resources/<slot>-apiconfig.json} 与
 * {@code examples/designer-video-generate/src/main/resources/<slot>-apiconfig.json}。</p>
 *
 * <p>键：{@code API_BASE} / {@code API_KEY} / {@code MODEL_PROVIDER} /
 * {@code MODEL_NAME} / {@code LLM_SSL_VERIFY}；video 槽位可选
 * {@code IMAGE_MODEL_NAME}（生图模型，默认 {@code image-01}）。</p>
 *
 * @since 2026-11-09
 */
final class ApiConfig {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Map<String, ApiConfig> CACHE = new LinkedHashMap<>();

    private final String slot;
    private final String source;
    private final Map<String, String> values;

    private ApiConfig(String slot, String source, Map<String, String> values) {
        this.slot = slot;
        this.source = source;
        this.values = values;
    }

    /**
     * 加载并缓存一个槽位的配置。
     *
     * @param slot {@code llm} 或 {@code video}
     * @return 配置视图
     */
    static ApiConfig load(String slot) {
        synchronized (CACHE) {
            ApiConfig cached = CACHE.get(slot);
            if (cached != null) {
                return cached;
            }
            ApiConfig loaded = read(slot);
            CACHE.put(slot, loaded);
            return loaded;
        }
    }

    private static ApiConfig read(String slot) {
        String resource = resourceName(slot);
        List<Path> candidates = candidates(slot, resource);
        for (Path candidate : candidates) {
            Path normalized = candidate.toAbsolutePath().normalize();
            if (Files.isRegularFile(normalized)) {
                return new ApiConfig(slot, normalized.toString(), readFile(normalized));
            }
        }
        try (InputStream stream = ApiConfig.class.getClassLoader().getResourceAsStream(resource)) {
            if (stream != null) {
                return new ApiConfig(slot, "classpath:" + resource,
                        MAPPER.readValue(stream, new TypeReference<Map<String, String>>() {
                        }));
            }
        } catch (IOException ex) {
            throw new IllegalStateException("读取配置失败: classpath:" + resource, ex);
        }
        throw new IllegalStateException("找不到 " + resource + "（已尝试 " + candidates + " 与 classpath）");
    }

    private static List<Path> candidates(String slot, String resource) {
        List<Path> candidates = new ArrayList<>();
        String property = System.getProperty("openjiuwen.example." + slot + ".config");
        if (property != null && !property.isBlank()) {
            candidates.add(Path.of(property));
        }
        String envName = "OPENJIUWEN_" + slot.toUpperCase(Locale.ROOT) + "_API_CONFIG";
        String fromEnv = System.getenv(envName);
        if (fromEnv != null && !fromEnv.isBlank()) {
            candidates.add(Path.of(fromEnv));
        }
        // IDE 直接运行时的兜底：模块根目录或仓库根目录下的资源文件。
        candidates.add(Path.of("src", "main", "resources", resource));
        candidates.add(Path.of("examples", "designer-video-generate", "src", "main", "resources",
                resource));
        return candidates;
    }

    private static String resourceName(String slot) {
        return slot + "-apiconfig.json";
    }

    private static Map<String, String> readFile(Path path) {
        try (InputStream stream = Files.newInputStream(path)) {
            return MAPPER.readValue(stream, new TypeReference<Map<String, String>>() {
            });
        } catch (IOException ex) {
            throw new IllegalStateException("读取配置失败: " + path, ex);
        }
    }

    String slot() {
        return slot;
    }

    String source() {
        return source;
    }

    /**
     * 读取一个配置值。
     *
     * @param key 键名
     * @return 去空白后的值，缺失返回空串
     */
    String text(String key) {
        String value = values.get(key);
        return value == null ? "" : value.strip();
    }

    /**
     * {@code LLM_SSL_VERIFY} 解析，缺失或空串默认开启校验。
     *
     * @return 是否校验 SSL
     */
    boolean sslVerify() {
        String value = text("LLM_SSL_VERIFY");
        return value.isEmpty() || Boolean.parseBoolean(value);
    }
}
