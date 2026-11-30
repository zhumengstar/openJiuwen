/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter;

import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Verifies the EDPAgent multipart sample mapping:
 * {@code Context.files(UploadedFile)} → {@code Part(raw)} (base64 encoded host-side),
 * {@code Context.body} message field → {@code Part(text)},
 * each remaining body field is mapped independently — structured values → its own
 * {@code Part(data)}, plain text values → its own {@code Part(text)} labelled with
 * the field name (per-field JSON-parsability split).
 *
 * @since 0.1.0
 */
class EdpaCustomRestAdapterMultipartTest {
        @Test
        void mapsUploadedFilesToRawPartsAfterTheTextField() {
                // null config is allowed: the merged remote input-security check guards on it,
                // and these mapping tests do not exercise input security limits.
                EdpaCustomRestAdapter adapter = new EdpaCustomRestAdapter(null);
                byte[] contract = {1, 2, 3};
                byte[] appendix = {4, 5};
                CustomRestProtocolAdapter.Context context = new CustomRestProtocolAdapter.Context(Map.of(),
                                Map.of("conversation_id", "conversation-1"), Map.of(),
                                Map.of("message", "analyze the attached report"),
                                List.of(new CustomRestProtocolAdapter.UploadedFile("contract", "contract.pdf",
                                                "application/pdf", contract),
                                                new CustomRestProtocolAdapter.UploadedFile("appendix", "appendix.txt",
                                                                "text/plain", appendix)));

                CustomRestProtocolAdapter.A2ASendCommand command = adapter.toA2ARequest(context);

                assertThat(command.params().message().contextId()).isEqualTo("conversation-1");
                List<Part<?>> parts = command.params().message().parts();
                assertThat(parts).hasSize(3);
                assertThat(parts.get(0)).isInstanceOfSatisfying(TextPart.class,
                                part -> assertThat(part.text()).isEqualTo("analyze the attached report"));
                assertThat(parts.get(1)).isInstanceOf(FilePart.class);
                assertThat(assertInstanceOf(FilePart.class, parts.get(1)).file())
                                .isInstanceOfSatisfying(FileWithBytes.class, file -> {
                                        assertThat(file.bytes())
                                                        .isEqualTo(Base64.getEncoder().encodeToString(contract));
                                        assertThat(file.name()).isEqualTo("contract.pdf");
                                        assertThat(file.mimeType()).isEqualTo("application/pdf");
                                });
                assertThat(parts.get(2)).isInstanceOf(FilePart.class);
                assertThat(assertInstanceOf(FilePart.class, parts.get(2)).file())
                                .isInstanceOfSatisfying(FileWithBytes.class, file -> {
                                        assertThat(file.bytes())
                                                        .isEqualTo(Base64.getEncoder().encodeToString(appendix));
                                        assertThat(file.name()).isEqualTo("appendix.txt");
                                        assertThat(file.mimeType()).isEqualTo("text/plain");
                                });
        }

        @Test
        void textOnlyRequestsKeepTheSingleTextPart() {
                // null config is allowed: the merged remote input-security check guards on it,
                // and these mapping tests do not exercise input security limits.
                EdpaCustomRestAdapter adapter = new EdpaCustomRestAdapter(null);
                CustomRestProtocolAdapter.Context context = new CustomRestProtocolAdapter.Context(Map.of(),
                                Map.of("conversation_id", "conversation-1"), Map.of(), Map.of("message", "hello"));

                CustomRestProtocolAdapter.A2ASendCommand command = adapter.toA2ARequest(context);

                List<Part<?>> parts = command.params().message().parts();
                assertThat(parts).hasSize(1);
                assertThat(parts.get(0)).isInstanceOfSatisfying(TextPart.class,
                                part -> assertThat(part.text()).isEqualTo("hello"));
        }

        @Test
        void mapsStructuredAndPlainFieldsToIndependentPartsAfterFiles() {
                // null config is allowed: the merged remote input-security check guards on it,
                // and these mapping tests do not exercise input security limits.
                EdpaCustomRestAdapter adapter = new EdpaCustomRestAdapter(null);
                byte[] contract = {9};
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("message", "review the loan file");
                body.put("amount", 500);
                body.put("order_ref", "ORD-2026-001");
                CustomRestProtocolAdapter.Context context = new CustomRestProtocolAdapter.Context(Map.of(),
                                Map.of("conversation_id", "conversation-1"), Map.of(), body,
                                List.of(new CustomRestProtocolAdapter.UploadedFile("contract", "contract.pdf",
                                                "application/pdf", contract)));

                CustomRestProtocolAdapter.A2ASendCommand command = adapter.toA2ARequest(context);

                List<Part<?>> parts = command.params().message().parts();
                assertThat(parts).hasSize(4);
                assertThat(parts.get(0)).isInstanceOf(TextPart.class);
                assertThat(parts.get(1)).isInstanceOf(FilePart.class);
                // structured (non-string) field value → its own Part(data)
                assertThat(parts.get(2)).isInstanceOfSatisfying(DataPart.class,
                                part -> assertThat(part.data()).isEqualTo(500));
                // plain text field value → its own Part(text) labelled with the field name
                assertThat(parts.get(3)).isInstanceOfSatisfying(TextPart.class,
                                part -> assertThat(part.text()).isEqualTo("\norder_ref: ORD-2026-001"));
        }

        @Test
        void mapsJsonFieldToDataPartAndPlainFieldToLabelTextPart() {
                // null config is allowed: the merged remote input-security check guards on it,
                // and these mapping tests do not exercise input security limits.
                EdpaCustomRestAdapter adapter = new EdpaCustomRestAdapter(null);
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("message", "查询订单");
                body.put("order_ctx", Map.of("channel", "app", "vip", true));
                body.put("order_ref", "ORD-2026-001");
                CustomRestProtocolAdapter.Context context = new CustomRestProtocolAdapter.Context(Map.of(),
                                Map.of("conversation_id", "conversation-1"), Map.of(), body);

                CustomRestProtocolAdapter.A2ASendCommand command = adapter.toA2ARequest(context);

                List<Part<?>> parts = command.params().message().parts();
                assertThat(parts).hasSize(3);
                assertThat(parts.get(0)).isInstanceOfSatisfying(TextPart.class,
                                part -> assertThat(part.text()).isEqualTo("查询订单"));
                // JSON-parsable field value arrives structured from the host and maps to Part(data)
                assertThat(parts.get(1)).isInstanceOfSatisfying(DataPart.class,
                                part -> assertThat(part.data()).isEqualTo(Map.of("channel", "app", "vip", true)));
                assertThat(parts.get(2)).isInstanceOfSatisfying(TextPart.class,
                                part -> assertThat(part.text()).isEqualTo("\norder_ref: ORD-2026-001"));
        }

        @Test
        void plainTextOnlyBodyFieldsProduceLabelTextPartsWithoutData() {
                // null config is allowed: the merged remote input-security check guards on it,
                // and these mapping tests do not exercise input security limits.
                EdpaCustomRestAdapter adapter = new EdpaCustomRestAdapter(null);
                CustomRestProtocolAdapter.Context context = new CustomRestProtocolAdapter.Context(Map.of(),
                                Map.of("conversation_id", "conversation-1"), Map.of(),
                                Map.of("order_ref", "ORD-2026-001"));

                CustomRestProtocolAdapter.A2ASendCommand command = adapter.toA2ARequest(context);

                List<Part<?>> parts = command.params().message().parts();
                assertThat(parts).hasSize(2);
                assertThat(parts.get(0)).isInstanceOf(TextPart.class);
                assertThat(assertInstanceOf(TextPart.class, parts.get(0)).text()).isEmpty();
                assertThat(parts.get(1)).isInstanceOfSatisfying(TextPart.class,
                                part -> assertThat(part.text()).isEqualTo("\norder_ref: ORD-2026-001"));
        }
}
