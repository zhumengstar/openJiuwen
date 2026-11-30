package com.openjiuwen.swarm.gateway.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ChannelSessionContextTest {
    @Test
    void normalizesHeadersProtectsSecretsAndAllowsAuthoritativeIdentity() {
        AtomicInteger closeCode = new AtomicInteger();
        AtomicReference<String> closeReason = new AtomicReference<>();
        ChannelSessionContext context = new ChannelSessionContext("tui", "/cli", "loopback",
                Map.of("Authorization", "Bearer secret", "X-Token", "also-secret"), "untrusted",
                (code, reason) -> { closeCode.set(code); closeReason.set(reason); });

        assertThat(context.header("authorization")).isEqualTo("Bearer secret");
        assertThat(context.toString()).doesNotContain("secret");
        context.authenticateAs("alice");
        context.close(1008, "denied");

        assertThat(context.userId()).isEqualTo("alice");
        assertThat(closeCode).hasValue(1008);
        assertThat(closeReason).hasValue("denied");
        assertThatThrownBy(() -> context.authenticateAs(" ")).isInstanceOf(IllegalArgumentException.class);
    }
}
