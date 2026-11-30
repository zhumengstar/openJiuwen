package com.openjiuwen.swarm.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Early, stdlib-only diagnostics for frozen desktop startup failures.
 *
 * <p>Mirrors {@code jiuwenswarm/common/startup_diagnostics.py}.
 *
 * <p>This module stays importable before application business modules. The
 * Windows installer and a failed desktop startup both execute {@code --doctor}
 * via the installed executable, so a broken native extension can be reported
 * without entering the normal application import chain.
 *
 * <p>In Java, "native import checks" translate to {@code Class.forName} probes
 * for JNI/native-backed libraries. The doctor supervisor + worker subprocess
 * pattern translates to a {@code ProcessBuilder} spawned child JVM.
 */
public final class StartupDiagnostics {

    private static final Logger log = LoggerFactory.getLogger(StartupDiagnostics.class);
    private static final ObjectMapper mapper = new ObjectMapper();

    // ────────────────────────── Constants ──────────────────────────

    public static final String DOCTOR_FLAG = "--doctor";
    public static final String DOCTOR_WORKER_FLAG = "--doctor-worker";
    public static final String DOCTOR_OUTPUT_FLAG = "--doctor-output";
    public static final String DOCTOR_SUMMARY_OUTPUT_FLAG = "--doctor-summary-output";
    public static final double DOCTOR_TIMEOUT_SECONDS = 45.0;
    public static final int DOCTOR_EXIT_OK = 0;
    public static final int DOCTOR_EXIT_ENVIRONMENT_ERROR = 10;
    public static final int DOCTOR_EXIT_INTERNAL_ERROR = 11;

    public static final String STARTUP_DIAGNOSTICS_DIR_ENV = "JIUWENSWARM_STARTUP_DIAGNOSTICS_DIR";
    public static final int SCHEMA_VERSION = 1;

    // Native import checks: (class name, display name)
    private static final List<String[]> NATIVE_IMPORT_CHECKS = List.of(
            new String[]{"com.sun.jna.Native", "JNA Native 扩展"},
            new String[]{"org.bytedeco.javacpp.Loader", "JavaCPP Native 扩展"},
            new String[]{"net.java.dev.jna.platform.win32.Kernel32", "JNA Platform Native 扩展"},
            new String[]{"org.graalvm.nativeimage.IsolatedThread", "GraalVM Native Image"},
            new String[]{"io.netty.channel.epoll.Epoll", "Netty Native epoll 扩展"},
            new String[]{"io.netty.channel.unix.DomainSocketChannel", "Netty Unix Domain Socket"},
            new String[]{"org.sqlite.JDBC", "SQLite JDBC Native 扩展"},
            new String[]{"org.xerial.snappy.SnappyNative", "Snappy Native 扩展"}
    );

    // Known system-level prerequisites for native extensions
    private static final Map<String, List<String>> NATIVE_SYSTEM_DEPENDENCIES = Map.of(
            "org.sqlite.JDBC", List.of("dbghelp.dll"),
            "org.xerial.snappy.SnappyNative", List.of("dbghelp.dll")
    );

    private static final List<String> NATIVE_FAILURE_MARKERS = List.of(
            "dll load failed",
            ".dll",
            "native extension",
            "cannot open shared object file",
            "failed to load shared library",
            "mach-o",
            "UnsatisfiedLinkError"
    );

    private StartupDiagnostics() {
    }

    // ────────────────────────── Utility ──────────────────────────

    private static String utcNow() {
        return Instant.now().toString();
    }

    private static Path dataDir() {
        String configured = System.getenv("JIUWENSWARM_JAVA_DATA_DIR");
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured);
        }
        return Path.of(System.getProperty("user.home"), ".jiuwenswarm-java");
    }

    /**
     * Return the persistent diagnostic path used outside installer overrides.
     */
    public static Path defaultDoctorOutputPath() {
        return dataDir().resolve("agent").resolve(".logs").resolve("startup-doctor.json");
    }

    private static Map<String, String> checkResult(String name, String displayName,
                                                     String kind, String status, String message) {
        Map<String, String> result = new LinkedHashMap<>();
        result.put("name", name);
        result.put("display_name", displayName);
        result.put("kind", kind);
        result.put("status", status);
        result.put("message", message == null ? "" : message);
        return result;
    }

    // ────────────────────────── Data dir check ──────────────────────────

    private static Map<String, String> checkDataDirectory(Path dataDir) {
        Path probePath = null;
        try {
            Files.createDirectories(dataDir);
            probePath = Files.createTempFile(dataDir, ".doctor-write-", ".tmp");
            return checkResult("data_directory", "用户数据目录", "filesystem", "ok", dataDir.toString());
        } catch (IOException e) {
            return checkResult("data_directory", "用户数据目录", "filesystem", "failed",
                    e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            if (probePath != null) {
                try {
                    Files.deleteIfExists(probePath);
                } catch (IOException e) {
                    // ignore
                }
            }
        }
    }

    // ────────────────────────── Doctor runner ──────────────────────────

    /**
     * Run environment checks without importing application business modules.
     *
     * @param importModule a function that loads a class by name (defaults to {@code Class.forName})
     * @param platformName the platform identifier (e.g. {@code "win32"}, {@code "linux"})
     * @return the doctor result map
     */
    public static Map<String, Object> runDoctor(
            Function<String, Object> importModule,
            String platformName
    ) {
        String currentPlatform = platformName != null ? platformName : currentPlatformName();
        List<Map<String, String>> checks = new ArrayList<>();
        checks.add(checkDataDirectory(dataDir()));

        if ("win32".equals(currentPlatform)) {
            checks.add(checkDbgHelp());
        }

        Function<String, Object> loader = importModule != null ? importModule : StartupDiagnostics::defaultImportModule;

        for (String[] check : NATIVE_IMPORT_CHECKS) {
            String moduleName = check[0];
            String displayName = check[1];
            try {
                loader.apply(moduleName);
                checks.add(checkResult(moduleName, displayName, "native_import", "ok", ""));
            } catch (Throwable e) {
                checks.add(checkResult(moduleName, displayName, "native_import", "failed",
                        e.getClass().getSimpleName() + ": " + e.getMessage()));
            }
        }

        List<Map<String, String>> failedChecks = checks.stream()
                .filter(c -> "failed".equals(c.get("status")))
                .toList();

        String status = failedChecks.isEmpty() ? "ok" : "environment_error";

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("schema_version", SCHEMA_VERSION);
        result.put("type", "doctor_result");
        result.put("status", status);
        result.put("timestamp_utc", utcNow());
        result.put("platform", currentPlatform);
        result.put("platform_version", System.getProperty("os.version"));
        result.put("python_version", "java " + System.getProperty("java.version"));
        result.put("frozen", false);
        result.put("executable", ProcessHandle.current().info().command().orElse(""));
        result.put("data_dir", dataDir().toString());
        result.put("checks", checks);
        return result;
    }

    /**
     * Run doctor with defaults.
     */
    public static Map<String, Object> runDoctor() {
        return runDoctor(null, null);
    }

    private static Map<String, String> checkDbgHelp() {
        try {
            // On Windows, check if dbghelp.dll is loadable via System.loadLibrary
            // or JNA. Best-effort: check if the file exists in system directories.
            String systemRoot = System.getenv("SystemRoot");
            if (systemRoot == null) systemRoot = "C:\\Windows";
            Path dbgHelp = Path.of(systemRoot, "System32", "dbghelp.dll");
            if (Files.exists(dbgHelp)) {
                return checkResult("dbghelp.dll", "Windows 系统库 dbghelp.dll",
                        "system_library", "ok", "LoadLibrary succeeded");
            }
            return checkResult("dbghelp.dll", "Windows 系统库 dbghelp.dll",
                    "system_library", "failed", "dbghelp.dll not found");
        } catch (Exception e) {
            return checkResult("dbghelp.dll", "Windows 系统库 dbghelp.dll",
                    "system_library", "failed",
                    e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private static Object defaultImportModule(String className) {
        try {
            return Class.forName(className);
        } catch (ClassNotFoundException e) {
            throw new RuntimeException(e);
        }
    }

    private static String currentPlatformName() {
        String osName = System.getProperty("os.name", "").toLowerCase();
        if (osName.contains("win")) return "win32";
        if (osName.contains("mac")) return "darwin";
        if (osName.contains("linux")) return "linux";
        return osName;
    }

    // ────────────────────────── Summary ──────────────────────────

    /**
     * Build a user-facing summary that is safe for the installer and UI.
     */
    public static String summarizeDoctorResult(Map<String, Object> result) {
        if ("ok".equals(result.get("status"))) {
            return BuildConfig.DISPLAY_NAME + " 安装后环境自检通过。";
        }
        @SuppressWarnings("unchecked")
        List<Map<String, String>> checks = (List<Map<String, String>>) result.get("checks");
        List<Map<String, String>> failedChecks = checks == null ? List.of() :
                checks.stream().filter(c -> "failed".equals(c.get("status"))).toList();

        List<String> lines = new ArrayList<>();
        lines.add(BuildConfig.DISPLAY_NAME + " 环境自检未通过，以下组件在当前系统中无法使用：");
        for (Map<String, String> check : failedChecks) {
            String displayName = check.getOrDefault("display_name", check.getOrDefault("name", "未知组件"));
            String message = check.getOrDefault("message", "加载失败");
            lines.add("- " + displayName + ": " + message);
        }
        lines.add("应用已完成安装，但不会自动启动。请修复系统环境后重新运行自检。");
        return String.join("\n", lines);
    }

    // ────────────────────────── Atomic write ──────────────────────────

    private static void atomicWriteText(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        Path tempPath = Files.createTempFile(path.getParent(), "." + path.getFileName() + ".", ".tmp");
        try {
            Files.writeString(tempPath, content, StandardCharsets.UTF_8,
                    StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(tempPath, path,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                // Fallback to non-atomic move on platforms that don't support it
                Files.move(tempPath, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            try {
                Files.deleteIfExists(tempPath);
            } catch (IOException e) {
                // ignore
            }
        }
    }

    // ────────────────────────── Doctor result persistence ──────────────────────────

    /**
     * Write the doctor result to a JSON file.
     */
    public static void writeDoctorResult(Path path, Map<String, Object> result) throws IOException {
        atomicWriteText(path, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(result) + "\n");
    }

    /**
     * Load a doctor result from a JSON file.
     *
     * @param path the file path
     * @return the parsed result, or {@code null} when invalid or missing
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> loadDoctorResult(Path path) {
        try {
            String content = Files.readString(path, StandardCharsets.UTF_8);
            Map<String, Object> payload = mapper.readValue(content, Map.class);
            if (!(payload instanceof Map) || !"doctor_result".equals(payload.get("type"))) {
                return null;
            }
            return payload;
        } catch (Exception e) {
            return null;
        }
    }

    // ────────────────────────── Startup failure ──────────────────────────

    private static String processRole(List<String> argv) {
        Map<String, String> roleFlags = Map.of(
                "--desktop-run-app", "app",
                "--desktop-run-web", "web",
                "--desktop-run-agent", "agent",
                "--desktop-run-gateway", "gateway",
                "--desktop-install-update", "update-helper"
        );
        for (Map.Entry<String, String> entry : roleFlags.entrySet()) {
            if (argv.contains(entry.getKey())) {
                return entry.getValue();
            }
        }
        return "unknown";
    }

    /**
     * Atomically record an exception for the current desktop startup session.
     *
     * @param exc            the exception to record
     * @param argv           the process arguments
     * @param diagnosticsDir the diagnostics directory (may be {@code null})
     * @return the path to the written failure record, or {@code null} when no diagnostics dir is configured
     */
    public static Path writeStartupFailure(Throwable exc, List<String> argv, Path diagnosticsDir) {
        if (diagnosticsDir == null) {
            String configured = System.getenv(STARTUP_DIAGNOSTICS_DIR_ENV);
            if (configured == null || configured.isBlank()) {
                return null;
            }
            diagnosticsDir = Path.of(configured);
        }

        Map<String, Object> record = new LinkedHashMap<>();
        record.put("schema_version", SCHEMA_VERSION);
        record.put("type", "startup_failure");
        record.put("timestamp_utc", utcNow());
        record.put("pid", ProcessHandle.current().pid());
        record.put("process_role", processRole(argv));
        record.put("argv", argv);
        record.put("error_type", exc.getClass().getSimpleName());
        record.put("message", exc.getMessage() == null ? "" : exc.getMessage());
        record.put("traceback", stackTraceToString(exc));

        Path outputPath = diagnosticsDir.resolve(
                "failure-" + ProcessHandle.current().pid() + "-" + UUID.randomUUID().toString().replace("-", "") + ".json");
        try {
            atomicWriteText(outputPath, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(record) + "\n");
            return outputPath;
        } catch (IOException e) {
            log.error("[startup_diagnostics] Failed to write startup failure record", e);
            return null;
        }
    }

    /**
     * Load only records belonging to the explicitly provided startup session.
     */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> loadStartupFailures(Path diagnosticsDir) {
        List<Map<String, Object>> records = new ArrayList<>();
        try (var stream = Files.list(diagnosticsDir)) {
            List<Path> paths = stream
                    .filter(p -> p.getFileName().toString().startsWith("failure-"))
                    .filter(p -> p.getFileName().toString().endsWith(".json"))
                    .toList();
            for (Path path : paths) {
                try {
                    String content = Files.readString(path, StandardCharsets.UTF_8);
                    Map<String, Object> payload = mapper.readValue(content, Map.class);
                    if (payload instanceof Map && "startup_failure".equals(payload.get("type"))) {
                        payload.put("diagnostic_path", path.toString());
                        records.add(payload);
                    }
                } catch (Exception e) {
                    // skip unreadable files
                }
            }
        } catch (IOException e) {
            return records;
        }
        records.sort(Comparator.comparing(item -> String.valueOf(item.getOrDefault("timestamp_utc", ""))));
        return records;
    }

    // ────────────────────────── Failure analysis ──────────────────────────

    /**
     * Return whether a child failure justifies running native diagnostics.
     */
    public static boolean isNativeStartupFailure(Map<String, Object> record) {
        if (record == null) {
            return false;
        }
        String errorType = String.valueOf(record.getOrDefault("error_type", ""));
        if ("NoClassDefFoundError".equals(errorType) || "UnsatisfiedLinkError".equals(errorType)
                || "ClassNotFoundException".equals(errorType)) {
            return true;
        }
        String details = (String.valueOf(record.getOrDefault("message", ""))
                + "\n" + String.valueOf(record.getOrDefault("traceback", ""))).toLowerCase();
        return NATIVE_FAILURE_MARKERS.stream().anyMatch(details::contains);
    }

    private static boolean nameAppearsInFailure(String name, String leafName, String failureText) {
        if (failureText.contains(name)) {
            return true;
        }
        return leafName.length() >= 4 && failureText.contains(leafName);
    }

    /**
     * Prefer an actionable import/native error over a wrapper SystemExit.
     */
    public static Map<String, Object> selectStartupFailure(List<Map<String, Object>> records) {
        if (records == null || records.isEmpty()) {
            return null;
        }
        Map<String, Object> best = null;
        int bestScore = -1;
        for (Map<String, Object> record : records) {
            String errorType = String.valueOf(record.getOrDefault("error_type", ""));
            int actionable = isNativeStartupFailure(record) ? 1 : 0;
            int nonWrapper = !"SystemExit".equals(errorType) ? 1 : 0;
            int score = actionable * 10 + nonWrapper;
            if (score > bestScore) {
                bestScore = score;
                best = record;
            }
        }
        return best;
    }

    /**
     * Select one doctor finding only when it can explain the startup blocker.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, String> selectBlockingDoctorCheck(
            Map<String, Object> doctorResult,
            Map<String, Object> startupFailure
    ) {
        if (doctorResult == null || !"environment_error".equals(doctorResult.get("status"))) {
            return null;
        }
        Object checksObj = doctorResult.get("checks");
        if (!(checksObj instanceof List<?> checksList)) {
            return null;
        }
        List<Map<String, String>> failedChecks = new ArrayList<>();
        for (Object item : checksList) {
            if (item instanceof Map<?, ?> map && "failed".equals(map.get("status"))) {
                failedChecks.add((Map<String, String>) map);
            }
        }
        if (failedChecks.isEmpty()) {
            return null;
        }
        if (startupFailure != null && !isNativeStartupFailure(startupFailure)) {
            return null;
        }

        String failureText = "";
        if (startupFailure != null) {
            failureText = (String.valueOf(startupFailure.getOrDefault("message", ""))
                    + "\n" + String.valueOf(startupFailure.getOrDefault("traceback", ""))).toLowerCase();
        }

        List<Map<String, String>> matchedNativeChecks = new ArrayList<>();
        for (Map<String, String> check : failedChecks) {
            if (!"native_import".equals(check.get("kind"))) {
                continue;
            }
            String name = check.getOrDefault("name", "").toLowerCase();
            String leafName = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1) : name;
            if (!failureText.isEmpty() && nameAppearsInFailure(name, leafName, failureText)) {
                matchedNativeChecks.add(check);
            }
        }

        // When both an extension and its known system prerequisite fail, report
        // the prerequisite as the single root blocker.
        List<Map<String, String>> dependencyCandidates = matchedNativeChecks;
        if (startupFailure == null) {
            dependencyCandidates = failedChecks.stream()
                    .filter(c -> "native_import".equals(c.get("kind")))
                    .toList();
        }
        Map<String, Map<String, String>> failedByName = new LinkedHashMap<>();
        for (Map<String, String> check : failedChecks) {
            failedByName.put(check.getOrDefault("name", "").toLowerCase(), check);
        }
        for (Map<String, String> nativeCheck : dependencyCandidates) {
            String nativeName = nativeCheck.getOrDefault("name", "").toLowerCase();
            List<String> deps = NATIVE_SYSTEM_DEPENDENCIES.get(nativeName);
            if (deps != null) {
                for (String dep : deps) {
                    String depLower = dep.toLowerCase();
                    if (failedByName.containsKey(depLower)) {
                        return failedByName.get(depLower);
                    }
                }
            }
        }

        if (!matchedNativeChecks.isEmpty()) {
            return matchedNativeChecks.get(0);
        }
        if (startupFailure == null && failedChecks.size() == 1) {
            return failedChecks.get(0);
        }
        return null;
    }

    // ────────────────────────── Doctor main ──────────────────────────

    /**
     * Run the actual checks in the isolated doctor worker process.
     *
     * @param args the command-line arguments (parsed for --doctor-output, --doctor-summary-output)
     * @return the exit code
     */
    public static int doctorMain(String[] args) {
        String outputPathArg = getArgValue(args, DOCTOR_OUTPUT_FLAG);
        String summaryOutputArg = getArgValue(args, DOCTOR_SUMMARY_OUTPUT_FLAG);

        try {
            Map<String, Object> result = runDoctor();
            String summary = summarizeDoctorResult(result);
            Path outputPath = (outputPathArg != null && !outputPathArg.isEmpty())
                    ? Path.of(outputPathArg)
                    : defaultDoctorOutputPath();
            writeDoctorResult(outputPath, result);
            if (summaryOutputArg != null && !summaryOutputArg.isEmpty()) {
                atomicWriteText(Path.of(summaryOutputArg), summary + "\n");
            }
            System.out.println(summary);
            return "ok".equals(result.get("status")) ? DOCTOR_EXIT_OK : DOCTOR_EXIT_ENVIRONMENT_ERROR;
        } catch (Exception e) {
            String message = BuildConfig.DISPLAY_NAME + " 自检程序执行失败: " + e.getClass().getSimpleName() + ": " + e.getMessage();
            if (summaryOutputArg != null && !summaryOutputArg.isEmpty()) {
                try {
                    atomicWriteText(Path.of(summaryOutputArg), message + "\n");
                } catch (IOException ex) {
                    // ignore
                }
            }
            System.out.println(message);
            return DOCTOR_EXIT_INTERNAL_ERROR;
        }
    }

    /**
     * Run doctor checks with a hard timeout so an installer cannot hang.
     *
     * <p>Spawns a child JVM with {@code --doctor-worker} to run the actual checks,
     * with a hard timeout so a stuck native extension cannot hang the installer.
     *
     * @param args the command-line arguments
     * @return the exit code
     */
    public static int doctorSupervisorMain(String[] args) {
        String outputPathArg = getArgValue(args, DOCTOR_OUTPUT_FLAG);
        String summaryOutputArg = getArgValue(args, DOCTOR_SUMMARY_OUTPUT_FLAG);

        Path outputPath = (outputPathArg != null && !outputPathArg.isEmpty())
                ? Path.of(outputPathArg)
                : defaultDoctorOutputPath();
        Path summaryOutputPath = (summaryOutputArg != null && !summaryOutputArg.isEmpty())
                ? Path.of(summaryOutputArg)
                : null;

        // Build child process command
        String javaHome = System.getProperty("java.home");
        String javaBin = javaHome + java.io.File.separator + "bin" + java.io.File.separator + "java";
        List<String> command = new ArrayList<>();
        command.add(javaBin);
        // Pass classpath
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(StartupDiagnostics.class.getName());
        command.add(DOCTOR_WORKER_FLAG);
        command.add(DOCTOR_OUTPUT_FLAG);
        command.add(outputPath.toString());
        if (summaryOutputPath != null) {
            command.add(DOCTOR_SUMMARY_OUTPUT_FLAG);
            command.add(summaryOutputPath.toString());
        }

        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectInput(ProcessBuilder.Redirect.DISCARD);
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process process = pb.start();
            if (!process.waitFor((long) DOCTOR_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                String message = BuildConfig.DISPLAY_NAME + " 环境自检超过 " + (int) DOCTOR_TIMEOUT_SECONDS
                        + " 秒，可能有 Native 扩展加载卡住。";
                writeSupervisorFailure(summaryOutputPath, message);
                return DOCTOR_EXIT_INTERNAL_ERROR;
            }
            int exitCode = process.exitValue();
            Map<String, Object> result = loadDoctorResult(outputPath);
            if (exitCode != DOCTOR_EXIT_OK && exitCode != DOCTOR_EXIT_ENVIRONMENT_ERROR || result == null) {
                String message = BuildConfig.DISPLAY_NAME + " 自检程序执行失败，退出码：" + exitCode;
                writeSupervisorFailure(summaryOutputPath, message);
                return DOCTOR_EXIT_INTERNAL_ERROR;
            }
            System.out.println(summarizeDoctorResult(result));
            return exitCode;
        } catch (IOException e) {
            String message = BuildConfig.DISPLAY_NAME + " 自检程序无法启动: " + e.getClass().getSimpleName() + ": " + e.getMessage();
            writeSupervisorFailure(summaryOutputPath, message);
            return DOCTOR_EXIT_INTERNAL_ERROR;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            String message = BuildConfig.DISPLAY_NAME + " 自检程序被中断";
            writeSupervisorFailure(summaryOutputPath, message);
            return DOCTOR_EXIT_INTERNAL_ERROR;
        }
    }

    private static void writeSupervisorFailure(Path summaryOutputPath, String message) {
        if (summaryOutputPath != null) {
            try {
                atomicWriteText(summaryOutputPath, message + "\n");
            } catch (IOException e) {
                // ignore
            }
        }
        System.out.println(message);
    }

    // ────────────────────────── Helpers ──────────────────────────

    private static String getArgValue(String[] args, String flag) {
        for (int i = 0; i < args.length - 1; i++) {
            if (flag.equals(args[i])) {
                return args[i + 1];
            }
        }
        return null;
    }

    private static String stackTraceToString(Throwable t) {
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }

    /**
     * Entry point for doctor worker/supervisor execution.
     */
    public static void main(String[] args) {
        boolean isWorker = false;
        for (String arg : args) {
            if (DOCTOR_WORKER_FLAG.equals(arg)) {
                isWorker = true;
                break;
            }
        }
        int exitCode = isWorker ? doctorMain(args) : doctorSupervisorMain(args);
        System.exit(exitCode);
    }

    /**
     * Build the argument parser for the doctor CLI. In Java, argument parsing
     * is done manually (no argparse); this method returns the list of accepted
     * flags. Mirrors Python {@code _doctor_parser}.
     *
     * @return list of accepted doctor CLI flags
     */
    public static List<String> doctorParser() {
        return List.of(DOCTOR_FLAG, DOCTOR_WORKER_FLAG, DOCTOR_OUTPUT_FLAG, DOCTOR_SUMMARY_OUTPUT_FLAG);
    }

    /**
     * Build the command list to launch the doctor worker subprocess. Mirrors
     * Python {@code _doctor_worker_command}.
     *
     * @param outputPath         the output path for the doctor report
     * @param summaryOutputPath  optional summary output path (may be {@code null})
     * @return the command list for the worker subprocess
     */
    public static List<String> doctorWorkerCommand(Path outputPath, Path summaryOutputPath) {
        List<String> workerArgs = new ArrayList<>();
        workerArgs.add(DOCTOR_WORKER_FLAG);
        workerArgs.add(DOCTOR_OUTPUT_FLAG);
        workerArgs.add(outputPath.toString());
        if (summaryOutputPath != null) {
            workerArgs.add(DOCTOR_SUMMARY_OUTPUT_FLAG);
            workerArgs.add(summaryOutputPath.toString());
        }
        String javaHome = System.getProperty("java.home");
        String javaBin = javaHome + java.io.File.separator + "bin" + java.io.File.separator + "java";
        List<String> command = new ArrayList<>();
        command.add(javaBin);
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(StartupDiagnostics.class.getName());
        command.addAll(workerArgs);
        return command;
    }

    /**
     * Emit a message to stdout. Mirrors Python {@code _emit_console}, which
     * uses a temporary logging.StreamHandler. In Java, we simply print to
     * stdout (the Logback console appender handles structured logging).
     *
     * @param message the message to emit
     */
    public static void emitConsole(String message) {
        System.out.println(message);
    }
}
