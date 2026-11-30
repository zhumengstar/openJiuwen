/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Detects the external runtimes required by hybrid skills. */
public final class ExternalRuntimeProbe {
    private static final Pattern VERSION = Pattern.compile("(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?");
    private static final Pattern PYTHON_MODULE = Pattern.compile("[A-Za-z_][A-Za-z0-9_.]*");
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(5);
    private final Map<String, String> environment;

    public ExternalRuntimeProbe() {
        this(System.getenv());
    }

    /** Build a probe from an explicit environment snapshot, primarily for embedders and deterministic tests. */
    public ExternalRuntimeProbe(Map<String, String> environment) {
        this.environment = Map.copyOf(Objects.requireNonNull(environment, "environment"));
    }

    /** Probe JDK, Node, and Python in release-gate order. */
    public List<RuntimeStatus> probeAll() {
        return List.of(probeJava(), probeNode(), probePython());
    }

    public RuntimeStatus probeJava() {
        String version = System.getProperty("java.version", "unknown");
        int[] parsed = parseVersion(version);
        Availability availability = parsed[0] == 21 ? Availability.AVAILABLE : Availability.DEGRADED;
        return new RuntimeStatus("java", availability, System.getProperty("java.home", ""), version,
                availability == Availability.AVAILABLE ? "JDK 21 available" : "JDK 21 is required");
    }

    public RuntimeStatus probeNode() {
        String executable = environment.getOrDefault("JIUWENSWARM_NODE", "node");
        return probeCommand("node", executable, List.of("--version"), version -> parseVersion(version)[0] >= 20,
                "Node 20+ is required");
    }

    public RuntimeStatus probePython() {
        String executable = resolvePythonExecutable();
        return probeCommand("python", executable, List.of("--version"), version -> {
            int[] parsed = parseVersion(version);
            return parsed[0] == 3 && parsed[1] >= 11 && parsed[1] < 14;
        }, "Python 3.11-3.13 is required");
    }

    /** Probe whether the configured Python can import an optional skill dependency. */
    public RuntimeStatus probePythonModule(String module) {
        if (module == null || !PYTHON_MODULE.matcher(module).matches()) {
            throw new IllegalArgumentException("Invalid Python module name: " + module);
        }
        String executable = resolvePythonExecutable();
        String code = "import importlib.util,sys;sys.exit(0 if importlib.util.find_spec('" + module
                + "') else 3)";
        CommandOutput output = run(List.of(executable, "-c", code));
        if (output.exitCode() == 0) {
            return new RuntimeStatus("python-module:" + module, Availability.AVAILABLE, executable, "",
                    "Python module is available");
        }
        return new RuntimeStatus("python-module:" + module,
                output.started() ? Availability.DEGRADED : Availability.UNAVAILABLE,
                executable, "", "Install the optional dependency group containing " + module);
    }

    /** Parse up to three numeric version components. Missing components are zero. */
    public static int[] parseVersion(String value) {
        Matcher matcher = VERSION.matcher(value == null ? "" : value);
        if (!matcher.find()) {
            return new int[] {0, 0, 0};
        }
        return new int[] {
                Integer.parseInt(matcher.group(1)),
                matcher.group(2) == null ? 0 : Integer.parseInt(matcher.group(2)),
                matcher.group(3) == null ? 0 : Integer.parseInt(matcher.group(3))
        };
    }

    /** Resolve the Python executable using overrides and the managed runtime directory. */
    public String resolvePythonExecutable() {
        String override = environment.get("JIUWENSWARM_PYTHON");
        if (override != null && !override.isBlank()) {
            return override;
        }
        Path managed = runtimeDirectory().resolve("python").resolve("bin").resolve("python");
        return Files.isExecutable(managed) ? managed.toString() : "python3";
    }

    /** Resolve the Node executable override or system command. */
    public String resolveNodeExecutable() {
        return environment.getOrDefault("JIUWENSWARM_NODE", "node");
    }

    private Path runtimeDirectory() {
        String explicit = environment.get("JIUWENSWARM_RUNTIME_DIR");
        if (explicit != null && !explicit.isBlank()) {
            return Path.of(explicit).toAbsolutePath().normalize();
        }
        String data = environment.get("JIUWENSWARM_JAVA_DATA_DIR");
        Path base = data == null || data.isBlank()
                ? Path.of(System.getProperty("user.home"), ".jiuwenswarm-java")
                : Path.of(data);
        return base.toAbsolutePath().normalize().resolve("runtime");
    }

    private RuntimeStatus probeCommand(String id, String executable, List<String> arguments,
            VersionPredicate predicate, String mismatchMessage) {
        List<String> command = new ArrayList<>();
        command.add(executable);
        command.addAll(arguments);
        CommandOutput output = run(command);
        if (!output.started()) {
            return new RuntimeStatus(id, Availability.UNAVAILABLE, executable, "", output.output());
        }
        String version = output.output().trim();
        if (output.exitCode() != 0) {
            return new RuntimeStatus(id, Availability.UNAVAILABLE, executable, version,
                    "Runtime probe exited with code " + output.exitCode());
        }
        boolean supported = predicate.test(version);
        return new RuntimeStatus(id, supported ? Availability.AVAILABLE : Availability.DEGRADED,
                executable, version, supported ? "Runtime is supported" : mismatchMessage);
    }

    private static CommandOutput run(List<String> command) {
        Process process;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
        } catch (IOException e) {
            return new CommandOutput(false, -1, e.getMessage());
        }
        try {
            if (!process.waitFor(PROBE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return new CommandOutput(true, -1, "Runtime probe timed out");
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return new CommandOutput(true, process.exitValue(), output);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            return new CommandOutput(true, -1, "Runtime probe interrupted");
        } catch (IOException e) {
            return new CommandOutput(true, -1, e.getMessage());
        }
    }

    public enum Availability {
        AVAILABLE,
        DEGRADED,
        UNAVAILABLE
    }

    public record RuntimeStatus(String id, Availability availability, String executable, String version,
            String message) {
    }

    private record CommandOutput(boolean started, int exitCode, String output) {
    }

    @FunctionalInterface
    private interface VersionPredicate {
        boolean test(String version);
    }
}
