/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.util;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Outbound URL validation for workflow-configured HTTP/MCP endpoints (SSRF mitigation).
 *
 * <p>Private, loopback, link-local and cloud-metadata targets are rejected by default. This is
 * deliberate security hardening (the Python oracle leaves KB/Flow API endpoints unvalidated; the
 * closest analogue is the SSRF check in {@code jiuwen/extension/wrapper/restful_api_new.py}); to
 * reach an intranet endpoint set {@code STUDIO_DSL_OUTBOUND_ALLOW_PRIVATE=true} (or
 * {@code -Dstudio.dsl.outbound.allowPrivate=true}).
 *
 * @since 2026-08-27
 */
public final class OutboundUrlSafety {
    /** Soft cap for HTTP response bodies (KB / Flow API). L1#18: align oracle MAX_RESULT_SIZE = 10MB. */
    public static final int MAX_HTTP_BODY_BYTES = 10 * 1024 * 1024;

    /** Soft cap for a single SSE line. */
    public static final int MAX_SSE_LINE_CHARS = 1024 * 1024;

    /**
     * Appended to every restricted-target rejection so the operator sees how to reach an intranet
     * endpoint (e.g. an on-prem KB / Flow API deployment) without reading the source.
     */
    private static final String PRIVATE_TARGET_HINT =
            " (SSRF hardening: private/intranet targets are rejected by default; set "
                    + "STUDIO_DSL_OUTBOUND_ALLOW_PRIVATE=true or -Dstudio.dsl.outbound.allowPrivate=true "
                    + "to allow them)";

    private OutboundUrlSafety() {}

    /**
     * Prepared outbound target: connect URI may be IP-pinned for plain HTTP to shrink DNS-rebinding
     * window; HTTPS keeps the original hostname (SNI) after dual-resolve validation.
     *
     * @param connectUri URI passed to {@link HttpRequest}
     * @param hostHeader optional {@code Host} override when connectUri is IP-pinned (null if unused)
     */
    public record PreparedOutbound(URI connectUri, String hostHeader) {}

    /**
     * Validate URL before outbound HTTP/MCP calls.
     *
     * @param url rendered URL
     * @throws IllegalArgumentException when URL is unsafe or malformed
     */
    public static void validateOutbound(String url) {
        prepareOutbound(url);
    }

    /**
     * Validate and prepare a connect URI. Plain {@code http} is rewritten to the first resolved
     * public IP with a {@code Host} header (mitigates DNS rebinding TOCTOU). {@code https} keeps
     * the hostname for SNI after resolving twice and requiring a stable public answer set.
     *
     * @param url rendered URL
     * @return prepared target
     */
    public static PreparedOutbound prepareOutbound(String url) {
        URI uri = parseHttpUri(url);
        String host = uri.getHost();
        if (allowsPrivateOutbound()) {
            return new PreparedOutbound(uri, null);
        }
        if (isBlockedHost(host)) {
            throw new IllegalArgumentException(
                    "outbound URL targets restricted host: " + host + PRIVATE_TARGET_HINT);
        }
        InetAddress[] first = resolveAll(host);
        assertAllPublic(first);
        InetAddress[] second = resolveAll(host);
        assertAllPublic(second);
        if (!sameAddressSet(first, second)) {
            throw new IllegalArgumentException("outbound URL DNS answer unstable (possible rebinding): " + host);
        }
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        if ("http".equals(scheme) && !isIpLiteral(host)) {
            return pinHttpToAddress(uri, host, first[0]);
        }
        return new PreparedOutbound(uri, null);
    }

    /**
     * Apply optional Host header for IP-pinned HTTP requests.
     *
     * @param builder request builder
     * @param prepared prepared outbound
     */
    public static void applyHostHeader(HttpRequest.Builder builder, PreparedOutbound prepared) {
        if (prepared.hostHeader() != null && !prepared.hostHeader().isBlank()) {
            builder.setHeader("Host", prepared.hostHeader());
        }
    }

    /**
     * Body handler that rejects responses larger than {@link #MAX_HTTP_BODY_BYTES}.
     *
     * @return limited string body handler
     */
    public static HttpResponse.BodyHandler<String> limitedStringBodyHandler() {
        return limitedStringBodyHandler(MAX_HTTP_BODY_BYTES);
    }

    /**
     * Body handler that rejects responses larger than {@code maxBytes}.
     *
     * @param maxBytes max response size
     * @return limited string body handler
     */
    public static HttpResponse.BodyHandler<String> limitedStringBodyHandler(int maxBytes) {
        return info -> HttpResponse.BodySubscribers.mapping(
                new LimitingByteArraySubscriber(maxBytes),
                bytes -> new String(bytes, StandardCharsets.UTF_8));
    }

    /**
     * Collects at most {@code maxBytes} from the response; throws if the body is larger.
     */
    private static final class LimitingByteArraySubscriber
            implements HttpResponse.BodySubscriber<byte[]> {
        private final int maxBytes;
        private final java.util.concurrent.CompletableFuture<byte[]> result =
                new java.util.concurrent.CompletableFuture<>();
        private final java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        private volatile boolean overflow;

        LimitingByteArraySubscriber(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public java.util.concurrent.CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(java.util.List<java.nio.ByteBuffer> items) {
            if (overflow) {
                return;
            }
            for (java.nio.ByteBuffer bb : items) {
                int remaining = bb.remaining();
                if (buf.size() + remaining > maxBytes) {
                    overflow = true;
                    result.completeExceptionally(
                            new IllegalStateException(
                                    "outbound HTTP response exceeds " + maxBytes + " bytes"));
                    return;
                }
                byte[] chunk = new byte[remaining];
                bb.get(chunk);
                buf.write(chunk, 0, chunk.length);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            result.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            if (!overflow) {
                result.complete(buf.toByteArray());
            }
        }
    }

    private static URI parseHttpUri(String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("outbound URL is empty");
        }
        URI uri;
        try {
            uri = URI.create(url.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("invalid outbound URL: " + url, e);
        }
        String scheme = uri.getScheme();
        if (scheme == null) {
            throw new IllegalArgumentException("outbound URL missing scheme: " + url);
        }
        String s = scheme.toLowerCase(Locale.ROOT);
        if (!"http".equals(s) && !"https".equals(s)) {
            throw new IllegalArgumentException("outbound URL scheme not allowed: " + scheme);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("outbound URL missing host: " + url);
        }
        return uri;
    }

    private static InetAddress[] resolveAll(String host) {
        try {
            InetAddress[] addrs = InetAddress.getAllByName(host);
            if (addrs == null || addrs.length == 0) {
                throw new IllegalArgumentException("outbound URL did not resolve: " + host);
            }
            return addrs;
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("outbound URL DNS lookup failed: " + host, e);
        }
    }

    private static void assertAllPublic(InetAddress[] addrs) {
        for (InetAddress addr : addrs) {
            if (isBlockedAddress(addr)) {
                throw new IllegalArgumentException(
                        "outbound URL resolves to restricted address: " + addr.getHostAddress() + PRIVATE_TARGET_HINT);
            }
        }
    }

    private static boolean sameAddressSet(InetAddress[] a, InetAddress[] b) {
        Set<String> left = new HashSet<>();
        for (InetAddress addr : a) {
            left.add(addr.getHostAddress());
        }
        Set<String> right = new HashSet<>();
        for (InetAddress addr : b) {
            right.add(addr.getHostAddress());
        }
        return left.equals(right);
    }

    private static PreparedOutbound pinHttpToAddress(URI uri, String originalHost, InetAddress addr) {
        String ipHost = formatLiteralHost(addr);
        try {
            URI pinned = new URI(
                    uri.getScheme(),
                    uri.getUserInfo(),
                    ipHost,
                    uri.getPort(),
                    uri.getPath(),
                    uri.getQuery(),
                    uri.getFragment());
            String hostHeader = originalHost;
            int port = uri.getPort();
            if (port > 0 && port != 80) {
                hostHeader = originalHost + ":" + port;
            }
            return new PreparedOutbound(pinned, hostHeader);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("failed to pin outbound URL to resolved address", e);
        }
    }

    private static String formatLiteralHost(InetAddress addr) {
        String ha = addr.getHostAddress();
        // Strip IPv6 zone id if present (fe80::1%eth0)
        int zone = ha.indexOf('%');
        if (zone >= 0) {
            ha = ha.substring(0, zone);
        }
        if (addr.getAddress().length == 16) {
            return ha;
        }
        return ha;
    }

    private static boolean isIpLiteral(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        // URI host for IPv6 is without brackets
        try {
            InetAddress addr = InetAddress.getByName(host);
            return Objects.equals(addr.getHostAddress(), host)
                    || host.contains(":")
                    || host.chars().allMatch(c -> (c >= '0' && c <= '9') || c == '.');
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private static boolean isBlockedHost(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        if ("localhost".equals(h) || h.endsWith(".localhost")) {
            return true;
        }
        if ("metadata.google.internal".equals(h) || "metadata.google".equals(h)) {
            return true;
        }
        return false;
    }

    /**
     * Private/intranet opt-out: env {@code STUDIO_DSL_OUTBOUND_ALLOW_PRIVATE} wins, then the system
     * property {@code studio.dsl.outbound.allowPrivate} (module convention, lets tests drive the
     * contract); unset → blocked.
     *
     * @return true when private targets are allowed
     */
    private static boolean allowsPrivateOutbound() {
        String env = System.getenv("STUDIO_DSL_OUTBOUND_ALLOW_PRIVATE");
        if (env != null && !env.isBlank()) {
            return Boolean.parseBoolean(env.trim());
        }
        return Boolean.getBoolean("studio.dsl.outbound.allowPrivate");
    }

    static boolean isBlockedAddress(InetAddress addr) {
        if (addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress()) {
            return true;
        }
        if (addr.isSiteLocalAddress()) {
            return true;
        }
        byte[] raw = addr.getAddress();
        if (raw.length == 16 && isIpv4Mapped(raw)) {
            return isBlockedIpv4(raw[12] & 0xFF, raw[13] & 0xFF, raw[14] & 0xFF, raw[15] & 0xFF);
        }
        if (raw.length == 16) {
            return isBlockedIpv6(raw);
        }
        if (raw.length == 4) {
            return isBlockedIpv4(raw[0] & 0xFF, raw[1] & 0xFF, raw[2] & 0xFF, raw[3] & 0xFF);
        }
        return false;
    }

    private static boolean isIpv4Mapped(byte[] raw) {
        // ::ffff:0:0/96
        for (int i = 0; i < 10; i++) {
            if (raw[i] != 0) {
                return false;
            }
        }
        return (raw[10] & 0xFF) == 0xFF && (raw[11] & 0xFF) == 0xFF;
    }

    private static boolean isBlockedIpv6(byte[] raw) {
        int b0 = raw[0] & 0xFF;
        // Unique local addresses fc00::/7
        if ((b0 & 0xFE) == 0xFC) {
            return true;
        }
        // Deprecated site-local fec0::/10 (also covered by isSiteLocalAddress on some JDKs)
        if (b0 == 0xFE && (raw[1] & 0xC0) == 0xC0) {
            return true;
        }
        return false;
    }

    private static boolean isBlockedIpv4(int b0, int b1, int b2, int b3) {
        // 0.0.0.0/8
        if (b0 == 0) {
            return true;
        }
        // 127.0.0.0/8
        if (b0 == 127) {
            return true;
        }
        // 10.0.0.0/8
        if (b0 == 10) {
            return true;
        }
        // 172.16.0.0/12
        if (b0 == 172 && b1 >= 16 && b1 <= 31) {
            return true;
        }
        // 192.168.0.0/16
        if (b0 == 192 && b1 == 168) {
            return true;
        }
        // 169.254.0.0/16 link-local / cloud metadata
        if (b0 == 169 && b1 == 254) {
            return true;
        }
        // CGNAT 100.64.0.0/10
        if (b0 == 100 && b1 >= 64 && b1 <= 127) {
            return true;
        }
        // Alibaba / common cloud metadata 100.100.100.200
        if (b0 == 100 && b1 == 100 && b2 == 100 && b3 == 200) {
            return true;
        }
        return false;
    }
}
