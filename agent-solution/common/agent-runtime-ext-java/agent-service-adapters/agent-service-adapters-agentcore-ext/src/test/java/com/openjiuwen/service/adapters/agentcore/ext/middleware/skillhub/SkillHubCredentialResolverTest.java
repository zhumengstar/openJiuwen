/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillHubCredentialResolver;

import org.junit.jupiter.api.Test;

/** Exercises credential separation and redaction without reflection into Spring configuration. */
class SkillHubCredentialResolverTest {
    @Test
    void absentDecryptorDisablesBothCredentialDomains() {
        var resolver = new SkillHubCredentialResolver(null);

        assertThat(resolver.outbound("outbound-ciphertext")).isEmpty();
        assertThat(resolver.admin("admin-ciphertext")).isEmpty();
    }

    @Test
    void emptySettingsDoNotInvokeDecryptor() {
        var resolver = new SkillHubCredentialResolver(value -> {
            throw new AssertionError("blank configuration must not be decrypted");
        });

        assertThat(resolver.outbound(null)).isEmpty();
        assertThat(resolver.admin("  ")).isEmpty();
    }

    @Test
    void inboundAndOutboundCredentialsAreResolvedSeparately() {
        var resolver = new SkillHubCredentialResolver(value -> "decrypted:" + value);

        assertThat(resolver.outbound("outbound")).isEqualTo("decrypted:outbound");
        assertThat(resolver.admin("admin")).contains("decrypted:admin");
    }

    @Test
    void decryptFailuresAreFailFastAndDoNotExposeCiphertextOrCause() {
        var resolver = new SkillHubCredentialResolver(value -> {
            throw new IllegalStateException("secret ciphertext=" + value);
        });

        assertThatThrownBy(() -> resolver.outbound("secret-ciphertext")).isInstanceOf(IllegalStateException.class)
                .hasMessage("SkillHub credential decryption failed").hasNoCause();
        assertThatThrownBy(() -> resolver.admin("admin-ciphertext")).isInstanceOf(IllegalStateException.class)
                .hasMessage("SkillHub credential decryption failed").hasNoCause();
    }

    @Test
    void emptyDecryptionResultDoesNotBecomeAnAbsentCredential() {
        var resolver = new SkillHubCredentialResolver(value -> " ");

        assertThatThrownBy(() -> resolver.admin("configured")).isInstanceOf(IllegalStateException.class)
                .hasMessage("SkillHub credential decryption failed");
    }
}
