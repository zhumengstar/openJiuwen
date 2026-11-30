/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.compact;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.agents.contextcompression.StructuredCompactProcessorConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.service.app.config.llm.LlmConfigResolver;
import com.openjiuwen.service.app.config.llm.LlmProperties;
import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

import java.util.Map;

/**
 * Verifies the shipped YAML with Runtime's resolver and Boot's normal override precedence.
 *
 * @since 2026-10-20
 */
class DemoPropertiesTest {
    private static StandardEnvironment environment(Map<String, Object> overrides) throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        new YamlPropertySourceLoader().load("example", new FileSystemResource("application-local.example.yml"))
                .forEach(source -> env.getPropertySources().addLast(source));
        env.getPropertySources().addFirst(new MapPropertySource("overrides", overrides));
        return env;
    }

    @Test
    void bindsCompleteTemplateAndResolvesRuntimeModel() throws Exception {
        StandardEnvironment env = environment(Map.of("openjiuwen.service.llm.api-key", "test-only",
                "demo.compression.trigger-total-tokens", "23000", "demo.compression.messages-to-keep", "6",
                "demo.compression.compression-call-max-tokens", "40000", "demo.compression.identifier-limit", "42",
                "demo.compression.min-middle-retention-ratio", "0.12", "demo.summary-max-tokens", "9000"));
        DemoProperties properties = Binder.get(env).bind("demo", Bindable.of(DemoProperties.class)).get();
        properties.validate();
        StructuredCompactProcessorConfig compression = properties.getCompression();
        assertEquals(23000, compression.getTriggerTotalTokens());
        assertEquals(6, compression.getMessagesToKeep());
        assertEquals(40000, compression.getCompressionCallMaxTokens());
        assertEquals(42, compression.getIdentifierLimit());
        assertEquals(0.12, compression.getMinMiddleRetentionRatio());
        assertEquals(9000, properties.getSummaryMaxTokens());
        LlmProperties model = Binder.get(env).bind("openjiuwen.service.llm", Bindable.of(LlmProperties.class)).get();
        ResolvedLlmConfig resolved = new LlmConfigResolver(model, env, value -> value).resolveRequired();
        ModelClientConfig client = ShoppingAgent.clientConfig(resolved);
        assertEquals("test-only", client.getApiKey());
        assertEquals("OpenAI", client.getClientProvider());
        assertTrue(client.isVerifySsl());
        assertEquals(60.0, client.getTimeout());
        assertEquals(0, client.getMaxRetries());
        assertFalse(resolved.toString().contains("test-only"));
    }

    @Test
    void missingCompressionSettingsUseSdkDefaultsExceptDemoTrigger() {
        DemoProperties properties = new DemoProperties();
        properties.validate();
        assertEquals(22000, properties.getCompression().getTriggerTotalTokens());
        assertEquals(10, properties.getCompression().getMessagesToKeep());
        assertEquals(0.10, properties.getCompression().getMinMiddleRetentionRatio());
    }

    @Test
    void rejectsInvalidCompressionAndOutputLimitsBeforeModelCalls() throws Exception {
        StandardEnvironment env = environment(Map.of("demo.compression.min-middle-retention-ratio", "NaN"));
        assertThrows(RuntimeException.class, () -> Binder.get(env).bind("demo", Bindable.of(DemoProperties.class)));
        DemoProperties properties = new DemoProperties();
        properties.setSummaryMaxTokens(0);
        assertThrows(IllegalArgumentException.class, properties::validate);
    }

    @Test
    void doesNotSilentlyIgnoreAnAlternateCompressionModel() {
        DemoProperties properties = new DemoProperties();
        properties.getCompression().setModel(ModelRequestConfig.builder().modelName("other-model").build());
        assertThrows(IllegalArgumentException.class, properties::validate);
    }
}
