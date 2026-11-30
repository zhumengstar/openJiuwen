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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.assertj.core.api.InstanceOfAssertFactories;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.FileWithUri;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * LLD Feat-Func-028 §7.2: url/raw attachments keep their original Part type
 * (FileWithUri / FileWithBytes) and are never converted to text.
 */
class EdpaA2aAttachmentPartMappingTest {
    private final EdpaA2aGatewayMessageBuilder builder = new EdpaA2aGatewayMessageBuilder();

    @Test
    void urlAttachmentStaysFileWithUri() {
        Map<String, Object> url = new LinkedHashMap<>();
        url.put("kind", "url");
        url.put("url", "https://example.com/report.pdf");
        url.put("filename", "report.pdf");
        url.put("mediaType", "application/pdf");
        url.put("metadata", Map.of("traceId", "t-1"));

        Message message = builder.build("q", Map.of(), List.of(url), "ctx-1", null);

        assertThat(message.parts()).hasSize(2);
        assertThat(message.parts().get(0)).isInstanceOf(TextPart.class);
        assertThat(message.parts().get(1)).asInstanceOf(InstanceOfAssertFactories.type(FilePart.class))
                .satisfies(fp -> {
                    assertThat(fp.file()).asInstanceOf(InstanceOfAssertFactories.type(FileWithUri.class))
                            .satisfies(file -> {
                                assertThat(file.uri()).isEqualTo("https://example.com/report.pdf");
                                assertThat(file.name()).isEqualTo("report.pdf");
                                assertThat(file.mimeType()).isEqualTo("application/pdf");
                            });
                    assertThat(fp.metadata()).containsEntry("traceId", "t-1");
                });
    }

    @Test
    void rawAttachmentStaysFileWithBytes() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("kind", "raw");
        raw.put("bytesBase64", "aGVsbG8=");
        raw.put("filename", "doc.txt");
        raw.put("mediaType", "text/plain");

        Message message = builder.build("q", Map.of(), List.of(raw), "ctx-1", null);

        assertThat(message.parts().get(1)).asInstanceOf(InstanceOfAssertFactories.type(FilePart.class))
                .satisfies(fp -> assertThat(fp.file())
                        .asInstanceOf(InstanceOfAssertFactories.type(FileWithBytes.class))
                        .satisfies(file -> {
                            assertThat(file.bytes()).isEqualTo("aGVsbG8=");
                            assertThat(file.name()).isEqualTo("doc.txt");
                            assertThat(file.mimeType()).isEqualTo("text/plain");
                        }));
    }

    @Test
    void urlAttachmentMissingUrlFailsFast() {
        Map<String, Object> url = new LinkedHashMap<>();
        url.put("kind", "url");
        url.put("filename", "report.pdf");

        assertThatThrownBy(() -> builder.build("q", Map.of(), List.of(url), "ctx-1", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(EdpaA2aGatewayMessageBuilder.ERROR_UNSUPPORTED_PART_KIND)
                .hasMessageContaining("'url'");
    }

    @Test
    void rawAttachmentMissingBytesBase64FailsFast() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("kind", "raw");
        raw.put("filename", "doc.txt");

        assertThatThrownBy(() -> builder.build("q", Map.of(), List.of(raw), "ctx-1", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(EdpaA2aGatewayMessageBuilder.ERROR_UNSUPPORTED_PART_KIND)
                .hasMessageContaining("'bytesBase64'");
    }
}
