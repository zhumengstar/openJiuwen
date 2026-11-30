/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import com.openjiuwen.extensions.tracerotel.OtelTracerConfig;
import com.openjiuwen.extensions.tracerotel.OtelTracerSetup;
import com.openjiuwen.service.adapters.agentcore.autoconfigure.AgentCoreAdaptersAutoConfiguration;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.egress.EgressContextStash;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.egress.OtelRemoteAgentCallerDecorator;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.egress.OtelRemoteAgentCallerPostProcessor;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.egress.OtelRemoteClientDecoratorFactory;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.egress.TraceparentResolver;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.http.HttpRequestSpanFilter;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.audit.AuditEventCollector;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity.TraceContextCarrier;
import com.openjiuwen.service.adapters.agentcore.external.AgentCoreRemoteClientDecoratorFactory;
import com.openjiuwen.service.adapters.agentcore.external.ExternalSvcAdapterRegistrar;
import com.openjiuwen.service.adapters.agentcore.middleware.MiddlewareAdapterRegistrar;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.controller.a2a.client.A2AOutboundRequest;
import com.openjiuwen.service.app.controller.a2a.client.A2APropagationHeaderProvider;
import com.openjiuwen.service.app.controller.a2a.client.A2APropagationHeaderRegistry;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.hosting.HostedRuntimeAssembler;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.spi.AgentHandler;

import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SpanExporter;

import org.a2aproject.sdk.server.tasks.TaskStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigureBefore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;

import java.util.HashMap;
import java.util.Map;

/**
 * Assembles OTel trajectory export for the agent runtime. Active only when
 * {@code openjiuwen.service.otel.enabled=true} and the engine's tracerotel extension is on
 * the classpath; otherwise the host behaves exactly as before.
 *
 * @since 2026-08-07
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "openjiuwen.service.otel", name = "enabled", havingValue = "true")
@ConditionalOnClass(name = "com.openjiuwen.extensions.tracerotel.OtelTracerSetup")
@AutoConfigureBefore(AgentCoreAdaptersAutoConfiguration.class)
@EnableConfigurationProperties(OtelTrajectoryProperties.class)
public class OtelAutoConfiguration {
    private static final Logger LOGGER = LoggerFactory.getLogger(OtelAutoConfiguration.class);

    @Bean
    OtelEnvProperties otelEnvProperties(OtelTrajectoryProperties props) {
        Map<String, String> overrides = new HashMap<>();
        putIfPresent(overrides, "endpoint", props.getEndpoint());
        putIfPresent(overrides, "protocol", props.getProtocol());
        putIfPresent(overrides, "service-name", props.getServiceName());
        putIfPresent(overrides, "service-version", props.getServiceVersion());
        putIfPresent(overrides, "service-instance-id", props.getServiceInstanceId());
        if (props.getTimeout() != null) {
            overrides.put("timeout", String.valueOf(props.getTimeout().toMillis()));
        }
        if (props.getSampleRate() != null) {
            overrides.put("sample-rate", String.valueOf(props.getSampleRate()));
        }
        if (props.getMetricExportInterval() != null) {
            overrides.put("metric-export-interval", String.valueOf(props.getMetricExportInterval().toMillis()));
        }
        if (props.getMetricExportTimeout() != null) {
            overrides.put("metric-export-timeout", String.valueOf(props.getMetricExportTimeout().toMillis()));
        }
        return new OtelEnvProperties(System::getenv, overrides::get, props.getHeaders());
    }

    private static void putIfPresent(Map<String, String> overrides, String key, String value) {
        if (value != null && !value.isBlank()) {
            overrides.put(key, value.trim());
        }
    }

    @Bean
    InitializingBean otelUnsupportedVariableWarning(OtelEnvProperties properties) {
        return () -> {
            for (String name : properties.unsupportedVariables()) {
                LOGGER.warn("otel env {} is set but not supported by this runtime; see DFX-001 config doc", name);
            }
        };
    }

    @Bean
    OtelTracerConfig otelTracerConfig(OtelEnvProperties properties) {
        return properties.toTracerConfig();
    }

    @Bean(destroyMethod = "close")
    OtelProviderHolder otelProviderHolder(OtelTracerConfig config, OtelEnvProperties properties,
                                          ObjectProvider<TraceContextCarrier> carrierProvider) {
        String instanceId = properties.getServiceInstanceId().orElse(null);
        Resource resource = OtelSdkFactory.createResource(config, instanceId);
        // Metrics 与 Trace 共用 Resource 身份与 Collector 连接配置，但各自持有 exporter/reader；
        // 装配失败在启动期直接抛出，不静默丢弃统计。
        SdkMeterProvider meterProvider = OtelSdkFactory.createMeterProvider(resource, properties);
        SpanExporter otlpExporter = OtelTracerSetup.createOtlpExporter(config);
        SdkTracerProvider provider = OtelSdkFactory.createProvider(config, resource, otlpExporter,
                carrierProvider::getIfAvailable, OtelSdkFactory.MetricsWiring.of(meterProvider));
        return new OtelProviderHolder(provider, meterProvider);
    }

    @Bean
    HttpContextBridge httpContextBridge() {
        return new HttpContextBridge();
    }

    @Bean
    @ConditionalOnBean(HostedAgentDefinitions.class)
    EgressContextStash.Local hostedDefaultEgressStash() {
        return new EgressContextStash.Local();
    }

    @Bean
    @ConditionalOnBean(HostedAgentDefinitions.class)
    HostedRuntimeAssembler.Extension hostedOtelAssembly(HostedAgentDefinitions definitions,
            HttpContextBridge defaultBridge, OtelProviderHolder holder, OtelTracerConfig config,
            ObjectProvider<A2ARemoteAgentCardRegistry> registry, EgressContextStash.Local defaultStash) {
        return new HostedRuntimeAssembler.Extension() {
            @Override
            public TaskStore decorateTaskStore(HostedRuntimeAssembler.Assembly assembly, TaskStore store) {
                var bridge = definitions.defaultAgentId().equals(assembly.agentId())
                        ? defaultBridge : new HttpContextBridge();
                var stash = definitions.defaultAgentId().equals(assembly.agentId())
                        ? defaultStash : new EgressContextStash.Local();
                assembly.bind(HttpContextBridge.class, bridge);
                assembly.bind(EgressContextStash.Local.class, stash);
                assembly.onClose(stash::clear);
                return store;
            }

            @Override
            public RemoteAgentCaller decorateRemoteCaller(HostedRuntimeAssembler.Assembly assembly,
                    RemoteAgentCaller caller) {
                return new OtelRemoteAgentCallerDecorator(caller, holder.provider().get(config.getTracerName()),
                        assembly.component(A2ARemoteAgentCardRegistry.class).orElseGet(registry::getIfAvailable),
                        assembly.component(TraceContextCarrier.class).orElse(null),
                        assembly.component(HttpContextBridge.class).orElseThrow(),
                        assembly.component(EgressContextStash.Local.class).orElseThrow());
            }

            @Override
            public void configureHandler(HostedRuntimeAssembler.Assembly assembly) {
                if (assembly.handler() instanceof JiuwenCoreAgentExtHandler handler) {
                    handler.bindHostedObservation(assembly.component(HttpContextBridge.class).orElseThrow(),
                            assembly.component(EgressContextStash.Local.class).orElseThrow(),
                            assembly.component(AuditEventCollector.class).orElse(null),
                            assembly.component(TraceContextCarrier.class).orElse(null));
                }
            }
        };
    }

    @Bean
    InitializingBean otelRuntimeSupportActivator(HttpContextBridge bridge) {
        return () -> OtelRuntimeSupport.activate(bridge);
    }

    @Bean
    InitializingBean otelAgentRegistrarActivator(OtelProviderHolder holder, OtelTracerConfig config) {
        return () -> new OtelAgentRegistrar(holder.provider().get(config.getTracerName()),
                config).register();
    }

    @Bean
    @ConditionalOnClass(HttpRequestSpanFilter.class)
    FilterRegistrationBean<HttpRequestSpanFilter> httpRequestSpanFilter(OtelProviderHolder holder,
                                                                        HttpContextBridge bridge,
                                                                        OtelTracerConfig config,
            ObjectProvider<HostedAgentDefinitions> definitions, ObjectProvider<EgressContextStash.Local> defaultStash) {
        FilterRegistrationBean<HttpRequestSpanFilter> registration = new FilterRegistrationBean<>();
        registration.setFilter(new HttpRequestSpanFilter(holder.provider().get(config.getTracerName()), bridge,
                definitions.getIfAvailable() != null, defaultStash.getIfAvailable()));
        registration.addUrlPatterns("/a2a", "/a2a/*", "/v1/*");
        registration.setOrder(0);
        return registration;
    }

    @Bean
    @ConditionalOnMissingBean(AgentCoreRemoteClientDecoratorFactory.class)
    AgentCoreRemoteClientDecoratorFactory otelRemoteClientDecoratorFactory(OtelProviderHolder holder,
                                                                            OtelTracerConfig config) {
        return new OtelRemoteClientDecoratorFactory(holder.provider().get(config.getTracerName()));
    }

    @Bean
    InitializingBean otelPropagationHeaderRegistrar() {
        return () -> A2APropagationHeaderRegistry.registerProvider(new A2APropagationHeaderProvider() {
            @Override
            public Map<String, String> headersFor(A2AOutboundRequest request) {
                return TraceparentResolver.provideHeaders(request);
            }

            @Override
            public A2APropagationHeaderProvider capture() {
                var traceparent = TraceparentResolver.resolve();
                return traceparent.<A2APropagationHeaderProvider>map(value -> request -> Map.of("traceparent", value))
                        .orElse(this);
            }
        });
    }

    @Bean
    @ConditionalOnMissingBean(HostedAgentDefinitions.class)
    static OtelRemoteAgentCallerPostProcessor otelRemoteAgentCallerPostProcessor(
            OtelProviderHolder holder, OtelTracerConfig config,
            ObjectProvider<A2ARemoteAgentCardRegistry> registry,
            ObjectProvider<TraceContextCarrier> carrierProvider) {
        return new OtelRemoteAgentCallerPostProcessor(holder.provider().get(config.getTracerName()), registry,
                carrierProvider);
    }

    @Bean
    @ConditionalOnMissingBean({AgentHandler.class, HostedAgentDefinitions.class})
    @ConditionalOnExpression("'${openjiuwen.service.agent-id:}' != '' "
            + "&& '${openjiuwen.service.handler:agentcore}' == 'agentcore'")
    AgentHandler otelAgentHandler(@Value("${openjiuwen.service.agent-id}") String agentId,
                                  @org.springframework.beans.factory.annotation.Autowired(
                                          required = false) MiddlewareAdapterRegistrar middlewareAdapterRegistrar,
                                  ExternalSvcAdapterRegistrar externalSvcAdapterRegistrar) {
        return new OtelJiuwenCoreAgentHandler(agentId, middlewareAdapterRegistrar, externalSvcAdapterRegistrar);
    }

    /**
     * Holds the providers so shutdown flushes the batch queue before closing.
     *
     * <p>关闭顺序固定为 Trace 先、Metrics 后：Trace 的最终 batch 必须先把计数落定，随后才 flush
     * Metrics，否则最后一个周期的统计会丢失。各步骤均为有界等待。</p>
     */
    public static final class OtelProviderHolder implements AutoCloseable {
        private static final long SHUTDOWN_TIMEOUT_SECONDS = 10L;

        private final SdkTracerProvider provider;
        private final SdkMeterProvider meterProvider;

        OtelProviderHolder(SdkTracerProvider provider) {
            this(provider, null);
        }

        OtelProviderHolder(SdkTracerProvider provider, SdkMeterProvider meterProvider) {
            this.provider = provider;
            this.meterProvider = meterProvider;
        }

        /**
         * Returns the assembled tracer provider.
         *
         * @return tracer provider
         */
        public SdkTracerProvider provider() {
            return provider;
        }

        /**
         * Returns the assembled meter provider, or {@code null} when the metrics pipeline is absent.
         *
         * @return meter provider, possibly null
         */
        public SdkMeterProvider meterProvider() {
            return meterProvider;
        }

        @Override
        public void close() {
            try {
                try {
                    provider.forceFlush().join(SHUTDOWN_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
                } catch (IllegalStateException | IllegalArgumentException | UnsupportedOperationException e) {
                    LOGGER.warn("otel provider flush on shutdown failed: {}", e.getClass().getSimpleName());
                }
                provider.close();
                closeMeterProvider();
            } finally {
                OtelRuntimeSupport.deactivate();
            }
        }

        private void closeMeterProvider() {
            if (meterProvider == null) {
                return;
            }
            try {
                meterProvider.forceFlush().join(SHUTDOWN_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
            } catch (IllegalStateException | IllegalArgumentException | UnsupportedOperationException e) {
                LOGGER.warn("otel meter flush on shutdown failed: {}", e.getClass().getSimpleName());
            }
            meterProvider.close();
        }
    }
}
