package com.openjiuwen.swarm.common;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Live thread-state dump for diagnosing stalls and deadlocks.
 *
 * <p>Mirrors {@code jiuwenswarm/common/debug_dump.py}.
 *
 * <p>In Python, this module dumps asyncio tasks and coroutine stacks via
 * {@code gc.get_objects()} and {@code signal.SIGUSR1}. In Java, there is no
 * asyncio equivalent — threads carry their own stacks, so we use
 * {@link ThreadMXBean#dumpAllThreads} and {@link Thread#getAllStackTraces} to
 * capture every thread's stack. The dump is written to
 * {@code <logs_dir>/async_dump/} for parity with the Python output path.
 *
 * <p>SIGUSR1 does not exist on Windows, so {@link #installDumpHandler} is a
 * no-op there; {@link #dumpState} remains directly callable on all platforms.
 */
public final class DebugDump {

    private static final Logger log = LoggerFactory.getLogger(DebugDump.class);
    private static final ThreadMXBean threadMx = ManagementFactory.getThreadMXBean();
    private static final DateTimeFormatter TIMESTAMP_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss_SSS").withZone(ZoneId.systemDefault());

    private DebugDump() {
    }

    // ────────────────────────── Thread stacks ──────────────────────────

    /**
     * Write all thread stacks to the output writer.
     */
    private static void writeThreadStacks(PrintWriter out) {
        out.println("\n########## THREAD STACKS ##########\n");
        // Build thread id → name map
        Map<Thread, StackTraceElement[]> allStacks = Thread.getAllStackTraces();
        for (Map.Entry<Thread, StackTraceElement[]> entry : allStacks.entrySet()) {
            Thread t = entry.getKey();
            out.println("\n--- Thread " + t.threadId() + " (" + t.getName() + ") ---");
            for (StackTraceElement frame : entry.getValue()) {
                out.println("  at " + frame);
            }
        }
    }

    /**
     * Write thread info using ThreadMXBean for more detail (locked monitors, deadlock detection).
     */
    private static void writeDetailedThreadInfo(PrintWriter out) {
        out.println("\n########## DETAILED THREAD INFO ##########\n");
        long[] deadlockedIds = threadMx.findDeadlockedThreads();
        if (deadlockedIds != null && deadlockedIds.length > 0) {
            out.println("DEADLOCKED THREADS DETECTED: " + deadlockedIds.length);
            ThreadInfo[] deadlocked = threadMx.getThreadInfo(deadlockedIds, true, true);
            for (ThreadInfo ti : deadlocked) {
                if (ti != null) {
                    out.println(formatThreadInfo(ti));
                }
            }
        } else {
            out.println("No deadlocked threads detected.");
        }

        long[] allIds = threadMx.getAllThreadIds();
        ThreadInfo[] allInfo = threadMx.getThreadInfo(allIds, Integer.MAX_VALUE);
        out.println("\nAll threads (" + allIds.length + "):");
        for (ThreadInfo ti : allInfo) {
            if (ti != null) {
                out.println("  [" + ti.getThreadState() + "] " + ti.getThreadId() + " " + ti.getThreadName());
            }
        }
    }

    private static String formatThreadInfo(ThreadInfo ti) {
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        pw.println("Thread " + ti.getThreadId() + " (" + ti.getThreadName() + ")");
        pw.println("  State: " + ti.getThreadState());
        pw.println("  Lock: " + ti.getLockName() + " owned by " + ti.getLockOwnerId() + " (" + ti.getLockOwnerName() + ")");
        if (ti.getLockedMonitors() != null) {
            for (java.lang.management.MonitorInfo mi : ti.getLockedMonitors()) {
                pw.println("  Locked monitor: " + mi.getIdentityHashCode() + " at " + mi.getLockedStackFrame());
            }
        }
        if (ti.getLockedSynchronizers() != null) {
            for (java.lang.management.LockInfo li : ti.getLockedSynchronizers()) {
                pw.println("  Locked synchronizer: " + li.getIdentityHashCode() + " " + li.getClassName());
            }
        }
        StackTraceElement[] stack = ti.getStackTrace();
        if (stack != null) {
            for (StackTraceElement frame : stack) {
                pw.println("  at " + frame);
            }
        }
        return sw.toString();
    }

    // ────────────────────────── Public API ──────────────────────────

    /**
     * Write a full thread snapshot to the dump directory.
     *
     * <p>Safe to call from any thread: it only reads VM state and never raises.
     *
     * @param serviceName short service identifier used in the dump file name
     * @return the path of the written dump file, or {@code null} if the dump failed
     */
    public static Path dumpState(String serviceName) {
        try {
            Path dumpDir = Paths.getLogsDir().resolve("async_dump");
            Files.createDirectories(dumpDir);
            String timestamp = TIMESTAMP_FMT.format(Instant.now());
            long pid = ProcessHandle.current().pid();
            Path dumpPath = dumpDir.resolve(serviceName + "_" + pid + "_" + timestamp + ".txt");
            try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(dumpPath, StandardCharsets.UTF_8))) {
                out.println("===== THREAD STATE DUMP service=" + serviceName + " pid=" + pid + " time=" + timestamp + " =====");
                out.println("argv: " + String.join(" ", ManagementFactory.getRuntimeMXBean().getInputArguments()));
                writeThreadStacks(out);
                writeDetailedThreadInfo(out);
                out.println("\n===== END OF DUMP =====\n");
            }
            log.info("[debug_dump] thread state dumped to {}", dumpPath);
            return dumpPath;
        } catch (Exception e) {
            log.error("[debug_dump] thread state dump failed", e);
            return null;
        }
    }

    /**
     * Register a signal handler that snapshots live thread state to a file.
     *
     * <p>Must be called from the main thread. On platforms without SIGUSR1
     * (Windows) this is a no-op.
     *
     * @param serviceName short service identifier used in dump file names
     */
    public static void installDumpHandler(String serviceName) {
        // SIGUSR1 does not exist on Windows; Java has no portable signal handler API.
        // On Unix, sun.misc.Signal could be used, but it's internal API.
        // Instead, provide a management interface (JMX) or rely on external
        // tools like jcmd/JFR for production diagnostics.
        String osName = System.getProperty("os.name", "").toLowerCase();
        if (osName.contains("win")) {
            log.debug("[debug_dump] SIGUSR1 unavailable on Windows; async dump handler not installed");
            return;
        }
        // On Unix, register a shutdown hook that can be triggered externally
        // via kill -USR1 <pid> using sun.misc.Signal (best-effort, non-portable).
        try {
            Class<?> signalClass = Class.forName("sun.misc.Signal");
            Class<?> handlerClass = Class.forName("sun.misc.SignalHandler");
            java.lang.reflect.Method handle = signalClass.getMethod("handle", signalClass, handlerClass);

            // Create a Signal for "USR1"
            Class<?> signalTypeEnum = Class.forName("sun.misc.Signal");
            java.lang.reflect.Constructor<?> signalCtor = signalTypeEnum.getConstructor(String.class);
            Object usr1Signal = signalCtor.newInstance("USR1");

            // Create a proxy handler
            Object handler = java.lang.reflect.Proxy.newProxyInstance(
                    DebugDump.class.getClassLoader(),
                    new Class<?>[]{handlerClass},
                    (proxy, method, args) -> {
                        if ("handle".equals(method.getName())) {
                            dumpState(serviceName);
                        }
                        return null;
                    });

            handle.invoke(null, usr1Signal, handler);
            log.info("[debug_dump] async dump handler installed for {}: kill -USR1 {}",
                    serviceName, pid());
        } catch (ClassNotFoundException e) {
            log.debug("[debug_dump] sun.misc.Signal not available; dump handler not installed");
        } catch (Exception e) {
            log.warn("[debug_dump] Failed to install SIGUSR1 handler: {}", e.getMessage());
        }
    }

    private static long pid() {
        return ProcessHandle.current().pid();
    }

    /**
     * Alias for {@link #dumpState(String)} mirroring Python's
     * {@code dump_async_state}.
     *
     * @param serviceName short service identifier used in the dump file name
     * @return the path of the written dump file, or {@code null} if the dump failed
     */
    public static Path dumpAsyncState(String serviceName) {
        return dumpState(serviceName);
    }

    /**
     * Alias for {@link #installDumpHandler(String)} mirroring Python's
     * {@code install_async_dump_handler}.
     *
     * @param serviceName short service identifier used in dump file names
     */
    public static void installAsyncDumpHandler(String serviceName) {
        installDumpHandler(serviceName);
    }
}
