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

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * LLD Feat-Func-028 §3.4: gateway target resolver maps query_intent to the
 * target agentId from the intent-mapping, with whitespace trimming.
 */
class EdpaA2aGatewayTargetResolverTest {
    private static EdpaA2aGatewayTargetResolver resolver(Map<String, String> mapping) {
        return new EdpaA2aGatewayTargetResolver(mapping);
    }

    @Test
    void resolvesExactIntentToAgentId() {
        assertThat(resolver(Map.of("wealth_recommendation", "wealth-workflow"))
                .resolve("wealth_recommendation")).isEqualTo("wealth-workflow");
    }

    @Test
    void trimsIntentWhitespaceBeforeMatching() {
        assertThat(resolver(Map.of("wealth_recommendation", "wealth-workflow"))
                .resolve("  wealth_recommendation  ")).isEqualTo("wealth-workflow");
    }

    @Test
    void rejectsUnmappedIntentWithEdpaErrorCode() {
        assertThatThrownBy(() -> resolver(Map.of("wealth_recommendation", "wealth-workflow"))
                .resolve("unknown_intent"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("EDPA_A2A_GATEWAY_TARGET_MISSING");
    }

    @Test
    void rejectsBlankIntent() {
        assertThatThrownBy(() -> resolver(Map.of("wealth_recommendation", "wealth-workflow")).resolve("  "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("EDPA_A2A_GATEWAY_TARGET_MISSING");
        assertThatThrownBy(() -> resolver(Map.of("wealth_recommendation", "wealth-workflow")).resolve(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("EDPA_A2A_GATEWAY_TARGET_MISSING");
    }

    @Test
    void rejectsBlankMappingValue() {
        Map<String, String> mapping = new LinkedHashMap<>();
        mapping.put("wealth_recommendation", "  ");
        assertThatThrownBy(() -> resolver(mapping).resolve("wealth_recommendation"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("EDPA_A2A_GATEWAY_TARGET_MISSING");
    }

    @Test
    void hasIntentMappingReflectsConfiguredMapping() {
        assertThat(resolver(Map.of()).hasIntentMapping()).isFalse();
        assertThat(resolver(null).hasIntentMapping()).isFalse();
        assertThat(resolver(Map.of("wealth_recommendation", "wealth-workflow")).hasIntentMapping()).isTrue();
    }
}
