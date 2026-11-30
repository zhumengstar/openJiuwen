/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.channel_manager.im_platforms.wechat;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.common.schema.EventType;
import com.openjiuwen.swarm.common.schema.Message;

/**
 * 单元测试：{@link WechatChannel} 的静态方法。
 *
 * <p>对齐 Python {@code wechat_channel.py} 中纯逻辑函数的行为预期。
 *
 * @since 0.2.0
 */
class WechatChannelTest {

    // ── chunkText ──────────────────────────────────────

    @Test
    void chunkText_null_returnsEmpty() {
        assertTrue(WechatChannel.chunkText(null, 100).isEmpty());
    }

    @Test
    void chunkText_empty_returnsEmpty() {
        assertTrue(WechatChannel.chunkText("", 100).isEmpty());
    }

    @Test
    void chunkText_shortText_returnsSingleChunk() {
        List<String> chunks = WechatChannel.chunkText("hello", 100);
        assertEquals(1, chunks.size());
        assertEquals("hello", chunks.get(0));
    }

    @Test
    void chunkText_exactMaxLen_returnsSingleChunk() {
        List<String> chunks = WechatChannel.chunkText("abcde", 5);
        assertEquals(1, chunks.size());
        assertEquals("abcde", chunks.get(0));
    }

    @Test
    void chunkText_longText_hardCut() {
        // 没有可用的换行或空格，按 maxLen 硬切
        List<String> chunks = WechatChannel.chunkText("abcdefghij", 4);
        assertFalse(chunks.isEmpty());
        // 每段不超过 maxLen
        for (String c : chunks) {
            assertTrue(c.length() <= 4);
        }
    }

    @Test
    void chunkText_breaksOnDoubleNewline() {
        String text = "line1\n\nline2\n\nline3";
        List<String> chunks = WechatChannel.chunkText(text, 12);
        // 应该在 \n\n 处断行
        assertTrue(chunks.size() >= 2);
    }

    @Test
    void chunkText_breaksOnSingleNewline() {
        String text = "line1\nline2\nline3";
        List<String> chunks = WechatChannel.chunkText(text, 10);
        assertTrue(chunks.size() >= 2);
    }

    @Test
    void chunkText_breaksOnSpace() {
        String text = "word1 word2 word3 word4 word5";
        List<String> chunks = WechatChannel.chunkText(text, 15);
        assertTrue(chunks.size() >= 2);
        for (String c : chunks) {
            assertTrue(c.length() <= 15);
        }
    }

    @Test
    void chunkText_reassemblesToOriginal() {
        String text = "第一段内容\n\n第二段内容\n\n第三段内容";
        List<String> chunks = WechatChannel.chunkText(text, 10);
        assertEquals(text, String.join("", chunks));
    }

    // ── stripBase64Payload ─────────────────────────────

    @Test
    void stripBase64Payload_null_returnsEmpty() {
        assertEquals("", WechatChannel.stripBase64Payload(null));
    }

    @Test
    void stripBase64Payload_noWhitespace_returnsSame() {
        assertEquals("abc123", WechatChannel.stripBase64Payload("abc123"));
    }

    @Test
    void stripBase64Payload_withWhitespace_stripsAll() {
        assertEquals("abc123", WechatChannel.stripBase64Payload(" a b c \n 1 2 3 \t"));
    }

    @Test
    void stripBase64Payload_empty_returnsEmpty() {
        assertEquals("", WechatChannel.stripBase64Payload(""));
    }

    // ── payloadFromPossibleBase64Text ──────────────────

    @Test
    void payloadFromPossibleBase64Text_null_returnsNull() {
        assertNull(WechatChannel.payloadFromPossibleBase64Text(null));
    }

    @Test
    void payloadFromPossibleBase64Text_tooShort_returnsNull() {
        assertNull(WechatChannel.payloadFromPossibleBase64Text("abc"));
    }

    @Test
    void payloadFromPossibleBase64Text_validHttpUrl_returnsDecodedText() {
        String url = "https://example.com/qr";
        String b64 = Base64.getEncoder().encodeToString(url.getBytes(StandardCharsets.UTF_8));
        assertEquals(url, WechatChannel.payloadFromPossibleBase64Text(b64));
    }

    @Test
    void payloadFromPossibleBase64Text_validWeixinUrl_returnsDecodedText() {
        String url = "weixin://wxlogin";
        String b64 = Base64.getEncoder().encodeToString(url.getBytes(StandardCharsets.UTF_8));
        assertEquals(url, WechatChannel.payloadFromPossibleBase64Text(b64));
    }

    @Test
    void payloadFromPossibleBase64Text_nonUrlContent_returnsNull() {
        // 解码后不以 http:// https:// weixin:// 开头
        String text = "hello world";
        String b64 = Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
        assertNull(WechatChannel.payloadFromPossibleBase64Text(b64));
    }

    @Test
    void payloadFromPossibleBase64Text_invalidBase64_returnsNull() {
        assertNull(WechatChannel.payloadFromPossibleBase64Text("!!!not_base64!!!"));
    }

    @Test
    void payloadFromPossibleBase64Text_tooLarge_returnsNull() {
        // 构造一个解码后超过 8192 字节的 base64 字符串
        byte[] big = new byte[8200];
        java.util.Arrays.fill(big, (byte) 'x');
        String b64 = Base64.getEncoder().encodeToString(big);
        assertNull(WechatChannel.payloadFromPossibleBase64Text(b64));
    }

    // ── guessImageMimeFromBytes ────────────────────────

    @Test
    void guessImageMimeFromBytes_null_returnsNull() {
        assertNull(WechatChannel.guessImageMimeFromBytes(null));
    }

    @Test
    void guessImageMimeFromBytes_tooShort_returnsNull() {
        assertNull(WechatChannel.guessImageMimeFromBytes(new byte[]{1, 2, 3}));
    }

    @Test
    void guessImageMimeFromBytes_png_returnsImagePng() {
        byte[] head = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', (byte) 0x1A, '\n', 0, 0, 0, 0};
        assertEquals("image/png", WechatChannel.guessImageMimeFromBytes(head));
    }

    @Test
    void guessImageMimeFromBytes_jpeg_returnsImageJpeg() {
        byte[] head = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 0, 0, 0, 0, 0, 0, 0};
        assertEquals("image/jpeg", WechatChannel.guessImageMimeFromBytes(head));
    }

    @Test
    void guessImageMimeFromBytes_gif87a_returnsImageGif() {
        byte[] head = "GIF87a".getBytes();
        byte[] padded = new byte[12];
        System.arraycopy(head, 0, padded, 0, 6);
        assertEquals("image/gif", WechatChannel.guessImageMimeFromBytes(padded));
    }

    @Test
    void guessImageMimeFromBytes_gif89a_returnsImageGif() {
        byte[] head = "GIF89a".getBytes();
        byte[] padded = new byte[12];
        System.arraycopy(head, 0, padded, 0, 6);
        assertEquals("image/gif", WechatChannel.guessImageMimeFromBytes(padded));
    }

    @Test
    void guessImageMimeFromBytes_webp_returnsImageWebp() {
        byte[] head = new byte[12];
        System.arraycopy("RIFF".getBytes(), 0, head, 0, 4);
        System.arraycopy("WEBP".getBytes(), 0, head, 8, 4);
        assertEquals("image/webp", WechatChannel.guessImageMimeFromBytes(head));
    }

    @Test
    void guessImageMimeFromBytes_unknown_returnsNull() {
        byte[] head = new byte[12];
        assertEquals(null, WechatChannel.guessImageMimeFromBytes(head));
    }

    // ── isPlausibleRasterImage ─────────────────────────

    @Test
    void isPlausibleRasterImage_nullMime_returnsFalse() {
        assertFalse(WechatChannel.isPlausibleRasterImage(null, new byte[100]));
    }

    @Test
    void isPlausibleRasterImage_nullRaw_returnsFalse() {
        assertFalse(WechatChannel.isPlausibleRasterImage("image/png", null));
    }

    @Test
    void isPlausibleRasterImage_pngTooSmall_returnsFalse() {
        assertFalse(WechatChannel.isPlausibleRasterImage("image/png", new byte[32]));
    }

    @Test
    void isPlausibleRasterImage_pngValid_returnsTrue() {
        // 构造一个最小的合法 PNG：签名 + IHDR 块
        byte[] raw = new byte[64];
        raw[0] = (byte) 0x89; raw[1] = 'P'; raw[2] = 'N'; raw[3] = 'G';
        raw[4] = '\r'; raw[5] = '\n'; raw[6] = (byte) 0x1A; raw[7] = '\n';
        // offset 12: IHDR
        raw[12] = 'I'; raw[13] = 'H'; raw[14] = 'D'; raw[15] = 'R';
        // offset 16-19: width = 1
        raw[16] = 0; raw[17] = 0; raw[18] = 0; raw[19] = 1;
        // offset 20-23: height = 1
        raw[20] = 0; raw[21] = 0; raw[22] = 0; raw[23] = 1;
        assertTrue(WechatChannel.isPlausibleRasterImage("image/png", raw));
    }

    @Test
    void isPlausibleRasterImage_pngInvalidWidth_returnsFalse() {
        byte[] raw = new byte[64];
        raw[0] = (byte) 0x89; raw[1] = 'P'; raw[2] = 'N'; raw[3] = 'G';
        raw[4] = '\r'; raw[5] = '\n'; raw[6] = (byte) 0x1A; raw[7] = '\n';
        raw[12] = 'I'; raw[13] = 'H'; raw[14] = 'D'; raw[15] = 'R';
        // width = 0 (非法)
        raw[16] = 0; raw[17] = 0; raw[18] = 0; raw[19] = 0;
        raw[20] = 0; raw[21] = 0; raw[22] = 0; raw[23] = 1;
        assertFalse(WechatChannel.isPlausibleRasterImage("image/png", raw));
    }

    @Test
    void isPlausibleRasterImage_pngWidthTooLarge_returnsFalse() {
        byte[] raw = new byte[64];
        raw[0] = (byte) 0x89; raw[1] = 'P'; raw[2] = 'N'; raw[3] = 'G';
        raw[4] = '\r'; raw[5] = '\n'; raw[6] = (byte) 0x1A; raw[7] = '\n';
        raw[12] = 'I'; raw[13] = 'H'; raw[14] = 'D'; raw[15] = 'R';
        // width = 5000 (超过 4096 上限)
        raw[16] = 0; raw[17] = 0; raw[18] = (byte) 0x88; raw[19] = (byte) 0xB8;
        raw[20] = 0; raw[21] = 0; raw[22] = 0; raw[23] = 1;
        assertFalse(WechatChannel.isPlausibleRasterImage("image/png", raw));
    }

    @Test
    void isPlausibleRasterImage_jpegTooSmall_returnsFalse() {
        assertFalse(WechatChannel.isPlausibleRasterImage("image/jpeg", new byte[50]));
    }

    @Test
    void isPlausibleRasterImage_jpegValidSize_returnsTrue() {
        assertTrue(WechatChannel.isPlausibleRasterImage("image/jpeg", new byte[100]));
    }

    @Test
    void isPlausibleRasterImage_gifTooSmall_returnsFalse() {
        assertFalse(WechatChannel.isPlausibleRasterImage("image/gif", new byte[40]));
    }

    @Test
    void isPlausibleRasterImage_gifValidSize_returnsTrue() {
        assertTrue(WechatChannel.isPlausibleRasterImage("image/gif", new byte[80]));
    }

    @Test
    void isPlausibleRasterImage_webpTooSmall_returnsFalse() {
        assertFalse(WechatChannel.isPlausibleRasterImage("image/webp", new byte[32]));
    }

    @Test
    void isPlausibleRasterImage_webpValidSize_returnsTrue() {
        assertTrue(WechatChannel.isPlausibleRasterImage("image/webp", new byte[64]));
    }

    @Test
    void isPlausibleRasterImage_unknownMime_returnsFalse() {
        assertFalse(WechatChannel.isPlausibleRasterImage("image/bmp", new byte[100]));
    }

    // ── coerceBase64ImageToDataUrl ─────────────────────

    @Test
    void coerceBase64ImageToDataUrl_null_returnsNull() {
        assertNull(WechatChannel.coerceBase64ImageToDataUrl(null));
    }

    @Test
    void coerceBase64ImageToDataUrl_emptyString_returnsNull() {
        assertNull(WechatChannel.coerceBase64ImageToDataUrl(""));
    }

    @Test
    void coerceBase64ImageToDataUrl_httpUrl_returnsNull() {
        assertNull(WechatChannel.coerceBase64ImageToDataUrl("https://example.com/img.png"));
    }

    @Test
    void coerceBase64ImageToDataUrl_invalidBase64_returnsNull() {
        assertNull(WechatChannel.coerceBase64ImageToDataUrl("!!!notbase64!!!"));
    }

    @Test
    void coerceBase64ImageToDataUrl_validPngBase64_returnsDataUrl() {
        // 构造一个最小的合法 PNG
        byte[] png = new byte[64];
        png[0] = (byte) 0x89; png[1] = 'P'; png[2] = 'N'; png[3] = 'G';
        png[4] = '\r'; png[5] = '\n'; png[6] = (byte) 0x1A; png[7] = '\n';
        png[12] = 'I'; png[13] = 'H'; png[14] = 'D'; png[15] = 'R';
        png[16] = 0; png[17] = 0; png[18] = 0; png[19] = 1;
        png[20] = 0; png[21] = 0; png[22] = 0; png[23] = 1;
        String b64 = Base64.getEncoder().encodeToString(png);
        String result = WechatChannel.coerceBase64ImageToDataUrl(b64);
        assertNotNull(result);
        assertTrue(result.startsWith("data:image/png;base64,"));
    }

    @Test
    void coerceBase64ImageToDataUrl_dataUrlInput_returnsNormalizedDataUrl() {
        // 输入已经是 data URL 格式
        byte[] png = new byte[64];
        png[0] = (byte) 0x89; png[1] = 'P'; png[2] = 'N'; png[3] = 'G';
        png[4] = '\r'; png[5] = '\n'; png[6] = (byte) 0x1A; png[7] = '\n';
        png[12] = 'I'; png[13] = 'H'; png[14] = 'D'; png[15] = 'R';
        png[16] = 0; png[17] = 0; png[18] = 0; png[19] = 1;
        png[20] = 0; png[21] = 0; png[22] = 0; png[23] = 1;
        String b64 = Base64.getEncoder().encodeToString(png);
        String input = "data:image/png;base64," + b64;
        String result = WechatChannel.coerceBase64ImageToDataUrl(input);
        assertNotNull(result);
        assertTrue(result.startsWith("data:image/png;base64,"));
    }

    @Test
    void coerceBase64ImageToDataUrl_nonImageBase64_returnsNull() {
        // 解码后不是图片头
        byte[] data = "hello world text".getBytes(StandardCharsets.UTF_8);
        String b64 = Base64.getEncoder().encodeToString(data);
        assertNull(WechatChannel.coerceBase64ImageToDataUrl(b64));
    }

    // ── asQrImgContentString ───────────────────────────

    @Test
    void asQrImgContentString_null_returnsEmpty() {
        assertEquals("", WechatChannel.asQrImgContentString(null));
    }

    @Test
    void asQrImgContentString_string_returnsStripped() {
        assertEquals("hello", WechatChannel.asQrImgContentString("  hello  "));
    }

    @Test
    void asQrImgContentString_emptyString_returnsEmpty() {
        assertEquals("", WechatChannel.asQrImgContentString(""));
    }

    @Test
    void asQrImgContentString_blankString_returnsEmpty() {
        assertEquals("", WechatChannel.asQrImgContentString("   "));
    }

    @Test
    void asQrImgContentString_byteArray_returnsBase64() {
        byte[] data = {1, 2, 3};
        String expected = Base64.getEncoder().encodeToString(data);
        assertEquals(expected, WechatChannel.asQrImgContentString(data));
    }

    @Test
    void asQrImgContentString_intList_returnsBase64() {
        List<Integer> list = List.of(65, 66, 67);
        String result = WechatChannel.asQrImgContentString(list);
        assertEquals(Base64.getEncoder().encodeToString(new byte[]{65, 66, 67}), result);
    }

    @Test
    void asQrImgContentString_emptyList_returnsEmpty() {
        assertEquals("", WechatChannel.asQrImgContentString(List.of()));
    }

    @Test
    void asQrImgContentString_otherType_returnsEmpty() {
        assertEquals("", WechatChannel.asQrImgContentString(42));
    }

    // ── buildWechatQrDisplay ───────────────────────────

    @Test
    void buildWechatQrDisplay_null_returnsNull() {
        assertNull(WechatChannel.buildWechatQrDisplay(null));
    }

    @Test
    void buildWechatQrDisplay_emptyMap_returnsNull() {
        assertNull(WechatChannel.buildWechatQrDisplay(new LinkedHashMap<>()));
    }

    @Test
    void buildWechatQrDisplay_httpUrlImg_returnsUrlKind() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("qrcode_img_content", "https://example.com/qr.png");
        Map<String, Object> result = WechatChannel.buildWechatQrDisplay(data);
        assertNotNull(result);
        assertEquals("url", result.get("kind"));
        assertEquals("https://example.com/qr.png", result.get("value"));
    }

    @Test
    void buildWechatQrDisplay_qrcodeUrl_returnsUrlKind() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("qrcode", "https://example.com/qr");
        Map<String, Object> result = WechatChannel.buildWechatQrDisplay(data);
        assertNotNull(result);
        assertEquals("url", result.get("kind"));
        assertEquals("https://example.com/qr", result.get("value"));
    }

    @Test
    void buildWechatQrDisplay_qrcodeText_returnsTextKind() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("qrcode", "some_qr_token_string");
        Map<String, Object> result = WechatChannel.buildWechatQrDisplay(data);
        assertNotNull(result);
        assertEquals("text", result.get("kind"));
        assertEquals("some_qr_token_string", result.get("value"));
    }

    @Test
    void buildWechatQrDisplay_validBase64PngImg_returnsDataUrlKind() {
        // 构造一个最小的合法 PNG
        byte[] png = new byte[64];
        png[0] = (byte) 0x89; png[1] = 'P'; png[2] = 'N'; png[3] = 'G';
        png[4] = '\r'; png[5] = '\n'; png[6] = (byte) 0x1A; png[7] = '\n';
        png[12] = 'I'; png[13] = 'H'; png[14] = 'D'; png[15] = 'R';
        png[16] = 0; png[17] = 0; png[18] = 0; png[19] = 1;
        png[20] = 0; png[21] = 0; png[22] = 0; png[23] = 1;
        String b64 = Base64.getEncoder().encodeToString(png);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("qrcode_img_content", b64);
        Map<String, Object> result = WechatChannel.buildWechatQrDisplay(data);
        assertNotNull(result);
        assertEquals("data_url", result.get("kind"));
        assertTrue(((String) result.get("value")).startsWith("data:image/png;base64,"));
    }

    @Test
    void buildWechatQrDisplay_base64EncodedUrl_returnsEncodeKind() {
        // img_content 是 base64 编码的 URL（非图片），应走 encode 分支
        String url = "https://example.com/qr_login";
        String b64 = Base64.getEncoder().encodeToString(url.getBytes(StandardCharsets.UTF_8));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("qrcode_img_content", b64);
        Map<String, Object> result = WechatChannel.buildWechatQrDisplay(data);
        assertNotNull(result);
        assertEquals("encode", result.get("kind"));
        assertEquals(url, result.get("value"));
    }

    // ── formatToolResultMessage ─────────────────────────

    @Test
    void formatToolResultMessage_null_returnsDefaultText() {
        // null payload 走 early return，不经过 strip()，保留尾部 \n
        assertEquals("[工具结果] 结果\n", WechatChannel.formatToolResultMessage(null));
    }

    @Test
    void formatToolResultMessage_withToolNameAndResult_returnsFormatted() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tool_name", "search");
        payload.put("result", "found it");
        assertEquals("[search] 结果\nfound it", WechatChannel.formatToolResultMessage(payload));
    }

    @Test
    void formatToolResultMessage_withNameKey_returnsFormatted() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "calculator");
        payload.put("result", "42");
        assertEquals("[calculator] 结果\n42", WechatChannel.formatToolResultMessage(payload));
    }

    @Test
    void formatToolResultMessage_noToolName_returnsDefaultName() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("result", "data");
        assertEquals("[工具结果] 结果\ndata", WechatChannel.formatToolResultMessage(payload));
    }

    @Test
    void formatToolResultMessage_mapResult_returnsJsonString() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tool_name", "search");
        Map<String, Object> resultMap = new LinkedHashMap<>();
        resultMap.put("key", "value");
        payload.put("result", resultMap);
        String formatted = WechatChannel.formatToolResultMessage(payload);
        assertTrue(formatted.startsWith("[search] 结果\n"));
        assertTrue(formatted.contains("\"key\""));
        assertTrue(formatted.contains("\"value\""));
    }

    @Test
    void formatToolResultMessage_nullResult_returnsEmptyResult() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tool_name", "search");
        payload.put("result", null);
        assertEquals("[search] 结果", WechatChannel.formatToolResultMessage(payload));
    }

    // ── clearWechatBoundSession ─────────────────────────

    @Test
    void clearWechatBoundSession_clearsTokenAndIlinkFields() {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("bot_token", "tok_abc");
        conf.put("ilink_bot_id", "bot123");
        conf.put("ilink_user_id", "user456");
        conf.put("other_field", "preserved");
        // 使用不存在的凭据路径，避免删除真实文件
        conf.put("credential_file", "/tmp/nonexistent_wx_test_creds_xyz.json");

        Map<String, Object> result = WechatChannel.clearWechatBoundSession(conf);

        assertEquals("", result.get("bot_token"));
        assertEquals("", result.get("ilink_bot_id"));
        assertEquals("", result.get("ilink_user_id"));
        assertEquals("preserved", result.get("other_field"));
    }

    @Test
    void clearWechatBoundSession_noCredentialFile_usesDefaultAndStillClears() {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("bot_token", "tok_abc");

        Map<String, Object> result = WechatChannel.clearWechatBoundSession(conf);

        assertEquals("", result.get("bot_token"));
        // credential_file 默认路径指向 ~/.wx-ai-bridge/credentials.json
        // 测试环境下该文件不存在，不会报错
    }

    @Test
    void clearWechatBoundSession_returnsNewMapInstance() {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("bot_token", "tok_abc");
        conf.put("credential_file", "/tmp/nonexistent_wx_test_creds_xyz.json");

        Map<String, Object> result = WechatChannel.clearWechatBoundSession(conf);

        assertNotSame(conf, result);
    }

    // ── extractContent ────────────────────────────────

    @Test
    void extractContent_chatError_returnsErrorWithWarning() {
        Message msg = new Message();
        msg.setType("event");
        msg.setEventType(EventType.CHAT_ERROR);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("error", "request failed");
        msg.setPayload(payload);
        assertEquals("⚠️ request failed", WechatChannel.extractContent(msg));
    }

    @Test
    void extractContent_heartbeatRelay_returnsHeartbeat() {
        Message msg = new Message();
        msg.setType("event");
        msg.setEventType(EventType.HEARTBEAT_RELAY);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("heartbeat", "ping");
        msg.setPayload(payload);
        assertEquals("ping", WechatChannel.extractContent(msg));
    }

    @Test
    void extractContent_paramsContent_returnsFromParams() {
        Message msg = new Message();
        msg.setType("res");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("content", "from params");
        msg.setParams(params);
        assertEquals("from params", WechatChannel.extractContent(msg));
    }

    @Test
    void extractContent_payloadContent_returnsFromPayload() {
        Message msg = new Message();
        msg.setType("res");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", "from payload");
        msg.setPayload(payload);
        assertEquals("from payload", WechatChannel.extractContent(msg));
    }

    @Test
    void extractContent_contentMapWithOutput_returnsOutputValue() {
        Message msg = new Message();
        msg.setType("res");
        Map<String, Object> contentMap = new LinkedHashMap<>();
        contentMap.put("output", "inner output");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", contentMap);
        msg.setPayload(payload);
        assertEquals("inner output", WechatChannel.extractContent(msg));
    }

    @Test
    void extractContent_noContent_returnsEmpty() {
        Message msg = new Message();
        msg.setType("res");
        msg.setPayload(new LinkedHashMap<>());
        assertEquals("", WechatChannel.extractContent(msg));
    }

    @Test
    void extractContent_nullPayloadNullParams_returnsEmpty() {
        Message msg = new Message();
        assertEquals("", WechatChannel.extractContent(msg));
    }

    // ── parseItemList ──────────────────────────────────

    @Test
    void parseItemList_textItem_returnsText() {
        Map<String, Object> textItem = new LinkedHashMap<>();
        textItem.put("type", 1);
        Map<String, Object> textPart = new LinkedHashMap<>();
        textPart.put("text", "hello world");
        textItem.put("text_item", textPart);
        String[] result = WechatChannel.parseItemList(List.of(textItem));
        assertEquals("hello world", result[0]);
        assertEquals("", result[1]);
    }

    @Test
    void parseItemList_multipleTextItems_joinsWithNewline() {
        Map<String, Object> item1 = new LinkedHashMap<>();
        item1.put("type", 1);
        item1.put("text_item", Map.of("text", "line1"));
        Map<String, Object> item2 = new LinkedHashMap<>();
        item2.put("type", 1);
        item2.put("text_item", Map.of("text", "line2"));
        String[] result = WechatChannel.parseItemList(List.of(item1, item2));
        assertEquals("line1\nline2", result[0]);
    }

    @Test
    void parseItemList_voiceItem_type3_returnsVoiceText() {
        Map<String, Object> voiceItem = new LinkedHashMap<>();
        voiceItem.put("type", 3);
        voiceItem.put("voice_item", Map.of("text", "voice transcription"));
        String[] result = WechatChannel.parseItemList(List.of(voiceItem));
        assertEquals("voice transcription", result[0]);
    }

    @Test
    void parseItemList_quotePrefix_stripsIt() {
        Map<String, Object> textItem = new LinkedHashMap<>();
        textItem.put("type", 1);
        textItem.put("text_item", Map.of("text", "[引用]: actual text"));
        String[] result = WechatChannel.parseItemList(List.of(textItem));
        assertEquals("actual text", result[0]);
    }

    @Test
    void parseItemList_unknownType_skipped() {
        Map<String, Object> unknownItem = new LinkedHashMap<>();
        unknownItem.put("type", 99);
        Map<String, Object> textItem = new LinkedHashMap<>();
        textItem.put("type", 1);
        textItem.put("text_item", Map.of("text", "kept text"));
        String[] result = WechatChannel.parseItemList(List.of(unknownItem, textItem));
        assertEquals("kept text", result[0]);
    }

    @Test
    void parseItemList_emptyList_returnsEmptyStrings() {
        String[] result = WechatChannel.parseItemList(List.of());
        assertEquals("", result[0]);
        assertEquals("", result[1]);
    }

    @Test
    void parseItemList_nonMapItem_skipped() {
        String[] result = WechatChannel.parseItemList(List.of("not a map", 42));
        assertEquals("", result[0]);
    }

    @Test
    void parseItemList_textAndVoiceMixed_joinsWithNewline() {
        Map<String, Object> textItem = new LinkedHashMap<>();
        textItem.put("type", 1);
        textItem.put("text_item", Map.of("text", "typed"));
        Map<String, Object> voiceItem = new LinkedHashMap<>();
        voiceItem.put("type", 3);
        voiceItem.put("voice_item", Map.of("text", "voiced"));
        String[] result = WechatChannel.parseItemList(List.of(textItem, voiceItem));
        assertEquals("typed\nvoiced", result[0]);
    }
}
