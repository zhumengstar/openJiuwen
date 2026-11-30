/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.agentscopehotel.runtime;

import com.openjiuwen.example.agentscopehotel.agent.HotelAgentDefinition;
import com.openjiuwen.example.agentscopehotel.agent.mock.MockHotelInventory;
import com.openjiuwen.service.adapters.agentscope.agentfw.AgentScopeAgentHandler;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.model.Model;
import io.agentscope.extensions.model.openai.OpenAIChatModel;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

/**
 * Spring Boot entrypoint for the AgentScope hotel demo. Wires the model, agent, inventory,
 * and openJiuwen {@link AgentScopeAgentHandler} — everything Spring-related is confined to
 * this {@code runtime/} package per the openJiuwen convention.
 *
 * <p>The agent-service-app auto-configuration picks up the {@code AgentScopeAgentHandler}
 * bean below and exposes the standard A2A JSON-RPC endpoints on {@code SERVER_PORT}
 * (default 18120 via {@code application.yml}).
 *
 * @since 2026-08-25
 */
@SpringBootApplication(scanBasePackages = "com.openjiuwen.example.agentscopehotel")
public class AgentscopeHotelApplication {
    /**
     * Boots the Spring Boot application.
     *
     * @param args command-line args
     */
    public static void main(String[] args) {
        SpringApplication.run(AgentscopeHotelApplication.class, args);
    }

    /**
     * The shared hotel inventory (loaded once from {@code mock/hotels.json}).
     *
     * @return the immutable inventory instance
     */
    @Bean
    MockHotelInventory hotelInventory() {
        return new MockHotelInventory();
    }

    /**
     * The DeepSeek-compatible OpenAI chat model. Configuration is required — a missing
     * key or base URL fails fast at startup.
     *
     * @param apiKey    DeepSeek API key (env: DEEPSEEK_API_KEY)
     * @param baseUrl   DeepSeek base URL (env: DEEPSEEK_BASE_URL)
     * @param modelName model name (env: DEEPSEEK_MODEL)
     * @return a streaming-enabled chat model
     */
    @Bean
    Model deepSeekModel(
        @Value("${agentscope.hotel.api-key}") String apiKey,
        @Value("${agentscope.hotel.base-url}") String baseUrl,
        @Value("${agentscope.hotel.model}") String modelName) {
        return OpenAIChatModel.builder()
            .apiKey(required(apiKey, "DEEPSEEK_API_KEY"))
            .baseUrl(required(baseUrl, "DEEPSEEK_BASE_URL"))
            .modelName(required(modelName, "DEEPSEEK_MODEL"))
            .stream(true)
            .build();
    }

    /**
     * The AgentScope ReActAgent with hotel tools and the ASK rule on {@code book_hotel}.
     *
     * @param deepSeekModel LLM model bean
     * @param inventory     shared inventory bean
     * @return configured ReActAgent
     */
    @Bean
    ReActAgent hotelReactAgent(Model deepSeekModel, MockHotelInventory inventory) {
        return HotelAgentDefinition.build(deepSeekModel, inventory);
    }

    /**
     * The openJiuwen bridge that adapts the AgentScope agent into the runtime
     * {@code AgentHandler} SPI. Present as a bean makes {@code agent-service-app}
     * expose standard A2A endpoints backed by this agent.
     *
     * @param hotelReactAgent the AgentScope agent to expose
     * @return the openJiuwen adapter handler
     */
    @Bean
    AgentScopeAgentHandler hotelAgentHandler(ReActAgent hotelReactAgent) {
        return AgentScopeAgentHandler.forReActAgent(hotelReactAgent);
    }

    private static String required(String value, String environmentName) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(environmentName + " must be configured");
        }
        return value;
    }
}
