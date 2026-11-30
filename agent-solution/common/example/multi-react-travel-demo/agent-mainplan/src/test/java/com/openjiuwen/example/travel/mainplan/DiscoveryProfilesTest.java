/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.travel.mainplan;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.directregistry.config.RegistryProperties;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Loads the real Spring profiles: catches list merging and role/registration leakage. */
class DiscoveryProfilesTest {
    @ParameterizedTest
    @ValueSource(strings = {"static", "dynamic", "mixed-trip-static", "mixed-hotel-static"})
    void discoveryAndRegistrationAreIndependentAcrossProcesses(String profile) {
        for (String role : List.of("mainplan", "trip", "hotel")) {
            StandardEnvironment environment = new StandardEnvironment();
            // Make the configuration check independent of the developer's shell.
            environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
            environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
            Path resources = Path.of("..", "agent-" + role, "src", "main", "resources").toAbsolutePath().normalize();
            environment.getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                    "spring.config.location", resources.toUri().toString(),
                    "spring.profiles.active", profile)));
            ConfigDataEnvironmentPostProcessor.applyTo(environment);
            A2AProperties a2a = Binder.get(environment).bind("openjiuwen.service.a2a", A2AProperties.class).get();
            RegistryProperties registry = Binder.get(environment)
                    .bind("openjiuwen.service.a2a.registry", RegistryProperties.class).get();

            assertThat(registry.getDiscovery().isEnabled())
                    .isEqualTo("mainplan".equals(role) && !"static".equals(profile));
            boolean shouldRegister = "trip".equals(role) && List.of("dynamic", "mixed-hotel-static").contains(profile)
                    || "hotel".equals(role) && List.of("dynamic", "mixed-trip-static").contains(profile);
            assertThat(registry.getRegistration().isEnabled()).isEqualTo(shouldRegister);
            assertThat(registry.getDiscovery().getCallAddressPolicy()).isEqualTo("resolve");
            assertThat(registry.getTenantId()).isEqualTo("travel-demo-" + profile);
            assertThat(a2a.getPublicUrl()).isEqualTo("http://127.0.0.1:" + registry.getRegistration().getPort());

            List<String> expectedTargets = !"mainplan".equals(role) ? List.of() : switch (profile) {
                case "static" -> List.of("travel-trip", "travel-hotel");
                case "mixed-trip-static" -> List.of("travel-trip");
                case "mixed-hotel-static" -> List.of("travel-hotel");
                default -> List.of();
            };
            assertThat(a2a.getRemoteAgents()).extracting(A2AProperties.RemoteAgentProperties::getName)
                    .containsExactlyElementsOf(expectedTargets);
            a2a.getRemoteAgents().stream().filter(remote -> "travel-hotel".equals(remote.getName()))
                    .forEach(remote -> assertThat(remote.getUrl()).endsWith("/a2a/agents/travel-hotel"));
            if ("hotel".equals(role)) {
                assertThat(a2a.getAgents()).containsOnlyKeys("travel-hotel", "travel-hotel-alt");
            }
        }
    }
}
