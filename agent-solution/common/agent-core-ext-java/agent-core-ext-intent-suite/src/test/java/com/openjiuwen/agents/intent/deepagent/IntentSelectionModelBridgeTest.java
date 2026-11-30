/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.deepagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import com.openjiuwen.core.foundation.llm.Model;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.AudioGenerationResponse;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ImageGenerationResponse;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.foundation.llm.schema.VideoGenerationResponse;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Verifies request isolation, stream normalization and failure propagation. */
class IntentSelectionModelBridgeTest {
    @Test
    void bridgePreservesMultimodalClientCapabilities() {
        Model.ModelClient client = mock(Model.ModelClient.class);
        Model bridge = new IntentSelectionModelBridge(new Model(client));
        var image = CompletableFuture.completedFuture(new ImageGenerationResponse());
        when(client.generateImage(any(), any())).thenReturn(image);
        assertThat(bridge.generateImage(List.of(new UserMessage("image")))).isSameAs(image);
        var speech = CompletableFuture.completedFuture(new AudioGenerationResponse());
        when(client.generateSpeech(any(), any())).thenReturn(speech);
        assertThat(bridge.generateSpeech(List.of(new UserMessage("speech")))).isSameAs(speech);
        var video = CompletableFuture.completedFuture(new VideoGenerationResponse());
        when(client.generateVideo(any(), any())).thenReturn(video);
        assertThat(bridge.generateVideo(List.of(new UserMessage("video")))).isSameAs(video);
    }

    @Test
    void unableArgumentsPreserveSpecialCharactersInConfirmationId() throws Exception {
        Model delegate = mock(Model.class, withSettings().useConstructor(mock(Model.ModelClient.class)));
        when(delegate.invoke(org.mockito.ArgumentMatchers.anyList(), any()))
                .thenReturn(CompletableFuture.completedFuture(new AssistantMessage("cannot choose")));
        IntentSelectionModelBridge bridge = new IntentSelectionModelBridge(delegate);
        String confirmation = "confirmation\"\\\n";

        AssistantMessage response = bridge
                .invoke(List.of(new IntentSelectionModelBridge.SelectionMessage(confirmation)), null)
                .toCompletableFuture().join();

        assertThat(response.getToolCalls()).hasSize(1);
        ToolCall call = response.getToolCalls().get(0);
        assertThat(call.getName()).isEqualTo("intent_match");
        assertThat(new ObjectMapper().readTree(call.getArguments())).isEqualTo(new ObjectMapper()
                .valueToTree(java.util.Map.of("unable", java.util.Map.of("confirmationId", confirmation))));
    }

    @Test
    void allModelEntryPointsNormalizeOnlyTheCandidateRequest() throws Exception {
        Model delegate = mock(Model.class, withSettings().useConstructor(mock(Model.ModelClient.class)));
        AssistantMessage text = new AssistantMessage("not a business result");
        AssistantMessageChunk chunk = AssistantMessageChunk.builder().content(text.getContent()).build();
        when(delegate.invoke(org.mockito.ArgumentMatchers.anyList(), any()))
                .thenReturn(CompletableFuture.completedFuture(text));
        when(delegate.stream(org.mockito.ArgumentMatchers.anyList(), any()))
                .thenAnswer(call -> List.of(chunk).iterator());
        when(delegate.invokeAsync(org.mockito.ArgumentMatchers.anyList(), any())).thenReturn(Mono.just(text));
        when(delegate.streamAsync(org.mockito.ArgumentMatchers.anyList(), any())).thenReturn(Flux.just(chunk));
        IntentSelectionModelBridge bridge = new IntentSelectionModelBridge(delegate);
        List<BaseMessage> selecting = List.of(new UserMessage("replace"),
                new IntentSelectionModelBridge.SelectionMessage("confirmation"));
        List<AssistantMessage> responses = List.of(bridge.invoke(selecting, null).toCompletableFuture().join(),
                bridge.stream(selecting, null).next(), bridge.invokeAsync(selecting, null).block(),
                bridge.streamAsync(selecting, null).blockFirst());
        for (AssistantMessage response : responses) {
            assertThat(response.getContentAsString()).isEmpty();
            assertThat(response.getToolCalls()).singleElement().satisfies(call -> {
                assertThat(call.getName()).isEqualTo("intent_match");
                assertThat(call.getArguments()).isEqualTo("{\"unable\":{\"confirmationId\":\"confirmation\"}}");
            });
        }
        List<BaseMessage> ordinary = List.of(new UserMessage("ordinary"));
        assertThat(bridge.invoke(ordinary, null).toCompletableFuture().join()).isSameAs(text);
        assertThat(bridge.stream(ordinary, null).next()).isSameAs(chunk);
        assertThat(selecting.get(1)).isInstanceOf(IntentSelectionModelBridge.SelectionMessage.class);
    }

    @Test
    void staleAssociationAndTransportFailuresDoNotBecomeUserQuestions() throws Exception {
        Model delegate = mock(Model.class, withSettings().useConstructor(mock(Model.ModelClient.class)));
        AssistantMessage stale = AssistantMessage.builder()
                .toolCalls(List.of(ToolCall.builder().id("selection").name("intent_match")
                        .arguments("{\"selection\":{\"intentId\":\"credit\",\"confirmationId\":\"old\"}}").build(),
                        ToolCall.builder().id("other").name("other").arguments("{}").build()))
                .build();
        when(delegate.invoke(org.mockito.ArgumentMatchers.anyList(), any()))
                .thenReturn(CompletableFuture.completedFuture(stale))
                .thenThrow(new IllegalStateException("transport failed"));
        IntentSelectionModelBridge bridge = new IntentSelectionModelBridge(delegate);
        List<BaseMessage> request = List.of(new IntentSelectionModelBridge.SelectionMessage("current"));
        assertThatThrownBy(() -> bridge.invoke(request, null).toCompletableFuture().join())
                .hasRootCauseInstanceOf(IllegalArgumentException.class).rootCause()
                .hasMessageContaining("confirmationId");
        assertThatThrownBy(() -> bridge.invoke(request, null).toCompletableFuture().join())
                .isInstanceOf(IllegalStateException.class).hasMessage("transport failed");
    }

    @Test
    void fragmentedSelectionKeepsTheModelCallIdWithoutTextLeakage() throws Exception {
        Model delegate = mock(Model.class, withSettings().useConstructor(mock(Model.ModelClient.class)));
        AssistantMessageChunk first = AssistantMessageChunk.builder().content("thinking").toolCalls(List.of(
                ToolCall.builder().index(0).id("selected").name("intent_match").arguments("{\"selection\":{").build()))
                .build();
        AssistantMessageChunk second = AssistantMessageChunk.builder().toolCalls(List.of(ToolCall.builder().index(0)
                .arguments("\"intentId\":\"credit\",\"confirmationId\":\"current\"}}").build())).build();
        when(delegate.stream(org.mockito.ArgumentMatchers.anyList(), any()))
                .thenReturn(List.of(first, second).iterator());
        IntentSelectionModelBridge bridge = new IntentSelectionModelBridge(delegate);
        AssistantMessageChunk response = bridge
                .stream(List.of(new IntentSelectionModelBridge.SelectionMessage("current")), null).next();
        assertThat(response.getContentAsString()).isEmpty();
        assertThat(response.getToolCalls()).singleElement().satisfies(call -> {
            assertThat(call.getId()).isEqualTo("selected");
            assertThat(call.getArguments()).contains("credit", "current");
        });
    }
}
