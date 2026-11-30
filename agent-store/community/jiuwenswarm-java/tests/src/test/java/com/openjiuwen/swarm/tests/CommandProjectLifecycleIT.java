/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.tests;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.swarm.agents.tools.ManagedCommandRuntime;
import com.openjiuwen.swarm.agents.tools.SwarmToolContext;
import com.openjiuwen.swarm.agents.tools.SwarmToolRegistry;
import com.openjiuwen.swarm.agents.tools.SwarmToolRuntimeBindings;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** End-to-end command-tool lifecycle over a disposable local project. */
@Tag("integration")
class CommandProjectLifecycleIT {
    @TempDir
    Path project;

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void createsEnvironmentInstallsLocalDependencyBuildsTestsStartsAndStops() throws Exception {
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/usr/bin/bwrap")),
                "bubblewrap is required for command integration tests");
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/usr/bin/npm")),
                "npm is required for the local dependency fixture");
        writeFixture();

        try (ManagedCommandRuntime commands = new ManagedCommandRuntime(project,
                Map.of("PATH", "/usr/local/bin:/usr/bin:/bin"))) {
            SwarmToolRuntimeBindings bindings = SwarmToolRuntimeBindings.none().withCommandRuntime(commands);
            Map<String, Tool> tools = SwarmToolRegistry.defaults().build(new SwarmToolContext(project, bindings))
                    .stream().collect(Collectors.toMap(tool -> tool.getCard().getName(), tool -> tool));

            assertSuccess(invoke(tools.get("bash"), Map.of("command", "mkdir -p .environment")));
            assertSuccess(invoke(tools.get("bash"), Map.of(
                    "command", "npm install --ignore-scripts --offline", "timeout_seconds", 15)));
            assertThat(project.resolve("node_modules/local-dependency/index.js")).exists();
            assertSuccess(invoke(tools.get("bash"), Map.of(
                    "command", "npm run build && npm test", "timeout_seconds", 15)));
            assertThat(project.resolve("dist/app.js")).exists();

            Map<String, Object> started = invoke(tools.get("bash"), Map.of(
                    "command", "npm run start", "background", true));
            assertSuccess(started);
            Map<String, Object> startedData = map(started.get("data"));
            String handle = String.valueOf(startedData.get("handle_id"));
            assertThat(startedData).containsEntry("state", "running").doesNotContainKey("pid");

            Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                Map<String, Object> status = invoke(tools.get("process_status"), Map.of("handle_id", handle));
                assertSuccess(status);
                assertThat(String.valueOf(map(status.get("data")).get("stdout"))).contains("service-ready");
            });
            Map<String, Object> stopped = invoke(tools.get("process_stop"), Map.of("handle_id", handle));
            assertThat(map(stopped.get("data"))).containsEntry("state", "cancelled");
        }
    }

    private void writeFixture() throws Exception {
        Files.createDirectories(project.resolve("local-dependency"));
        Files.writeString(project.resolve("local-dependency/package.json"),
                "{\"name\":\"local-dependency\",\"version\":\"1.0.0\",\"main\":\"index.js\"}");
        Files.writeString(project.resolve("local-dependency/index.js"), "exports.value = 'installed';\n");
        Files.writeString(project.resolve("src.js"),
                "exports.ok = require('local-dependency').value === 'installed';\n");
        Files.writeString(project.resolve("package.json"), "{"
                + "\"name\":\"swarm-command-fixture\",\"version\":\"1.0.0\","
                + "\"dependencies\":{\"local-dependency\":\"file:./local-dependency\"},"
                + "\"scripts\":{"
                + "\"build\":\"mkdir -p dist && cp src.js dist/app.js\","
                + "\"test\":\"node -e \\\"if (!require('./dist/app').ok) process.exit(1)\\\"\","
                + "\"start\":\"node -e \\\"console.log('service-ready'); setInterval(() => {}, 1000)\\\"\"}"
                + "}");
    }

    private static Map<String, Object> invoke(Tool tool, Map<String, Object> arguments) throws Exception {
        return map(tool.invoke(arguments, Map.of()));
    }

    private static void assertSuccess(Map<String, Object> result) {
        assertThat(result).containsEntry("success", true);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }
}
