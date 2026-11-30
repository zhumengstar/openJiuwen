/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.sandbox;

import com.openjiuwen.swarm.common.ExternalScriptRunner;
import com.openjiuwen.swarm.common.SensitiveDataFilter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Lifecycle owner for the approved hybrid Jiuwenbox Python service.
 *
 * <p>Java owns policy validation, allow-listed launch, health checks, timeout,
 * diagnostics, and process-tree cleanup. It never installs Jiuwenbox or Python
 * dependencies at runtime.</p>
 */
public final class JiuwenboxRunner implements AutoCloseable {
    public static final String EXECUTABLE_ID = "jiuwenbox-service";
    public static final String ENTRY_PATH = "agent/runtime/jiuwenbox_server.py";

    private static final Logger LOG = LoggerFactory.getLogger(JiuwenboxRunner.class);
    private static final int STDERR_TAIL_LINES = 40;
    private static final Duration HEALTH_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(60);

    private final ExternalScriptRunner scripts;
    private final HttpClient http;
    private final Path runtimeRoot;
    private final ExecutorService pumps;
    private final ReentrantLock lifecycleLock = new ReentrantLock();
    private final Deque<String> stderrTail = new ArrayDeque<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    private ExternalScriptRunner.ManagedProcess process;
    private Endpoint endpoint;
    private Path policyPath;
    private boolean ownsProcess;
    private Instant startedAt;

    public JiuwenboxRunner(Path runtimeRoot) {
        this(runtimeRoot, new ExternalScriptRunner(), HttpClient.newBuilder()
                .connectTimeout(HEALTH_TIMEOUT).build());
    }

    JiuwenboxRunner(Path runtimeRoot, ExternalScriptRunner scripts, HttpClient http) {
        this.runtimeRoot = Objects.requireNonNull(runtimeRoot, "runtimeRoot").toAbsolutePath().normalize();
        this.scripts = Objects.requireNonNull(scripts, "scripts");
        this.http = Objects.requireNonNull(http, "http");
        this.pumps = Executors.newFixedThreadPool(2, runnable -> {
            Thread thread = new Thread(runnable, "jiuwenswarm-jiuwenbox-output");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Ensure an internal or externally managed service is healthy. */
    public Status ensureRunning(StartRequest request) {
        Objects.requireNonNull(request, "request");
        lifecycleLock.lock();
        try {
            ensureOpen();
            Endpoint requested = validateEndpoint(request.host(), request.port(), request.mode());
            Path requestedPolicy = validatePolicy(request.policyPath());
            if (healthCheck(requested)) {
                if (ownsProcess && (!requested.equals(endpoint) || !Objects.equals(requestedPolicy, policyPath))) {
                    stopOwnedProcess();
                } else {
                    endpoint = requested;
                    policyPath = requestedPolicy;
                    return status(State.READY, "healthy");
                }
            }
            if (request.mode() == StartupMode.EXTERNAL) {
                endpoint = requested;
                policyPath = requestedPolicy;
                ownsProcess = false;
                return status(State.UNAVAILABLE, "external service is not healthy");
            }
            stopOwnedProcess();
            Map<String, String> environment = requestedPolicy == null
                    ? Map.of() : Map.of("JIUWENBOX_POLICY_PATH", requestedPolicy.toString());
            try {
                process = scripts.startManaged(EXECUTABLE_ID, ENTRY_PATH,
                        List.of("--host", requested.host(), "--port", Integer.toString(requested.port())),
                        runtimeRoot, environment);
            } catch (IOException | IllegalArgumentException exception) {
                // IllegalArgumentException covers an executable id that the packaged
                // catalog no longer declares (e.g. the bundled script was removed).
                throw new JiuwenboxException("JIUWENBOX_START_FAILED",
                        "Unable to start the configured Jiuwenbox runtime", exception);
            }
            endpoint = requested;
            policyPath = requestedPolicy;
            ownsProcess = true;
            startedAt = Instant.now();
            synchronized (stderrTail) {
                stderrTail.clear();
            }
            pump(process.stdout(), false);
            pump(process.stderr(), true);
            Duration timeout = request.startupTimeout() == null ? Duration.ofSeconds(30) : request.startupTimeout();
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                if (!process.handle().isAlive()) {
                    String detail;
                    synchronized (stderrTail) {
                        detail = stderrTail.isEmpty() ? "process exited during startup" : stderrTail.getLast();
                    }
                    stopOwnedProcess();
                    return status(State.FAILED, detail);
                }
                if (healthCheck(requested)) {
                    return status(State.READY, "healthy");
                }
                LockSupport.parkNanos(Duration.ofMillis(100).toNanos());
                if (Thread.currentThread().isInterrupted()) {
                    stopOwnedProcess();
                    throw new JiuwenboxException("JIUWENBOX_INTERRUPTED", "Jiuwenbox startup was interrupted");
                }
            }
            stopOwnedProcess();
            return status(State.UNAVAILABLE, "health check timed out");
        } finally {
            lifecycleLock.unlock();
        }
    }

    /** Probe the configured endpoint without starting a process. */
    public Status probe(String host, int port) {
        Endpoint requested = validateEndpoint(host, port, StartupMode.EXTERNAL);
        lifecycleLock.lock();
        try {
            endpoint = requested;
            return healthCheck(requested) ? status(State.READY, "healthy")
                    : status(State.UNAVAILABLE, "health check failed");
        } finally {
            lifecycleLock.unlock();
        }
    }

    public Status status() {
        lifecycleLock.lock();
        try {
            if (closed.get()) {
                return status(State.CLOSED, "closed");
            }
            if (endpoint == null) {
                return status(State.STOPPED, "not started");
            }
            if (ownsProcess && (process == null || !process.handle().isAlive())) {
                return status(State.FAILED, "owned process is not alive");
            }
            return healthCheck(endpoint) ? status(State.READY, "healthy")
                    : status(State.UNAVAILABLE, "health check failed");
        } finally {
            lifecycleLock.unlock();
        }
    }

    /** Stop only the process owned by this runner. */
    public void stop() {
        lifecycleLock.lock();
        try {
            stopOwnedProcess();
            endpoint = null;
            policyPath = null;
        } finally {
            lifecycleLock.unlock();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        stop();
        pumps.shutdownNow();
        try {
            if (!pumps.awaitTermination(5, TimeUnit.SECONDS)) {
                LOG.warn("[JiuwenboxRunner] output workers did not stop within the timeout");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean healthCheck(Endpoint target) {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://" + target.host() + ":" + target.port()
                + "/health")).timeout(HEALTH_TIMEOUT).GET().build();
        try {
            HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode() == 200;
        } catch (IOException exception) {
            return false;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void stopOwnedProcess() {
        ExternalScriptRunner.ManagedProcess owned = process;
        process = null;
        if (owned == null || !ownsProcess) {
            ownsProcess = false;
            return;
        }
        owned.close();
        long deadline = System.nanoTime() + STOP_TIMEOUT.toNanos();
        while (owned.handle().isAlive() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(Duration.ofMillis(20).toNanos());
        }
        ownsProcess = false;
    }

    private void pump(InputStream input, boolean stderr) {
        CompletableFuture.runAsync(() -> {
            try (input; BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String safeLine = SensitiveDataFilter.sanitize(line);
                    if (stderr) {
                        synchronized (stderrTail) {
                            stderrTail.addLast(safeLine);
                            while (stderrTail.size() > STDERR_TAIL_LINES) {
                                stderrTail.removeFirst();
                            }
                        }
                    }
                    LOG.debug("[jiuwenbox/{}] {}", stderr ? "stderr" : "stdout", safeLine);
                }
            } catch (IOException exception) {
                LOG.debug("[JiuwenboxRunner] output stream closed: {}", exception.getMessage());
            }
        }, pumps);
    }

    private Status status(State state, String detail) {
        long pid = ownsProcess && process != null ? process.handle().pid() : -1L;
        List<String> diagnostics;
        synchronized (stderrTail) {
            diagnostics = List.copyOf(stderrTail);
        }
        return new Status(state, endpoint, ownsProcess, pid, startedAt,
                SensitiveDataFilter.sanitize(detail), diagnostics);
    }

    private static Endpoint validateEndpoint(String host, int port, StartupMode mode) {
        if (host == null || host.isBlank() || port < 1 || port > 65535) {
            throw new IllegalArgumentException("A valid Jiuwenbox host and port are required");
        }
        try {
            InetAddress address = InetAddress.getByName(host);
            if (mode == StartupMode.INTERNAL && !address.isLoopbackAddress()) {
                throw new JiuwenboxException("BIND_REJECTED", "Internal Jiuwenbox must bind to a loopback address");
            }
        } catch (java.net.UnknownHostException exception) {
            throw new IllegalArgumentException("Invalid Jiuwenbox host", exception);
        }
        return new Endpoint(host, port);
    }

    private static Path validatePolicy(Path policy) {
        if (policy == null) {
            return null;
        }
        Path normalized = policy.toAbsolutePath().normalize();
        if (!Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(normalized)) {
            throw new JiuwenboxException("POLICY_REJECTED", "Jiuwenbox policy must be a regular non-link file");
        }
        return normalized;
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new JiuwenboxException("RUNNER_CLOSED", "Jiuwenbox runner is closed");
        }
    }

    public enum StartupMode {
        INTERNAL,
        EXTERNAL
    }

    public enum State {
        STOPPED,
        READY,
        UNAVAILABLE,
        FAILED,
        CLOSED
    }

    public record Endpoint(String host, int port) {
    }

    public record StartRequest(String host, int port, StartupMode mode, Path policyPath, Duration startupTimeout) {
        public StartRequest {
            mode = mode == null ? StartupMode.INTERNAL : mode;
        }
    }

    public record Status(State state, Endpoint endpoint, boolean owned, long pid, Instant startedAt,
            String detail, List<String> stderrTail) {
    }

    /** Typed lifecycle failure suitable for an RPC error envelope. */
    public static final class JiuwenboxException extends RuntimeException {
        private final String code;

        public JiuwenboxException(String code, String message) {
            super(message);
            this.code = code;
        }

        public JiuwenboxException(String code, String message, Throwable cause) {
            super(message, cause);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }
}
