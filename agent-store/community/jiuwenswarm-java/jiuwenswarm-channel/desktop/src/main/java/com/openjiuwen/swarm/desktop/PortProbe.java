/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.desktop;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.time.Duration;

/**
 * Probes TCP and HTTP readiness of backend services launched by the desktop shell.
 *
 * <p>Mirrors the Python {@code wait_for_tcp} / {@code wait_for_http} helpers in
 * {@code desktop_app.py}: polls every 350&nbsp;ms until the port responds or the
 * deadline expires. A dead child process should be detected by the caller via
 * {@link Process#isAlive} between probes rather than waiting the full timeout.
 *
 * @since 0.2.5
 */
public final class PortProbe {

    private static final Duration POLL_INTERVAL = Duration.ofMillis(350);
    private static final int CONNECT_TIMEOUT_MS = 1500;

    private PortProbe() {
    }

    /**
     * Block until a TCP connection to {@code host:port} succeeds.
     *
     * @param host            target host
     * @param port            target port
     * @param timeoutSeconds  maximum wait in seconds
     * @throws InterruptedException if the calling thread is interrupted while sleeping
     * @throws IOException           if the port is not accepting connections within the timeout
     */
    public static void waitForTcp(String host, int port, long timeoutSeconds)
            throws InterruptedException, IOException {
        long deadline = System.currentTimeMillis() + timeoutSeconds * 1000;
        IOException lastError = null;
        while (System.currentTimeMillis() < deadline) {
            if (probeTcp(host, port)) {
                return;
            }
            Thread.sleep(POLL_INTERVAL.toMillis());
        }
        throw new IOException("Port " + host + ":" + port
                + " not ready within " + timeoutSeconds + "s"
                + (lastError != null ? ": " + lastError.getMessage() : ""));
    }

    /**
     * Block until an HTTP GET to {@code http://host:port/path} returns a status code below 500.
     *
     * <p>A 404 still counts as ready — the server is up, the path just may not exist yet.
     *
     * @param host            target host
     * @param port            target port
     * @param path            HTTP path (e.g. {@code "/"})
     * @param timeoutSeconds  maximum wait in seconds
     * @throws InterruptedException if the calling thread is interrupted while sleeping
     * @throws IOException           if the HTTP endpoint is not responding within the timeout
     */
    public static void waitForHttp(String host, int port, String path, long timeoutSeconds)
            throws InterruptedException, IOException {
        long deadline = System.currentTimeMillis() + timeoutSeconds * 1000;
        while (System.currentTimeMillis() < deadline) {
            int status = probeHttp(host, port, path);
            if (status > 0 && status < 500) {
                return;
            }
            Thread.sleep(POLL_INTERVAL.toMillis());
        }
        throw new IOException("HTTP " + host + ":" + port + path
                + " not ready within " + timeoutSeconds + "s");
    }

    /** Single TCP connect attempt. Returns {@code true} on success. */
    public static boolean probeTcp(String host, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    /** Single HTTP GET attempt. Returns the status code, or -1 on failure. */
    public static int probeHttp(String host, int port, String path) {
        try {
            URI uri = new URI("http", null, host, port, path, null, null);
            HttpURLConnection conn = (HttpURLConnection) uri.toURL().openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(CONNECT_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            return conn.getResponseCode();
        } catch (Exception ignored) {
            return -1;
        }
    }
}
