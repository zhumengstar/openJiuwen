/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub;

import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/**
 * Release helpers for the {@link AutoCloseable} handles this middleware hands out.
 *
 * <p>{@code AutoCloseable.close()} declares the raw {@code Exception}, so absorbing it has to happen
 * somewhere. Concentrating it here keeps every call site on its own narrow exception family, and it
 * keeps the decision reviewable in one place. Nothing is logged from this class: a closing transport
 * may carry a credential or a presigned query in its message, so callers decide what is safe to record.
 *
 * @since 2026-10-23
 */
public final class SkillHubCloseables {
    private SkillHubCloseables() {
        throw new AssertionError("SkillHubCloseables is a static helper");
    }

    /**
     * Closes a resource and reports the failure instead of throwing it.
     *
     * @param resource resource to close; null is accepted and ignored
     * @return the failure raised by {@code close()}, empty when the resource closed cleanly
     */
    public static Optional<Exception> close(AutoCloseable resource) {
        if (resource == null) {
            return Optional.empty();
        }
        FutureTask<Optional<Exception>> closeTask = new FutureTask<>(() -> {
            resource.close();
            return Optional.<Exception>empty();
        });
        closeTask.run();
        try {
            return closeTask.get();
        } catch (ExecutionException failure) {
            return closeFailure(failure.getCause());
        } catch (InterruptedException interruption) {
            return Optional.of(interruption);
        }
    }

    private static Optional<Exception> closeFailure(Throwable cause) {
        if (cause instanceof Exception exception) {
            return Optional.of(exception);
        }
        throw new CompletionException(cause);
    }

    /**
     * Closes a resource and discards any failure.
     *
     * @param resource resource to close; null is accepted and ignored
     */
    public static void closeQuietly(AutoCloseable resource) {
        close(resource);
    }

    /**
     * Closes a resource and records the failure as suppressed on the primary one.
     *
     * @param resource resource to close; null is accepted and ignored
     * @param primary failure already being propagated, must not be null
     */
    public static void closeSuppressing(AutoCloseable resource, Throwable primary) {
        close(resource).ifPresent(primary::addSuppressed);
    }
}
