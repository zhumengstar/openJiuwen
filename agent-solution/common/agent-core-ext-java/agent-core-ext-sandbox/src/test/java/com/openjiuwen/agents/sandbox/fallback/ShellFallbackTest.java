/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.fallback;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agents.sandbox.spi.FileEntry;
import com.openjiuwen.agents.sandbox.spi.SandboxConnectorException;
import com.openjiuwen.agents.sandbox.testing.LocalShellConnectorFactory;
import com.openjiuwen.agents.sandbox.testing.LocalShellConnectorFactory.LocalShellConnector;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletionException;

/**
 * Tests for the shell commands that emulate optional connector capabilities.
 *
 * @since 0.1.3
 */
class ShellFallbackTest {
    private static final String SH_REQUIRED = "local test connector requires POSIX sh";

    @TempDir
    Path root;

    private final LocalShellConnector connector = new LocalShellConnector();

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = SH_REQUIRED)
    void quoteEmbeddedQuotesAndMetacharactersStayOneLiteralWord() {
        String nasty = "it's $(rm -rf /) `x` \"y\"; echo";

        String echoed = ShellFallback.run(connector, "printf '%s' " + ShellQuote.quote(nasty), 10, "echo").join()
                .stdout();

        assertThat(ShellQuote.quote("a'b")).isEqualTo("'a'\\''b'");
        assertThat(echoed).isEqualTo(nasty);
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = SH_REQUIRED)
    void writeFileExactlyChunkBoundaryAndEmptyContentRoundTrip() throws Exception {
        byte[] data = new byte[ShellFallback.WRITE_CHUNK_BYTES * 2];
        Arrays.fill(data, (byte) 'x');
        Path boundary = root.resolve("boundary.bin");
        Path empty = root.resolve("sub/empty.txt");
        int before = LocalShellConnectorFactory.EXEC_COUNT.get();

        ShellFallback.writeFile(connector, boundary.toString(), data, false, 10).join();
        ShellFallback.writeFile(connector, empty.toString(), new byte[0], false, 10).join();

        assertThat(Files.readAllBytes(boundary)).isEqualTo(data);
        assertThat(Files.size(empty)).isZero();
        assertThat(LocalShellConnectorFactory.EXEC_COUNT.get() - before).isEqualTo(5);
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = SH_REQUIRED)
    void readFileBinaryContentDecodesBase64() throws Exception {
        byte[] data = new byte[] {0, (byte) 0xff, 10, 13, 'a'};
        Path file = Files.write(root.resolve("bin"), data);

        assertThat(ShellFallback.readFile(connector, file.toString(), 10).join()).isEqualTo(data);
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = SH_REQUIRED)
    void listDirDepthAndFindOutputParsing() throws Exception {
        Files.createDirectories(root.resolve("d1/d2"));
        Files.writeString(root.resolve("d1/d2/f.txt"), "12345", StandardCharsets.UTF_8);

        List<FileEntry> shallow = ShellFallback.listDir(connector, root.toString(), 1, 10).join();
        List<FileEntry> deep = ShellFallback.listDir(connector, root.toString(), 0, 10).join();

        assertThat(shallow).extracting(FileEntry::name).containsExactly("d1");
        assertThat(deep).filteredOn(entry -> !entry.directory()).singleElement()
                .satisfies(entry -> {
                    assertThat(entry.size()).isEqualTo(5L);
                    assertThat(entry.modifiedTime()).endsWith("Z");
                });
    }

    @Test
    @DisabledOnOs(value = OS.WINDOWS, disabledReason = SH_REQUIRED)
    void runMissingCommandReportsUnsupported() {
        assertThatThrownBy(() -> ShellFallback.run(connector, "ojw-no-such-command", 10, "probe").join())
                .isInstanceOf(CompletionException.class)
                .hasCauseInstanceOf(SandboxConnectorException.class)
                .hasMessageContaining("declare the matching capability");
    }

    @Test
    void parseFindOutputSkipsMalformedLines() {
        List<FileEntry> entries = ShellFallback.parseFindOutput("f\t3\t1700000000.5\t/a/b.txt\ngarbage\n");

        assertThat(entries).singleElement().satisfies(entry -> {
            assertThat(entry.path()).isEqualTo("/a/b.txt");
            assertThat(entry.name()).isEqualTo("b.txt");
            assertThat(entry.modifiedTime()).isEqualTo("2023-11-14T22:13:20.500Z");
        });
    }
}
