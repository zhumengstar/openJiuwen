/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowapi;

import com.openjiuwen.studio.dsl.util.OutboundUrlSafety;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

/**
 * HTTP SSE reader — 1:1 with Python {@code RestfulApiToolNew.astream} line protocol.
 *
 * <p>Reads response body line-by-line; yields payloads of lines starting with {@code data:}
 * after stripping the prefix (same as {@code DATA_PREFIX} / {@code removeprefix}).
 *
 * @since 2026-08-26
 */
public final class RestfulApiSseClient {
    /**
     * * * Python {@code DATA_PREFIX}.
     */
    public static final String DATA_PREFIX = "data:";

    private RestfulApiSseClient() {}

    /**
     * Parse SSE {@code data:} lines from an input stream (test / shared entry).
     *
     * @param in response body
     * @return iterator of payloads (prefix stripped)
     */
    public static Iterator<Object> parseSseDataLines(InputStream in) {
        return parseSseDataLines(in, 0);
    }

    /**
     * * Parse SSE with optional wall-clock deadline (0 = no extra deadline beyond HttpRequest timeout).
     *
     * @param in in
     * @param deadlineMs deadlineMs
     * @return result
     * @since 0.1.0
     */
    public static Iterator<Object> parseSseDataLines(InputStream in, long deadlineMs) {
        long deadlineNanos = deadlineMs > 0 ? System.nanoTime() + deadlineMs * 1_000_000L : 0L;
        BufferedReader reader =
                new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8), 8192);
        return new SseDataLineIterator(reader, deadlineNanos);
    }

    private static final class SseDataLineIterator implements Iterator<Object> {
        private final BufferedReader reader;
        private final long deadlineNanos;
        private String next;
        private boolean primed;
        private boolean closed;

        SseDataLineIterator(BufferedReader reader, long deadlineNanos) {
            this.reader = reader;
            this.deadlineNanos = deadlineNanos;
        }

        private void closeReader() {
            if (!closed) {
                closed = true;
                try {
                    reader.close();
                } catch (IOException ignored) {
                    // ignore
                }
            }
        }

        private void checkDeadline() {
            if (deadlineNanos > 0 && System.nanoTime() > deadlineNanos) {
                throw new UncheckedIOException(new IOException("SSE read deadline exceeded"));
            }
        }

        /**
         * Read one SSE line with a hard length cap (BufferedReader.readLine has no limit).
         *
         * @return line text, or empty when EOF with no pending chars
         * @throws IOException when the underlying reader fails or the line is too long
         */
        private Optional<String> readLimitedLine() throws IOException {
            StringBuilder sb = new StringBuilder();
            while (true) {
                int ch = reader.read();
                if (ch < 0) {
                    return sb.length() == 0 ? Optional.empty() : Optional.of(sb.toString());
                }
                if (ch == '\n') {
                    return Optional.of(sb.toString());
                }
                if (ch == '\r') {
                    reader.mark(1);
                    int n = reader.read();
                    if (n != '\n' && n >= 0) {
                        reader.reset();
                    }
                    return Optional.of(sb.toString());
                }
                sb.append((char) ch);
                if (sb.length() > OutboundUrlSafety.MAX_SSE_LINE_CHARS) {
                    throw new IOException(
                            "SSE line exceeds " + OutboundUrlSafety.MAX_SSE_LINE_CHARS + " characters");
                }
            }
        }

        private void prime() {
            if (primed) {
                return;
            }
            primed = true;
            next = null;
            try {
                Optional<String> line;
                while ((line = readLimitedLine()).isPresent()) {
                    checkDeadline();
                    String stripped = line.get().strip();
                    if (!stripped.isEmpty() && stripped.startsWith(DATA_PREFIX)) {
                        next = stripped.substring(DATA_PREFIX.length());
                        return;
                    }
                }
                closeReader();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /**
         * hasNext.
         *
         * @return result
         * @since 0.1.0
         */

        @Override
        public boolean hasNext() {
            prime();
            if (next == null) {
                closeReader();
            }
            return next != null;
        }

        /**
         * next.
         *
         * @return result
         * @since 0.1.0
         */

        @Override
        public Object next() {
            if (!hasNext()) {
                throw new NoSuchElementException();
            }
            String out = next;
            next = null;
            primed = false;
            return out;
        }
    }

    /**
     * Eager collect for tests.
     *
     * @param body utf-8 SSE body
     * @return payloads
     */
    public static List<Object> parseSseDataLines(String body) {
        List<Object> out = new ArrayList<>();
        parseSseDataLines(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)))
                .forEachRemaining(out::add);
        return out;
    }

    /**
     * Outbound target plus original URL used only in non-2xx error messages.
     *
     * @param prepared prepared / possibly IP-pinned outbound
     * @param diagnosticUrl original request URL (query stripped in error path)
     */
    public record DiagnosticTarget(OutboundUrlSafety.PreparedOutbound prepared, String diagnosticUrl) {}

    /**
     * Stream HTTP response as SSE data lines (Python {@code astream} HTTP path).
     *
     * @param url url
     * @param method method
     * @param body request body
     * @param headers headers
     * @param timeoutMs timeout
     * @return iterator of data-line payloads
     * @throws Exception on transport / non-2xx
     */
    public static Iterator<Object> stream(
            String url, String method, String body, Map<String, String> headers, long timeoutMs)
            throws Exception {
        return stream(
                new DiagnosticTarget(OutboundUrlSafety.prepareOutbound(url), url),
                method,
                body,
                headers,
                timeoutMs);
    }

    /**
     * Stream using a pre-validated / possibly IP-pinned outbound target.
     *
     * @param prepared prepared outbound
     * @param method method
     * @param body body
     * @param headers headers
     * @param timeoutMs timeout
     * @return iterator
     * @throws Exception on transport / non-2xx
     */
    public static Iterator<Object> stream(
            OutboundUrlSafety.PreparedOutbound prepared,
            String method,
            String body,
            Map<String, String> headers,
            long timeoutMs)
            throws Exception {
        String diagnosticUrl =
                prepared == null || prepared.connectUri() == null
                        ? ""
                        : prepared.connectUri().toString();
        return stream(new DiagnosticTarget(prepared, diagnosticUrl), method, body, headers, timeoutMs);
    }

    /**
     * Stream using a pre-validated outbound target, with original URL for error diagnostics.
     *
     * @param target prepared outbound + diagnostic URL
     * @param method method
     * @param body body
     * @param headers headers
     * @param timeoutMs timeout
     * @return iterator
     * @throws Exception on transport / non-2xx
     */
    public static Iterator<Object> stream(
            DiagnosticTarget target,
            String method,
            String body,
            Map<String, String> headers,
            long timeoutMs)
            throws Exception {
        OutboundUrlSafety.PreparedOutbound prepared = target.prepared();
        String diagnosticUrl = target.diagnosticUrl();
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(timeoutMs)).build();
        HttpRequest.Builder rb =
                HttpRequest.newBuilder(prepared.connectUri()).timeout(Duration.ofMillis(timeoutMs));
        OutboundUrlSafety.applyHostHeader(rb, prepared);
        if (headers != null) {
            headers.forEach(rb::header);
        }
        applyMethod(rb, method, body == null ? "" : body);
        HttpResponse<InputStream> resp =
                client.send(rb.build(), HttpResponse.BodyHandlers.ofInputStream());
        int code = resp.statusCode();
        if (code < 200 || code >= 300) {
            String snippet = readLimitedUtf8(resp.body(), FlowApiHttpErrorDetail.MAX_BODY_CHARS);
            throw new IOException(FlowApiHttpErrorDetail.format(code, diagnosticUrl, snippet));
        }
        InputStream bodyStream = resp.body();
        Iterator<Object> inner = parseSseDataLines(bodyStream, timeoutMs);
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                try {
                    return inner.hasNext();
                } catch (UncheckedIOException e) {
                    closeQuietly(bodyStream);
                    throw e;
                }
            }

            @Override
            public Object next() {
                try {
                    Object v = inner.next();
                    if (!inner.hasNext()) {
                        closeQuietly(bodyStream);
                    }
                    return v;
                } catch (NoSuchElementException | UncheckedIOException e) {
                    closeQuietly(bodyStream);
                    throw e;
                }
            }
        };
    }

    private static void applyMethod(HttpRequest.Builder rb, String method, String body) {
        String payload = body == null ? "" : body;
        String m = method == null || method.isBlank() ? "POST" : method.toUpperCase(Locale.ROOT);
        switch (m) {
            case "GET" -> rb.GET();
            case "HEAD", "OPTIONS", "TRACE" -> rb.method(m, HttpRequest.BodyPublishers.noBody());
            case "POST" -> rb.POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            case "PUT" -> rb.PUT(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            case "PATCH" -> rb.method("PATCH", HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            case "DELETE" -> rb.DELETE();
            default -> throw new IllegalArgumentException("unsupported HTTP method: " + m);
        }
    }

    private static String readLimitedUtf8(InputStream in, int maxChars) {
        if (in == null) {
            return "";
        }
        try (InputStream stream = in) {
            byte[] bytes = stream.readNBytes(Math.max(0, maxChars));
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            return "";
        }
    }

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException ignored) {
            // ignore
        }
    }
}
