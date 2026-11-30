/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.stream;

import com.openjiuwen.studio.dsl.multiagent.model.MultiAgentReasonCode;

import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * Per-send stream handler bridging the run-space producer and the control-loop consumer (L2 §3.8,
 * Python {@code core/stream/stream_handler.py:StreamHandler}).
 *
 * <p>The producer (member dispatch) pushes frames via {@link #onStream(Object)} and terminates the
 * stream with {@link #STREAM_END_FRAME}; the consumer (control agent) iterates
 * {@link #streamOutput()}. A poll exceeding the configured timeout raises the
 * {@code STREAM_FRAME_TIMEOUT} (Python 104008 {@code EXECUTOR_STREAM_DATA_ERROR}) failure.
 * The timeout is read from the system property / environment variable
 * {@code STUDIO_DSL_MULTI_AGENT_STREAM_TIMEOUT_SECONDS} (hosts binding the YAML key
 * {@code studio.dsl.multi-agent.stream-timeout-seconds} should pass the value through the
 * constructor, which takes precedence), falling back to the deprecated legacy key
 * {@code STREAM_FRAME_TIMEOUT}, then to 300 seconds (L2 §4.12/§6.2).</p>
 *
 * @since 0.1.1
 */
public class StreamHandler {
    /**
     * End-of-stream sentinel string (Python parity {@code "end_of_stream_frame"}).
     *
     * @since 0.1.1
     */
    public static final String STREAM_END_FRAME = "end_of_stream_frame";

    /**
     * Default frame timeout seconds (Python {@code DEFAULT_STREAM_FRAME_TIMEOUT = 300}).
     *
     * @since 0.1.1
     */
    public static final int DEFAULT_STREAM_FRAME_TIMEOUT = 300;

    /**
     * New stream-timeout key, preferred over the legacy {@code STREAM_FRAME_TIMEOUT}.
     *
     * @since 0.1.1
     */
    public static final String STREAM_TIMEOUT_KEY = "STUDIO_DSL_MULTI_AGENT_STREAM_TIMEOUT_SECONDS";

    /**
     * Deprecated legacy stream-timeout key, kept for backward compatibility.
     *
     * @since 0.1.1
     * @deprecated use {@link #STREAM_TIMEOUT_KEY} instead
     */
    @Deprecated
    public static final String LEGACY_STREAM_FRAME_TIMEOUT_KEY = "STREAM_FRAME_TIMEOUT";

    private static final Logger LOG = Logger.getLogger(StreamHandler.class.getName());

    private final LinkedBlockingQueue<Object> queue = new LinkedBlockingQueue<>();
    private final int timeoutSeconds;
    private volatile boolean running = true;

    public StreamHandler() {
        this(resolveTimeoutSeconds());
    }

    /**
     * Constructor with an explicit timeout (tests / hosts overriding the default).
     *
     * @param timeoutSeconds frame timeout seconds
     * @since 0.1.1
     */
    public StreamHandler(int timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    /**
     * Python {@code is_running} parity.
     *
     * @return true while the stream is still open
     * @since 0.1.1
     */
    public boolean isRunning() {
        return running;
    }

    /**
     * Python {@code on_stream} parity — producer side. Frames pushed after {@link #stop()} are
     * dropped with a warning, never raising.
     *
     * @param message stream frame (a {@code Message}, a raw chunk, or the end sentinel)
     * @since 0.1.1
     */
    public void onStream(Object message) {
        if (!running) {
            LOG.warning("StreamHandler is not running, message not put into the queue");
            return;
        }
        queue.add(message);
    }

    /**
     * Python {@code stream_output} parity — consumer side. Blocks per frame up to the timeout;
     * the end sentinel stops the stream and ends the iterator. Timeout raises the
     * {@code STREAM_FRAME_TIMEOUT} failure; cancellation/other errors stop the stream quietly.
     *
     * @return frame iterator
     * @since 0.1.1
     */
    public Iterator<Object> streamOutput() {
        return new Iterator<>() {
            private Object buffered;
            private boolean done;

            @Override
            public boolean hasNext() {
                if (buffered != null) {
                    return true;
                }
                if (done) {
                    return false;
                }
                Optional<Object> frameOpt = pollFrame();
                if (frameOpt.isEmpty()) {
                    done = true;
                    return false;
                }
                Object frame = frameOpt.get();
                if (STREAM_END_FRAME.equals(frame)) {
                    stop();
                    done = true;
                    return false;
                }
                buffered = frame;
                return true;
            }

            @Override
            public Object next() {
                if (!hasNext()) {
                    throw new NoSuchElementException("StreamHandler output exhausted");
                }
                Object frame = buffered;
                buffered = null;
                return frame;
            }
        };
    }

    /**
     * Python {@code stop} parity — idempotent; sets the running flag false, drains pending frames
     * and wakes blocked consumers (Java hardening so an aborted dispatch does not strand the
     * consumer until timeout).
     *
     * @since 0.1.1
     */
    public void stop() {
        if (!running) {
            LOG.warning("StreamHandler is already stopped");
            return;
        }
        running = false;
        queue.clear();
        queue.add(STREAM_END_FRAME);
    }

    private Optional<Object> pollFrame() {
        while (running) {
            try {
                Object frame = queue.poll(timeoutSeconds, TimeUnit.SECONDS);
                if (frame == null) {
                    LOG.severe("StreamHandler get stream data time out");
                    throw MultiAgentReasonCode.STREAM_FRAME_TIMEOUT.buildError(null);
                }
                return Optional.of(frame);
            } catch (InterruptedException e) {
                LOG.warning("StreamHandler is cancelled, stop the stream data queue");
                stop();
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    private static int resolveTimeoutSeconds() {
        String[] keys = {STREAM_TIMEOUT_KEY, LEGACY_STREAM_FRAME_TIMEOUT_KEY};
        for (String key : keys) {
            Optional<String> valueOpt = readConfig(key);
            if (valueOpt.isEmpty()) {
                continue;
            }
            String value = valueOpt.get();
            try {
                return Integer.parseInt(value.trim());
            } catch (NumberFormatException e) {
                LOG.warning("Invalid " + key + " value '" + value + "', falling back to "
                        + DEFAULT_STREAM_FRAME_TIMEOUT);
                return DEFAULT_STREAM_FRAME_TIMEOUT;
            }
        }
        return DEFAULT_STREAM_FRAME_TIMEOUT;
    }

    private static Optional<String> readConfig(String name) {
        String property = System.getProperty(name);
        if (property != null && !property.isBlank()) {
            return Optional.of(property);
        }
        String env = System.getenv(name);
        return (env == null || env.isBlank()) ? Optional.empty() : Optional.of(env);
    }
}
