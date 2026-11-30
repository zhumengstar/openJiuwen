package com.openjiuwen.swarm.plugin.cordis.utils;

/**
 * cosmokit {@code hyphenate(name)} — camelCase → kebab-case.
 * {@code LoggerService} uses it for default logger names.
 */
public final class Hyphenate {

    private Hyphenate() {
    }

    public static String hyphenate(String name) {
        if (name == null || name.isEmpty()) return name;
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isUpperCase(c)) {
                if (i > 0) out.append('-');
                out.append(Character.toLowerCase(c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    public static boolean isNullable(Object value) {
        return value == null;
    }

    public static boolean isObject(Object value) {
        return value != null && (value instanceof java.util.Map
                || value instanceof java.util.Collection
                || value.getClass().isArray()
                || !value.getClass().isPrimitive() && !value.getClass().getName().startsWith("java.")
                && !(value instanceof Number)
                && !(value instanceof Boolean)
                && !(value instanceof CharSequence));
    }
}
