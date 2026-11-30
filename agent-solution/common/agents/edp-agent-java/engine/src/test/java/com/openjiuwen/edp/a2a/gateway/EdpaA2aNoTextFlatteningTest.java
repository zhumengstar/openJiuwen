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

import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * LLD Feat-Func-028 §4.2 constraint 6: structured fields must NEVER be
 * serialized into TextPart.text (EdpaA2aNoTextFlatteningTest).
 */
class EdpaA2aNoTextFlatteningTest {
    private final EdpaA2aGatewayMessageBuilder builder = new EdpaA2aGatewayMessageBuilder();

    @Test
    void intentJsonNeverAppearsInTextPart() {
        Map<String, Object> structured = Map.of("intent", "wealth_recommendation", "entityId", "L-2026-001");
        Message message = builder.build("推荐理财", structured, List.of(), "ctx-1", null);

        assertThat(message.parts()).filteredOn(p -> p instanceof TextPart).singleElement()
                .satisfies(p -> {
                    assertThat(((TextPart) p).text()).isEqualTo("推荐理财");
                    assertThat(((TextPart) p).text()).doesNotContain("wealth_recommendation");
                    assertThat(((TextPart) p).text()).doesNotContain("entityId");
                });
        assertThat(message.parts()).anyMatch(p -> p instanceof DataPart);
    }

    @Test
    void textPartCountIsExactlyOne() {
        Message message = builder.build("q", Map.of("intent", "i"), List.of(), "ctx-1", null);
        long textParts = message.parts().stream().filter(p -> p instanceof TextPart).count();
        assertThat(textParts).isEqualTo(1);
    }
}
