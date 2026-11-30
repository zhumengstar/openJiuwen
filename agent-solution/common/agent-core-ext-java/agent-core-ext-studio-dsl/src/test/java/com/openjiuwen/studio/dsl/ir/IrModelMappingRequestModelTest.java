/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * {@code model-mapping.json} {@code model_name} is copied into session model_map for
 * {@link com.openjiuwen.studio.dsl.util.StudioModelConfigs#resolveRequestModelName}.
 *
 * @since 0.1.3
 */
class IrModelMappingRequestModelTest {
    @Test
    void toSessionModelMapPropagatesModelName() {
        final String json =
                """
                {
                  "schemaVersion": "1",
                  "models": {
                    "shoujiyinhang_glm4_7-flash-w8a8-prefixcache": {
                      "endpoint": "http://aigc.example/chat/completions",
                      "apiKey": "secret",
                      "client_provider": "OpenAI",
                      "model_name": "openaiApi|glm4_7-flash-w8a8-prefixcache"
                    }
                  }
                }
                """;
        final IrModelMapping mapping =
                IrModelMapping.fromJsonBytes(json.getBytes(StandardCharsets.UTF_8));
        final Map<String, Object> session = mapping.toSessionModelMap();
        @SuppressWarnings("unchecked")
        final Map<String, Object> row =
                (Map<String, Object>)
                        session.get("shoujiyinhang_glm4_7-flash-w8a8-prefixcache");
        assertThat(row)
                .containsEntry(
                        "model_name", "openaiApi|glm4_7-flash-w8a8-prefixcache")
                .containsEntry("api_base", "http://aigc.example/chat/completions");
    }

    @Test
    void mergeKeepsRequestModelFromOther() {
        final IrModelMapping base =
                IrModelMapping.fromJsonBytes(
                        "{\"models\":{\"m1\":{\"endpoint\":\"http://a\",\"apiKey\":\"k\"}}}"
                                .getBytes(StandardCharsets.UTF_8));
        final IrModelMapping overlay =
                IrModelMapping.fromJsonBytes(
                        ("{\"models\":{\"m1\":{\"endpoint\":\"http://b\",\"apiKey\":\"k2\","
                                        + "\"model_name\":\"openaiApi|x\"}}}")
                                .getBytes(StandardCharsets.UTF_8));
        @SuppressWarnings("unchecked")
        final Map<String, Object> row =
                (Map<String, Object>) base.merge(overlay).toSessionModelMap().get("m1");
        assertThat(row)
                .containsEntry("model_name", "openaiApi|x")
                .containsEntry("api_base", "http://b");
    }
}
