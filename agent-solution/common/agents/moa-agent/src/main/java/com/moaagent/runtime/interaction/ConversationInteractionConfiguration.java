/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.interaction;

import com.moaagent.agent.interaction.ConversationInteractionListener;
import com.moaagent.agent.interaction.ConversationInteractionPublisher;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * 装配 MOA 业务交互发布器及业务监听器。
 *
 * @since 0.1.0
 */
@AutoConfiguration
public class ConversationInteractionConfiguration {
    @Bean
    @ConditionalOnMissingBean
    ConversationInteractionPublisher conversationInteractionPublisher(
            ObjectProvider<ConversationInteractionListener> listeners) {
        return new ConversationInteractionPublisher(() -> listeners.orderedStream().toList());
    }
}
