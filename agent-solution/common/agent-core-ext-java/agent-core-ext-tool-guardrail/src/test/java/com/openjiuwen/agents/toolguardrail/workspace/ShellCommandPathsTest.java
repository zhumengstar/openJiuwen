/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.workspace;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * ShellCommandPaths: outside-path detection, Windows switches, POSIX routing, tokenizing; absolute path literals
 * inside quoted code and heredoc bodies (division operators in code are not paths).
 */
class ShellCommandPathsTest {
    @TempDir
    Path tempDir;

    private Path workspace;

    @BeforeEach
    void createWorkspace() throws IOException {
        workspace = Files.createDirectories(tempDir.resolve("ws"));
    }

    @Test
    void firstOutsidePathRelativeInsideWorkspaceEmpty() {
        assertThat(ShellCommandPaths.firstOutsidePath("type docs\\sample.txt", workspace)).isEmpty();
        assertThat(ShellCommandPaths.firstOutsidePath("echo a && echo b", workspace)).isEmpty();
        assertThat(ShellCommandPaths.firstOutsidePath("python -c \"print(1/2)\"", workspace)).isEmpty();
    }

    @Test
    void firstOutsidePathParentTraversalReported() {
        assertThat(ShellCommandPaths.firstOutsidePath("cat ../secret.txt | wc -l", workspace))
                .contains("../secret.txt");
        assertThat(ShellCommandPaths.firstOutsidePath("echo x >../leak.txt", workspace)).contains("../leak.txt");
        assertThat(ShellCommandPaths.firstOutsidePath("echo x > out/ok.txt", workspace)).isEmpty();
    }

    @Test
    void firstOutsidePathHomeAndUrlHandled() {
        assertThat(ShellCommandPaths.firstOutsidePath("cat ~/notes/plan.txt", workspace)).contains("~/notes/plan.txt");
        assertThat(ShellCommandPaths.firstOutsidePath("curl -s http://127.0.0.1:8080/v1/models", workspace))
                .as("a URL is not a file path").isEmpty();
    }

    @Test
    void firstOutsidePathWindowsSwitchesNotPathsOnlyInCmdLines() {
        assertThat(ShellCommandPaths.firstOutsidePath("dir /b docs", workspace, true)).isEmpty();
        assertThat(ShellCommandPaths.firstOutsidePath("dir /a:h /o:n", workspace, true)).isEmpty();
        assertThat(ShellCommandPaths.firstOutsidePath("dir /b docs", workspace, false))
                .as("on Linux /b is a root path").contains("/b");
        assertThat(ShellCommandPaths.firstOutsidePath("dir /b out | find /c \".md\"", workspace, true))
                .as("lines with a POSIX command run in Git Bash, where /b is a path").contains("/b");
    }

    @Test
    void runsInPosixShellDetectsAnySegment() {
        assertThat(ShellCommandPaths.runsInPosixShell("dir /b docs")).isFalse();
        assertThat(ShellCommandPaths.runsInPosixShell("echo a && ls -la")).isTrue();
        assertThat(ShellCommandPaths.runsInPosixShell("type a.txt | wc -l")).isTrue();
        assertThat(ShellCommandPaths.isWindowsSwitch("/b")).isTrue();
        assertThat(ShellCommandPaths.isWindowsSwitch("/etc/passwd")).isFalse();
    }

    @Test
    void tokenizeRespectsQuotes() {
        assertThat(ShellCommandPaths.tokenize("type \"docs/file with space.txt\" 'a b'"))
                .containsExactly("type", "docs/file with space.txt", "a b");
    }

    @Test
    void quotedCodeWithAbsolutePathOutsideReported() {
        assertThat(ShellCommandPaths.firstOutsidePathIncludingCode(
                "python3 -c \"import pandas as pd; pd.read_excel('/app/data/original/kb/x.xlsx')\"", workspace))
                .contains("/app/data/original/kb/x.xlsx");
        assertThat(ShellCommandPaths.firstOutsidePath(
                "python3 -c \"import pandas as pd; pd.read_excel('/app/data/original/kb/x.xlsx')\"", workspace))
                .as("plain word check misses it").isEmpty();
    }

    @Test
    void heredocBodyScannedForPathsButDivisionIsNotARootPath() {
        assertThat(ShellCommandPaths.firstOutsidePathIncludingCode(
                "python3 <<'EOF'\nprint(7 // 2, 9 / 3)\nEOF", workspace)).isEmpty();
        assertThat(ShellCommandPaths.firstOutsidePath("python3 <<'EOF'\nprint(7 // 2, 9 / 3)\nEOF", workspace))
                .as("old word check flags the operators").isPresent();
        assertThat(ShellCommandPaths.firstOutsidePathIncludingCode(
                "python3 <<EOF\nopen('/etc/passwd').read()\nEOF", workspace)).contains("/etc/passwd");
    }

    @Test
    void unitStringsInCodeAreNotPaths() {
        // 价格单位 "元/Wh" 不应被当成 /Wh
        assertThat(ShellCommandPaths.firstOutsidePathIncludingCode(
                "python3 -c \"print(str(0.42) + '元/Wh', 'km /h', 'MWh /kg')\"", workspace)).isEmpty();
        assertThat(ShellCommandPaths.firstOutsidePathIncludingCode(
                "python3 -c \"open('/tmp').close()\"", workspace)).contains("/tmp");
    }

    @Test
    void relativePathsUrlsAndInsideAbsolutePathsAllowed() {
        assertThat(ShellCommandPaths.firstOutsidePathIncludingCode(
                "python3 -c \"open('data/a.csv'); print('https://example.com/x/y')\"", workspace)).isEmpty();
        assertThat(ShellCommandPaths.firstOutsidePathIncludingCode("cat ../x", workspace)).contains("../x");
    }

    @Test
    void longQuotedCodeIsScannedWithoutStackOverflow() {
        // 22 万字符的引号段：逐字符递归的引号正则在默认栈上就会栈溢出，手写扫描不随长度加深调用栈
        String body = "print('x')\n".repeat(20_000) + "open('/etc/hosts').read()\n";

        assertThat(ShellCommandPaths.firstOutsidePathIncludingCode("python3 -c \"" + body + "\"", workspace))
                .contains("/etc/hosts");
    }

    @Test
    void quotedSegmentsHandleEscapesAndUnclosedQuotes() {
        assertThat(ShellCommandPaths.quotedSegments("echo \"a \\\" b\" 'c\\' d \"e"))
                .containsExactly("a \\\" b", "c\\");
        assertThat(ShellCommandPaths.quotedSegments("it's \"fine\"")).containsExactly("fine");
        assertThat(ShellCommandPaths.quotedSegments("no quotes")).isEmpty();
    }
}
