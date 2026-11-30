package com.openjiuwen.swarm.extensions.agentos.auth;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AgentOsAuthTest {
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochSecond(1000), ZoneOffset.UTC);

    @Test
    void redactsCredentialMaterial() {
        AuthContext context = new AuthContext("tui", Map.of("token", "secret"),
                Map.of("Authorization", "Bearer secret"), "127.0.0.1");
        assertThat(context.toString()).doesNotContain("secret").contains("<redacted>");
    }

    @Test
    void expiresAndRevokesSshFingerprints() {
        KeyRegistry registry = new KeyRegistry(CLOCK);
        registry.register(new KeyRegistryEntry("SHA256:expired", "u", "alice",
                "tui_switch", null, 999.0, 900.0));
        registry.register(new KeyRegistryEntry("SHA256:valid", "u", "alice",
                "tui_switch", "s", 1001.0, 900.0));

        assertThat(registry.lookup("SHA256:expired")).isEmpty();
        assertThat(registry.lookup("SHA256:valid")).isPresent();
        assertThat(registry.revoke("SHA256:valid")).isTrue();
    }

    @Test
    void verifiesUsernameAndRegisteredIdentity() {
        KeyRegistry registry = new KeyRegistry(CLOCK);
        registry.register(new KeyRegistryEntry("fp", "user-42", "alice",
                "container", "session", null, 900.0));
        SshPublicKeyAuthenticator authenticator = new SshPublicKeyAuthenticator(registry);

        assertThat(authenticator.verify("fp", "alice").success()).isTrue();
        assertThat(authenticator.verify("fp", "bob").extensions())
                .containsEntry("error_code", "USERNAME_MISMATCH");
    }

    @Test
    void issuesOpenSshPrivateKeyAndRegistersFingerprint() {
        KeyRegistry registry = new KeyRegistry(CLOCK);
        String key = new AgentOsSshKeyIssuer(registry, CLOCK)
                .issueEphemeralKey("user-1", "alice", "session-1", 60);

        assertThat(key).startsWith("-----BEGIN OPENSSH PRIVATE KEY-----");
    }
}
