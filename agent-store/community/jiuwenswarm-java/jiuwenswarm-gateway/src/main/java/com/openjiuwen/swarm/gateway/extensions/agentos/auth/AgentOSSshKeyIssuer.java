/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.extensions.agentos.auth;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

import org.bouncycastle.crypto.params.AsymmetricKeyParameter;
import org.bouncycastle.crypto.util.OpenSSHPrivateKeyUtil;
import org.bouncycastle.crypto.util.OpenSSHPublicKeyUtil;
import org.bouncycastle.crypto.util.PrivateKeyFactory;
import org.bouncycastle.crypto.util.PublicKeyFactory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Generate OpenSSH ephemeral keys and register fingerprints in {@link KeyRegistry}.
 *
 * <p>Mirrors Python's {@code AgentOSSshKeyIssuer} in
 * {@code extensions/agentos/auth/ssh_key_issuer.py}. Python uses {@code asyncssh.generate_private_key}
 * for key generation; this Java equivalent uses JCA ({@link KeyPairGenerator}) for key generation
 * and serializes the private key in OpenSSH/PKCS8 PEM format.
 *
 * @since 0.2.0
 */
public class AgentOSSshKeyIssuer implements SshKeyIssuer {

    private static final Logger LOG = LoggerFactory.getLogger(AgentOSSshKeyIssuer.class);

    private final KeyRegistry registry;
    private final String keyType;

    public AgentOSSshKeyIssuer(KeyRegistry registry, String keyType) {
        this.registry = registry;
        String kt = keyType == null ? "" : keyType.strip();
        this.keyType = kt.isEmpty() ? "ssh-ed25519" : kt;
    }

    public AgentOSSshKeyIssuer(KeyRegistry registry) {
        this(registry, "ssh-ed25519");
    }

    public KeyRegistry getRegistry() {
        return registry;
    }

    @Override
    public String issueEphemeralKey(String userId, String username, String sessionId, double ttlSec) {
        try {
            KeyPair keyPair = generateKeyPair(keyType);
            AsymmetricKeyParameter publicKey = PublicKeyFactory.createKey(keyPair.getPublic().getEncoded());
            AsymmetricKeyParameter privateKey = PrivateKeyFactory.createKey(keyPair.getPrivate().getEncoded());
            String fingerprint = computeFingerprint(OpenSSHPublicKeyUtil.encodePublicKey(publicKey));
            double now = System.currentTimeMillis() / 1000.0;
            double ttl = Math.max(0.0, ttlSec);
            String uid = userId == null ? "" : userId.strip();
            String uname = (username == null || username.strip().isEmpty())
                    ? (uid.isEmpty() ? "unknown" : uid)
                    : username.strip();
            String sid = (sessionId == null || sessionId.strip().isEmpty())
                    ? null : sessionId.strip();
            Double expiresAt = ttl > 0 ? now + ttl : null;

            registry.register(new KeyRegistryEntry(
                    fingerprint, uid, uname, "tui_switch", sid, expiresAt, now));

            LOG.info("[AgentOSAuth] issued ephemeral SSH key: user_id={} session={} ttl={}s fp={}",
                    uid, sid, (int) ttl, fingerprint);

            return exportPrivateKey(OpenSSHPrivateKeyUtil.encodePrivateKey(privateKey));
        } catch (Exception e) {
            throw new RuntimeException("Failed to issue ephemeral SSH key: " + e.getMessage(), e);
        }
    }

    private KeyPair generateKeyPair(String keyType) throws NoSuchAlgorithmException {
        if ("ssh-ed25519".equals(keyType)) {
            KeyPairGenerator g = KeyPairGenerator.getInstance("Ed25519");
            return g.generateKeyPair();
        } else if (keyType.startsWith("ssh-rsa") || "rsa".equalsIgnoreCase(keyType)) {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            return g.generateKeyPair();
        } else {
            throw new IllegalArgumentException("Unsupported key type: " + keyType);
        }
    }

    /**
     * Compute the SSH public-key fingerprint in SHA-256 format (matching OpenSSH {@code SHA256:base64}).
     */
    private static String computeFingerprint(byte[] openSshBlob) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            byte[] hash = sha256.digest(openSshBlob);
            return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(hash);
        } catch (Exception e) {
            throw new RuntimeException("Failed to compute fingerprint: " + e.getMessage(), e);
        }
    }

    /**
     * Export a private key in PKCS8 PEM format.
     */
    private static String exportPrivateKey(byte[] privateKey) {
        Base64.Encoder encoder = Base64.getMimeEncoder(64, "\n".getBytes());
        String encoded = encoder.encodeToString(privateKey);
        return "-----BEGIN OPENSSH PRIVATE KEY-----\n" + encoded
                + "\n-----END OPENSSH PRIVATE KEY-----\n";
    }
}
