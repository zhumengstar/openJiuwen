/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExternalRuntimeProbeTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void parseVersion_whenRuntimeUsesPrefix_extractsNumericComponents() {
        assertThat(ExternalRuntimeProbe.parseVersion("v20.18.1")).containsExactly(20, 18, 1);
        assertThat(ExternalRuntimeProbe.parseVersion("Python 3.12.3")).containsExactly(3, 12, 3);
        assertThat(ExternalRuntimeProbe.parseVersion("unknown")).containsExactly(0, 0, 0);
    }

    @Test
    void probeJava_reportsWhetherReleaseGateIsMet() {
        ExternalRuntimeProbe.RuntimeStatus status = new ExternalRuntimeProbe().probeJava();

        assertThat(status.id()).isEqualTo("java");
        assertThat(status.version()).isNotBlank();
        assertThat(status.availability()).isNotNull();
    }

    @Test
    void configuredRuntimes_reportAvailableVersions() throws IOException {
        Path node = executable("node", "printf 'v22.23.0\\n'");
        Path python = executable("python", "printf 'Python 3.12.3\\n'");
        ExternalRuntimeProbe probe = new ExternalRuntimeProbe(Map.of(
                "JIUWENSWARM_NODE", node.toString(),
                "JIUWENSWARM_PYTHON", python.toString()));

        assertThat(probe.probeAll()).extracting(ExternalRuntimeProbe.RuntimeStatus::availability)
                .containsOnly(ExternalRuntimeProbe.Availability.AVAILABLE);
        assertThat(probe.resolveNodeExecutable()).isEqualTo(node.toString());
        assertThat(probe.resolvePythonExecutable()).isEqualTo(python.toString());
    }

    @Test
    void unsupportedAndMissingRuntimes_returnActionableStatus() throws IOException {
        Path oldNode = executable("old-node", "printf 'v18.20.0\\n'");
        Path brokenPython = executable("broken-python", "printf 'broken\\n'; exit 4");
        ExternalRuntimeProbe probe = new ExternalRuntimeProbe(Map.of(
                "JIUWENSWARM_NODE", oldNode.toString(),
                "JIUWENSWARM_PYTHON", brokenPython.toString()));

        assertThat(probe.probeNode().availability()).isEqualTo(ExternalRuntimeProbe.Availability.DEGRADED);
        assertThat(probe.probePython().availability()).isEqualTo(ExternalRuntimeProbe.Availability.UNAVAILABLE);

        ExternalRuntimeProbe missing = new ExternalRuntimeProbe(Map.of(
                "JIUWENSWARM_NODE", temporaryDirectory.resolve("missing").toString(),
                "JIUWENSWARM_PYTHON", temporaryDirectory.resolve("missing").toString()));
        assertThat(missing.probeNode().availability()).isEqualTo(ExternalRuntimeProbe.Availability.UNAVAILABLE);
        assertThat(missing.probePythonModule("missing_module").availability())
                .isEqualTo(ExternalRuntimeProbe.Availability.UNAVAILABLE);
    }

    @Test
    void pythonModuleProbe_validatesModuleNamesAndDetectsStandardLibrary() {
        ExternalRuntimeProbe probe = new ExternalRuntimeProbe(Map.of("JIUWENSWARM_PYTHON", "python3"));

        assertThat(probe.probePythonModule("json").availability())
                .isEqualTo(ExternalRuntimeProbe.Availability.AVAILABLE);
        assertThat(probe.probePythonModule("module_that_does_not_exist_jiuwenswarm").availability())
                .isEqualTo(ExternalRuntimeProbe.Availability.DEGRADED);
        assertThatThrownBy(() -> probe.probePythonModule("bad;module"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void runtimeDirectoryOverride_resolvesManagedPythonWhenExecutable() throws IOException {
        Path python = temporaryDirectory.resolve("runtime/python/bin/python");
        Files.createDirectories(python.getParent());
        Files.writeString(python, "#!/bin/sh\nprintf 'Python 3.12.3\\n'\n");
        applyExecutableMode(python);

        ExternalRuntimeProbe probe = new ExternalRuntimeProbe(Map.of(
                "JIUWENSWARM_RUNTIME_DIR", temporaryDirectory.resolve("runtime").toString()));
        assertThat(probe.resolvePythonExecutable()).isEqualTo(python.toString());
    }

    private Path executable(String name, String body) throws IOException {
        Path executable = temporaryDirectory.resolve(name);
        Files.writeString(executable, "#!/bin/sh\n" + body + "\n");
        applyExecutableMode(executable);
        return executable;
    }

    private static void applyExecutableMode(Path executable) throws IOException {
        try {
            Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException e) {
            Assumptions.abort(
                    "POSIX file permissions are unsupported in this environment: " + e);
        }
    }
}
