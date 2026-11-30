/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.sandbox.testing.Sandboxes;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.sysop.BaseCodeOperation.CodeLanguage;
import com.openjiuwen.core.sysop.BaseFsOperation.FileMode;
import com.openjiuwen.core.sysop.BaseFsOperation.SortBy;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.protocal.BaseFsProtocal.LineRange;
import com.openjiuwen.core.sysop.result.DownloadFileStreamResult;
import com.openjiuwen.core.sysop.result.ExecuteCmdBackgroundResult;
import com.openjiuwen.core.sysop.result.ExecuteCmdResult;
import com.openjiuwen.core.sysop.result.ExecuteCmdStreamResult;
import com.openjiuwen.core.sysop.result.ExecuteCodeResult;
import com.openjiuwen.core.sysop.result.ExecuteCodeStreamResult;
import com.openjiuwen.core.sysop.result.FileSystemItem;
import com.openjiuwen.core.sysop.result.ListDirsResult;
import com.openjiuwen.core.sysop.result.ListFilesResult;
import com.openjiuwen.core.sysop.result.ReadFileResult;
import com.openjiuwen.core.sysop.result.ReadFileStreamResult;
import com.openjiuwen.core.sysop.result.SearchFilesResult;
import com.openjiuwen.core.sysop.result.UploadFileStreamResult;
import com.openjiuwen.core.sysop.result.WriteFileResult;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Drives every shell, fs and code method through core {@link SysOperation} into a connector that only implements
 * {@code exec}, so all optional capabilities run through the shell fallback.
 *
 * <p>The local connector runs POSIX {@code sh} and GNU tools, so the class is skipped on Windows.</p>
 *
 * @since 0.1.3
 */
@DisabledOnOs(value = OS.WINDOWS, disabledReason = "local test connector requires POSIX sh")
class FakeConnectorEndToEndTest {
    private static SysOperation sysOperation;

    @TempDir
    Path root;

    @BeforeAll
    static void createOperation() {
        sysOperation = Sandboxes.localSysOperation("e2e");
    }

    @Test
    void executeCmdSuccessAndFailureKeepsExitCodeAsBusinessResult() {
        ExecuteCmdResult ok = sysOperation.shell().executeCmd("echo hello", null, 30, null, null);
        ExecuteCmdResult failed = sysOperation.shell().executeCmd("echo oops >&2; exit 3", null, 30, null, null);

        assertThat(ok.getCode()).isEqualTo(StatusCode.SUCCESS.getCode());
        assertThat(ok.getData().getStdout()).isEqualTo("hello\n");
        assertThat(ok.getData().getExitCode()).isZero();
        assertThat(failed.getCode()).isEqualTo(StatusCode.SUCCESS.getCode());
        assertThat(failed.getData().getExitCode()).isEqualTo(3);
        assertThat(failed.getData().getStderr()).isEqualTo("oops\n");
    }

    @Test
    void executeCmdCwdAndEnvironmentArePassedToSandbox() {
        ExecuteCmdResult result = sysOperation.shell().executeCmd("pwd; echo $GREETING", root.toString(), 30,
                Map.of("GREETING", "hi"), null);

        assertThat(result.getData().getStdout()).isEqualTo(root + "\nhi\n");
    }

    @Test
    void executeCmdTimeoutReturnsShellErrorWithExitCode124() {
        ExecuteCmdResult result = sysOperation.shell().executeCmd("sleep 5", null, 1, null, null);

        assertThat(result.getCode()).isEqualTo(StatusCode.SYS_OPERATION_SHELL_EXECUTION_ERROR.getCode());
        assertThat(result.getData().getExitCode()).isEqualTo(124);
        assertThat(result.getMessage()).contains("execution timeout after 1 seconds");
    }

    @Test
    void executeCmdStreamWithoutNativeStreamSplitsLines() {
        List<ExecuteCmdStreamResult> chunks = Sandboxes.collect(
                sysOperation.shell().executeCmdStream("printf 'a\\nb\\n'; exit 2", null, 30, null, null, null));

        assertThat(chunks).extracting(chunk -> chunk.getData().getText()).containsExactly("a\n", "b\n", "");
        assertThat(chunks).extracting(chunk -> chunk.getData().getChunkIndex()).containsExactly(0, 1, 2);
        assertThat(chunks.get(2).getData().getExitCode()).isEqualTo(2);
    }

    @Test
    void executeCmdBackgroundWithoutNativeBackgroundReportsPid() {
        ExecuteCmdBackgroundResult result = sysOperation.shell()
                .executeCmdBackground("sleep 1", null, null, 0.0d, null).join();

        assertThat(result.getCode()).isEqualTo(StatusCode.SUCCESS.getCode());
        assertThat(result.getData().getPid()).isPositive();
    }

    @Test
    void writeAndReadFileUnicodeTextRoundTripsWithLineSelection() {
        String path = root.resolve("nested/dir/notes.txt").toString();
        WriteFileResult written = sysOperation.fs().writeFile(path, "第一行\nsecond 'quoted'\nthird\n", FileMode.TEXT,
                false, false, false, true, null, null, null).join();
        ReadFileResult whole = read(path, null, null, null);
        ReadFileResult head = read(path, 1, null, null);
        ReadFileResult tail = read(path, null, 1, null);
        ReadFileResult range = read(path, null, null, new LineRange(2, 3));

        assertThat(written.getCode()).isEqualTo(StatusCode.SUCCESS.getCode());
        assertThat(whole.getData().getContent()).isEqualTo("第一行\nsecond 'quoted'\nthird\n");
        assertThat(head.getData().getContent()).isEqualTo("第一行\n");
        assertThat(tail.getData().getContent()).isEqualTo("third\n");
        assertThat(range.getData().getContent()).isEqualTo("second 'quoted'\nthird\n");
    }

    @Test
    void writeFileLargeBinaryIsChunkedAndAppended() throws IOException {
        byte[] first = new byte[100 * 1024];
        new SecureRandom().nextBytes(first);
        byte[] second = "tail".getBytes(StandardCharsets.UTF_8);
        String path = root.resolve("blob.bin").toString();

        sysOperation.fs().writeFile(path, first, FileMode.BYTES, false, false, false, true, null, null, null).join();
        sysOperation.fs().writeFile(path, second, FileMode.BYTES, false, false, true, true, null, null, null).join();
        ReadFileResult read = sysOperation.fs().readFile(path, FileMode.BYTES, null, null, null, null, 0, null).join();

        byte[] expected = new byte[first.length + second.length];
        System.arraycopy(first, 0, expected, 0, first.length);
        System.arraycopy(second, 0, expected, first.length, second.length);
        assertThat(Files.readAllBytes(Path.of(path))).isEqualTo(expected);
        assertThat((byte[]) read.getData().getContent()).isEqualTo(expected);
    }

    @Test
    void readFileMissingFileReturnsFsError() {
        ReadFileResult result = read(root.resolve("missing.txt").toString(), null, null, null);

        assertThat(result.getCode()).isEqualTo(StatusCode.SYS_OPERATION_FS_EXECUTION_ERROR.getCode());
        assertThat(result.getMessage()).contains("BAD_REQUEST");
    }

    @Test
    void readFileStreamTextEmitsOneChunkPerLine() throws IOException {
        Path file = Files.writeString(root.resolve("lines.txt"), "x\ny\n");

        List<ReadFileStreamResult> chunks = Sandboxes.collect(sysOperation.fs().readFileStream(file.toString(),
                FileMode.TEXT, null, null, null, null, 0, null));

        assertThat(chunks).extracting(chunk -> chunk.getData().getChunkContent()).containsExactly("x\n", "y\n");
        assertThat(chunks.get(1).getData().isLastChunk()).isTrue();
    }

    @Test
    void listFilesAndDirectoriesRecursiveFilterAndSort() throws IOException {
        Files.createDirectories(root.resolve("a/b"));
        Files.writeString(root.resolve("z.txt"), "zz");
        Files.writeString(root.resolve("a/b/c.md"), "c");
        Files.writeString(root.resolve("a/y.txt"), "y");

        ListFilesResult files = sysOperation.fs().listFiles(root.toString(), true, null, SortBy.NAME, false,
                List.of(".txt"), null).join();
        ListFilesResult direct = sysOperation.fs().listFiles(root.toString(), false, null, SortBy.SIZE, true, null,
                null).join();
        ListDirsResult dirs = sysOperation.fs().listDirectories(root.toString(), true, null, SortBy.NAME, false,
                null).join();

        assertThat(files.getData().getListItems()).extracting(FileSystemItem::getName).containsExactly("y.txt",
                "z.txt");
        assertThat(direct.getData().getListItems()).extracting(FileSystemItem::getName).containsExactly("z.txt");
        assertThat(dirs.getData().getListItems()).extracting(FileSystemItem::getName).containsExactly("a", "b");
        assertThat(files.getData().getListItems().get(0).getType()).isEqualTo(".txt");
    }

    @Test
    void searchFilesGlobAndExcludesMatchRelativePathOrName() throws IOException {
        Files.createDirectories(root.resolve("src/gen"));
        Files.writeString(root.resolve("src/A.java"), "a");
        Files.writeString(root.resolve("src/gen/B.java"), "b");
        Files.writeString(root.resolve("src/readme.md"), "r");

        SearchFilesResult result = sysOperation.fs().searchFiles(root.toString(), "*.java", List.of("**/gen/**"))
                .join();

        assertThat(result.getData().getMatchingFiles()).extracting(FileSystemItem::getName).containsExactly("A.java");
    }

    @Test
    void uploadAndDownloadRoundTripThroughSandbox() throws IOException {
        Path local = Files.writeString(root.resolve("local.txt"), "payload");
        String remote = root.resolve("remote/target.txt").toString();
        Path back = root.resolve("back/copy.txt");

        int uploaded = sysOperation.fs().uploadFile(local.toString(), remote, true, true, false, 0, null).join()
                .getData().getSize();
        int downloaded = sysOperation.fs().downloadFile(remote, back.toString(), true, true, false, 0, null).join()
                .getData().getSize();

        assertThat(uploaded).isEqualTo(7);
        assertThat(downloaded).isEqualTo(7);
        assertThat(Files.readString(back)).isEqualTo("payload");
    }

    @Test
    void uploadFileExistingTargetWithoutOverwriteReturnsFsError() throws IOException {
        Path local = Files.writeString(root.resolve("src.txt"), "new");
        Path existing = Files.writeString(root.resolve("existing.txt"), "old");

        int code = sysOperation.fs().uploadFile(local.toString(), existing.toString(), false, true, false, 0, null)
                .join().getCode();

        assertThat(code).isEqualTo(StatusCode.SYS_OPERATION_FS_EXECUTION_ERROR.getCode());
        assertThat(Files.readString(existing)).isEqualTo("old");
    }

    @Test
    void uploadAndDownloadStreamChunkedTransfer() throws IOException {
        Path local = Files.writeString(root.resolve("stream.txt"), "abcdefghij");
        String remote = root.resolve("stream-remote.txt").toString();
        Path back = root.resolve("stream-back.txt");

        List<UploadFileStreamResult> up = Sandboxes.collect(sysOperation.fs().uploadFileStream(local.toString(),
                remote, true, true, false, 4, null));
        List<DownloadFileStreamResult> down = Sandboxes.collect(sysOperation.fs().downloadFileStream(remote,
                back.toString(), true, true, false, 4, null));

        assertThat(up).hasSize(3);
        assertThat(down).hasSize(3);
        assertThat(Files.readString(back)).isEqualTo("abcdefghij");
    }

    @Test
    void executeCodePythonRunsThroughTemporaryFile() {
        ExecuteCodeResult result = sysOperation.code().executeCode("import sys\nprint('py', 1 + 1)\nsys.exit(4)",
                "python", 30, null, null, null).join();

        assertThat(result.getCode()).isEqualTo(StatusCode.SUCCESS.getCode());
        assertThat(result.getData().getStdout()).isEqualTo("py 2\n");
        assertThat(result.getData().getExitCode()).isEqualTo(4);
    }

    @Test
    void executeCodeStreamPythonStreamsLines() {
        List<ExecuteCodeStreamResult> chunks = Sandboxes.collect(sysOperation.code().executeCodeStream(
                "print('a')\nprint('b')", CodeLanguage.PYTHON, 30, null, null, null));

        String text = chunks.stream().map(chunk -> chunk.getData().getText()).collect(Collectors.joining());
        assertThat(text).isEqualTo("a\nb\n");
        assertThat(chunks.get(chunks.size() - 1).getData().getExitCode()).isZero();
    }

    private ReadFileResult read(String path, Integer head, Integer tail, LineRange range) {
        return sysOperation.fs().readFile(path, FileMode.TEXT, head, tail, range, null, 0, null).join();
    }
}
