/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.sdk;

import com.openjiuwen.core.foundation.llm.model_clients.BaseModelClient;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.UsageMetadata;
import com.openjiuwen.gateway.config.TokenRecorder;
import com.openjiuwen.mvp.runtime.TokenRecordingModelClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Executes against the delivered SDK jar: a swallowed linkage error must fail the test.
 */
class SdkTokenRecorderCompatibilityTest {
    @AfterEach
    void reset() {
        TokenRecordingModelClient.setRecorder(null);
    }

    @Test
    void deliveredJarRecordsUsageThroughGateway032Contract() throws Exception {
        BaseModelClient delegate = mock(BaseModelClient.class);
        TokenRecorder recorder = mock(TokenRecorder.class);
        UsageMetadata usage = new UsageMetadata();
        usage.setInputTokens(10);
        usage.setOutputTokens(5);
        usage.setTotalTokens(15);
        AssistantMessage response = new AssistantMessage("ok");
        response.setUsageMetadata(usage);
        when(delegate.invoke(null, null, null, null, null, null, null, null, null, null)).thenReturn(response);
        TokenRecordingModelClient wrapper = client(delegate, recorder);
        Object actual = wrapper.invoke(null, null, null, null, null, null, null, null, null, null);
        assertSame(response, actual);
        ArgumentCaptor<TokenRecorder.TokenUsage> captured = ArgumentCaptor.forClass(TokenRecorder.TokenUsage.class);
        verify(recorder).record(captured.capture());
        assertEquals(15, captured.getValue().totalTokens());
        assertEquals("test-agent", captured.getValue().agentId());
    }

    @Test
    void deliveredJarRecordsFailureAndPreservesOriginalError() throws Exception {
        BaseModelClient delegate = mock(BaseModelClient.class);
        TokenRecorder recorder = mock(TokenRecorder.class);
        RuntimeException failure = new RuntimeException("test failure");
        when(delegate.invoke(null, null, null, null, null, null, null, null, null, null)).thenThrow(failure);
        TokenRecordingModelClient wrapper = client(delegate, recorder);
        assertSame(failure, assertThrows(RuntimeException.class,
            () -> wrapper.invoke(null, null, null, null, null, null, null, null, null, null)));
        ArgumentCaptor<TokenRecorder.TokenFailure> captured =
            ArgumentCaptor.forClass(TokenRecorder.TokenFailure.class);
        verify(recorder).recordFailure(captured.capture());
        assertEquals("test failure", captured.getValue().errorMessage());
    }

    private TokenRecordingModelClient client(BaseModelClient delegate, TokenRecorder recorder) {
        TokenRecordingModelClient.setRecorder(recorder);
        ModelClientConfig clientConfig = ModelClientConfig.builder()
            .clientId("test-agent")
            .clientProvider("openai")
            .apiKey("test-placeholder")
            .apiBase("https://example.invalid")
            .build();
        return new TokenRecordingModelClient(ModelRequestConfig.builder().modelName("test-model").build(),
            clientConfig, delegate);
    }
}
