/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * DA 媒体元数据只读访问（共享卷文件系统形态，与 DA MediaStore.getMeta 等价）。
 *
 * <p>布局：{dataDir}/sessions/{sessionId}/media/{mediaId}/meta.json，
 * 内容为 MediaMeta JSON（mediaId/fileName/mimeType/size/width?/height?/createdAt）。
 * 路径穿越防御：sessionId 与 mediaId 拼入路径前先规范化，解析结果的 canonical
 * 路径必须落在 dataDir canonical 之下，越界即视为不存在（不报错、不泄露路径）。</p>
 *
 * @since 0.1.1
 */
public class DaMediaStore {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaMediaStore.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path dataDir;

    /**
     * 构造媒体库访问。
     *
     * @param mediaDir DA 数据目录（共享卷挂点）
     */
    public DaMediaStore(String mediaDir) {
        this.dataDir = Path.of(mediaDir);
    }

    /**
     * 读媒体元数据。
     *
     * @param sessionId 会话 id
     * @param mediaId 媒体 id
     * @return 元数据（文件缺失、路径越界或解析失败均为空，DA 同源 null 语义）
     */
    public Optional<DaMediaMeta> getMeta(String sessionId, String mediaId) {
        Optional<Path> metaPath = resolveWithinRoot(sessionId, mediaId);
        if (metaPath.isEmpty() || !Files.isRegularFile(metaPath.get())) {
            return Optional.empty();
        }
        try {
            String content = Files.readString(metaPath.get(), StandardCharsets.UTF_8);
            return Optional.of(MAPPER.readValue(content, DaMediaMeta.class));
        } catch (IOException failure) {
            LOGGER.warn("media meta read failed mediaId={}: {}", mediaId, failure.getMessage());
            return Optional.empty();
        }
    }

    private Optional<Path> resolveWithinRoot(String sessionId, String mediaId) {
        try {
            String rootCanonical = dataDir.toFile().getCanonicalPath();
            Path metaPath = dataDir.resolve("sessions").resolve(sessionId).resolve("media").resolve(mediaId)
                    .resolve("meta.json");
            if (!metaPath.toFile().getCanonicalPath().startsWith(rootCanonical + File.separator)) {
                LOGGER.warn("media meta path escapes data root, rejected mediaId={}", mediaId);
                return Optional.empty();
            }
            return Optional.of(metaPath);
        } catch (IOException | SecurityException failure) {
            LOGGER.warn("media meta path canonicalization failed mediaId={}: {}", mediaId, failure.getMessage());
            return Optional.empty();
        }
    }

    /**
     * DA 媒体元数据（meta.json 投影；未知字段容忍）。
     *
     * @param mediaId 媒体 id
     * @param fileName 文件名
     * @param mimeType MIME 类型
     * @param size 字节数
     * @param width 宽（图片，可空）
     * @param height 高（图片，可空）
     * @param createdAt 创建时刻 ISO 串
     * @since 0.1.1
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DaMediaMeta(String mediaId, String fileName, String mimeType, long size, Integer width,
            Integer height, String createdAt) {
    }
}
