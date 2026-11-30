/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * DaMediaStore 单测：meta.json 读取、未知字段容忍、路径穿越防御。
 *
 * @since 0.1.1
 */
class DaMediaStoreTest {
    @TempDir
    private Path dataDir;

    @Test
    void getMeta_existingMeta_returnsParsed() throws Exception {
        // Given：{dataDir}/sessions/s1/media/m1/meta.json
        Path itemDir = dataDir.resolve("sessions").resolve("s1").resolve("media").resolve("m1");
        Files.createDirectories(itemDir);
        Files.writeString(itemDir.resolve("meta.json"),
                "{\"mediaId\":\"m1\",\"fileName\":\"a.png\",\"mimeType\":\"image/png\",\"size\":12,"
                        + "\"width\":3,\"height\":4,\"createdAt\":\"2026-09-18T00:00:00Z\",\"extra\":\"tolerated\"}",
                StandardCharsets.UTF_8);
        // When
        Optional<DaMediaStore.DaMediaMeta> meta = new DaMediaStore(dataDir.toString()).getMeta("s1", "m1");
        // Then
        assertThat(meta).isPresent();
        assertThat(meta.get().fileName()).isEqualTo("a.png");
        assertThat(meta.get().mimeType()).isEqualTo("image/png");
        assertThat(meta.get().size()).isEqualTo(12L);
        assertThat(meta.get().width()).isEqualTo(3);
    }

    @Test
    void getMeta_missingFile_returnsEmpty() {
        // Given / When / Then
        assertThat(new DaMediaStore(dataDir.toString()).getMeta("s1", "absent")).isEmpty();
    }

    @Test
    void getMeta_pathTraversal_rejectedAsEmpty() throws Exception {
        // Given：根外文件被恶意 mediaId 指向
        Path outside = dataDir.getParent().resolve("escape-target");
        Files.createDirectories(outside);
        Path metaFile = outside.resolve("meta.json");
        Files.writeString(metaFile, "{\"mediaId\":\"evil\",\"fileName\":\"e\",\"mimeType\":\"text/plain\",\"size\":1}",
                StandardCharsets.UTF_8);
        // When：mediaId 经 ../ 越界
        DaMediaStore store = new DaMediaStore(dataDir.toString());
        Optional<DaMediaStore.DaMediaMeta> meta = store.getMeta("s1", "../../../../escape-target");
        // Then：越界即不存在（不泄露、不读取）
        assertThat(meta).isEmpty();
    }
}
