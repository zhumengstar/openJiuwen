/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.auth;

import org.bouncycastle.crypto.params.AsymmetricKeyParameter;
import org.bouncycastle.crypto.util.OpenSSHPrivateKeyUtil;
import org.bouncycastle.crypto.util.OpenSSHPublicKeyUtil;
import org.bouncycastle.crypto.util.PrivateKeyFactory;
import org.bouncycastle.crypto.util.PublicKeyFactory;

import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.Base64;

/** JDK/BouncyCastle Ed25519 implementation of the AgentOS ephemeral-key issuer. */
public final class AgentOsSshKeyIssuer implements SshKeyIssuer {
    private final KeyRegistry registry;
    private final Clock clock;

    public AgentOsSshKeyIssuer(KeyRegistry registry) { this(registry, Clock.systemUTC()); }
    public AgentOsSshKeyIssuer(KeyRegistry registry, Clock clock) {
        this.registry = registry;
        this.clock = clock;
    }

    @Override
    public String issueEphemeralKey(String userId, String username, String sessionId, double ttlSeconds) {
        try {
            var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            AsymmetricKeyParameter privateKey = PrivateKeyFactory.createKey(pair.getPrivate().getEncoded());
            AsymmetricKeyParameter publicKey = PublicKeyFactory.createKey(pair.getPublic().getEncoded());
            byte[] publicBlob = OpenSSHPublicKeyUtil.encodePublicKey(publicKey);
            String fingerprint = "SHA256:" + Base64.getEncoder().withoutPadding()
                    .encodeToString(MessageDigest.getInstance("SHA-256").digest(publicBlob));
            double now = clock.millis() / 1000.0;
            double ttl = Math.max(ttlSeconds, 0);
            String resolvedUserId = userId == null ? "" : userId.strip();
            String resolvedUsername = username == null || username.isBlank() ? resolvedUserId : username.strip();
            registry.register(new KeyRegistryEntry(fingerprint, resolvedUserId,
                    resolvedUsername.isEmpty() ? "unknown" : resolvedUsername, "tui_switch",
                    sessionId == null || sessionId.isBlank() ? null : sessionId.strip(),
                    ttl > 0 ? now + ttl : null, now));
            byte[] encoded = OpenSSHPrivateKeyUtil.encodePrivateKey(privateKey);
            return pem("OPENSSH PRIVATE KEY", encoded);
        } catch (Exception error) {
            throw new IllegalStateException("failed to issue ephemeral SSH key", error);
        }
    }

    private static String pem(String type, byte[] data) {
        String body = Base64.getMimeEncoder(70, "\n".getBytes()).encodeToString(data);
        return "-----BEGIN " + type + "-----\n" + body + "\n-----END " + type + "-----\n";
    }
}
