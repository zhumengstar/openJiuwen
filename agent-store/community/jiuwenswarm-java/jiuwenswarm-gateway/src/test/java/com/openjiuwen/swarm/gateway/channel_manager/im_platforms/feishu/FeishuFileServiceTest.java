/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.channel_manager.im_platforms.feishu;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/**
 * 单元测试：{@link FeishuFileService} 的静态辅助方法。
 *
 * <p>对齐 Python {@code feishu_file_service.py} 的行为预期。
 *
 * @since 0.2.0
 */
class FeishuFileServiceTest {

    // ── getFeishuFileType ───────────────────────────────

    @Test
    void getFeishuFileType_opus_returnsOpus() {
        assertEquals("opus", FeishuFileService.getFeishuFileType("file.opus"));
    }

    @Test
    void getFeishuFileType_mp3_returnsStream() {
        assertEquals("stream", FeishuFileService.getFeishuFileType("file.mp3"));
    }

    @Test
    void getFeishuFileType_mp4_returnsMp4() {
        assertEquals("mp4", FeishuFileService.getFeishuFileType("file.mp4"));
    }

    @Test
    void getFeishuFileType_pdf_returnsPdf() {
        assertEquals("pdf", FeishuFileService.getFeishuFileType("file.pdf"));
    }

    @Test
    void getFeishuFileType_doc_returnsDoc() {
        assertEquals("doc", FeishuFileService.getFeishuFileType("file.doc"));
    }

    @Test
    void getFeishuFileType_docx_returnsDoc() {
        assertEquals("doc", FeishuFileService.getFeishuFileType("file.docx"));
    }

    @Test
    void getFeishuFileType_xls_returnsXls() {
        assertEquals("xls", FeishuFileService.getFeishuFileType("file.xls"));
    }

    @Test
    void getFeishuFileType_xlsx_returnsStream() {
        assertEquals("stream", FeishuFileService.getFeishuFileType("file.xlsx"));
    }

    @Test
    void getFeishuFileType_ppt_returnsPpt() {
        assertEquals("ppt", FeishuFileService.getFeishuFileType("file.ppt"));
    }

    @Test
    void getFeishuFileType_pptx_returnsStream() {
        assertEquals("stream", FeishuFileService.getFeishuFileType("file.pptx"));
    }

    @Test
    void getFeishuFileType_unknownExt_returnsStream() {
        assertEquals("stream", FeishuFileService.getFeishuFileType("file.unknownext"));
    }

    @Test
    void getFeishuFileType_noExt_returnsStream() {
        assertEquals("stream", FeishuFileService.getFeishuFileType("file_no_ext"));
    }

    // ── isImageFile / isAudioFile / isVideoFile ─────────

    @Test
    void isImageFile_jpg_returnsTrue() {
        assertTrue(FeishuFileService.isImageFile("photo.jpg"));
    }

    @Test
    void isImageFile_png_returnsTrue() {
        assertTrue(FeishuFileService.isImageFile("photo.png"));
    }

    @Test
    void isImageFile_webp_returnsTrue() {
        assertTrue(FeishuFileService.isImageFile("photo.webp"));
    }

    @Test
    void isImageFile_pdf_returnsFalse() {
        assertFalse(FeishuFileService.isImageFile("doc.pdf"));
    }

    @Test
    void isAudioFile_mp3_returnsTrue() {
        assertTrue(FeishuFileService.isAudioFile("audio.mp3"));
    }

    @Test
    void isAudioFile_opus_returnsTrue() {
        assertTrue(FeishuFileService.isAudioFile("audio.opus"));
    }

    @Test
    void isAudioFile_wav_returnsTrue() {
        assertTrue(FeishuFileService.isAudioFile("audio.wav"));
    }

    @Test
    void isAudioFile_mp4_returnsFalse() {
        assertFalse(FeishuFileService.isAudioFile("video.mp4"));
    }

    @Test
    void isVideoFile_mp4_returnsTrue() {
        assertTrue(FeishuFileService.isVideoFile("video.mp4"));
    }

    @Test
    void isVideoFile_mov_returnsTrue() {
        assertTrue(FeishuFileService.isVideoFile("video.mov"));
    }

    @Test
    void isVideoFile_avi_returnsTrue() {
        assertTrue(FeishuFileService.isVideoFile("video.avi"));
    }

    @Test
    void isVideoFile_mp3_returnsFalse() {
        assertFalse(FeishuFileService.isVideoFile("audio.mp3"));
    }

    // ── detectImageExtension ────────────────────────────

    @Test
    void detectImageExtension_png_returnsPng() {
        byte[] pngHeader = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', (byte) 0x1A, '\n'};
        assertEquals(".png", FeishuFileService.detectImageExtension(pngHeader));
    }

    @Test
    void detectImageExtension_jpeg_returnsJpg() {
        byte[] jpegHeader = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0};
        assertEquals(".jpg", FeishuFileService.detectImageExtension(jpegHeader));
    }

    @Test
    void detectImageExtension_gif_returnsGif() {
        byte[] gifHeader = {'G', 'I', 'F', '8', '9', 'a'};
        assertEquals(".gif", FeishuFileService.detectImageExtension(gifHeader));
    }

    @Test
    void detectImageExtension_webp_returnsWebp() {
        byte[] webpHeader = {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P'};
        assertEquals(".webp", FeishuFileService.detectImageExtension(webpHeader));
    }

    @Test
    void detectImageExtension_bmp_returnsBmp() {
        byte[] bmpHeader = {'B', 'M', 0, 0};
        assertEquals(".bmp", FeishuFileService.detectImageExtension(bmpHeader));
    }

    @Test
    void detectImageExtension_unknown_returnsPngDefault() {
        byte[] unknown = {0x01, 0x02, 0x03, 0x04};
        assertEquals(".png", FeishuFileService.detectImageExtension(unknown));
    }

    @Test
    void detectImageExtension_null_returnsPngDefault() {
        assertEquals(".png", FeishuFileService.detectImageExtension(null));
    }

    @Test
    void detectImageExtension_tooShort_returnsPngDefault() {
        assertEquals(".png", FeishuFileService.detectImageExtension(new byte[]{1, 2}));
    }

    // ── detectAudioExtension ────────────────────────────

    @Test
    void detectAudioExtension_ogg_returnsOpus() {
        byte[] oggHeader = {'O', 'g', 'g', 'S', 0, 0};
        assertEquals(".opus", FeishuFileService.detectAudioExtension(oggHeader));
    }

    @Test
    void detectAudioExtension_id3_returnsMp3() {
        byte[] id3Header = {'I', 'D', '3', 0x04};
        assertEquals(".mp3", FeishuFileService.detectAudioExtension(id3Header));
    }

    @Test
    void detectAudioExtension_flac_returnsFlac() {
        byte[] flacHeader = {'f', 'L', 'a', 'C', 0, 0};
        assertEquals(".flac", FeishuFileService.detectAudioExtension(flacHeader));
    }

    @Test
    void detectAudioExtension_wav_returnsWav() {
        byte[] wavHeader = {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'A', 'V', 'E'};
        assertEquals(".wav", FeishuFileService.detectAudioExtension(wavHeader));
    }

    @Test
    void detectAudioExtension_mp3Frame_returnsMp3() {
        // FF FB 是合法的 MP3 frame header（0xFB & 0xE0 == 0xE0）
        byte[] mp3FrameHeader = {(byte) 0xFF, (byte) 0xFB, 0, 0};
        assertEquals(".mp3", FeishuFileService.detectAudioExtension(mp3FrameHeader));
    }

    @Test
    void detectAudioExtension_unknown_returnsOpusDefault() {
        byte[] unknown = {0x01, 0x02, 0x03, 0x04};
        assertEquals(".opus", FeishuFileService.detectAudioExtension(unknown));
    }

    @Test
    void detectAudioExtension_null_returnsOpusDefault() {
        assertEquals(".opus", FeishuFileService.detectAudioExtension(null));
    }

    @Test
    void detectAudioExtension_tooShort_returnsOpusDefault() {
        assertEquals(".opus", FeishuFileService.detectAudioExtension(new byte[]{1, 2}));
    }

    // ── detectVideoExtension ────────────────────────────

    @Test
    void detectVideoExtension_mp4_returnsMp4() {
        // 需要 12 字节，offset 4 处是 "ftyp"
        byte[] mp4Header = {0, 0, 0, 0, 'f', 't', 'y', 'p', 0, 0, 0, 0};
        assertEquals(".mp4", FeishuFileService.detectVideoExtension(mp4Header));
    }

    @Test
    void detectVideoExtension_avi_returnsAvi() {
        byte[] aviHeader = {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'A', 'V', 'I', ' '};
        assertEquals(".avi", FeishuFileService.detectVideoExtension(aviHeader));
    }

    @Test
    void detectVideoExtension_mkv_returnsMkv() {
        byte[] mkvHeader = {(byte) 0x1A, (byte) 0x45, (byte) 0xDF, (byte) 0xA3, 0, 0, 0, 0, 0, 0, 0, 0};
        assertEquals(".mkv", FeishuFileService.detectVideoExtension(mkvHeader));
    }

    @Test
    void detectVideoExtension_unknown_returnsMp4Default() {
        byte[] unknown = {0, 0, 0, 0, 0x01, 0x02, 0x03, 0x04, 0, 0, 0, 0};
        assertEquals(".mp4", FeishuFileService.detectVideoExtension(unknown));
    }

    @Test
    void detectVideoExtension_null_returnsMp4Default() {
        assertEquals(".mp4", FeishuFileService.detectVideoExtension(null));
    }

    @Test
    void detectVideoExtension_tooShort_returnsMp4Default() {
        assertEquals(".mp4", FeishuFileService.detectVideoExtension(new byte[]{0, 0, 0}));
    }

    // ── generateLocalFilename ──────────────────────────

    @Test
    void generateFilename_withExtension_returnsFullFilename() {
        String result = FeishuFileService.generateLocalFilename("msg001", "key_abc", "original.png", ".png");
        assertEquals("msg001_key_abc.png", result);
    }

    @Test
    void generateFilename_noExtension_derivesFromOriginalName() {
        String result = FeishuFileService.generateLocalFilename("msg001", "key_abc", "original.jpg", null);
        assertEquals("msg001_key_abc.jpg", result);
    }

    @Test
    void generateFilename_extensionWithoutDot_addsDot() {
        String result = FeishuFileService.generateLocalFilename("msg001", "key_abc", "file.txt", "pdf");
        assertEquals("msg001_key_abc.pdf", result);
    }

    @Test
    void generateFilename_specialCharsInKey_sanitized() {
        // @ # $ % 都不是 [a-zA-Z0-9_-]，各自替换为下划线
        String result = FeishuFileService.generateLocalFilename("msg001", "key@#$%abc", null, ".png");
        assertEquals("msg001_key____abc.png", result);
    }

    @Test
    void generateFilename_nullKey_usesUnknown() {
        String result = FeishuFileService.generateLocalFilename("msg001", null, null, ".png");
        assertEquals("msg001_unknown.png", result);
    }

    @Test
    void generateFilename_noExtensionAndNoOriginalName_returnsWithoutExt() {
        String result = FeishuFileService.generateLocalFilename("msg001", "key_abc", null, null);
        assertEquals("msg001_key_abc", result);
    }

    // ── guessMimeType ───────────────────────────────────

    @Test
    void guessMimeType_jpg_returnsImageJpeg() {
        assertEquals("image/jpeg", FeishuFileService.guessMimeType("photo.jpg"));
    }

    @Test
    void guessMimeType_png_returnsImagePng() {
        assertEquals("image/png", FeishuFileService.guessMimeType("photo.png"));
    }

    @Test
    void guessMimeType_mp3_returnsAudioMpeg() {
        assertEquals("audio/mpeg", FeishuFileService.guessMimeType("audio.mp3"));
    }

    @Test
    void guessMimeType_pdf_returnsApplicationPdf() {
        assertEquals("application/pdf", FeishuFileService.guessMimeType("doc.pdf"));
    }

    @Test
    void guessMimeType_null_returnsOctetStream() {
        assertEquals("application/octet-stream", FeishuFileService.guessMimeType(null));
    }

    @Test
    void guessMimeType_empty_returnsOctetStream() {
        assertEquals("application/octet-stream", FeishuFileService.guessMimeType(""));
    }
}
