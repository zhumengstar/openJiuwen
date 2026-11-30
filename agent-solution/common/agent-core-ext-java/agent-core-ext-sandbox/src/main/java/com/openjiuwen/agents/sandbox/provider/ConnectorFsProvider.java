/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.provider;

import com.openjiuwen.agents.sandbox.fallback.ShellFallback;
import com.openjiuwen.agents.sandbox.spi.Capability;
import com.openjiuwen.agents.sandbox.spi.FileEntry;
import com.openjiuwen.agents.sandbox.spi.SandboxConnector;
import com.openjiuwen.agents.sandbox.spi.SandboxConnectorException;
import com.openjiuwen.agents.sandbox.support.Publishers;
import com.openjiuwen.agents.sandbox.support.SandboxExecutors;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.result.DownloadFileChunkData;
import com.openjiuwen.core.sysop.result.DownloadFileData;
import com.openjiuwen.core.sysop.result.DownloadFileResult;
import com.openjiuwen.core.sysop.result.DownloadFileStreamResult;
import com.openjiuwen.core.sysop.result.FileSystemData;
import com.openjiuwen.core.sysop.result.FileSystemItem;
import com.openjiuwen.core.sysop.result.ListDirsResult;
import com.openjiuwen.core.sysop.result.ListFilesResult;
import com.openjiuwen.core.sysop.result.ReadFileChunkData;
import com.openjiuwen.core.sysop.result.ReadFileData;
import com.openjiuwen.core.sysop.result.ReadFileResult;
import com.openjiuwen.core.sysop.result.ReadFileStreamResult;
import com.openjiuwen.core.sysop.result.SearchFilesData;
import com.openjiuwen.core.sysop.result.SearchFilesResult;
import com.openjiuwen.core.sysop.result.UploadFileChunkData;
import com.openjiuwen.core.sysop.result.UploadFileData;
import com.openjiuwen.core.sysop.result.UploadFileResult;
import com.openjiuwen.core.sysop.result.UploadFileStreamResult;
import com.openjiuwen.core.sysop.result.WriteFileData;
import com.openjiuwen.core.sysop.result.WriteFileResult;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxEndpoint;
import com.openjiuwen.core.sysop.sandbox.providers.BaseFsProvider;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Flow;
import java.util.function.Predicate;

/**
 * File system provider shared by every registered sandbox type.
 *
 * <p>Uses the connector's native file capabilities when declared and {@link ShellFallback} otherwise. Text
 * decoding, line selection, filtering and sorting happen on the client with the semantics of core providers.
 * Every failure becomes an error result with code 199003.</p>
 *
 * @since 0.1.3
 */
public class ConnectorFsProvider extends BaseFsProvider {
    private final ConnectorBinding binding;

    /**
     * Creates the provider for one sandbox. Does not contact the sandbox.
     *
     * @param endpoint endpoint returned by the connect launcher
     * @param config gateway configuration of the sandbox card
     */
    public ConnectorFsProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
        super(endpoint, config);
        this.binding = new ConnectorBinding(endpoint, config);
    }

    @Override
    public CompletableFuture<ReadFileResult> readFile(String path, String mode, Integer head, Integer tail,
            LineRange lineRange, String encoding, int chunkSize, Map<String, Object> options) {
        String effectiveMode = modeOrText(mode);
        TextSelection selection = TextSelection.of(head, tail, lineRange);
        Optional<String> invalid = selection.validate(effectiveMode);
        if (invalid.isPresent()) {
            return CompletableFuture.completedFuture(
                    ResultMapper.fsError("read_file", invalid.get(), ReadFileResult.class));
        }
        return readBytes(path).handle((bytes, error) -> {
            if (error != null) {
                return ResultMapper.fsError("read_file", ResultMapper.describe(error), ReadFileResult.class);
            }
            Object content;
            if (MODE_BYTES.equals(effectiveMode)) {
                content = chunkSize > 0 && bytes.length > chunkSize ? Arrays.copyOf(bytes, chunkSize) : bytes;
            } else {
                String text = new String(bytes, charset(encoding));
                content = selection.isEmpty() ? text : selection.apply(text);
            }
            return ResultMapper.success(ReadFileResult::new,
                    ReadFileData.builder().path(path).content(content).mode(effectiveMode).build());
        });
    }

    @Override
    public Flow.Publisher<ReadFileStreamResult> readFileStream(String path, String mode, Integer head, Integer tail,
            LineRange lineRange, String encoding, int chunkSize, Map<String, Object> options) {
        String effectiveMode = modeOrText(mode);
        return Publishers.emit(emitter -> {
            ReadFileResult result = readFile(path, effectiveMode, head, tail, lineRange, encoding, 0, options).join();
            if (result.getCode() != StatusCode.SUCCESS.getCode()) {
                emitter.emit(ResultMapper.fsError("read_file_stream", stripReason(result.getMessage()),
                        ReadFileStreamResult.class));
                return;
            }
            Object content = result.getData().getContent();
            List<Object> pieces = content instanceof byte[] bytes
                    ? new ArrayList<>(splitBytes(bytes, chunkSize > 0 ? chunkSize : DEFAULT_READ_STREAM_CHUNK_SIZE))
                    : new ArrayList<>(TextSelection.splitLines(String.valueOf(content)));
            Charset charset = charset(encoding);
            for (int index = 0; index < pieces.size(); index++) {
                Object piece = pieces.get(index);
                int size = piece instanceof byte[] raw ? raw.length : String.valueOf(piece).getBytes(charset).length;
                if (!emitter.emit(ResultMapper.success(ReadFileStreamResult::new, ReadFileChunkData.builder()
                        .path(path).chunkContent(piece).mode(effectiveMode).chunkSize(size).chunkIndex(index)
                        .isLastChunk(index == pieces.size() - 1).build()))) {
                    return;
                }
            }
        });
    }

    @Override
    public CompletableFuture<WriteFileResult> writeFile(String path, String content, String mode,
            boolean prependNewline, boolean appendNewline, boolean append, boolean createIfNotExist,
            String permissions, String encoding, Map<String, Object> options) {
        String text = content == null ? "" : content;
        if (prependNewline) {
            text = "\n" + text;
        }
        if (appendNewline) {
            text = text + "\n";
        }
        return writeContent(path, text.getBytes(charset(encoding)), MODE_TEXT, append, permissions);
    }

    @Override
    public CompletableFuture<WriteFileResult> writeFile(String path, byte[] content, String mode,
            boolean prependNewline, boolean appendNewline, boolean append, boolean createIfNotExist,
            String permissions, String encoding, Map<String, Object> options) {
        byte[] raw = content == null ? new byte[0] : content;
        if (MODE_BYTES.equals(mode)) {
            return writeContent(path, raw, MODE_BYTES, append, permissions);
        }
        return writeFile(path, new String(raw, charset(encoding)), mode, prependNewline, appendNewline, append,
                createIfNotExist, permissions, encoding, options);
    }

    @Override
    public CompletableFuture<UploadFileResult> uploadFile(String localPath, String targetPath, boolean overwrite,
            boolean createParentDirs, boolean preservePermissions, int chunkSize, Map<String, Object> options) {
        return readLocal(localPath)
                .thenCompose(bytes -> prepareTarget(targetPath, overwrite, createParentDirs)
                        .thenCompose(ignored -> writeBytes(targetPath, bytes, false))
                        .thenApply(ignored -> bytes.length))
                .handle((size, error) -> error == null
                        ? ResultMapper.success(UploadFileResult::new, UploadFileData.builder().localPath(localPath)
                                .targetPath(targetPath).size(size).build())
                        : ResultMapper.fsError("upload_file", ResultMapper.describe(error), UploadFileResult.class));
    }

    @Override
    public Flow.Publisher<UploadFileStreamResult> uploadFileStream(String localPath, String targetPath,
            boolean overwrite, boolean createParentDirs, boolean preservePermissions, int chunkSize,
            Map<String, Object> options) {
        int pieceSize = chunkSize > 0 ? chunkSize : DEFAULT_UPLOAD_STREAM_CHUNK_SIZE;
        return Publishers.emit(emitter -> {
            try {
                byte[] bytes = readLocal(localPath).join();
                prepareTarget(targetPath, overwrite, createParentDirs).join();
                List<byte[]> pieces = splitBytes(bytes, pieceSize);
                for (int index = 0; index < pieces.size(); index++) {
                    writeBytes(targetPath, pieces.get(index), index > 0).join();
                    if (!emitter.emit(ResultMapper.success(UploadFileStreamResult::new, UploadFileChunkData.builder()
                            .localPath(localPath).targetPath(targetPath).chunkSize(pieces.get(index).length)
                            .chunkIndex(index).isLastChunk(index == pieces.size() - 1).build()))) {
                        return;
                    }
                }
            } catch (CompletionException ex) {
                emitter.emit(ResultMapper.fsError("upload_file_stream", ResultMapper.describe(ex),
                        UploadFileStreamResult.class));
            }
        });
    }

    @Override
    public CompletableFuture<DownloadFileResult> downloadFile(String sourcePath, String localPath, boolean overwrite,
            boolean createParentDirs, boolean preservePermissions, int chunkSize, Map<String, Object> options) {
        return readBytes(sourcePath)
                .thenApplyAsync(bytes -> {
                    writeLocal(localPath, List.of(bytes), overwrite, createParentDirs);
                    return bytes.length;
                }, SandboxExecutors.io())
                .handle((size, error) -> error == null
                        ? ResultMapper.success(DownloadFileResult::new, DownloadFileData.builder()
                                .sourcePath(sourcePath).localPath(localPath).size(size).build())
                        : ResultMapper.fsError("download_file", ResultMapper.describe(error),
                                DownloadFileResult.class));
    }

    @Override
    public Flow.Publisher<DownloadFileStreamResult> downloadFileStream(String sourcePath, String localPath,
            boolean overwrite, boolean createParentDirs, boolean preservePermissions, int chunkSize,
            Map<String, Object> options) {
        int pieceSize = chunkSize > 0 ? chunkSize : DEFAULT_DOWNLOAD_STREAM_CHUNK_SIZE;
        return Publishers.emit(emitter -> {
            try {
                List<byte[]> pieces = splitBytes(readBytes(sourcePath).join(), pieceSize);
                writeLocal(localPath, pieces, overwrite, createParentDirs);
                for (int index = 0; index < pieces.size(); index++) {
                    if (!emitter.emit(ResultMapper.success(DownloadFileStreamResult::new, DownloadFileChunkData
                            .builder().sourcePath(sourcePath).localPath(localPath)
                            .chunkSize(pieces.get(index).length).chunkIndex(index)
                            .isLastChunk(index == pieces.size() - 1).build()))) {
                        return;
                    }
                }
            } catch (CompletionException | UncheckedIOException ex) {
                emitter.emit(ResultMapper.fsError("download_file_stream", ResultMapper.describe(ex),
                        DownloadFileStreamResult.class));
            }
        });
    }

    @Override
    public CompletableFuture<ListFilesResult> listFiles(String path, boolean recursive, Integer maxDepth,
            String sortBy, boolean sortDescending, List<String> fileTypes, Map<String, Object> options) {
        Predicate<FileEntry> filter = entry -> !entry.directory()
                && (fileTypes == null || fileTypes.isEmpty() || fileTypes.contains(extensionOf(entry.name())));
        return listItems(path, recursive, maxDepth, filter, comparator(sortBy, sortDescending)).handle(
                (items, error) -> error == null
                        ? ResultMapper.success(ListFilesResult::new, listData(path, recursive, maxDepth, items))
                        : ResultMapper.fsError("list_files", ResultMapper.describe(error), ListFilesResult.class));
    }

    @Override
    public CompletableFuture<ListDirsResult> listDirectories(String path, boolean recursive, Integer maxDepth,
            String sortBy, boolean sortDescending, Map<String, Object> options) {
        Comparator<FileSystemItem> order = comparator(sortBy, sortDescending);
        return listItems(path, recursive, maxDepth, FileEntry::directory, order).handle(
                (items, error) -> error == null
                        ? ResultMapper.success(ListDirsResult::new, listData(path, recursive, maxDepth, items))
                        : ResultMapper.fsError("list_directories", ResultMapper.describe(error),
                                ListDirsResult.class));
    }

    @Override
    public CompletableFuture<SearchFilesResult> searchFiles(String path, String pattern, List<String> excludePatterns) {
        String glob = pattern == null || pattern.isBlank() ? "**" : pattern;
        List<String> excludes = excludePatterns == null ? List.of() : excludePatterns;
        return binding.call(connector -> searchEntries(connector, path, glob)).handle((matches, error) -> {
            if (error != null) {
                return ResultMapper.fsError("search_files", ResultMapper.describe(error), SearchFilesResult.class);
            }
            List<FileSystemItem> items = matches.stream()
                    .filter(entry -> excludes.stream().noneMatch(exclude -> matchesGlob(path, entry, exclude)))
                    .map(ConnectorFsProvider::toItem)
                    .sorted(comparator(SORT_BY_NAME, false))
                    .toList();
            return ResultMapper.success(SearchFilesResult::new, SearchFilesData.builder().totalMatches(items.size())
                    .matchingFiles(items).searchPath(path).searchPattern(pattern).excludePatterns(excludePatterns)
                    .build());
        });
    }

    private CompletableFuture<byte[]> readBytes(String path) {
        return binding.call(connector -> connector.capabilities().contains(Capability.READ_FILE)
                ? connector.readFile(path)
                : ShellFallback.readFile(connector, path, binding.timeoutSeconds()));
    }

    private CompletableFuture<Void> writeBytes(String path, byte[] bytes, boolean append) {
        return binding.call(connector -> connector.capabilities().contains(Capability.WRITE_FILE)
                ? connector.writeFile(path, bytes, append)
                : ShellFallback.writeFile(connector, path, bytes, append, binding.timeoutSeconds()));
    }

    private CompletableFuture<WriteFileResult> writeContent(String path, byte[] bytes, String mode, boolean append,
            String permissions) {
        boolean shouldChmod = permissions != null && !permissions.isBlank()
                && !DEFAULT_PERMISSIONS.equals(permissions);
        return writeBytes(path, bytes, append)
                .thenCompose(ignored -> shouldChmod
                        ? binding.call(connector -> ShellFallback.chmod(connector, path, permissions,
                                binding.timeoutSeconds()))
                        : CompletableFuture.<Void>completedFuture(null))
                .handle((ignored, error) -> error == null
                        ? ResultMapper.success(WriteFileResult::new,
                                WriteFileData.builder().path(path).size(bytes.length).mode(mode).build())
                        : ResultMapper.fsError("write_file", ResultMapper.describe(error), WriteFileResult.class));
    }

    private CompletableFuture<Void> prepareTarget(String targetPath, boolean overwrite, boolean createParentDirs) {
        return binding.call(connector -> {
            int timeout = binding.timeoutSeconds();
            CompletableFuture<Void> check = overwrite ? CompletableFuture.completedFuture(null)
                    : ShellFallback.exists(connector, targetPath, timeout).thenAccept(exists -> {
                        if (exists) {
                            throw new SandboxConnectorException(SandboxConnectorException.Kind.BAD_REQUEST,
                                    "File already exists: " + targetPath);
                        }
                    });
            boolean hasNativeWrite = connector.capabilities().contains(Capability.WRITE_FILE);
            return createParentDirs && hasNativeWrite
                    ? check.thenCompose(ignored -> ShellFallback.makeParentDirs(connector, targetPath, timeout))
                    : check;
        });
    }

    private CompletableFuture<List<FileSystemItem>> listItems(String path, boolean recursive, Integer maxDepth,
            Predicate<FileEntry> filter, Comparator<FileSystemItem> order) {
        int depth = recursive ? (maxDepth == null ? 0 : Math.max(1, maxDepth)) : 1;
        return binding.call(connector -> connector.capabilities().contains(Capability.LIST_DIR)
                ? connector.listDir(path, depth)
                : ShellFallback.listDir(connector, path, depth, binding.timeoutSeconds()))
                .thenApply(entries -> entries.stream().filter(filter).map(ConnectorFsProvider::toItem)
                        .sorted(order).toList());
    }

    private CompletableFuture<List<FileEntry>> searchEntries(SandboxConnector connector, String root, String glob) {
        if (connector.capabilities().contains(Capability.SEARCH)) {
            return connector.search(root, glob);
        }
        CompletableFuture<List<FileEntry>> files = connector.capabilities().contains(Capability.LIST_DIR)
                ? connector.listDir(root, 0)
                : ShellFallback.listFilesRecursively(connector, root, binding.timeoutSeconds());
        return files.thenApply(entries -> entries.stream()
                .filter(entry -> !entry.directory() && matchesGlob(root, entry, glob))
                .toList());
    }

    private static boolean matchesGlob(String root, FileEntry entry, String glob) {
        PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + glob);
        String prefix = root.endsWith("/") ? root : root + "/";
        String relative = entry.path().startsWith(prefix) ? entry.path().substring(prefix.length()) : entry.path();
        return matcher.matches(Path.of(relative)) || matcher.matches(Path.of(entry.name()));
    }

    private static FileSystemData listData(String path, boolean recursive, Integer maxDepth,
            List<FileSystemItem> items) {
        return FileSystemData.builder().totalCount(items.size()).listItems(items).rootPath(path).recursive(recursive)
                .maxDepth(maxDepth).build();
    }

    private static FileSystemItem toItem(FileEntry entry) {
        return FileSystemItem.builder()
                .name(entry.name())
                .path(entry.path())
                .size((int) Math.min(Integer.MAX_VALUE, Math.max(0L, entry.size())))
                .modifiedTime(entry.modifiedTime())
                .isDirectory(entry.directory())
                .type(entry.directory() ? null : extensionOf(entry.name()))
                .build();
    }

    private static Comparator<FileSystemItem> comparator(String sortBy, boolean descending) {
        Comparator<FileSystemItem> comparator;
        if (SORT_BY_MODIFIED_TIME.equals(sortBy)) {
            comparator = Comparator.comparing(FileSystemItem::getModifiedTime,
                    Comparator.nullsFirst(String::compareTo));
        } else if (SORT_BY_SIZE.equals(sortBy)) {
            comparator = Comparator.comparingInt(FileSystemItem::getSize);
        } else {
            comparator = Comparator.comparing(FileSystemItem::getName, Comparator.nullsFirst(String::compareTo));
        }
        return descending ? comparator.reversed() : comparator;
    }

    private static CompletableFuture<byte[]> readLocal(String localPath) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return Files.readAllBytes(Path.of(localPath));
            } catch (IOException ex) {
                throw new UncheckedIOException("cannot read local file " + localPath + ": " + ex.getMessage(), ex);
            }
        }, SandboxExecutors.io());
    }

    private static void writeLocal(String localPath, List<byte[]> pieces, boolean overwrite,
            boolean createParentDirs) {
        Path target = Path.of(localPath);
        try {
            if (createParentDirs && target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            if (!overwrite && Files.exists(target)) {
                throw new IOException("File already exists: " + localPath);
            }
            try (OutputStream output = Files.newOutputStream(target)) {
                for (byte[] piece : pieces) {
                    output.write(piece);
                }
            }
        } catch (IOException ex) {
            throw new UncheckedIOException(ex.getMessage(), ex);
        }
    }

    private static List<byte[]> splitBytes(byte[] bytes, int pieceSize) {
        List<byte[]> pieces = new ArrayList<>();
        for (int start = 0; start < bytes.length; start += pieceSize) {
            pieces.add(Arrays.copyOfRange(bytes, start, Math.min(bytes.length, start + pieceSize)));
        }
        return pieces;
    }

    private static String extensionOf(String name) {
        int dot = name == null ? -1 : name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot) : "";
    }

    private static String modeOrText(String mode) {
        return mode == null || mode.isBlank() ? MODE_TEXT : mode;
    }

    private static Charset charset(String encoding) {
        return encoding == null || encoding.isBlank() ? StandardCharsets.UTF_8 : Charset.forName(encoding);
    }

    private static String stripReason(String message) {
        String text = message == null ? "" : message;
        int index = text.indexOf("reason: ");
        return index >= 0 ? text.substring(index + "reason: ".length()) : text;
    }
}
