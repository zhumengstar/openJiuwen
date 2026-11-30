/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLConnection;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * Minimal mTLS client used by the Windows verification script.
 *
 * <p>Presents {@code tls/client.p12} as the client certificate, trusts the server
 * certificate in {@code tls/client-trust.p12}, and connects to the demo's HTTPS
 * endpoint. This avoids the built-in Windows {@code curl.exe}
 * limitation: its Schannel backend cannot present a PKCS12 client certificate.
 *
 * <p>Usage: {@code java scripts/MtlsClient.java [pkcs12-path] [password] [url]
 * [expected-status] [user-id]}
 * Run from the demo root so the default relative {@code tls/client.p12} resolves.
 *
 * @since 0.1.2
 */
public class MtlsClient {
    /**
     * Sends one mTLS request and verifies the returned HTTP status.
     *
     * @param args optional PKCS12 path, password, URL, expected status, and user ID
     * @throws GeneralSecurityException if TLS material cannot be initialized
     * @throws IOException if TLS material or the endpoint cannot be read
     */
    public static void main(String[] args) throws GeneralSecurityException, IOException {
        String keystorePath = args.length > 0 ? args[0] : "tls/client.p12";
        String password = args.length > 1 ? args[1] : "demo-tls-pass";
        String url = args.length > 2 ? args[2] : "https://127.0.0.1:8443/health";
        int expectedStatus = args.length > 3 ? Integer.parseInt(args[3]) : 200;
        String userId = args.length > 4 ? args[4] : "";

        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(keystorePath)) {
            ks.load(in, password.toCharArray());
        }
        kmf.init(ks, password.toCharArray());

        Path truststorePath = Path.of(keystorePath).resolveSibling("client-trust.p12");
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        KeyStore truststore = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(truststorePath.toFile())) {
            truststore.load(in, password.toCharArray());
        }
        tmf.init(truststore);

        SSLContext ctx = SSLContext.getInstance("TLS"); // NOSONAR: java:S4423 - "TLS" 为 JSSE 最强协商别名
        ctx.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);

        URLConnection connection = URI.create(url).toURL().openConnection();
        if (!(connection instanceof HttpsURLConnection conn)) {
            throw new IllegalArgumentException("HTTPS URL is required: " + url);
        }
        conn.setSSLSocketFactory(ctx.getSocketFactory());
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(8000);
        if (!userId.isBlank()) {
            conn.setRequestProperty("X-User-ID", userId);
        }

        int code = conn.getResponseCode();
        try (InputStream body = code < 400 ? conn.getInputStream() : conn.getErrorStream()) {
            if (body != null) {
                body.readAllBytes();
            }
        }
        if (code != expectedStatus) {
            throw new IllegalStateException("Expected HTTP " + expectedStatus + " but received " + code);
        }
    }
}
