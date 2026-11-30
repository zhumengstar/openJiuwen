/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.material;

/**
 * Minimal EXIF orientation reader for JPEG bytes.
 *
 * <p>Scans JPEG segments for the first {@code APP1} Exif payload and reads tag
 * {@code 0x0112} from IFD0. Malformed or missing metadata degrades to orientation
 * 1 instead of failing the load.</p>
 *
 * @since 0.1.3
 */
public final class ExifOrientation {
    private static final int MARKER_PREFIX = 0xFF;
    private static final int MARKER_SOI = 0xD8;
    private static final int MARKER_SOS = 0xDA;
    private static final int MARKER_EOI = 0xD9;
    private static final int MARKER_APP1 = 0xE1;
    private static final int TIFF_MAGIC = 42;
    private static final int TAG_ORIENTATION = 0x0112;
    private static final int TYPE_SHORT = 3;
    private static final int IFD_ENTRY_BYTES = 12;

    /**
     * Static EXIF orientation parser; instantiation is not meaningful.
     */
    private ExifOrientation() {
    }

    /**
     * Read the EXIF orientation from raw image bytes.
     *
     * @param data raw file bytes, may be any format
     * @return orientation 1..8; 1 when absent, not JPEG or malformed
     */
    public static int read(byte[] data) {
        int tiffBase = findExifTiffBase(data);
        if (tiffBase < 0) {
            return 1;
        }
        return readOrientationFromTiff(data, tiffBase);
    }

    /**
     * Locate the TIFF header of the first Exif APP1 segment.
     *
     * @param data raw JPEG bytes
     * @return absolute offset of the TIFF header, or -1 when absent
     */
    private static int findExifTiffBase(byte[] data) {
        if (data == null || data.length < 4 || (data[0] & 0xFF) != MARKER_PREFIX || (data[1] & 0xFF) != MARKER_SOI) {
            return -1;
        }
        int pos = 2;
        while (pos + 4 <= data.length && (data[pos] & 0xFF) == MARKER_PREFIX) {
            int marker = data[pos + 1] & 0xFF;
            if (marker == MARKER_PREFIX) {
                pos++;
                continue;
            }
            if (marker == MARKER_SOS || marker == MARKER_EOI) {
                return -1;
            }
            int segmentLength = ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
            if (segmentLength < 2 || pos + 2 + segmentLength > data.length) {
                return -1;
            }
            if (marker == MARKER_APP1 && segmentLength >= 10 && hasExifHeader(data, pos + 4)) {
                return pos + 10;
            }
            pos += 2 + segmentLength;
        }
        return -1;
    }

    /**
     * Check the six byte Exif identifier at the segment payload start.
     *
     * @param data   raw bytes
     * @param offset payload offset
     * @return true when the payload starts with the Exif header
     */
    private static boolean hasExifHeader(byte[] data, int offset) {
        return data[offset] == 'E' && data[offset + 1] == 'x' && data[offset + 2] == 'i' && data[offset + 3] == 'f'
                && data[offset + 4] == 0 && data[offset + 5] == 0;
    }

    /**
     * Read the orientation tag from the IFD0 of a TIFF structure.
     *
     * @param data raw bytes
     * @param base absolute offset of the TIFF header
     * @return orientation 1..8; 1 when the structure is malformed
     */
    private static int readOrientationFromTiff(byte[] data, int base) {
        if (base + 8 > data.length) {
            return 1;
        }
        boolean isLittleEndian;
        if (data[base] == 'I' && data[base + 1] == 'I') {
            isLittleEndian = true;
        } else if (data[base] == 'M' && data[base + 1] == 'M') {
            isLittleEndian = false;
        } else {
            return 1;
        }
        if (readU16(data, base + 2, isLittleEndian) != TIFF_MAGIC) {
            return 1;
        }
        int ifd = (int) (base + readU32(data, base + 4, isLittleEndian));
        if (ifd < base || ifd + 2 > data.length) {
            return 1;
        }
        int entryCount = readU16(data, ifd, isLittleEndian);
        if (ifd + 2 + entryCount * IFD_ENTRY_BYTES > data.length) {
            return 1;
        }
        return scanIfdEntries(data, ifd, entryCount, isLittleEndian);
    }

    /**
     * Scan IFD0 entries for the orientation tag.
     *
     * @param data           raw bytes
     * @param ifd            absolute offset of the IFD
     * @param entryCount     number of IFD entries
     * @param isLittleEndian byte order of the TIFF structure
     * @return orientation 1..8; 1 when absent or out of range
     */
    private static int scanIfdEntries(byte[] data, int ifd, int entryCount, boolean isLittleEndian) {
        for (int i = 0; i < entryCount; i++) {
            int entry = ifd + 2 + i * IFD_ENTRY_BYTES;
            if (readU16(data, entry, isLittleEndian) != TAG_ORIENTATION) {
                continue;
            }
            int type = readU16(data, entry + 2, isLittleEndian);
            int value = type == TYPE_SHORT
                    ? readU16(data, entry + 8, isLittleEndian)
                    : (int) readU32(data, entry + 8, isLittleEndian);
            return value >= 1 && value <= 8 ? value : 1;
        }
        return 1;
    }

    /**
     * Read an unsigned 16 bit value.
     *
     * @param data           raw bytes
     * @param offset         absolute offset
     * @param isLittleEndian byte order
     * @return the 16 bit value as int
     */
    private static int readU16(byte[] data, int offset, boolean isLittleEndian) {
        int first = data[offset] & 0xFF;
        int second = data[offset + 1] & 0xFF;
        return isLittleEndian ? (second << 8) | first : (first << 8) | second;
    }

    /**
     * Read an unsigned 32 bit value.
     *
     * @param data           raw bytes
     * @param offset         absolute offset
     * @param isLittleEndian byte order
     * @return the 32 bit value as long
     */
    private static long readU32(byte[] data, int offset, boolean isLittleEndian) {
        long value = 0L;
        for (int i = 0; i < 4; i++) {
            int b = data[isLittleEndian ? offset + 3 - i : offset + i] & 0xFF;
            value = (value << 8) | b;
        }
        return value;
    }
}
