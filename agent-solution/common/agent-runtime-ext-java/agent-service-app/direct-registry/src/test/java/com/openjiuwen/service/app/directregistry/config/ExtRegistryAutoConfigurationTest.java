/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.directregistry.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.adapters.common.credential.CredentialDecryptor;
import com.openjiuwen.service.app.a2a.catalog.RemoteCatalogSource;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.directregistry.catalog.CompositeRemoteCatalogSource;
import com.openjiuwen.service.app.directregistry.registration.InstanceRegistrationWorker;
import com.openjiuwen.service.app.hosting.InstanceCatalog;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Assembly tests of the extension auto-configuration (FEAT-062 L2
 * {@literal §}6.3/{@literal §}6.4): the composite source is always provided,
 * the registration worker only with its switch on, user-defined catalog
 * sources win, every misconfiguration fails fast with concrete check-item
 * guidance, and the encrypted registry token is resolved through the
 * {@code CredentialDecryptor} SPI before any client is constructed (FEAT-062
 * L2 §6.1).
 *
 * @since 0.1.4
 */
class ExtRegistryAutoConfigurationTest {
    @Test
    void bothSwitchesOffAssembleThePureStaticComposite() {
        runner(new A2AProperties()).run(context -> {
            assertThat(context).hasSingleBean(CompositeRemoteCatalogSource.class);
            assertThat(context).doesNotHaveBean(InstanceRegistrationWorker.class);
        });
    }

    @Test
    void discoveryWithoutAccessParametersFailsFastWithCheckItems() {
        runner(new A2AProperties())
                .withPropertyValues("openjiuwen.service.a2a.registry.discovery.enabled=true")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("openjiuwen.service.a2a.registry.base-url");
                });
    }

    @Test
    void illegalCallAddressPolicyFailsFastWithTheEnumGuidance() {
        runner(new A2AProperties())
                .withPropertyValues("openjiuwen.service.a2a.registry.discovery.enabled=true",
                        "openjiuwen.service.a2a.registry.base-url=http://registry:8080",
                        "openjiuwen.service.a2a.registry.token=tok-1",
                        "openjiuwen.service.a2a.registry.tenant-id=tenant-1",
                        "openjiuwen.service.a2a.registry.discovery.call-address-policy=bogus")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("must be 'resolve'")
                            .hasMessageContaining("'declared'");
                });
    }

    @Test
    void enabledDiscoveryAssemblesTheDynamicAwareComposite() {
        runner(new A2AProperties())
                .withPropertyValues("openjiuwen.service.a2a.registry.discovery.enabled=true",
                        "openjiuwen.service.a2a.registry.base-url=http://registry:8080",
                        "openjiuwen.service.a2a.registry.token=tok-1",
                        "openjiuwen.service.a2a.registry.tenant-id=tenant-1")
                .run(context -> {
                    assertThat(context).hasSingleBean(CompositeRemoteCatalogSource.class);
                    Object dynamicSource = ReflectionTestUtils.getField(
                            context.getBean(CompositeRemoteCatalogSource.class), "dynamicSource");
                    assertThat(dynamicSource).isNotNull();
                });
    }

    @Test
    void registrationWithoutDeploymentAddressFailsFast() {
        runner(a2aProperties("http://gateway:8080"))
                .withPropertyValues("openjiuwen.service.a2a.registry.registration.enabled=true",
                        "openjiuwen.service.a2a.registry.base-url=http://registry:8080",
                        "openjiuwen.service.a2a.registry.token=tok-1",
                        "openjiuwen.service.a2a.registry.tenant-id=tenant-1")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("deployment address is missing")
                            .hasMessageContaining("Downward API");
                });
    }

    @Test
    void registrationWithoutDeclaredPublicUrlFailsFast() {
        runner(new A2AProperties())
                .withPropertyValues("openjiuwen.service.a2a.registry.registration.enabled=true",
                        "openjiuwen.service.a2a.registry.base-url=http://registry:8080",
                        "openjiuwen.service.a2a.registry.token=tok-1",
                        "openjiuwen.service.a2a.registry.tenant-id=tenant-1",
                        "openjiuwen.service.a2a.registry.registration.address=10.1.2.3",
                        "openjiuwen.service.a2a.registry.registration.port=8080")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("openjiuwen.service.a2a.public-url");
                });
    }

    @Test
    void enabledRegistrationAssemblesTheWorker() {
        runner(a2aProperties("http://gateway:8080"))
                .withPropertyValues("openjiuwen.service.a2a.registry.registration.enabled=true",
                        "openjiuwen.service.a2a.registry.base-url=http://registry:8080",
                        "openjiuwen.service.a2a.registry.token=tok-1",
                        "openjiuwen.service.a2a.registry.tenant-id=tenant-1",
                        "openjiuwen.service.a2a.registry.registration.address=10.1.2.3",
                        "openjiuwen.service.a2a.registry.registration.port=8080")
                .run(context -> assertThat(context).hasSingleBean(InstanceRegistrationWorker.class));
    }

    @Test
    void userDefinedCatalogSourceDisplacesTheComposite() {
        runner(new A2AProperties())
                .withBean(RemoteCatalogSource.class, () -> mock(RemoteCatalogSource.class))
                .run(context -> {
                    assertThat(context).hasSingleBean(RemoteCatalogSource.class);
                    assertThat(context).doesNotHaveBean(CompositeRemoteCatalogSource.class);
                });
    }

    @Test
    void encryptedTokenWithoutDecryptorFailsTheStartup() {
        runner(new A2AProperties())
                .withPropertyValues("openjiuwen.service.a2a.registry.discovery.enabled=true",
                        "openjiuwen.service.a2a.registry.base-url=http://registry:8080",
                        "openjiuwen.service.a2a.registry.token=ENC(test-ciphertext)",
                        "openjiuwen.service.a2a.registry.tenant-id=tenant-1")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("no CredentialDecryptor bean is registered");
                });
    }

    @Test
    void encryptedTokenResolvesThroughTheRegisteredDecryptor() {
        CredentialDecryptor decryptor = mock(CredentialDecryptor.class);
        when(decryptor.decrypt("ENC(test-ciphertext)")).thenReturn("test-plaintext");
        runner(new A2AProperties())
                .withBean(CredentialDecryptor.class, () -> decryptor)
                .withPropertyValues("openjiuwen.service.a2a.registry.discovery.enabled=true",
                        "openjiuwen.service.a2a.registry.base-url=http://registry:8080",
                        "openjiuwen.service.a2a.registry.token=ENC(test-ciphertext)",
                        "openjiuwen.service.a2a.registry.tenant-id=tenant-1")
                .run(context -> {
                    assertThat(context).hasSingleBean(CompositeRemoteCatalogSource.class);
                    Object dynamicSource = ReflectionTestUtils.getField(
                            context.getBean(CompositeRemoteCatalogSource.class), "dynamicSource");
                    assertThat(ReflectionTestUtils.getField(dynamicSource, "authorizationToken"))
                            .isEqualTo("test-plaintext");
                });
    }

    @Test
    void resolvesCiphertextWithoutMutatingConfiguration() {
        RegistryProperties properties = new RegistryProperties();
        properties.setToken("ENC(test-ciphertext)");
        CredentialDecryptor decryptor = mock(CredentialDecryptor.class);
        when(decryptor.decrypt("ENC(test-ciphertext)")).thenReturn("test-plaintext");

        assertThat(ExtRegistryAutoConfiguration.resolveRegistryToken(properties, decryptorProvider(decryptor)))
                .isEqualTo("test-plaintext");
        assertThat(properties.getToken()).isEqualTo("ENC(test-ciphertext)");
        verify(decryptor).decrypt("ENC(test-ciphertext)");
    }

    @Test
    void encryptedTokenWithoutDecryptorFailsFastBeforeAnyRequest() {
        RegistryProperties properties = new RegistryProperties();
        properties.setToken("ENC(test-ciphertext)");

        assertThatThrownBy(() -> ExtRegistryAutoConfiguration.resolveRegistryToken(properties, absentProvider()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no CredentialDecryptor bean is registered");
    }

    @Test
    void passthroughDecryptionLeavingTheMarkerFailsFast() {
        RegistryProperties properties = new RegistryProperties();
        properties.setToken("ENC(test-ciphertext)");
        CredentialDecryptor passthrough = ciphertext -> ciphertext;

        assertThatThrownBy(() -> ExtRegistryAutoConfiguration.resolveRegistryToken(properties,
                decryptorProvider(passthrough)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("stayed encrypted");
    }

    @Test
    void decryptionFailureFailsFastWithoutLeakingTheCredential() {
        RegistryProperties properties = new RegistryProperties();
        properties.setToken("ENC(test-ciphertext)");
        CredentialDecryptor broken = ciphertext -> {
            throw new IllegalStateException("boom with ENC(test-ciphertext)");
        };

        assertThatThrownBy(() -> ExtRegistryAutoConfiguration.resolveRegistryToken(properties,
                decryptorProvider(broken)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("decryption failed")
                .hasMessageNotContaining("ENC(test-ciphertext)");
    }

    @Test
    void emptyResolvedTokenFailsFast() {
        RegistryProperties properties = new RegistryProperties();
        properties.setToken("ENC(test-ciphertext)");
        CredentialDecryptor emptying = ciphertext -> "  ";

        assertThatThrownBy(() -> ExtRegistryAutoConfiguration.resolveRegistryToken(properties,
                decryptorProvider(emptying)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("empty credential");
    }

    @Test
    void plaintextDevelopmentTokenIsSentAsIsWithoutADecryptor() {
        RegistryProperties properties = new RegistryProperties();
        properties.setToken("local-dev-token");

        assertThat(ExtRegistryAutoConfiguration.resolveRegistryToken(properties, absentProvider()))
                .isEqualTo("local-dev-token");
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<CredentialDecryptor> decryptorProvider(CredentialDecryptor decryptor) {
        ObjectProvider<CredentialDecryptor> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(decryptor);
        return provider;
    }

    private static ObjectProvider<CredentialDecryptor> absentProvider() {
        ObjectProvider<CredentialDecryptor> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        return provider;
    }

    private ApplicationContextRunner runner(A2AProperties a2aProperties) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ExtRegistryAutoConfiguration.class))
                .withBean(A2AProperties.class, () -> a2aProperties)
                .withBean(InstanceCatalog.class, () -> mock(InstanceCatalog.class));
    }

    private static A2AProperties a2aProperties(String publicUrl) {
        A2AProperties properties = new A2AProperties();
        properties.setPublicUrl(publicUrl);
        return properties;
    }
}
