package com.openjiuwen.swarm.plugin.cordis.core;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * TS {@code class Logger} — the per-name logger returned by
 * {@code ctx.logger(name)}. Holds {@code name}/{@code level}/{@code meta}
 * and four typed methods ({@code error/info/warn/debug}). Each call formats
 * and dispatches to all registered {@link Exporter}s.
 *
 * <p>TS uses {@code WeakRef<Fiber>}; Java uses {@link WeakReference}.
 *
 * <p>SKILL §5.2 — preserve the 16/256-color tables and {@code %s %d %o}
 * format-string behavior (asserted by {@code logger.spec.ts}).
 */
public final class Logger {

    // ── static color tables ─────────────────────────────────────────────
    public static final int[] C16 = {6, 2, 3, 4, 5, 1};
    public static final int[] C256 = {
            20, 21, 26, 27, 32, 33, 38, 39, 40, 41, 42, 43, 44, 45, 56, 57, 62,
            63, 68, 69, 74, 75, 76, 77, 78, 79, 80, 81, 92, 93, 98, 99, 112, 113,
            129, 134, 135, 148, 149, 160, 161, 162, 163, 164, 165, 166, 167, 168,
            169, 170, 171, 172, 173, 178, 179, 184, 185, 196, 197, 198, 199, 200,
            201, 202, 203, 204, 205, 206, 207, 208, 209, 214, 215, 220, 221,
    };

    /**
     * TS {@code defaultFormatters}.
     */
    public static final Map<String, Formatter> DEFAULT_FORMATTERS = new java.util.HashMap<>();

    static {
        DEFAULT_FORMATTERS.put("s", (v, e, m) -> String.valueOf(v));
        DEFAULT_FORMATTERS.put("d", (v, e, m) -> String.valueOf((long) Math.rint(toNumber(v))));
        DEFAULT_FORMATTERS.put("i", (v, e, m) -> String.valueOf((long) Math.rint(toNumber(v))));
        DEFAULT_FORMATTERS.put("f", (v, e, m) -> String.valueOf(toNumber(v)));
        DEFAULT_FORMATTERS.put("o", (v, e, m) -> com.openjiuwen.swarm.plugin.cordis.utils.Jsons.stringify(v));
        DEFAULT_FORMATTERS.put("O", (v, e, m) -> com.openjiuwen.swarm.plugin.cordis.utils.Jsons.stringify(v));
        DEFAULT_FORMATTERS.put("c", (v, e, m) -> "");
        DEFAULT_FORMATTERS.put("C", (v, e, m) ->
                color(e, code(m.name(), e.colors()), v, ""));
    }

    // ── instance state ──────────────────────────────────────────────────
    public final String name;
    public final Integer level;
    public final Map<String, Object> meta;
    private final LoggerService service;
    public Logger(String name, Integer level, Map<String, Object> meta, LoggerService service) {
        this.name = name;
        this.level = level;
        this.meta = meta;
        this.service = service;
    }

    public static String color(Exporter exporter, int code, Object value, String decoration) {
        Object colors = exporter.colors();
        int c = colors instanceof Boolean b ? (b ? 3 : 0) : (colors instanceof Integer i ? i : 0);
        if (c == 0) return String.valueOf(value);
        String codeStr = code < 8 ? String.valueOf(code) : "8;5;" + code;
        String deco = c >= 2 ? decoration : "";
        return "\u001b[3" + codeStr + deco + "m" + value + "\u001b[0m";
    }

    public static int code(String name, Object level) {
        int hash = 0;
        for (int i = 0; i < name.length(); i++) {
            hash = ((hash << 3) - hash) + name.charAt(i) + 13;
            hash |= 0;
        }
        int[] colors = (level == null || (level instanceof Boolean b && !b)) ? new int[0]
                : (level instanceof Integer li && li >= 2 ? C256 : C16);
        return colors.length == 0 ? 0 : colors[Math.abs(hash) % colors.length];
    }

    public static String format(Exporter exporter, Message message) {
        List<Object> args = new ArrayList<>(java.util.Arrays.asList(message.args));
        if (!args.isEmpty() && args.get(0) instanceof Throwable err) {
            java.io.StringWriter sw = new java.io.StringWriter();
            err.printStackTrace(new java.io.PrintWriter(sw));
            String stack = sw.toString();
            args.set(0, !stack.isEmpty() ? stack : String.valueOf(err.getMessage()));
            args.add(0, "%s");
        } else if (args.isEmpty() || !(args.get(0) instanceof String)) {
            args.add(0, "%o");
        }
        String fmt = (String) args.remove(0);
        StringBuilder out = new StringBuilder();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("%([a-zA-Z%])").matcher(fmt);
        int last = 0;
        while (m.find()) {
            out.append(fmt, last, m.start());
            last = m.end();
            char ch = m.group(1).charAt(0);
            if (ch == '%') {
                out.append('%');
                continue;
            }
            Formatter f = (exporter.formatters() != null ? exporter.formatters().get(String.valueOf(ch)) : null);
            if (f == null) f = DEFAULT_FORMATTERS.get(String.valueOf(ch));
            if (f != null) {
                // TS calls args.shift() which returns undefined when empty;
                // formatters that ignore their argument (e.g. () => 'custom')
                // must still fire. Mirror that by passing null when args is empty.
                Object val = args.isEmpty() ? null : args.remove(0);
                Object formatted = f.format(val, exporter, message);
                out.append(formatted);
            } else {
                out.append(m.group());
            }
        }
        out.append(fmt, last, fmt.length());
        Formatter oFmt = (exporter.formatters() != null ? exporter.formatters().get("o") : null);
        if (oFmt == null) oFmt = DEFAULT_FORMATTERS.get("o");
        for (Object arg : args) {
            if (arg != null && arg instanceof java.util.Map) {
                arg = oFmt.format(arg, exporter, message);
            }
            out.append(' ').append(arg);
        }
        int maxLength = exporter.maxLength();
        if (maxLength <= 0) maxLength = 10240;
        String[] lines = out.toString().split("\\r?\\n", -1);
        StringBuilder finalOut = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) finalOut.append('\n');
            if (lines[i].length() > maxLength) {
                finalOut.append(lines[i], 0, maxLength).append("...");
            } else {
                finalOut.append(lines[i]);
            }
        }
        return finalOut.toString();
    }

    private static double toNumber(Object v) {
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String s) {
            try {
                return Double.parseDouble(s);
            } catch (NumberFormatException e) {
                return Double.NaN;
            }
        }
        return Double.NaN;
    }

    public void error(Object... args) {
        dispatch("error", LoggerLevel.ERROR.level, args);
    }

    public void info(Object... args) {
        dispatch("info", LoggerLevel.INFO.level, args);
    }

    public void warn(Object... args) {
        dispatch("warn", LoggerLevel.WARN.level, args);
    }

    public void debug(Object... args) {
        dispatch("debug", LoggerLevel.DEBUG.level, args);
    }

    // ── static formatting helpers ───────────────────────────────────────

    private void dispatch(String type, int level, Object[] args) {
        if (args.length == 1 && args[0] instanceof Throwable err) {
            Throwable cause = err.getCause();
            if (cause != null) {
                dispatch(type, level, new Object[]{cause});
                return;
            }
            if (err instanceof AggregateException ae) {
                for (Throwable m : ae.members()) {
                    dispatch(type, level, new Object[]{m});
                }
                return;
            }
        }
        int sn = service._snMessage.incrementAndGet();
        long ts = System.currentTimeMillis();
        for (Exporter exporter : service.exporters.values()) {
            Integer targetLevel = null;
            if (exporter.levels() != null) {
                targetLevel = exporter.levels().get(this.name);
                if (targetLevel == null) targetLevel = exporter.levels().get("default");
            }
            if (targetLevel == null) targetLevel = this.level != null ? this.level : LoggerLevel.INFO.level;
            if (targetLevel < level) continue;
            WeakReference<Fiber> fiberRef = meta != null ? (WeakReference<Fiber>) meta.get("fiber") : null;
            Message msg = new Message(sn, ts, name, type, level, args, fiberRef);
            exporter.export(msg);
        }
    }

    @FunctionalInterface
    public interface Formatter {
        Object format(Object value, Exporter exporter, Message message);
    }

    public interface Exporter {
        /**
         * 0=no color, 1=basic16, 2=256+bold, 3=256+bold+italic, false=off.
         */
        Object colors();

        void colors(Object c);

        int maxLength();

        void maxLength(int n);

        Map<String, Integer> levels();

        void levels(Map<String, Integer> l);

        Map<String, Formatter> formatters();

        void formatters(Map<String, Formatter> f);

        void export(Message message);
    }

    /**
     * TS {@code interface Message}.
     */
    public record Message(
            int sn, long ts, String name, String type, int level, Object[] args,
            WeakReference<Fiber> fiber) {
    }
}
