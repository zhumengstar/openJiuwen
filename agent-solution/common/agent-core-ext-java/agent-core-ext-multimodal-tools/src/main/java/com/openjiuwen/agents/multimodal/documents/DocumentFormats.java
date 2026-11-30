/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;

import org.apache.poi.poifs.filesystem.POIFSFileSystem;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Document format detection and phase-one capability facts.
 *
 * <p>Detection trusts magic bytes over file names: PDF header, ZIP container with
 * OOXML part probing, and OLE2 with POIFS root entry inspection including the
 * encryption marker. WPS native formats are recognized by extension only and are
 * explicitly unsupported in phase one.</p>
 *
 * @since 0.1.3
 */
public enum DocumentFormats {
    /** Word OOXML document. */
    DOCX,
    /** Excel OOXML workbook. */
    XLSX,
    /** Excel OOXML macro-enabled workbook. */
    XLSM,
    /** Excel legacy binary workbook. */
    XLS,
    /** Word legacy binary document, phase one read-only. */
    DOC,
    /** PowerPoint OOXML presentation. */
    PPTX,
    /** PowerPoint legacy binary presentation. */
    PPT,
    /** PDF document. */
    PDF,
    /** WPS Writer native format, conversion required. */
    WPS,
    /** WPS Spreadsheets native format, conversion required. */
    ET,
    /** WPS Presentation native format, conversion required. */
    DPS,
    /** Not a recognized document format. */
    UNKNOWN;

    private static final byte[] OLE2_MAGIC = {(byte) 0xD0, (byte) 0xCF, (byte) 0x11, (byte) 0xE0, (byte) 0xA1,
            (byte) 0xB1, (byte) 0x1A, (byte) 0xE1};

    /**
     * Detection outcome carrying the encryption marker.
     *
     * @param format      detected format, UNKNOWN when unrecognizable
     * @param isEncrypted whether the container carries an encryption marker
     * @param detail      human readable detection evidence
     */
    public record Detection(DocumentFormats format, boolean isEncrypted, String detail) {
    }

    /**
     * Detect the format of a file by magic bytes with extension fallback.
     *
     * @param file existing regular file
     * @return detection outcome
     * @throws ImageMaterialException with {@code FILE_INVALID} when the file cannot be read
     */
    public static Detection detect(Path file) throws ImageMaterialException {
        byte[] head = readHead(file);
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (head.length >= 5 && head[0] == '%' && head[1] == 'P' && head[2] == 'D' && head[3] == 'F') {
            return new Detection(PDF, false, "magic=%PDF");
        }
        if (head.length >= 4 && head[0] == 'P' && head[1] == 'K' && head[2] == 3 && head[3] == 4) {
            return detectZipContainer(file);
        }
        if (startsWith(head, OLE2_MAGIC)) {
            return detectOle2(file, name);
        }
        return detectByExtension(name);
    }

    /**
     * Read the first eight bytes of a file.
     *
     * @param file existing file
     * @return head bytes, possibly shorter than eight for tiny files
     * @throws ImageMaterialException with {@code FILE_INVALID} on read failure
     */
    private static byte[] readHead(Path file) throws ImageMaterialException {
        try (InputStream in = Files.newInputStream(file)) {
            return in.readNBytes(8);
        } catch (IOException ex) {
            throw new ImageMaterialException(MaterialReasons.FILE_INVALID, "detect", "文件不可读: " + ex.getMessage(), ex);
        }
    }

    /**
     * Probe OOXML part names inside a ZIP container.
     *
     * @param file zip container file
     * @return detection outcome based on part names
     * @throws ImageMaterialException with {@code FILE_INVALID} when the container cannot be opened
     */
    private static Detection detectZipContainer(Path file) throws ImageMaterialException {
        Set<String> markers = scanZipMarkers(file);
        if (markers.contains("word")) {
            return new Detection(DOCX, false, "zip part word/");
        }
        if (markers.contains("xl")) {
            boolean hasVba = markers.contains("vba");
            return new Detection(hasVba ? XLSM : XLSX, false, hasVba ? "zip part xl/ + vbaProject" : "zip part xl/");
        }
        if (markers.contains("ppt")) {
            return new Detection(PPTX, false, "zip part ppt/");
        }
        return new Detection(UNKNOWN, false, "zip 容器但无 OOXML 部件");
    }

    /**
     * Collect the OOXML markers present inside a ZIP container.
     *
     * @param file zip container file
     * @return markers among {@code word}, {@code xl}, {@code vba} and {@code ppt}
     * @throws ImageMaterialException with {@code FILE_INVALID} when the container cannot be opened
     */
    private static Set<String> scanZipMarkers(Path file) throws ImageMaterialException {
        Set<String> markers = new LinkedHashSet<>();
        try (ZipFile zip = new ZipFile(file.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                String entryName = entries.nextElement().getName();
                if (entryName.startsWith("word/")) {
                    markers.add("word");
                }
                if (entryName.startsWith("xl/")) {
                    markers.add("xl");
                    if ("xl/vbaProject.bin".equals(entryName)) {
                        markers.add("vba");
                    }
                }
                if (entryName.startsWith("ppt/")) {
                    markers.add("ppt");
                }
            }
        } catch (IOException ex) {
            throw new ImageMaterialException(MaterialReasons.FILE_INVALID, "detect", "ZIP 容器损坏: " + ex.getMessage(),
                    ex);
        }
        return markers;
    }

    /**
     * Inspect an OLE2 container root entries for legacy formats and encryption.
     *
     * @param file OLE2 file
     * @param name lower case file name for extension hints
     * @return detection outcome
     * @throws ImageMaterialException with {@code FILE_INVALID} when the container cannot be parsed
     */
    private static Detection detectOle2(Path file, String name) throws ImageMaterialException {
        try (POIFSFileSystem fs = new POIFSFileSystem(file.toFile(), true)) {
            if (fs.getRoot().hasEntry("EncryptionInfo")) {
                return new Detection(detectByExtension(name).format(), true, "OLE2 + EncryptionInfo（加密容器）");
            }
            if (fs.getRoot().hasEntry("WordDocument")) {
                return new Detection(DOC, false, "OLE2 root WordDocument");
            }
            if (fs.getRoot().hasEntry("PowerPoint Document")) {
                return new Detection(PPT, false, "OLE2 root PowerPoint Document");
            }
            if (fs.getRoot().hasEntry("Workbook")) {
                return new Detection(XLS, false, "OLE2 root Workbook");
            }
            return new Detection(UNKNOWN, false, "OLE2 容器但根条目无法识别");
        } catch (IOException ex) {
            throw new ImageMaterialException(MaterialReasons.FILE_INVALID, "detect", "OLE2 容器损坏: " + ex.getMessage(),
                    ex);
        }
    }

    /**
     * Fall back to extension mapping for WPS native and unknown files.
     *
     * @param name lower case file name
     * @return detection outcome
     */
    private static Detection detectByExtension(String name) {
        if (name.endsWith(".wps")) {
            return new Detection(WPS, false, "extension .wps");
        }
        if (name.endsWith(".et")) {
            return new Detection(ET, false, "extension .et");
        }
        if (name.endsWith(".dps")) {
            return new Detection(DPS, false, "extension .dps");
        }
        if (name.endsWith(".docx")) {
            return new Detection(DOCX, false, "extension .docx");
        }
        if (name.endsWith(".xlsx")) {
            return new Detection(XLSX, false, "extension .xlsx");
        }
        if (name.endsWith(".xlsm")) {
            return new Detection(XLSM, false, "extension .xlsm");
        }
        if (name.endsWith(".pptx")) {
            return new Detection(PPTX, false, "extension .pptx");
        }
        if (name.endsWith(".pdf")) {
            return new Detection(PDF, false, "extension .pdf");
        }
        return new Detection(UNKNOWN, false, "扩展名与魔数均不识别");
    }

    /**
     * Tell whether phase one can read this format.
     *
     * @return true for the eight supported formats
     */
    public boolean isReadSupported() {
        return this != WPS && this != ET && this != DPS && this != UNKNOWN;
    }

    /**
     * Tell whether this is a WPS native format requiring conversion.
     *
     * @return true for WPS, ET and DPS
     */
    public boolean isWpsNative() {
        return this == WPS || this == ET || this == DPS;
    }

    /**
     * Return the phase one edit family name for facts and errors.
     *
     * @return one of fidelity-zip, sheet, pdf-overlay, legacy-rewrite, read-only,
     *         conversion-required, none
     */
    public String editFamily() {
        return switch (this) {
            case DOCX, PPTX -> "fidelity-zip";
            case XLSX, XLSM, XLS -> "sheet";
            case PDF -> "pdf-overlay";
            case PPT -> "legacy-rewrite";
            case DOC -> "read-only";
            case WPS, ET, DPS -> "conversion-required";
            default -> "none";
        };
    }

    /**
     * Compare a byte prefix against a magic sequence.
     *
     * @param data  head bytes
     * @param magic expected magic
     * @return true when data starts with magic
     */
    private static boolean startsWith(byte[] data, byte[] magic) {
        if (data.length < magic.length) {
            return false;
        }
        for (int i = 0; i < magic.length; i++) {
            if (data[i] != magic[i]) {
                return false;
            }
        }
        return true;
    }
}
