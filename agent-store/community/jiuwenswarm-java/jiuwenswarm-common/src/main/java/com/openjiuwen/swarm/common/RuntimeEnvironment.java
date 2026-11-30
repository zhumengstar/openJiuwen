/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Environment lookup with support for JiuwenSwarm's local {@code .env} file. */
public final class RuntimeEnvironment {
    /** Optional system property pointing at an explicit dotenv file. */
    public static final String DOTENV_PATH_PROPERTY = "jiuwenswarm.dotenv.path";

    private static final Pattern KEY_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern PLACEHOLDER_PATTERN =
            Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)(?::-([^}]*))?}");

    private RuntimeEnvironment() {
    }

    /** Return an OS environment value, falling back to the configured dotenv file. */
    public static String get(String name) {
        String environmentValue = System.getenv(name);
        if (environmentValue != null) {
            return environmentValue;
        }
        return readDotenv(dotenvPath()).get(name);
    }

    /** Return the first non-blank value among the supplied keys. */
    public static String firstNonBlank(String... names) {
        for (String name : names) {
            String value = get(name);
            if (value != null && !value.isBlank()) {
                return value.strip();
            }
        }
        return "";
    }

    /** Resolve {@code ${NAME}} and {@code ${NAME:-default}} placeholders in one string. */
    public static String resolve(String value) {
        return resolve(value, RuntimeEnvironment::get);
    }

    static String resolve(String value, java.util.function.Function<String, String> lookup) {
        if (value == null || value.isEmpty()) {
            return value == null ? "" : value;
        }
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(value);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            String replacement = lookup.apply(matcher.group(1));
            if (replacement == null || replacement.isEmpty()) {
                replacement = matcher.group(2) == null ? "" : matcher.group(2);
            }
            matcher.appendReplacement(result, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    static Map<String, String> readDotenv(Path path) {
        Map<String, String> values = new LinkedHashMap<>();
        if (path == null || !Files.isRegularFile(path)) {
            return values;
        }
        try {
            for (String sourceLine : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                String line = sourceLine.strip();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                if (line.startsWith("export ")) {
                    line = line.substring("export ".length()).stripLeading();
                }
                int separator = line.indexOf('=');
                if (separator <= 0) {
                    continue;
                }
                String key = line.substring(0, separator).strip();
                if (!KEY_PATTERN.matcher(key).matches()) {
                    continue;
                }
                values.put(key, unquote(line.substring(separator + 1).strip()));
            }
        } catch (IOException ignored) {
            // A missing or unreadable optional dotenv file is equivalent to no fallback values.
        }
        return values;
    }

    private static Path dotenvPath() {
        String configured = System.getProperty(DOTENV_PATH_PROPERTY, "").strip();
        return configured.isEmpty() ? Paths.getEnvFile() : Path.of(configured).toAbsolutePath().normalize();
    }

    private static String unquote(String value) {
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '\'' && last == '\'') || (first == '"' && last == '"')) {
                String unquoted = value.substring(1, value.length() - 1);
                return first == '"'
                        ? unquoted.replace("\\n", "\n").replace("\\r", "\r").replace("\\t", "\t")
                        : unquoted;
            }
        }
        int comment = value.indexOf(" #");
        return comment < 0 ? value : value.substring(0, comment).stripTrailing();
    }
}
