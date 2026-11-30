/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.kb;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.net.http.HttpClient;

/**
 * H16 parity: {@code KB_SSL_VERIFY} defaults to false (Python {@code settings.kb.ssl_verify});
 * when false, HttpClient uses a trust-all SSLContext.
 *
 * @since 2026-09-28
 */
class KbHttpSslVerifyParityTest {
    @AfterEach
    void tearDown() {
        System.clearProperty("KB_SSL_VERIFY");
        System.clearProperty("knowledge.kb.ssl.verify");
        KbHttp.resetClientForTests();
    }

    @Test
    void sslVerify_defaultsFalse() {
        System.clearProperty("KB_SSL_VERIFY");
        System.clearProperty("knowledge.kb.ssl.verify");
        assertThat(KbHttp.sslVerifyEnabled()).isFalse();
    }

    @Test
    void sslVerify_trueViaProperty() {
        System.setProperty("KB_SSL_VERIFY", "true");
        assertThat(KbHttp.sslVerifyEnabled()).isTrue();
    }

    @Test
    void buildClient_withoutVerify_usesCustomSslContext() throws Exception {
        HttpClient insecure = KbHttp.buildClient(false);
        HttpClient secure = KbHttp.buildClient(true);
        assertThat(sslContextIdentity(insecure)).isNotEqualTo(sslContextIdentity(secure));
        assertThat(sslContextIdentity(insecure)).isNotNull();
    }

    private static Object sslContextIdentity(HttpClient client) throws Exception {
        // HttpClient.sslContext() is public on JDK 11+
        Method m = HttpClient.class.getMethod("sslContext");
        return m.invoke(client);
    }
}
