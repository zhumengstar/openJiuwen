/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.enforcing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AudioGenerationResponse;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ImageGenerationResponse;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.foundation.llm.schema.VideoGenerationResponse;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * {@link CallTimeoutModel} 的两个 mutation-lock（自 loop-forest test 树
 * SmartResearchRailsTest 迁入，语义逐字保留）：
 * <ol>
 *   <li>resolve 替换规则：null→兜底；显式值保留；兜底值与 client 级 timeout 对齐</li>
 *   <li>分发纪律：invoke 必须走到被包装模型的覆写（super.invoke 直连 client
 *       会静默绕行 ToolCallingEnforcingModel 的 thinking 注入）</li>
 * </ol>
 */
class CallTimeoutModelTest {
    @Test
    void wrapperPreservesMultimodalClientCapabilities() {
        Model.ModelClient client = mock(Model.ModelClient.class);
        Model wrapper = new CallTimeoutModel(new Model(client));
        var image = CompletableFuture.completedFuture(new ImageGenerationResponse());
        when(client.generateImage(any(), any())).thenReturn(image);
        assertThat(wrapper.generateImage(List.of(new UserMessage("image")))).isSameAs(image);
        var speech = CompletableFuture.completedFuture(new AudioGenerationResponse());
        when(client.generateSpeech(any(), any())).thenReturn(speech);
        assertThat(wrapper.generateSpeech(List.of(new UserMessage("speech")))).isSameAs(speech);
        var video = CompletableFuture.completedFuture(new VideoGenerationResponse());
        when(client.generateVideo(any(), any())).thenReturn(video);
        assertThat(wrapper.generateVideo(List.of(new UserMessage("video")))).isSameAs(video);
    }

    /**
     * callTimeout 替换规则：null→兜底；显式值保留。
     */
    @Test
    void callTimeoutResolveSubstitutesNullOnly() {
        assertThat(CallTimeoutModel.resolve(null, 1200.0f))
                .isEqualTo(1200.0f);
        assertThat(CallTimeoutModel.resolve(90.0f, 1200.0f))
                .as("调用方显式值优先——装饰器不得覆盖")
                .isEqualTo(90.0f);
        assertThat(CallTimeoutModel.DEFAULT_CALL_TIMEOUT_SECONDS)
                .as("兜底须与 client 级 timeout(1200) 对齐")
                .isEqualTo(1200.0f);
    }

    /**
     * 分发纪律回归：invoke 必须走到被包装模型的覆写（thinking kwargs
     * 注入所在），且 null callTimeout 被替换、显式值透传。
     * super.invoke 直连 client 会静默绕行覆写。
     *
     * @throws Exception 执行异常
     */
    @Test
    void callTimeoutModelDispatchesThroughDelegateOverride() throws Exception {
        class RecordingModel extends com.openjiuwen.core.foundation.llm.Model {
            boolean overrideReached;
            Float seenCallTimeout;

            RecordingModel() {
                super(com.openjiuwen.core.foundation.llm.schema
                                .ModelClientConfig.builder()
                                .clientProvider("OpenAI")
                                // S5332/S6437 误报消警：测试桩占位凭据与环回端点，
                                // 不触网不涉真实凭据（同包 TCEMTest 同形态存量）
                                .apiKey("dummy")  // NOSONAR: java:S6437
                                .apiBase("http://localhost")  // NOSONAR: java:S5332
                                .build(),
                        com.openjiuwen.core.foundation.llm.schema
                                .ModelRequestConfig.builder().build());
            }

            @Override
            public CompletionStage<AssistantMessage> invoke(List<BaseMessage> messages, ModelInvokeOptions options) {
                overrideReached = true;
                seenCallTimeout = options.getTimeout();
                return CompletableFuture.completedFuture(null);
            }
        }
        RecordingModel rec = new RecordingModel();
        CallTimeoutModel decorated = new CallTimeoutModel(rec);

        decorated.invoke(List.<BaseMessage>of(), ModelInvokeOptions.builder().build());
        assertThat(rec.overrideReached)
                .as("被包装模型的覆写必须被走到（super.invoke 直连 client "
                        + "会绕过 ToolCallingEnforcingModel 的 thinking 注入）")
                .isTrue();
        assertThat(rec.seenCallTimeout)
                .as("null callTimeout 被替换为兜底 1200s")
                .isEqualTo(1200.0f);

        decorated.invoke(List.<BaseMessage>of(), ModelInvokeOptions.builder().timeout(90.0f).build());
        assertThat(rec.seenCallTimeout)
                .as("调用方显式值透传")
                .isEqualTo(90.0f);
    }
}
