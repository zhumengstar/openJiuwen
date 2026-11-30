/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents.ooxml;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Streaming zip repackager preserving every non-target entry byte for byte.
 *
 * <p>Entries keep their original order, names and timestamps. STORED entries get
 * recomputed CRC and sizes; DEFLATED entries are recompressed, so container bytes
 * may differ while every part payload except the changed ones stays identical.
 * The fidelity acceptance criterion is per-part comparison.</p>
 *
 * @since 0.1.3
 */
public final class ZipRewriter {
    private static final int COPY_BUFFER_BYTES = 8192;

    /**
     * Static zip repackager; instantiation is not meaningful.
     */
    private ZipRewriter() {
    }

    /**
     * Rewrite a zip archive replacing the given parts.
     *
     * @param source      original archive, stays untouched
     * @param target      output archive path
     * @param changedParts part name to new content bytes
     * @throws IOException when reading or writing fails
     */
    public static void rewrite(Path source, Path target, Map<String, byte[]> changedParts) throws IOException {
        Path parent = target.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = Files.createTempFile(parent, ".zipedit-", ".tmp");
        try (ZipFile zip = new ZipFile(source.toFile());
                ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(temp))) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                byte[] content = changedParts.get(entry.getName());
                if (content == null) {
                    content = readAll(zip.getInputStream(entry));
                }
                writeEntry(out, entry, content);
            }
        } catch (IOException | RuntimeException ex) {
            Files.deleteIfExists(temp);
            throw ex;
        }
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * Write one entry with the original method and timestamp.
     *
     * @param out     target stream
     * @param original original entry providing name, method and time
     * @param content final payload bytes
     * @throws IOException when writing fails
     */
    private static void writeEntry(ZipOutputStream out, ZipEntry original, byte[] content) throws IOException {
        ZipEntry next = new ZipEntry(original.getName());
        if (original.getTime() != -1) {
            next.setTime(original.getTime());
        }
        if (original.getMethod() == ZipEntry.STORED) {
            CRC32 crc = new CRC32();
            crc.update(content);
            next.setMethod(ZipEntry.STORED);
            next.setCrc(crc.getValue());
            next.setSize(content.length);
            next.setCompressedSize(content.length);
        }
        out.putNextEntry(next);
        out.write(content);
        out.closeEntry();
    }

    /**
     * Drain an input stream fully.
     *
     * @param in stream to read
     * @return all bytes
     * @throws IOException when reading fails
     */
    private static byte[] readAll(InputStream in) throws IOException {
        try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[COPY_BUFFER_BYTES];
            int read = stream.read(buffer);
            while (read > 0) {
                out.write(buffer, 0, read);
                read = stream.read(buffer);
            }
            return out.toByteArray();
        }
    }
}
