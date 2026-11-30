package com.openjiuwen.swarm.gateway.channel_manager.protocol.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class SshRelayBrokerTest {
    @Test
    void claimsOnceAndCompletesOnlyOnce() {
        AtomicInteger closes = new AtomicInteger();
        SshRelaySession relay = new SshRelaySession("s1", new ByteArrayInputStream(new byte[0]),
                new ByteArrayOutputStream(), new ByteArrayOutputStream(), closes::incrementAndGet);
        SshRelayBroker broker = new SshRelayBroker();
        broker.register(relay);

        assertThat(broker.claim("s1")).contains(relay);
        assertThat(broker.claim("s1")).isEmpty();
        relay.complete(7);
        relay.complete(9);

        assertThat(relay.getDone()).isCompletedWithValue(7);
        assertThat(closes).hasValue(0);
    }

    @Test
    void refusesDuplicateAndUnsafeAuthenticationDefaults() {
        SshRelayBroker broker = new SshRelayBroker();
        SshRelaySession relay = relay("same");
        broker.register(relay);
        assertThatThrownBy(() -> broker.register(relay("same"))).isInstanceOf(IllegalStateException.class);

        SshChannelConfig config = SshChannelConfig.fromDict(Map.of("enabled", true,
                "listen_host", "0.0.0.0", "auth", Map.of("enabled", false)));
        SshChannel channel = new SshChannel(config, new com.openjiuwen.swarm.gateway.channel_manager.RobotMessageRouter());
        assertThatThrownBy(() -> channel.start().join()).hasRootCauseMessage(
                "SSH without authentication requires a loopback listen address and auth.allow_insecure_auth=true");
    }

    @Test
    void exposesStreamsAndCancellationClosesNorthboundExactlyOnce() {
        AtomicInteger closes = new AtomicInteger();
        ByteArrayInputStream input = new ByteArrayInputStream(new byte[] {1});
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream error = new ByteArrayOutputStream();
        SshRelaySession relay = new SshRelaySession("cancel", input, output, error, closes::incrementAndGet);
        java.util.concurrent.CompletableFuture<Void> task = new java.util.concurrent.CompletableFuture<>();
        relay.setRelayTask(task);

        assertThat(relay.getInput()).isSameAs(input);
        assertThat(relay.getOutput()).isSameAs(output);
        assertThat(relay.getError()).isSameAs(error);
        assertThat(relay.cancelRelay()).isTrue();
        assertThat(relay.cancelRelay()).isFalse();
        assertThat(task).isCancelled();
        assertThat(relay.getDone()).isCompletedWithValue(130);
        assertThat(closes).hasValue(1);
    }

    @Test
    void keepsTerminalStateProcessLocalAndForwardsResizeEvents() {
        SshRelaySession relay = relay("pty");
        AtomicReference<SshRelaySession.TerminalSize> observed = new AtomicReference<>();
        assertThat(relay.getTerminalSize()).isEqualTo(SshRelaySession.TerminalSize.defaults());

        relay.setResizeHandler(observed::set);
        relay.updateTerminalSize(new SshRelaySession.TerminalSize("", 132, 0, -1, 720));

        assertThat(relay.getTerminalSize()).isEqualTo(
                new SshRelaySession.TerminalSize("xterm", 132, 1, 0, 720));
        assertThat(observed).hasValue(relay.getTerminalSize());
        relay.setResizeHandler(null);
        relay.updateTerminalSize(new SshRelaySession.TerminalSize("vt100", 80, 24, 0, 0));
        assertThat(observed.get().terminalType()).isEqualTo("xterm");
    }

    private static SshRelaySession relay(String id) {
        return new SshRelaySession(id, new ByteArrayInputStream(new byte[0]),
                new ByteArrayOutputStream(), new ByteArrayOutputStream(), () -> { });
    }
}
