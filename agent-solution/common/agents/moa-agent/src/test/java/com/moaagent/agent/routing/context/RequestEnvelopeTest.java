/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.context;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * 验证首次路由和中断恢复共用的请求外壳解包规则。
 *
 * @since 0.1.0
 */
class RequestEnvelopeTest {
    @Test
    void extractsQueryAndIntentFromA2aTextPart() {
        String raw = "{\"query\":\"确认\",\"intent\":\"\"}";

        assertThat(RequestEnvelope.query(raw)).isEqualTo("确认");
        assertThat(RequestEnvelope.intent(raw)).isEmpty();
    }

    @Test
    void supportsStructuredInputAndKeepsPlainTextUntouched() {
        assertThat(RequestEnvelope.query(Map.of("query", "查询容量", "intent", "容量")))
                .isEqualTo("查询容量");
        assertThat(RequestEnvelope.intent(Map.of("query", "查询容量", "intent", "容量")))
                .isEqualTo("容量");
        assertThat(RequestEnvelope.query("确认执行")).isEqualTo("确认执行");
        assertThat(RequestEnvelope.intent("确认执行")).isEmpty();
    }

    @Test
    void keepsInvalidOrUnrelatedJsonAsText() {
        for (String input : new String[] {"  确认  ", "{\"query\":", "{\"query\":true}",
                "{\"answer\":\"确认\"}", "{\"result\":{\"query\":\"确认\"}}", "[\"确认\"]"}) {
            assertThat(RequestEnvelope.query(input)).isEqualTo(input);
            assertThat(RequestEnvelope.intent(input)).isEmpty();
        }
        assertThat(RequestEnvelope.query(Map.of("query", 1))).isEmpty();
        assertThat(RequestEnvelope.query(null)).isEmpty();
        assertThat(RequestEnvelope.intent(Map.of("intent", false))).isEmpty();
        assertThat(RequestEnvelope.intent(null)).isEmpty();
    }

    @Test
    void onlyUnwrapsOneRequestLayer() {
        String businessText = "{\"query\":\"确认\",\"intent\":\"内层业务字段\"}";
        assertThat(RequestEnvelope.query(Map.of("query", businessText))).isEqualTo(businessText);
        assertThat(RequestEnvelope.query(com.moaagent.agent.support.Json.write(Map.of("query", businessText))))
                .isEqualTo(businessText);
    }
}
