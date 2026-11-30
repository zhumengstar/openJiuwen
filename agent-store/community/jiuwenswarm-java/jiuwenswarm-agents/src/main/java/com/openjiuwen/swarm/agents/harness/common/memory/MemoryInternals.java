/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.memory;

import com.openjiuwen.swarm.agents.harness.common.memory.MemoryTypes.MemoryChunk;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Internal utilities for the memory system.
 *
 * <p>Corresponds to Python {@code memory/internal.py}. All module-level functions
 * are exposed as static methods.
 */
public final class MemoryInternals {

    private MemoryInternals() {
    }

    /** Estimate token count for text (~4 characters per token). */
    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return text.length() / 4;
    }

    /** Ensure directory exists. */
    public static void ensureDir(String path) {
        if (path != null && !path.isEmpty()) {
            try {
                Files.createDirectories(Path.of(path));
            } catch (IOException e) {
                throw new RuntimeException("Failed to create directory: " + path, e);
            }
        }
    }

    /** List all memory files in workspace. */
    public static List<String> listMemoryFiles(String workspaceDir, List<String> extraPaths) {
        List<String> files = new ArrayList<>();
        List<String> extras = extraPaths != null ? extraPaths : List.of();

        for (String filename : new String[]{"MEMORY.md", "memory.md"}) {
            Path filepath = Path.of(workspaceDir, filename);
            if (Files.isRegularFile(filepath)) {
                files.add(filepath.toString());
            }
        }

        Path memoryDir = Path.of(workspaceDir, "memory");
        if (Files.isDirectory(memoryDir)) {
            files.addAll(walkMarkdownFiles(memoryDir));
        }

        for (String extra : extras) {
            Path fullPath = Path.of(workspaceDir, extra);
            if (Files.isRegularFile(fullPath)) {
                files.add(fullPath.toString());
            } else if (Files.isDirectory(fullPath)) {
                files.addAll(walkMarkdownFiles(fullPath));
            }
        }

        Set<String> seen = new HashSet<>();
        List<String> deduped = new ArrayList<>();
        for (String f : files) {
            if (seen.add(f)) {
                deduped.add(f);
            }
        }
        deduped.sort(null);
        return deduped;
    }

    private static List<String> walkMarkdownFiles(Path dir) {
        List<String> result = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(dir)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".md"))
                    .forEach(p -> result.add(p.toString()));
        } catch (IOException e) {
            // ignore walk errors
        }
        return result;
    }

    /** Build file entry for indexing. Returns a CompletableFuture (async in Python). */
    public static CompletableFuture<MemoryTypes.FileEntry> buildFileEntry(String absPath, String workspaceDir) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                BasicFileAttributes attrs = Files.readAttributes(Path.of(absPath), BasicFileAttributes.class);
                String content = Files.readString(Path.of(absPath));
                String contentHash = hashText(content);
                String relPath = Path.of(workspaceDir).relativize(Path.of(absPath)).toString();
                return new MemoryTypes.FileEntry(
                        relPath,
                        absPath,
                        contentHash,
                        attrs.lastModifiedTime().toMillis(),
                        attrs.size());
            } catch (IOException e) {
                throw new RuntimeException("Failed to build file entry: " + absPath, e);
            }
        });
    }

    /** Chunk markdown content by tokens. */
    public static List<MemoryChunk> chunkMarkdown(String content, Map<String, Object> settings) {
        int targetTokens = settings != null && settings.get("tokens") instanceof Number n ? n.intValue() : 256;
        int overlap = settings != null && settings.get("overlap") instanceof Number o ? o.intValue() : 32;

        String[] lines = content.split("\n", -1);
        List<MemoryChunk> chunks = new ArrayList<>();
        List<String> currentChunk = new ArrayList<>();
        int currentTokens = 0;
        int startLine = 1;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int lineNum = i + 1;
            int lineTokens = estimateTokens(line);

            if (currentTokens + lineTokens > targetTokens && !currentChunk.isEmpty()) {
                String chunkText = String.join("\n", currentChunk);
                chunks.add(new MemoryChunk(chunkText, startLine, lineNum - 1));

                List<String> overlapLines = new ArrayList<>();
                int overlapTokens = 0;
                for (int j = currentChunk.size() - 1; j >= 0; j--) {
                    int lt = estimateTokens(currentChunk.get(j));
                    if (overlapTokens + lt > overlap) {
                        break;
                    }
                    overlapLines.add(0, currentChunk.get(j));
                    overlapTokens += lt;
                }

                currentChunk = new ArrayList<>(overlapLines);
                currentTokens = overlapTokens;
                startLine = lineNum - overlapLines.size();
            }

            currentChunk.add(line);
            currentTokens += lineTokens;
        }

        if (!currentChunk.isEmpty()) {
            String chunkText = String.join("\n", currentChunk);
            chunks.add(new MemoryChunk(chunkText, startLine, lines.length));
        }

        return chunks;
    }

    /** Generate hash for text content (SHA-256, first 16 hex chars). */
    public static String hashText(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.substring(0, 16);
        } catch (Exception e) {
            throw new RuntimeException("Failed to hash text", e);
        }
    }

    /** Parse embedding from API response. */
    @SuppressWarnings("unchecked")
    public static List<Double> parseEmbedding(Object data) {
        if (data instanceof List<?> list) {
            return (List<Double>) list;
        }
        if (data instanceof Map<?, ?> map) {
            if (map.get("embedding") != null) {
                return parseEmbedding(map.get("embedding"));
            }
            Object inner = map.get("data");
            if (inner instanceof List<?> dataList && !dataList.isEmpty()
                    && dataList.get(0) instanceof Map<?, ?> first
                    && first.get("embedding") != null) {
                return parseEmbedding(first.get("embedding"));
            }
        }
        return null;
    }

    private static final Pattern WORD_PATTERN = Pattern.compile("\\w+");

    /** Build FTS5 query from user input. */
    public static String buildFtsQuery(String query) {
        String cleaned = query.strip();
        if (cleaned.isEmpty()) {
            return "";
        }
        Matcher m = WORD_PATTERN.matcher(cleaned);
        List<String> tokens = new ArrayList<>();
        while (m.find() && tokens.size() < 10) {
            tokens.add(m.group());
        }
        if (tokens.isEmpty()) {
            return "";
        }
        List<String> quoted = new ArrayList<>();
        for (String t : tokens) {
            quoted.add("\"" + t + "\"");
        }
        return String.join(" OR ", quoted);
    }

    /** Convert BM25 rank to similarity score (0-1). */
    public static double bm25RankToScore(double rank) {
        if (rank >= 0) {
            return 1.0 / (1.0 + rank);
        }
        return 1.0 / (1.0 - rank);
    }

    /** Check if path is a memory file. */
    public static boolean isMemoryPath(String relPath) {
        String basename = Path.of(relPath).getFileName().toString().toLowerCase(Locale.ROOT);
        if (basename.equals("memory.md") || basename.equals("memory")) {
            return true;
        }
        String[] parts = relPath.replace("\\", "/").split("/");
        for (String p : parts) {
            if (p.toLowerCase(Locale.ROOT).equals("memory")) {
                return true;
            }
        }
        return false;
    }

    /** Normalize extra memory paths. */
    public static List<String> normalizeExtraMemoryPaths(List<String> paths, String workspaceDir) {
        if (paths == null || paths.isEmpty()) {
            return List.of();
        }
        List<String> normalized = new ArrayList<>();
        for (String p : paths) {
            if (Path.of(p).isAbsolute()) {
                normalized.add(p);
            } else {
                normalized.add(Path.of(workspaceDir, p).toString());
            }
        }
        return normalized;
    }

    /** Calculate cosine similarity between two vectors. */
    public static double cosineSimilarity(List<Double> vec1, List<Double> vec2) {
        if (vec1.size() != vec2.size()) {
            return 0.0;
        }
        double dot = 0.0;
        for (int i = 0; i < vec1.size(); i++) {
            dot += vec1.get(i) * vec2.get(i);
        }
        double norm1 = 0.0;
        for (double a : vec1) {
            norm1 += a * a;
        }
        norm1 = Math.sqrt(norm1);
        double norm2 = 0.0;
        for (double b : vec2) {
            norm2 += b * b;
        }
        norm2 = Math.sqrt(norm2);

        if (norm1 < 1e-10 || norm2 < 1e-10) {
            return 0.0;
        }
        return dot / (norm1 * norm2);
    }
}
