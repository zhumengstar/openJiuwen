/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.a2a.gateway;

import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.FileWithUri;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.TextPart;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Converts the EDPA internal message envelope into a standard A2A Message
 * (LLD Feat-Func-028 §4.2): {@code TextPart(query)} first, then one
 * {@code FilePart} per url/raw attachment (in envelope order), then one
 * {@code DataPart} per data-kind attachment (in envelope order), then
 * {@code DataPart(structured)} — the same part order as
 * {@code EdpaCustomRestAdapter}.
 *
 * <p>Constraints honored (LLD §4.2): query only enters {@code TextPart.text};
 * intent and other structured fields only enter {@code DataPart.data};
 * url/raw attachments only enter {@code FilePart} (never converted to text);
 * no DataPart when structured is empty; no FilePart when attachments are
 * empty; auth material never placed in any Part.</p>
 *
 * @since 0.1.2
 */
public final class EdpaA2aGatewayMessageBuilder {
    /** Error code for unknown attachment kinds. */
    public static final String ERROR_UNSUPPORTED_PART_KIND = "EDPA_A2A_GATEWAY_UNSUPPORTED_PART_KIND";

    /**
     * Builds the outbound A2A message from the internal envelope coordinates.
     *
     * @param query           natural-language query; enters TextPart only
     * @param structuredInput structured fields (intent/entityId/...); enters DataPart only
     * @param attachments     envelope part maps ({@code kind:url/raw/data}); url/raw become
     *                        FileParts, data becomes a DataPart after the FileParts
     * @param contextId       conversation context id
     * @param taskId          remote task id to resume, or {@code null}
     * @return the standard A2A Message
     * @throws IllegalArgumentException when an attachment kind is unknown or
     *                                  an attachment entry is {@code null}
     */
    public Message build(String query, Map<String, Object> structuredInput,
            List<Map<String, Object>> attachments, String contextId, String taskId) {
        List<Part<?>> parts = new ArrayList<>();
        parts.add(new TextPart(query == null ? "" : query));
        List<Part<?>> dataParts = new ArrayList<>();
        List<Map<String, Object>> effectiveAttachments = attachments == null ? List.of() : attachments;
        for (Map<String, Object> attachment : effectiveAttachments) {
            if (attachment == null) {
                // parts 数组含 null 元素（畸形输入）：显式失败而非 NPE 逃逸（issue #270），
                // 落入 callOutcome 已有失败快速路径（failedFuture）
                throw new IllegalArgumentException(ERROR_UNSUPPORTED_PART_KIND + ": attachment must not be null");
            }
            if ("data".equals(String.valueOf(attachment.get("kind")))) {
                dataParts.add(fromAttachment(attachment));
            } else {
                parts.add(fromAttachment(attachment));
            }
        }
        parts.addAll(dataParts);
        if (structuredInput != null && !structuredInput.isEmpty()) {
            parts.add(new DataPart(new LinkedHashMap<>(structuredInput)));
        }
        Message.Builder builder = Message.builder()
                .role(Message.Role.ROLE_USER)
                .messageId(UUID.randomUUID().toString())
                .contextId(contextId)
                .parts(parts);
        if (taskId != null && !taskId.isBlank()) {
            builder.taskId(taskId);
        }
        return builder.build();
    }

    /**
     * Maps one envelope attachment map to an A2A Part (LLD §7.2 AttachmentPartMapping):
     * {@code kind:url → FilePart(FileWithUri)}, {@code kind:raw → FilePart(FileWithBytes)},
     * {@code kind:data → DataPart}. filename/mediaType/metadata are preserved when present.
     *
     * @param attachment the envelope part map
     * @return the A2A Part
     * @throws IllegalArgumentException when the kind is not url/raw/data
     */
    public Part<?> fromAttachment(Map<String, Object> attachment) {
        String kind = String.valueOf(attachment.get("kind"));
        switch (kind) {
        case "url":
            String url = stringOrNull(attachment.get("url")).orElse(null);
            if (url == null || url.isBlank()) {
                throw new IllegalArgumentException(ERROR_UNSUPPORTED_PART_KIND
                        + ": kind 'url' requires non-blank 'url'");
            }
            return new FilePart(new FileWithUri(
                    stringOrNull(attachment.get("mediaType")).orElse(null),
                    stringOrNull(attachment.get("filename")).orElse(null),
                    url),
                    metadata(attachment));
        case "raw":
            String bytesBase64 = stringOrNull(attachment.get("bytesBase64")).orElse(null);
            if (bytesBase64 == null || bytesBase64.isBlank()) {
                throw new IllegalArgumentException(ERROR_UNSUPPORTED_PART_KIND
                        + ": kind 'raw' requires non-blank 'bytesBase64'");
            }
            return new FilePart(new FileWithBytes(
                    stringOrNull(attachment.get("mediaType")).orElse(null),
                    stringOrNull(attachment.get("filename")).orElse(null),
                    bytesBase64),
                    metadata(attachment));
        case "data":
            return new DataPart(attachment.get("data") == null ? Map.of() : attachment.get("data"),
                    metadata(attachment));
        default:
            throw new IllegalArgumentException(ERROR_UNSUPPORTED_PART_KIND + ": attachment kind must be "
                    + "url/raw/data, got: '" + kind + "'");
        }
    }

    private static Optional<String> stringOrNull(Object value) {
        return value == null ? Optional.empty() : Optional.of(String.valueOf(value));
    }

    private static Map<String, Object> metadata(Map<String, Object> attachment) {
        Object raw = attachment.get("metadata");
        if (raw instanceof Map<?, ?> map && !map.isEmpty()) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((k, v) -> copy.put(String.valueOf(k), v));
            return copy;
        }
        return Map.of();
    }
}
