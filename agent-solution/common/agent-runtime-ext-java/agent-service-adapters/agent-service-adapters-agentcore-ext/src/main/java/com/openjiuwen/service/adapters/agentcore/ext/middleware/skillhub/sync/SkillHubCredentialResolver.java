/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import com.openjiuwen.service.adapters.common.credential.CredentialDecryptor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;

/**
 * Keeps inbound and outbound credential domains separate and never exposes decryption details.
 *
 * @since 2026-10-23
 */
public final class SkillHubCredentialResolver {
    private static final Logger LOG = LoggerFactory.getLogger(SkillHubCredentialResolver.class);

    private final CredentialDecryptor decryptor;

    public SkillHubCredentialResolver(CredentialDecryptor decryptor) {
        this.decryptor = decryptor;
    }

    /**
     * Decrypts an outbound credential, returning an empty string when nothing is configured.
     *
     * @param encrypted configured ciphertext, may be blank
     * @return plaintext credential or empty string
     */
    public String outbound(String encrypted) {
        return resolve(encrypted, false).orElse("");
    }

    /**
     * Decrypts the management token; an empty result disables the management routes.
     *
     * @param encrypted configured ciphertext, may be blank
     * @return plaintext token, empty when it is absent or undecryptable
     */
    public Optional<String> admin(String encrypted) {
        return resolve(encrypted, true);
    }

    private Optional<String> resolve(String encrypted, boolean admin) {
        if (encrypted == null || encrypted.isBlank()) {
            return Optional.empty();
        }
        if (decryptor == null) {
            LOG.warn(
                    "SkillHub credential decryptor unavailable; {}" + " credential" + " disabled", admin ? "management"
                    : "outbound");
            return Optional.empty();
        }
        try {
            String plain = decryptor.decrypt(encrypted);
            if (plain == null || plain.isBlank()) {
                throw new IllegalStateException("SkillHub credential decrypted to an empty value");
            }
            return Optional.of(plain);
        } catch (IllegalArgumentException | IllegalStateException ex) {
            // decrypt() documents IllegalArgumentException for undecryptable ciphertext; the message
            // is dropped so neither the ciphertext nor the decryptor's detail reaches the caller.
            throw new IllegalStateException("SkillHub credential decryption failed");
        }
    }
}
