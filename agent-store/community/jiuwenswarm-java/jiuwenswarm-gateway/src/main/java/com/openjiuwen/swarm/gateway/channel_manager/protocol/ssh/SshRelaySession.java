/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.protocol.ssh;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Shared northbound/southbound handle for one SSH interactive-shell relay.
 *
 * <p>Mirrors Python's {@code SshRelaySession} dataclass in
 * {@code channel_manager/protocol/ssh/ssh_connect.py}. The Python version uses
 * an {@code asyncio.Event} for completion signaling; this Java equivalent uses a
 * {@link CompletableFuture} which the relay task completes when done.
 *
 * @since 0.2.0
 */
public class SshRelaySession {

    /** Process-local PTY dimensions; this object is never put on the message bus. */
    public record TerminalSize(String terminalType, int columns, int lines, int width, int height) {
        public TerminalSize {
            terminalType = terminalType == null || terminalType.isBlank() ? "xterm" : terminalType;
            columns = Math.max(1, columns);
            lines = Math.max(1, lines);
            width = Math.max(0, width);
            height = Math.max(0, height);
        }

        public static TerminalSize defaults() {
            return new TerminalSize("xterm", 80, 24, 0, 0);
        }
    }

    private final String sessionId;
    private final InputStream input;
    private final OutputStream output;
    private final OutputStream error;
    private final Runnable closeAction;
    private final CompletableFuture<Integer> done = new CompletableFuture<>();
    private final AtomicBoolean completed = new AtomicBoolean();
    private final AtomicReference<TerminalSize> terminalSize =
            new AtomicReference<>(TerminalSize.defaults());
    private final AtomicReference<Consumer<TerminalSize>> resizeHandler = new AtomicReference<>();
    private volatile int exitCode = 0;
    private String command;
    private CompletableFuture<?> relayTask;

    public SshRelaySession(String sessionId, InputStream input, OutputStream output,
            OutputStream error, Runnable closeAction) {
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId");
        this.input = Objects.requireNonNull(input, "input");
        this.output = Objects.requireNonNull(output, "output");
        this.error = Objects.requireNonNull(error, "error");
        this.closeAction = closeAction == null ? () -> { } : closeAction;
    }

    public String getSessionId() { return sessionId; }
    public InputStream getInput() { return input; }
    public OutputStream getOutput() { return output; }
    public OutputStream getError() { return error; }
    public CompletableFuture<Integer> getDone() { return done; }
    public int getExitCode() { return exitCode; }
    public void setExitCode(int exitCode) { this.exitCode = exitCode; }
    public String getCommand() { return command; }
    public void setCommand(String command) { this.command = command; }
    public CompletableFuture<?> getRelayTask() { return relayTask; }
    public void setRelayTask(CompletableFuture<?> relayTask) { this.relayTask = relayTask; }
    public TerminalSize getTerminalSize() { return terminalSize.get(); }

    /** Update PTY dimensions and forward them to an attached southbound channel. */
    public void updateTerminalSize(TerminalSize size) {
        TerminalSize normalized = Objects.requireNonNull(size, "size");
        terminalSize.set(normalized);
        Consumer<TerminalSize> handler = resizeHandler.get();
        if (handler != null) handler.accept(normalized);
    }

    /** Attach or clear the process-local southbound resize callback. */
    public void setResizeHandler(Consumer<TerminalSize> handler) {
        resizeHandler.set(handler);
    }

    /**
     * Cancel the southbound relay task if it is still running.
     *
     * @return {@code true} if the task was cancelled
     */
    public boolean cancelRelay() {
        boolean changed = false;
        if (relayTask != null && !relayTask.isDone()) changed = relayTask.cancel(true);
        if (completed.compareAndSet(false, true)) {
            resizeHandler.set(null);
            closeAction.run();
            done.complete(130);
            return true;
        }
        return changed;
    }

    /**
     * Signal relay completion with the given exit code.
     */
    public void complete(int code) {
        if (completed.compareAndSet(false, true)) {
            this.exitCode = code;
            resizeHandler.set(null);
            // Normal completion must leave the northbound channel open long
            // enough for MINA's ExitCallback to send SSH_MSG_CHANNEL_REQUEST
            // (exit-status) and flush pending stdout/stderr. Cancellation and
            // timeout still use cancelRelay(), which closes immediately.
            done.complete(code);
        }
    }
}
