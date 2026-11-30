package com.openjiuwen.swarm.extensions.yuanrong;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class YuanrongFrontendAgentClientTest {

    @Test
    void requiresRuntimeAndImage() {
        assertThatThrownBy(() -> YuanrongFrontendAgentClient.normalizeRuntimeSpec(Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("runtime_spec.runtime");
    }

    @Test
    void unwrapsDoubleEncodedFaasBody() {
        var normalized = YuanrongFrontendAgentClient.normalizeFaasBody(Map.of(
                "innerCode", "0", "body", "{\"ok\":true,\"payload\":{}}"));

        assertThat(normalized.errorCode()).isNull();
        assertThat(normalized.body()).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) normalized.body()).get("ok")).isEqualTo(true);
    }

    @Test
    void buildsSessionAffinityAndOptionalUserHeaders() {
        var client = new YuanrongFrontendAgentClient("http://127.0.0.1:8080", "urn:test",
                3, 10, 20, "default", 900);
        Map<String, String> headers = client.invokeHeaders("session-1", "user-1", true);

        assertThat(headers).containsEntry("Accept", "text/event-stream");
        assertThat(headers.get("X-Instance-Session"))
                .contains("\"sessionID\":\"session-1\"")
                .contains("\"sessionTTL\":900")
                .contains("\"concurrency\":3");
        assertThat(headers.get("X-Session-Context")).contains("\"sessionCtx\":\"user-1\"");
        client.close();
    }

}
