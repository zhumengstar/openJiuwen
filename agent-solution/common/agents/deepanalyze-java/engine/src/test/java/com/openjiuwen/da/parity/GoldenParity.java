/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.parity;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * parity golden 比对器（Phase 0）——场景转录与 golden 文件的 diff 机制。
 *
 * <p>模式对齐 claw-code PARITY 的 record/diff 双态：golden 缺失→落盘（记录态，
 * 首跑立 golden）；存在→结构比对（{@code -Dparity.golden.reRecord=true} 强制重录）。
 * v0.1 比对<b>结构摘要</b>（请求数/路径/工具面/消息角色序）而非全量字面——
 * 对 clientId/时间戳等易变字段免疫；全量字面 golden 随 TS 侧录制（归一化规范
 * 一起定）再升级。</p>
 *
 * @since 0.1.3
 */
public final class GoldenParity {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private GoldenParity() {
    }

    /**
     * 断言场景转录与 golden 一致（缺失即记录）。
     *
     * @param goldenDir golden 目录（src/test/resources/parity-goldens 或测试临时目录）
     * @param name 场景名（文件名 &lt;name&gt;.json）
     * @param transcript 转录 JSON 文本
     * @throws IOException 落盘失败
     */
    public static void assertMatches(final Path goldenDir, final String name, final String transcript)
            throws IOException {
        Files.createDirectories(goldenDir);
        Path golden = goldenDir.resolve(name + ".json");
        boolean reRecord = Boolean.getBoolean("parity.golden.reRecord");
        if (!Files.exists(golden) || reRecord) {
            Files.writeString(golden, transcript, StandardCharsets.UTF_8);
            return;
        }
        JsonNode expected = MAPPER.readTree(Files.readString(golden, StandardCharsets.UTF_8));
        JsonNode actual = MAPPER.readTree(transcript);
        assertThat(actual).as("场景 %s 的 golden 结构比对（重录：-Dparity.golden.reRecord=true）", name)
                .isEqualTo(expected);
    }

    /**
     * 从 mock 请求转录提取<b>结构摘要</b>（确定性投影：请求数/路径/每请求的工具面
     * 与消息角色序——剥掉一切载荷细节）。
     *
     * @param paths 请求路径序
     * @param requestBodies 请求体序
     * @return 摘要 JSON 文本
     * @throws IOException 解析失败
     */
    public static String structuralDigest(final java.util.List<String> paths,
            final java.util.List<String> requestBodies) throws IOException {
        var root = MAPPER.createObjectNode();
        root.put("requestCount", requestBodies.size());
        var pathsNode = root.putArray("paths");
        paths.forEach(pathsNode::add);
        var requests = root.putArray("requests");
        for (String body : requestBodies) {
            JsonNode parsed = MAPPER.readTree(body);
            var entry = requests.addObject();
            if (parsed.has("tools") && parsed.get("tools").isArray()) {
                var tools = entry.putArray("toolNames");
                parsed.get("tools").forEach(t -> {
                    if (t.has("function") && t.get("function").has("name")) {
                        tools.add(t.get("function").get("name").asText());
                    }
                });
            }
            var roles = entry.putArray("messageRoles");
            if (parsed.has("messages") && parsed.get("messages").isArray()) {
                parsed.get("messages").forEach(m -> {
                    if (m.has("role")) {
                        roles.add(m.get("role").asText());
                    }
                });
            }
        }
        return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root);
    }
}
