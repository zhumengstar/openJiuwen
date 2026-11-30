/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 验证业务扩展在当前线程执行并保留异常类型与原始实例。
 *
 * @since 0.1.0
 */
class BusinessInvocationTest {
    @Test
    void invokesOnceOnCallingThreadAndPreservesNullResult() {
        Thread owner = Thread.currentThread();
        AtomicInteger calls = new AtomicInteger();
        Object result = BusinessInvocation.call(() -> {
            assertThat(Thread.currentThread()).isSameAs(owner);
            calls.incrementAndGet();
            return null;
        });
        assertThat(result).isNull();
        assertThat(calls).hasValue(1);
    }

    @Test
    void retainsOriginalRuntimeExceptionAndDoesNotSwallowErrors() {
        UnsupportedOperationException failure = new UnsupportedOperationException("business failure");
        assertThatThrownBy(() -> BusinessInvocation.run(() -> {
            throw failure;
        })).isInstanceOfSatisfying(BusinessInvocation.Failure.class,
                wrapped -> assertThat(wrapped.original()).isSameAs(failure));
        AssertionError error = new AssertionError("fatal failure");
        assertThatThrownBy(() -> BusinessInvocation.run(() -> {
            throw error;
        })).isSameAs(error);
    }
}
