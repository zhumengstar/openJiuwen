/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.util.JsonFormat;

import org.a2aproject.sdk.grpc.SendMessageRequest;
import org.junit.jupiter.api.Test;

/**
 * 验证 A2AProtobufCompatibility 的行为及回归场景。
 *
 * @since 0.1.0
 */
class A2AProtobufCompatibilityTest {
    @Test
    void generatedA2ARequestInitializesSupportsBinaryJsonRoundTrips() throws Exception {
        var request = SendMessageRequest.newBuilder().build();
        assertThat(SendMessageRequest.parseFrom(request.toByteArray())).isEqualTo(request);
        var builder = SendMessageRequest.newBuilder();
        JsonFormat.parser().merge(JsonFormat.printer().print(request), builder);
        assertThat(builder.build()).isEqualTo(request);
    }
}
