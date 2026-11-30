/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.e2a;

import com.openjiuwen.swarm.common.schema.Message;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Ensures unknown wire methods survive gateway-to-server normalization.
 *
 * @since 2026-11-06
 */
class GatewayNormalizeMethodTest {

    @Test
    void preservesMetadataMethodWhenReqMethodIsUnknown() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("method", "designer.graph.get");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("graph_id", "graph_1");
        Message message = new Message("req-1", "req", "web", "design_1", params, 1.0d, false);
        message.setMetadata(metadata);

        E2AEnvelope envelope = GatewayNormalize.messageToE2a(message);

        assertThat(envelope.getMethod()).isEqualTo("designer.graph.get");
        assertThat(envelope.getParams()).containsEntry("graph_id", "graph_1");
    }
}
