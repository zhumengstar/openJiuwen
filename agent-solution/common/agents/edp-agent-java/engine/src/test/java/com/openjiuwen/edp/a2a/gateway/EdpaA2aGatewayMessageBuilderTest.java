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
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.FilePart;
import org.a2aproject.sdk.spec.FileWithBytes;
import org.a2aproject.sdk.spec.FileWithUri;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * LLD Feat-Func-028 §4.2/§7.2: envelope → A2A Message conversion — part order
 * (TextPart, FileParts, DataPart, structured DataPart), omission rules and
 * attachment kind mapping.
 */
class EdpaA2aGatewayMessageBuilderTest {
    private final EdpaA2aGatewayMessageBuilder builder = new EdpaA2aGatewayMessageBuilder();

    private static Map<String, Object> attachment(String kind) {
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("kind", kind);
        return part;
    }

    @Test
    void partsOrderIsTextThenFilesThenData() {
        Map<String, Object> url = attachment("url");
        url.put("url", "https://example.com/report.pdf");
        url.put("filename", "report.pdf");
        url.put("mediaType", "application/pdf");
        Map<String, Object> raw = attachment("raw");
        raw.put("bytesBase64", "aGVsbG8=");
        raw.put("filename", "doc.txt");
        raw.put("mediaType", "text/plain");

        Message message = builder.build("推荐理财",
                Map.of("intent", "wealth_recommendation", "entityId", "L-2026-001"),
                List.of(url, raw), "ctx-1", null);

        assertThat(message.role()).isEqualTo(Message.Role.ROLE_USER);
        assertThat(message.contextId()).isEqualTo("ctx-1");
        assertThat(message.parts()).hasSize(4);
        assertThat(message.parts().get(0)).asInstanceOf(InstanceOfAssertFactories.type(TextPart.class))
                .satisfies(tp -> assertThat(tp.text()).isEqualTo("推荐理财"));
        assertThat(message.parts().get(1)).asInstanceOf(InstanceOfAssertFactories.type(FilePart.class))
                .satisfies(fp -> assertThat(fp.file())
                        .asInstanceOf(InstanceOfAssertFactories.type(FileWithUri.class))
                        .satisfies(f -> {
                            assertThat(f.uri()).isEqualTo("https://example.com/report.pdf");
                            assertThat(f.name()).isEqualTo("report.pdf");
                            assertThat(f.mimeType()).isEqualTo("application/pdf");
                        }));
        assertThat(message.parts().get(2)).asInstanceOf(InstanceOfAssertFactories.type(FilePart.class))
                .satisfies(fp -> assertThat(fp.file())
                        .asInstanceOf(InstanceOfAssertFactories.type(FileWithBytes.class))
                        .satisfies(f -> {
                            assertThat(f.bytes()).isEqualTo("aGVsbG8=");
                            assertThat(f.name()).isEqualTo("doc.txt");
                        }));
        assertThat(message.parts().get(3)).asInstanceOf(InstanceOfAssertFactories.type(DataPart.class))
                .satisfies(dp -> assertThat(dp.data()).isEqualTo(
                        Map.of("intent", "wealth_recommendation", "entityId", "L-2026-001")));
    }

    @Test
    void omitsDataPartWhenStructuredEmptyAndFilePartsWhenAttachmentsEmpty() {
        Message message = builder.build("推荐理财", Map.of(), List.of(), "ctx-1", null);
        assertThat(message.parts()).hasSize(1);
        assertThat(message.parts().get(0)).isInstanceOf(TextPart.class);
    }

    @Test
    void dataKindAttachmentBecomesDataPartAfterFiles() {
        Map<String, Object> data = attachment("data");
        data.put("data", Map.of("amount", 100));
        Message message = builder.build("q", Map.of("intent", "i"),
                List.of(data), "ctx-1", null);
        assertThat(message.parts()).hasSize(3);
        assertThat(message.parts().get(0)).isInstanceOf(TextPart.class);
        assertThat(message.parts().get(1)).asInstanceOf(InstanceOfAssertFactories.type(DataPart.class))
                .satisfies(dp -> assertThat(dp.data()).isEqualTo(Map.of("amount", 100)));
        assertThat(message.parts().get(2)).asInstanceOf(InstanceOfAssertFactories.type(DataPart.class))
                .satisfies(dp -> assertThat(dp.data()).isEqualTo(Map.of("intent", "i")));
    }

    @Test
    void interleavedAttachmentKindsBucketFilesBeforeDataParts() {
        Map<String, Object> dataA = attachment("data");
        dataA.put("data", Map.of("amount", 100));
        Map<String, Object> url = attachment("url");
        url.put("url", "https://example.com/report.pdf");
        url.put("filename", "report.pdf");
        url.put("mediaType", "application/pdf");
        Map<String, Object> dataB = attachment("data");
        dataB.put("data", Map.of("list", List.of(1, 2)));

        Message message = builder.build("q", Map.of("intent", "i"),
                List.of(dataA, url, dataB), "ctx-1", null);

        assertThat(message.parts()).hasSize(5);
        assertThat(message.parts().get(0)).asInstanceOf(InstanceOfAssertFactories.type(TextPart.class))
                .satisfies(tp -> assertThat(tp.text()).isEqualTo("q"));
        assertThat(message.parts().get(1)).asInstanceOf(InstanceOfAssertFactories.type(FilePart.class))
                .satisfies(fp -> assertThat(fp.file())
                        .asInstanceOf(InstanceOfAssertFactories.type(FileWithUri.class))
                        .satisfies(f -> {
                            assertThat(f.uri()).isEqualTo("https://example.com/report.pdf");
                            assertThat(f.name()).isEqualTo("report.pdf");
                        }));
        assertThat(message.parts().get(2)).asInstanceOf(InstanceOfAssertFactories.type(DataPart.class))
                .satisfies(dp -> assertThat(dp.data()).isEqualTo(Map.of("amount", 100)));
        assertThat(message.parts().get(3)).asInstanceOf(InstanceOfAssertFactories.type(DataPart.class))
                .satisfies(dp -> assertThat(dp.data()).isEqualTo(Map.of("list", List.of(1, 2))));
        assertThat(message.parts().get(4)).asInstanceOf(InstanceOfAssertFactories.type(DataPart.class))
                .satisfies(dp -> assertThat(dp.data()).isEqualTo(Map.of("intent", "i")));
    }

    @Test
    void rejectsUnknownAttachmentKind() {
        assertThatThrownBy(() -> builder.build("q", Map.of(), List.of(attachment("weird")), "ctx-1", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("EDPA_A2A_GATEWAY_UNSUPPORTED_PART_KIND");
    }

    @Test
    void rejectsNullAttachmentElementExplicitlyNotByNpe() {
        Map<String, Object> url = attachment("url");
        url.put("url", "https://example.com/report.pdf");
        // parts 数组含 null 元素（畸形输入）必须显式失败（issue #270），而非 NPE 逃逸
        assertThatThrownBy(() -> builder.build("q", Map.of(),
                Arrays.asList(url, null), "ctx-1", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("EDPA_A2A_GATEWAY_UNSUPPORTED_PART_KIND");
    }

    @Test
    void propagatesTaskIdWhenPresent() {
        Message message = builder.build("q", Map.of(), List.of(), "ctx-1", "task-9");
        assertThat(message.taskId()).isEqualTo("task-9");
    }
}
