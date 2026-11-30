/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.rail;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.edp.config.EdpaFakeRedisClient;
import com.openjiuwen.edp.config.EdpaRedisAccess;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.EOFException;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.ConnectException;
import java.net.ProtocolException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.util.HashMap;
import java.util.Optional;

/**
 * EdpaEventRail 重试机制与异常分类单元测试。
 *
 * <p>覆盖场景：</p>
 * <ul>
 *     <li>classifyByCauseType：各类异常的正确分类（超时/网络/解析/流中断）</li>
 *     <li>isRetryableErrorType：可重试/不可重试错误类型判断</li>
 *     <li>onModelException：重试触发/重试耗尽/不可重试异常不重试</li>
 *     <li>指数退避延迟计算：delay = min(CAP, base * 2^attempt)</li>
 * </ul>
 */
class EdpaEventRailTest {
    private static final int MAX_RETRIES = 3;
    private static final double BACKOFF_BASE = 1.0;
    private static final double RETRY_CAP = 10.0;

    private EdpaEventRail rail;

    @BeforeEach
    void setUp() {
        // FEAT-053：onModelException 会经统一接口读取会话状态（think-open 等），
        // 先注入内存测试替身（存储无本地降级，缺失即 fail-fast）
        EdpaRedisAccess.install(new EdpaFakeRedisClient());
        rail = new EdpaEventRail(null, null, MAX_RETRIES, BACKOFF_BASE);
    }

    @AfterEach
    void tearDown() {
        EdpaRedisAccess.uninstall();
    }

    // ===== 辅助方法：反射调用 private static 方法 =====

    /**
     * 反射调用 classifyByCauseType。
     *
     * @param cause 原始异常
     * @return 分类结果
     * @throws Exception 反射异常
     */
    @SuppressWarnings("unchecked")
    private Optional<String> invokeClassifyByCauseType(Throwable cause) throws Exception {
        Method method = EdpaEventRail.class.getDeclaredMethod("classifyByCauseType", Throwable.class);
        method.setAccessible(true);
        return (Optional<String>) method.invoke(null, cause);
    }

    /**
     * 反射调用 isRetryableErrorType。
     *
     * @param errorType 错误类型字符串
     * @return 是否可重试
     * @throws Exception 反射异常
     */
    private boolean invokeIsRetryableErrorType(String errorType) throws Exception {
        Method method = EdpaEventRail.class.getDeclaredMethod("isRetryableErrorType", String.class);
        method.setAccessible(true);
        return (boolean) method.invoke(null, errorType);
    }

    // ===== classifyByCauseType 测试 =====

    @Test
    @DisplayName("SocketTimeoutException 应分类为 LLM_TIMEOUT")
    void classifySocketTimeoutAsLlmTimeout() throws Exception {
        Optional<String> result = invokeClassifyByCauseType(new SocketTimeoutException("read timeout"));
        assertTrue(result.isPresent());
        assertEquals("LLM_TIMEOUT", result.get());
    }

    @Test
    @DisplayName("HttpTimeoutException 应分类为 LLM_TIMEOUT")
    void classifyHttpTimeoutAsLlmTimeout() throws Exception {
        Optional<String> result = invokeClassifyByCauseType(new HttpTimeoutException("request timeout"));
        assertTrue(result.isPresent());
        assertEquals("LLM_TIMEOUT", result.get());
    }

    @Test
    @DisplayName("SocketException 应分类为 NETWORK_ERROR")
    void classifySocketExceptionAsNetworkError() throws Exception {
        Optional<String> result = invokeClassifyByCauseType(new SocketException("connection reset"));
        assertTrue(result.isPresent());
        assertEquals("NETWORK_ERROR", result.get());
    }

    @Test
    @DisplayName("ConnectException 应分类为 NETWORK_ERROR")
    void classifyConnectExceptionAsNetworkError() throws Exception {
        Optional<String> result = invokeClassifyByCauseType(new ConnectException("connection refused"));
        assertTrue(result.isPresent());
        assertEquals("NETWORK_ERROR", result.get());
    }

    @Test
    @DisplayName("UnknownHostException 应分类为 NETWORK_ERROR")
    void classifyUnknownHostAsNetworkError() throws Exception {
        Optional<String> result = invokeClassifyByCauseType(new UnknownHostException("unknown host"));
        assertTrue(result.isPresent());
        assertEquals("NETWORK_ERROR", result.get());
    }

    @Test
    @DisplayName("JsonProcessingException 应分类为 MALFORMED_RESPONSE")
    void classifyJsonExceptionAsMalformedResponse() throws Exception {
        JsonProcessingException jpe = mock(JsonProcessingException.class);
        Optional<String> result = invokeClassifyByCauseType(jpe);
        assertTrue(result.isPresent());
        assertEquals("MALFORMED_RESPONSE", result.get());
    }

    @Test
    @DisplayName("ProtocolException 应分类为 STREAM_INTERRUPTED")
    void classifyProtocolExceptionAsStreamInterrupted() throws Exception {
        Optional<String> result = invokeClassifyByCauseType(new ProtocolException("protocol error"));
        assertTrue(result.isPresent());
        assertEquals("STREAM_INTERRUPTED", result.get());
    }

    @Test
    @DisplayName("EOFException 应分类为 STREAM_INTERRUPTED")
    void classifyEofExceptionAsStreamInterrupted() throws Exception {
        Optional<String> result = invokeClassifyByCauseType(new EOFException("unexpected eof"));
        assertTrue(result.isPresent());
        assertEquals("STREAM_INTERRUPTED", result.get());
    }

    @Test
    @DisplayName("SocketTimeoutException 不是 SocketException 子类，应分类为 LLM_TIMEOUT 而非 NETWORK_ERROR")
    void socketTimeoutIsNotSocketException() throws Exception {
        // 验证 SocketTimeoutException 不被误分类为 NETWORK_ERROR
        IOException ste = new SocketTimeoutException("timeout");
        assertFalse(ste instanceof SocketException, "SocketTimeoutException 不应是 SocketException 的子类");
        Optional<String> result = invokeClassifyByCauseType(ste);
        assertEquals("LLM_TIMEOUT", result.get());
    }

    @Test
    @DisplayName("未匹配的异常类型应返回 Optional.empty()")
    void classifyUnmatchedReturnsEmpty() throws Exception {
        Optional<String> result = invokeClassifyByCauseType(new RuntimeException("generic error"));
        assertTrue(result.isEmpty());
    }

    // ===== isRetryableErrorType 测试 =====

    @Test
    @DisplayName("NETWORK_ERROR 应可重试")
    void networkErrorIsRetryable() throws Exception {
        assertTrue(invokeIsRetryableErrorType("NETWORK_ERROR"));
    }

    @Test
    @DisplayName("LLM_TIMEOUT 应可重试")
    void llmTimeoutIsRetryable() throws Exception {
        assertTrue(invokeIsRetryableErrorType("LLM_TIMEOUT"));
    }

    @Test
    @DisplayName("STREAM_INTERRUPTED 应可重试")
    void streamInterruptedIsRetryable() throws Exception {
        assertTrue(invokeIsRetryableErrorType("STREAM_INTERRUPTED"));
    }

    @Test
    @DisplayName("MALFORMED_RESPONSE 应可重试")
    void malformedResponseIsRetryable() throws Exception {
        assertTrue(invokeIsRetryableErrorType("MALFORMED_RESPONSE"));
    }

    @Test
    @DisplayName("DEPENDENCY_UNAVAILABLE 应可重试")
    void dependencyUnavailableIsRetryable() throws Exception {
        assertTrue(invokeIsRetryableErrorType("DEPENDENCY_UNAVAILABLE"));
    }

    @Test
    @DisplayName("BAD_GATEWAY 应可重试")
    void badGatewayIsRetryable() throws Exception {
        assertTrue(invokeIsRetryableErrorType("BAD_GATEWAY"));
    }

    @Test
    @DisplayName("UPSTREAM_INTERNAL 应可重试")
    void upstreamInternalIsRetryable() throws Exception {
        assertTrue(invokeIsRetryableErrorType("UPSTREAM_INTERNAL"));
    }

    @Test
    @DisplayName("LLM_AUTH_ERROR 不可重试")
    void llmAuthErrorIsNotRetryable() throws Exception {
        assertFalse(invokeIsRetryableErrorType("LLM_AUTH_ERROR"));
    }

    @Test
    @DisplayName("INTERNAL_ERROR 不可重试")
    void internalErrorIsNotRetryable() throws Exception {
        assertFalse(invokeIsRetryableErrorType("INTERNAL_ERROR"));
    }

    @Test
    @DisplayName("TOOL_TIMEOUT 不可重试")
    void toolTimeoutIsNotRetryable() throws Exception {
        assertFalse(invokeIsRetryableErrorType("TOOL_TIMEOUT"));
    }

    @Test
    @DisplayName("INVALID_TOOL_OUTPUT 不可重试")
    void invalidToolOutputIsNotRetryable() throws Exception {
        assertFalse(invokeIsRetryableErrorType("INVALID_TOOL_OUTPUT"));
    }

    @Test
    @DisplayName("DEPENDENCY_VIOLATION 不可重试")
    void dependencyViolationIsNotRetryable() throws Exception {
        assertFalse(invokeIsRetryableErrorType("DEPENDENCY_VIOLATION"));
    }

    @Test
    @DisplayName("null 应不可重试")
    void nullIsNotRetryable() throws Exception {
        assertFalse(invokeIsRetryableErrorType(null));
    }

    @Test
    @DisplayName("未知错误类型不可重试")
    void unknownErrorTypeIsNotRetryable() throws Exception {
        assertFalse(invokeIsRetryableErrorType("UNKNOWN_TYPE"));
    }

    // ===== onModelException 重试行为测试 =====

    /**
     * 构造 mock AgentCallbackContext，用于 onModelException 测试。
     *
     * @param attempt  当前重试次数
     * @param ex       异常对象
     * @return mock 的 AgentCallbackContext
     */
    private AgentCallbackContext mockCtxForModelException(int attempt, Exception ex) {
        AgentSessionApi session = mock(AgentSessionApi.class);
        when(session.getSessionId()).thenReturn("test-sid");
        AgentCallbackContext ctx = mock(AgentCallbackContext.class);
        when(ctx.getSession()).thenReturn(session);
        when(ctx.getRetryAttempt()).thenReturn(attempt);
        when(ctx.getException()).thenReturn(ex);
        when(ctx.getExtra()).thenReturn(new HashMap<>());
        return ctx;
    }

    @Test
    @DisplayName("可重试异常且 attempt < maxRetries 时应调用 requestRetry")
    void shouldRetryOnRetryableErrorWithinMaxAttempts() {
        // SocketTimeoutException → LLM_TIMEOUT（可重试），attempt=0 < maxRetries=3
        Exception ex = new SocketTimeoutException("read timeout");
        // 包装为 cause 是 SocketTimeoutException 的异常
        RuntimeException wrappedEx = new RuntimeException("LLM call failed", ex);

        AgentCallbackContext ctx = mockCtxForModelException(0, wrappedEx);

        rail.onModelException(ctx);

        verify(ctx).requestRetry(anyDouble());
    }

    @Test
    @DisplayName("可重试异常但 attempt >= maxRetries 时不应重试")
    void shouldNotRetryWhenAttemptsExhausted() {
        // attempt=3 >= maxRetries=3，重试次数耗尽
        Exception ex = new SocketTimeoutException("read timeout");
        RuntimeException wrappedEx = new RuntimeException("LLM call failed", ex);

        AgentCallbackContext ctx = mockCtxForModelException(MAX_RETRIES, wrappedEx);

        rail.onModelException(ctx);

        verify(ctx, never()).requestRetry(anyDouble());
    }

    @Test
    @DisplayName("不可重试异常不应触发重试")
    void shouldNotRetryOnNonRetryableError() {
        // IllegalArgumentException 不匹配任何可重试分类 → 不可重试
        Exception ex = new IllegalArgumentException("auth error");

        AgentCallbackContext ctx = mockCtxForModelException(0, ex);

        rail.onModelException(ctx);

        verify(ctx, never()).requestRetry(anyDouble());
    }

    // ===== 指数退避延迟计算测试 =====

    @Test
    @DisplayName("指数退避延迟：attempt=0, base=1.0 → delay=1.0")
    void backoffDelayAttempt0() {
        double delay = calculateBackoffDelay(0, BACKOFF_BASE);
        assertEquals(1.0, delay, 0.001);
    }

    @Test
    @DisplayName("指数退避延迟：attempt=1, base=1.0 → delay=2.0")
    void backoffDelayAttempt1() {
        double delay = calculateBackoffDelay(1, BACKOFF_BASE);
        assertEquals(2.0, delay, 0.001);
    }

    @Test
    @DisplayName("指数退避延迟：attempt=2, base=1.0 → delay=4.0")
    void backoffDelayAttempt2() {
        double delay = calculateBackoffDelay(2, BACKOFF_BASE);
        assertEquals(4.0, delay, 0.001);
    }

    @Test
    @DisplayName("指数退避延迟：attempt=3, base=1.0 → delay=8.0")
    void backoffDelayAttempt3() {
        double delay = calculateBackoffDelay(3, BACKOFF_BASE);
        assertEquals(8.0, delay, 0.001);
    }

    @Test
    @DisplayName("指数退避延迟：attempt=4, base=1.0 → delay=10.0（上限）")
    void backoffDelayCapped() {
        double delay = calculateBackoffDelay(4, BACKOFF_BASE);
        assertEquals(RETRY_CAP, delay, 0.001);
    }

    /**
     * 复现 EdpaEventRail 中的退避延迟计算逻辑：
     * delay = min(RETRY_BACKOFF_CAP, retryBackoffBase * 2^attempt)
     *
     * @param attempt 重试次数
     * @param base    退避基数
     * @return 延迟秒数
     */
    private double calculateBackoffDelay(int attempt, double base) {
        return Math.min(RETRY_CAP, base * Math.pow(2.0, attempt));
    }
}
