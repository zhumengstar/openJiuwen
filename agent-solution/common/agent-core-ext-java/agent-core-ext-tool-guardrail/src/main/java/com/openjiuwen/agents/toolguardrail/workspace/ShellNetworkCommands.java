/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.workspace;

import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Detects shell commands that reach the network, so a host can refuse them when the session has web access off
 * (the web tools are already hidden then, but a model can fall back to {@code curl} in bash).
 *
 * <p>Command words are matched per segment (after {@code |}, {@code ;}, {@code &&}...), by basename and
 * case-insensitively; inline code is matched for the common HTTP client calls of Python. This is a best-effort
 * lexical check, not a sandbox: a script written to a file and then run is not inspected.</p>
 *
 * @since 0.1.3
 */
public final class ShellNetworkCommands {
    private static final Set<String> NETWORK_COMMANDS = Set.of("curl", "wget", "nc", "ncat", "netcat", "telnet",
            "ssh", "scp", "sftp", "ftp", "rsync", "aria2c", "http", "https", "invoke-webrequest",
            "invoke-restmethod", "iwr", "irm", "start-bitstransfer");

    /** Leading words that only wrap the real command. */
    private static final Set<String> WRAPPERS = Set.of("sudo", "env", "time", "nohup", "exec");

    /** Package installs download from the network too. */
    private static final Pattern PACKAGE_INSTALL = Pattern.compile(
            "(?i)\\b(?:pip3?|python3?\\s+-m\\s+pip|npm|pnpm|yarn|apt-get|apt|apk|yum|dnf)\\s+(?:install|add)\\b");

    /** HTTP client calls inside inline code. */
    private static final Pattern CODE_CLIENT = Pattern.compile(
            "\\b(?:requests\\.(?:get|post|put|patch|delete|head|request)|urllib\\.request|urlopen|http\\.client"
                    + "|httpx\\.(?:get|post|Client)|aiohttp|socket\\.create_connection)\\b");

    private static final Pattern SEGMENT_SPLIT = Pattern.compile("\\|\\||&&|[|;&\\n]|\\$\\(|`");

    private ShellNetworkCommands() {
    }

    /**
     * First network-reaching command or call in the command text.
     *
     * @param command shell command text (may be null)
     * @return the offending word or call, if any
     */
    public static Optional<String> firstNetworkUse(final String command) {
        if (command == null || command.isBlank()) {
            return Optional.empty();
        }
        for (String segment : SEGMENT_SPLIT.split(command)) {
            String[] words = segment.trim().split("\\s+");
            int i = 0;
            // skip env assignments and wrappers such as sudo / env / time
            while (i < words.length && (words[i].contains("=") || WRAPPERS.contains(words[i]))) {
                i++;
            }
            if (i < words.length) {
                String first = words[i].replaceAll("^[\"'(]+|[\"')]+$", "");
                String base = first.substring(first.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
                if (base.endsWith(".exe")) {
                    base = base.substring(0, base.length() - 4);
                }
                if (NETWORK_COMMANDS.contains(base)) {
                    return Optional.of(base);
                }
            }
        }
        Matcher install = PACKAGE_INSTALL.matcher(command);
        if (install.find()) {
            return Optional.of(install.group());
        }
        Matcher client = CODE_CLIENT.matcher(command);
        return client.find() ? Optional.of(client.group()) : Optional.empty();
    }
}
