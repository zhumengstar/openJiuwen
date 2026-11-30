/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.directregistry.config;

import com.openjiuwen.service.adapters.common.credential.CredentialDecryptor;
import com.openjiuwen.service.app.a2a.catalog.RemoteCatalogSource;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.directregistry.catalog.CallAddressPolicy;
import com.openjiuwen.service.app.directregistry.catalog.CatalogArbiter;
import com.openjiuwen.service.app.directregistry.catalog.CompositeRemoteCatalogSource;
import com.openjiuwen.service.app.directregistry.catalog.StaticCatalogSource;
import com.openjiuwen.service.app.directregistry.catalog.UnifiedRegistryDynamicSource;
import com.openjiuwen.service.app.directregistry.registration.InstanceRegistrationWorker;
import com.openjiuwen.service.app.directregistry.registration.UnifiedRegistryRegistrationClient;
import com.openjiuwen.service.app.hosting.InstanceCatalog;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Auto-configures the direct-mode dynamic registration and discovery
 * extension (FEAT-062 L2 §6.3): the composite catalog source is always
 * provided when the extension is deployed (pure static with both switches
 * off, dynamic merge with discovery on), and the instance registration worker
 * is provided only when the registration switch is on. The registry access
 * token is resolved here from its ciphertext form (FEAT-062 L2 §6.1) through
 * the {@code CredentialDecryptor} SPI before any client is constructed.
 * Every misconfiguration fails fast at assembly with concrete check-item
 * guidance (§6.4).
 *
 * @since 0.1.4
 */
@AutoConfiguration
@EnableConfigurationProperties(RegistryProperties.class)
public class ExtRegistryAutoConfiguration {
    private static final Logger log = LoggerFactory.getLogger(ExtRegistryAutoConfiguration.class);

    /**
     * Provides the composite remote catalog source unless the application
     * defines its own {@link RemoteCatalogSource}.
     *
     * @param a2aProperties the A2A configuration carrying the static remotes
     * @param registryProperties the registry switch and access configuration
     * @param decryptors the credential decryptor provider consuming the
     *        encrypted registry token
     * @return the composite catalog source
     */
    @Bean
    @ConditionalOnMissingBean(RemoteCatalogSource.class)
    public CompositeRemoteCatalogSource compositeRemoteCatalogSource(A2AProperties a2aProperties,
            RegistryProperties registryProperties, ObjectProvider<CredentialDecryptor> decryptors) {
        StaticCatalogSource staticSource = new StaticCatalogSource(a2aProperties);
        UnifiedRegistryDynamicSource dynamicSource = null;
        if (registryProperties.getDiscovery().isEnabled()) {
            CallAddressPolicy policy = validateDiscovery(registryProperties);
            dynamicSource = new UnifiedRegistryDynamicSource(registryProperties, policy,
                    resolveRegistryToken(registryProperties, decryptors));
            log.info("Unified-registry discovery enabled with call-address-policy '{}'", policy.configValue());
        }
        return new CompositeRemoteCatalogSource(staticSource, dynamicSource, new CatalogArbiter());
    }

    /**
     * Provides the instance registration worker when the registration switch
     * is on; access parameters, the deployment-injected address, and the
     * declared public URL are validated here so misconfiguration fails the
     * startup before any network call.
     *
     * @param instanceCatalog the runtime instance catalog to consume
     * @param a2aProperties the A2A configuration carrying the public URL
     * @param registryProperties the registry switch and access configuration
     * @param decryptors the credential decryptor provider consuming the
     *        encrypted registry token
     * @return the instance registration worker
     */
    @Bean
    @ConditionalOnProperty(prefix = "openjiuwen.service.a2a.registry.registration", name = "enabled",
            havingValue = "true")
    public InstanceRegistrationWorker instanceRegistrationWorker(InstanceCatalog instanceCatalog,
            A2AProperties a2aProperties, RegistryProperties registryProperties,
            ObjectProvider<CredentialDecryptor> decryptors) {
        requireAccess(registryProperties);
        requireRegistrationEndpoints(registryProperties, a2aProperties);
        return new InstanceRegistrationWorker(instanceCatalog,
                new UnifiedRegistryRegistrationClient(registryProperties,
                        resolveRegistryToken(registryProperties, decryptors)), registryProperties);
    }

    /**
     * Resolves the registry access token before any client is constructed so
     * credential faults fail the startup instead of surfacing as remote 401s
     * (FEAT-062 L2 §6.1: {@code registry.token} is ciphertext). The resolved
     * plaintext never re-enters the configuration object.
     *
     * <p>Values marked {@code ENC(...)} must be consumed by a registered
     * {@link CredentialDecryptor}; the default passthrough decryptor leaves
     * the marker intact, which is treated as a missing decryptor. Unmarked
     * values are development tokens and are sent as-is, preserving the
     * plaintext deployments.</p>
     *
     * @param properties the registry access configuration (kept as ciphertext)
     * @param decryptors the credential decryptor provider
     * @return the resolved plaintext token
     */
    static String resolveRegistryToken(RegistryProperties properties,
            ObjectProvider<CredentialDecryptor> decryptors) {
        String configured = properties.getToken();
        CredentialDecryptor decryptor = decryptors.getIfAvailable();
        if (decryptor == null) {
            return requireUnmarkedToken(configured);
        }
        // User boundary: the CredentialDecryptor SPI declares no exception
        // type, so the completion stage converts every decryption fault into
        // the stage failure and the sanitizing rethrow below runs without
        // catching a base exception type. Errors propagate untouched.
        AtomicReference<String> resolvedRef = new AtomicReference<>();
        AtomicReference<Throwable> decryptionFailure = new AtomicReference<>();
        CompletableFuture.runAsync(() -> resolvedRef.set(decryptor.decrypt(configured)), Runnable::run)
                .whenComplete((unused, failure) -> {
                    if (failure != null) {
                        decryptionFailure.set(failure);
                    }
                });
        Throwable fault = unwrapStageFailure(decryptionFailure.get());
        if (fault instanceof Error error) {
            throw error;
        }
        if (fault != null) {
            // the rethrow drops the cause so no credential material can reach the startup log
            throw new IllegalStateException("Unified-registry token decryption failed ("
                    + fault.getClass().getSimpleName() + "): the registry.token ciphertext must match the "
                    + "registered CredentialDecryptor");
        }
        String resolved = resolvedRef.get();
        if (resolved == null || resolved.isBlank()) {
            throw new IllegalStateException("Unified-registry token resolution returned an empty credential");
        }
        if (resolved.startsWith("ENC(")) {
            throw new IllegalStateException("Unified-registry token stayed encrypted after decryption: register "
                    + "a CredentialDecryptor that consumes the ENC(...) ciphertext (the default passthrough "
                    + "decryptor does not decrypt)");
        }
        return resolved;
    }

    private static Throwable unwrapStageFailure(Throwable failure) {
        if (failure instanceof CompletionException completion && completion.getCause() != null) {
            return completion.getCause();
        }
        return failure;
    }

    private static String requireUnmarkedToken(String configured) {
        if (configured != null && configured.startsWith("ENC(")) {
            throw new IllegalStateException("Unified-registry token is encrypted (ENC(...)) but no "
                    + "CredentialDecryptor bean is registered: register a decryptor or configure a plaintext "
                    + "development token");
        }
        return configured;
    }

    private static CallAddressPolicy validateDiscovery(RegistryProperties properties) {
        requireAccess(properties);
        Optional<CallAddressPolicy> policy = CallAddressPolicy.fromConfig(
                properties.getDiscovery().getCallAddressPolicy());
        if (policy.isEmpty()) {
            throw new IllegalStateException("Invalid unified-registry configuration: openjiuwen.service.a2a.registry."
                    + "discovery.call-address-policy='" + properties.getDiscovery().getCallAddressPolicy()
                    + "' must be 'resolve' (direct mode, D4-resolved instance addresses) or 'declared' "
                    + "(gateway mode, declared card addresses collapsed to one entry per agent)");
        }
        return policy.orElseThrow();
    }

    private static void requireAccess(RegistryProperties properties) {
        if (isBlank(properties.getBaseUrl()) || isBlank(properties.getToken())
                || isBlank(properties.getTenantId())) {
            throw new IllegalStateException("Unified-registry switch is enabled but access parameters are missing: "
                    + "openjiuwen.service.a2a.registry.base-url, .token (ciphertext) and .tenant-id must all be "
                    + "set; disable the switch or provide the missing parameters");
        }
    }

    private static void requireRegistrationEndpoints(RegistryProperties registryProperties,
            A2AProperties a2aProperties) {
        if (isBlank(registryProperties.getRegistration().getAddress())
                || registryProperties.getRegistration().getPort() == null) {
            throw new IllegalStateException("Unified-registry registration is enabled but the deployment address is "
                    + "missing: openjiuwen.service.a2a.registry.registration.address and .port must be injected "
                    + "by the deployment plane (K8s Downward API ${POD_IP} or a cross-boundary Service address); "
                    + "local NIC detection is not supported");
        }
        if (isBlank(a2aProperties.getPublicUrl())) {
            throw new IllegalStateException("Unified-registry registration is enabled but the declared address is "
                    + "missing: openjiuwen.service.a2a.public-url must be set because the registration path has "
                    + "no HTTP request context to derive the declared address from");
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
