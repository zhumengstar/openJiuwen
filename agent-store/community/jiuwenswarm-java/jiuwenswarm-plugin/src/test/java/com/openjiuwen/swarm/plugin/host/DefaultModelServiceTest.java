/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.host;

import com.openjiuwen.core.foundation.llm.Model.ModelClientFactory;
import com.openjiuwen.core.foundation.llm.modelclients.BaseModelClient;
import com.openjiuwen.core.foundation.llm.modelclients.OpenAiCompatibleModelClient;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;
import com.openjiuwen.swarm.plugin.cordis.core.Context;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

class DefaultModelServiceTest {

    @AfterEach
    void cleanup() {
        ModelServiceRegistry.clear();
    }

    @Test
    void buildUsesLegacyFactoryWhenNoCordisSlot() {
        Context ctx = new Context();
        AtomicReference<String> calledWith = new AtomicReference<>();
        Supplier<ModelClientFactory> legacy = () -> new ModelClientFactory() {
            @Override
            public String providerName() {
                return "JiuwenSwarmOpenAI";
            }

            @Override
            public BaseModelClient create(ModelRequestConfig mc, ModelClientConfig cc) {
                calledWith.set("legacy");
                return new OpenAiCompatibleModelClient(mc, cc);
            }
        };
        try (DefaultModelService svc = new DefaultModelService(ctx, legacy)) {
            ModelServiceRegistry.install(svc);
            ResolvedLlmConfig cfg = ResolvedLlmConfig.builder()
                    .provider("JiuwenSwarmOpenAI")
                    .apiKey("k")
                    .apiBase("https://api.example/v1")
                    .modelName("MiniMax-M2")
                    .sslVerify(true)
                    .timeout(Duration.ofSeconds(30))
                    .build();
            // Should not throw and should record legacy use via the factory callback.
            assertThat(svc.build(cfg)).isNotNull();
            assertThat(calledWith.get()).isEqualTo("legacy");
        }
    }

    @Test
    void buildRoutesDefaultProviderThroughLegacyFactoryProviderName() {
        // A profile with the DEFAULT provider name "OpenAI" and NO plugin slots at
        // all must resolve to the legacy Swarm factory: Model resolves its client by
        // clientProvider, so build must stamp the selected factory's providerName() —
        // NOT the raw profile provider string — or the stock OpenAiCompatibleModelClient
        // would silently handle the request and lose the Swarm wire contracts.
        Context ctx = new Context();
        AtomicReference<ModelClientConfig> capturedClientConfig = new AtomicReference<>();
        Supplier<ModelClientFactory> legacy = () -> new ModelClientFactory() {
            @Override
            public String providerName() {
                return "JiuwenSwarmOpenAI";
            }

            @Override
            public BaseModelClient create(ModelRequestConfig mc, ModelClientConfig cc) {
                capturedClientConfig.set(cc);
                return new OpenAiCompatibleModelClient(mc, cc);
            }
        };
        try (DefaultModelService svc = new DefaultModelService(ctx, legacy)) {
            ResolvedLlmConfig cfg = ResolvedLlmConfig.builder()
                    .provider("OpenAI")
                    .apiKey("k")
                    .apiBase("https://api.example/v1")
                    .modelName("gpt-test")
                    .sslVerify(true)
                    .timeout(Duration.ofSeconds(30))
                    .build();
            com.openjiuwen.core.foundation.llm.Model model = svc.build(cfg);
            assertThat(model).isNotNull();
            // The Model must be bound to the legacy Swarm provider name so its
            // client resolution hits the factory this service selected.
            assertThat(model.getModelClientConfig().getClientProvider())
                    .isEqualTo("JiuwenSwarmOpenAI");
        }
    }

    @Test
    void buildPrefersBundledSwarmPluginSlotOverLegacyWhenProviderIsDefaultOpenAI() {
        // Even with the default provider "OpenAI", the bundled Swarm plugin slot
        // (model/JiuwenSwarmOpenAI) wins over the host legacy factory: the plugin
        // JAR carries the Python-0.2.5 wire contracts and is the product's primary
        // provider implementation. The legacy factory is only a compile-time
        // fallback for environments where the plugin JAR is absent.
        Context ctx = new Context();
        AtomicReference<String> calledWith = new AtomicReference<>();
        ModelClientFactory bundledSlotFactory = new ModelClientFactory() {
            @Override
            public String providerName() {
                return "JiuwenSwarmOpenAI";
            }

            @Override
            public BaseModelClient create(ModelRequestConfig mc, ModelClientConfig cc) {
                calledWith.set("bundled-plugin");
                return new OpenAiCompatibleModelClient(mc, cc);
            }
        };
        ctx.reflect().provide("model/JiuwenSwarmOpenAI", bundledSlotFactory, () -> true, ctx);
        try (DefaultModelService svc = new DefaultModelService(ctx, () -> {
            throw new AssertionError("legacy factory must not be used when the bundled plugin slot exists");
        })) {
            ResolvedLlmConfig cfg = ResolvedLlmConfig.builder()
                    .provider("OpenAI")
                    .apiKey("k")
                    .apiBase("https://api.example/v1")
                    .modelName("gpt-test")
                    .sslVerify(true)
                    .timeout(Duration.ofSeconds(30))
                    .build();
            com.openjiuwen.core.foundation.llm.Model model = svc.build(cfg);
            assertThat(calledWith.get()).isEqualTo("bundled-plugin");
            assertThat(model.getModelClientConfig().getClientProvider())
                    .isEqualTo("JiuwenSwarmOpenAI");
        }
    }

    @Test
    void buildRoutesCordisSlotFactoryProviderNameEvenWhenProfileDiffers() {
        // A Cordis slot claims model/DashScopeCustom while the profile provider is
        // "OpenAI" (selectFactory falls back to slot lookup by profile name only).
        // Actually: slot lookup is BY profile provider name, so a slot named
        // model/OpenAI wins over the stock provider and build must stamp its
        // providerName.
        Context ctx = new Context();
        AtomicReference<String> calledWith = new AtomicReference<>();
        ModelClientFactory slotFactory = new ModelClientFactory() {
            @Override
            public String providerName() {
                return "JiuwenSwarmOpenAI";
            }

            @Override
            public BaseModelClient create(ModelRequestConfig mc, ModelClientConfig cc) {
                calledWith.set("cordis-slot");
                return new OpenAiCompatibleModelClient(mc, cc);
            }
        };
        ctx.reflect().provide("model/OpenAI", slotFactory, () -> true, ctx);
        try (DefaultModelService svc = new DefaultModelService(ctx, () -> {
            throw new AssertionError("legacy factory must not be used when a slot matches");
        })) {
            ResolvedLlmConfig cfg = ResolvedLlmConfig.builder()
                    .provider("OpenAI")
                    .apiKey("k")
                    .apiBase("https://api.example/v1")
                    .modelName("gpt-test")
                    .sslVerify(true)
                    .timeout(Duration.ofSeconds(30))
                    .build();
            com.openjiuwen.core.foundation.llm.Model model = svc.build(cfg);
            assertThat(calledWith.get()).isEqualTo("cordis-slot");
            assertThat(model.getModelClientConfig().getClientProvider())
                    .isEqualTo("JiuwenSwarmOpenAI");
        }
    }

    @Test
    void buildUsesCordisSlotWhenProvided() {
        Context ctx = new Context();
        // Provide a Cordis slot named model/JiuwenSwarmOpenAI.
        AtomicReference<String> calledWith = new AtomicReference<>();
        ModelClientFactory cordisFactory = new ModelClientFactory() {
            @Override
            public String providerName() {
                return "JiuwenSwarmOpenAI";
            }

            @Override
            public BaseModelClient create(ModelRequestConfig mc, ModelClientConfig cc) {
                calledWith.set("cordis");
                return new OpenAiCompatibleModelClient(mc, cc);
            }
        };
        ctx.reflect().provide("model/JiuwenSwarmOpenAI", cordisFactory, () -> true, ctx);

        Supplier<ModelClientFactory> legacy = () -> new ModelClientFactory() {
            @Override
            public String providerName() {
                return "JiuwenSwarmOpenAI";
            }

            @Override
            public BaseModelClient create(ModelRequestConfig mc, ModelClientConfig cc) {
                calledWith.set("legacy");
                return new OpenAiCompatibleModelClient(mc, cc);
            }
        };
        try (DefaultModelService svc = new DefaultModelService(ctx, legacy)) {
            ResolvedLlmConfig cfg = ResolvedLlmConfig.builder()
                    .provider("JiuwenSwarmOpenAI")
                    .apiKey("k")
                    .apiBase("https://api.example/v1")
                    .modelName("m2")
                    .sslVerify(true)
                    .timeout(Duration.ofSeconds(30))
                    .build();
            assertThat(svc.build(cfg)).isNotNull();
            assertThat(calledWith.get()).isEqualTo("cordis");
        }
    }

    @Test
    void availableProvidersReflectsRegisteredCordisSlots() {
        Context ctx = new Context();
        ModelClientFactory f = new ModelClientFactory() {
            @Override
            public String providerName() {
                return "Foo";
            }

            @Override
            public BaseModelClient create(ModelRequestConfig mc, ModelClientConfig cc) {
                return new OpenAiCompatibleModelClient(mc, cc);
            }
        };
        ctx.reflect().provide("model/Foo", f, () -> true, ctx);
        try (DefaultModelService svc = new DefaultModelService(ctx, () -> f)) {
            assertThat(svc.availableProviders()).containsExactly("Foo");
        }
    }

    @Test
    void buildDeclaresAscendAffinityCapabilityOnlyForAffinityProvider() {
        // The Cordis build path must carry the same affinity capability
        // declaration as the host legacy path: without extensions the model
        // client keeps agent_hint encoding off and every turn warns.
        Context ctx = new Context();
        try (DefaultModelService svc = new DefaultModelService(ctx,
                () -> new ModelClientFactory() {
                    @Override
                    public String providerName() {
                        return "JiuwenSwarmOpenAI";
                    }

                    @Override
                    public BaseModelClient create(ModelRequestConfig mc, ModelClientConfig cc) {
                        return new OpenAiCompatibleModelClient(mc, cc);
                    }
                })) {
            ResolvedLlmConfig affinity = ResolvedLlmConfig.builder()
                    .provider("AscendAffinity").apiKey("k").apiBase("https://api.example/v1")
                    .modelName("m").sslVerify(true).timeout(Duration.ofSeconds(30)).build();
            com.openjiuwen.core.foundation.llm.Model affinityModel = svc.build(affinity);
            assertThat(affinityModel.getModelClientConfig().getExtraFields())
                    .containsEntry("extensions", Map.of("kv_cache", Map.of("mode", "affinity")));

            ResolvedLlmConfig plain = ResolvedLlmConfig.builder()
                    .provider("OpenAI").apiKey("k").apiBase("https://api.example/v1")
                    .modelName("m").sslVerify(true).timeout(Duration.ofSeconds(30)).build();
            com.openjiuwen.core.foundation.llm.Model plainModel = svc.build(plain);
            assertThat(plainModel.getModelClientConfig().getExtraFields()).doesNotContainKey("extensions");
        }
    }

    @Test
    void buildAfterCloseThrows() {
        Context ctx = new Context();
        try (DefaultModelService svc = new DefaultModelService(ctx,
                () -> new ModelClientFactory() {
                    @Override
                    public String providerName() {
                        return "x";
                    }

                    @Override
                    public BaseModelClient create(ModelRequestConfig mc, ModelClientConfig cc) {
                        return new OpenAiCompatibleModelClient(mc, cc);
                    }
                })) {
            svc.close();
            ResolvedLlmConfig cfg = ResolvedLlmConfig.builder()
                    .provider("x").apiKey("k").apiBase("https://api.example/v1")
                    .modelName("m").sslVerify(true).timeout(Duration.ofSeconds(30)).build();
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> svc.build(cfg))
                    .isInstanceOf(IllegalStateException.class);
        }
    }
}
