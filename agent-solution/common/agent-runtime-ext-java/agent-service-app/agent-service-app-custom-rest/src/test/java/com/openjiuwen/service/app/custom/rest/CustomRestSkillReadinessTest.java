/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.custom.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;
import com.openjiuwen.service.spec.exception.AgentExecutionException;
import com.openjiuwen.service.spec.ext.skill.SkillInvocationReadiness;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.a2aproject.sdk.jsonrpc.common.wrappers.ListTasksResult;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;

/**
 * A custom REST transport rejects work while its skills are cold and stays available for agents
 * that do not depend on the SkillHub registry.
 *
 * @since 2026-10-23
 */
class CustomRestSkillReadinessTest {
    @Test
    void coldDefaultSkillHandlerRejectsBeforeTaskLookupOrAdmission() {
        AgentHandler skills = coldHandler();
        var requestHandler = mock(RequestHandler.class);
        var store = mock(TaskStore.class);
        var bridge = bridge(requestHandler, store);
        bridge.setAgentHandlerProvider(provider(skills));
        assertThatThrownBy(() -> bridge.prepare(context(), true))
                .isInstanceOfSatisfying(CustomRestFailure.class, failure -> {
                    assertThat(failure.getHttpStatus()).isEqualTo(503);
                    assertThat(failure.getCode()).isEqualTo("skills_not_ready");
                    assertThat(failure.getBusinessCode()).isEqualTo("SKILLS_NOT_READY");
                });
        verifyNoInteractions(store, requestHandler);
    }

    @Test
    void hostedDefaultStaysAvailableWhenOtherAgentIsCold() {
        var requestHandler = mock(RequestHandler.class);
        var store = mock(TaskStore.class);
        when(store.list(any())).thenReturn(new ListTasksResult(List.of()));
        var bridge = bridge(requestHandler, store);
        var definitions = HostedAgentDefinitions.builder().add("plain", mock(AgentHandler.class))
                .add("skills", coldHandler()).defaultAgent("plain").build();
        bridge.setHostedDefinitionsProvider(provider(definitions));
        var prepared = bridge.prepare(context(), true);
        assertThat(prepared).isNotNull();
        bridge.release(prepared);
    }

    @Test
    void hostedDefaultSkillHandlerIsCheckedEvenWhenItIsNotAStandaloneBean() {
        var bridge = bridge(mock(RequestHandler.class), mock(TaskStore.class));
        var definitions = HostedAgentDefinitions.builder().add("plain", mock(AgentHandler.class))
                .add("skills", coldHandler()).defaultAgent("skills").build();
        bridge.setHostedDefinitionsProvider(provider(definitions));
        assertThatThrownBy(() -> bridge.prepare(context(), true)).isInstanceOf(CustomRestFailure.class);
    }

    private static AgentHandler coldHandler() {
        var handler = mock(AgentHandler.class, withSettings().extraInterfaces(SkillInvocationReadiness.class));
        if (!(handler instanceof SkillInvocationReadiness readiness)) {
            throw new AssertionError("the mocked handler must expose SkillInvocationReadiness");
        }
        doThrow(new AgentExecutionException("Skills not ready",
                new AgentFailureDescriptor("SKILLS_NOT_READY", null, true), null))
                .when(readiness).requireSkillsReady();
        return handler;
    }

    private static CustomRestA2ABridge bridge(RequestHandler handler, TaskStore store) {
        var adapter = mock(CustomRestProtocolAdapter.class);
        var message = Message.builder().role(Message.Role.ROLE_USER).messageId("m").contextId("c")
                .parts(new TextPart("hi")).build();
        when(adapter.toA2ARequest(any()))
                .thenReturn(
                new CustomRestProtocolAdapter
                        .A2ASendCommand(MessageSendParams.builder().message(message).build(), false));
        return new CustomRestA2ABridge(adapter, handler, store, null);
    }

    private static CustomRestProtocolAdapter.Context context() {
        return new CustomRestProtocolAdapter.Context(Map.of(), Map.of(), Map.of(), Map.of(), List.of());
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> result = mock(ObjectProvider.class);
        when(result.getIfUnique()).thenReturn(value);
        when(result.getIfAvailable()).thenReturn(value);
        return result;
    }
}
