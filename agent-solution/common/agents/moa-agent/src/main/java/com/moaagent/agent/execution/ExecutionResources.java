/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.execution;

import com.moaagent.agent.discovery.CandidateCard;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 下载、校验和缓存执行资源，并限制归档大小及解压路径。
 *
 * @since 0.1.0
 */
public class ExecutionResources {
    private static final int MAX_ARCHIVE = 4 * 1024 * 1024;
    private static final int MAX_EXPANDED = 16 * 1024 * 1024;

    private final Path cache;

    public ExecutionResources(Path cache) {
        this.cache = cache;
    }

    /**
     * 准备候选资源并验证内容摘要，不信任未经校验的缓存。
     *
     * @param candidate 已选择的能力候选
     * @return 准备候选资源并验证内容摘要，不信任未经校验的缓存
     * @throws IOException 执行所述操作失败时抛出
     * @throws InterruptedException 执行所述操作失败时抛出
     */
    public Map<String, Object> prepare(CandidateCard candidate) throws IOException, InterruptedException {
        CandidateCard.Resource resource = candidate.resource();
        if (resource == null) {
            return Map.of();
        }
        String digest = resource.sha256().toLowerCase(Locale.ROOT);
        Path archive = cache.resolve(digest + ".zip");
        byte[] bytes = readArchive(archive, resource.url());
        if (!sha256(bytes).equals(digest)) {
            throw new IOException("资源 SHA-256 不匹配");
        }
        validateZip(bytes);
        Files.createDirectories(cache);
        Path temporary = Files.createTempFile(cache, "prepare-", ".zip");
        try {
            Files.write(temporary, bytes);
            Files.move(temporary, archive, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
        return Map.of("format", "zip", "sha256", digest,
                "archive_base64", Base64.getEncoder().encodeToString(bytes));
    }

    private byte[] readArchive(Path archive, String url) throws IOException {
        if (Files.isRegularFile(archive)) {
            try (InputStream input = Files.newInputStream(archive)) {
                return bounded(input);
            }
        }
        URI uri = URI.create(url);
        boolean loopback = "http".equals(uri.getScheme())
                && ("127.0.0.1".equals(uri.getHost()) || "localhost".equals(uri.getHost()));
        if (!"https".equals(uri.getScheme()) && !loopback && !"classpath".equals(uri.getScheme())) {
            throw new IOException("资源 URL 仅允许 HTTPS、loopback HTTP 或 classpath");
        }
        if ("classpath".equals(uri.getScheme())) {
            return readClasspathArchive(uri);
        }
        return downloadArchive(uri);
    }

    private byte[] readClasspathArchive(URI uri) throws IOException {
        try (InputStream input = getClass().getResourceAsStream("/"
                + uri.getSchemeSpecificPart().replaceFirst("^/", ""))) {
            if (input == null) {
                throw new IOException("classpath 资源不存在");
            }
            return bounded(input);
        }
    }

    private static byte[] downloadArchive(URI uri) throws IOException {
        if (!(uri.toURL().openConnection() instanceof HttpURLConnection connection)) {
            throw new IOException("资源下载必须使用 HTTP(S) 连接");
        }
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(30_000);
        connection.setInstanceFollowRedirects(false);
        try {
            if (connection.getResponseCode() != 200) {
                throw new IOException("资源下载 HTTP " + connection.getResponseCode());
            }
            try (InputStream input = connection.getInputStream()) {
                return bounded(input);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] bounded(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(MAX_ARCHIVE + 1);
        if (bytes.length > MAX_ARCHIVE) {
            throw new IOException("资源 ZIP 超过 4 MiB");
        }
        return bytes;
    }

    static void validateZip(byte[] bytes) throws IOException {
        int expanded = 0;
        boolean hasSkill = false;
        var names = new HashSet<String>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                if (name.startsWith("/") || name.contains("\\") || name.contains(":")
                        || Arrays.asList(name.split("/")).contains("..") || !names.add(name) || names.size() > 128) {
                    throw new IOException("非法 ZIP 条目: " + name);
                }
                expanded += zip.readNBytes(MAX_EXPANDED - expanded + 1).length;
                if (expanded > MAX_EXPANDED) {
                    throw new IOException("ZIP 解压大小超过 16 MiB");
                }
                hasSkill |= !entry.isDirectory() && ("SKILL.md".equals(name) || name.endsWith("/SKILL.md"));
            }
        }
        if (!hasSkill) {
            throw new IOException("ZIP 缺少 SKILL.md");
        }
    }

    /**
     * 计算资源内容的 SHA-256 十六进制摘要。
     *
     * @param bytes 待计算摘要的资源字节
     * @return 计算资源内容的 SHA-256 十六进制摘要
     */
    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
