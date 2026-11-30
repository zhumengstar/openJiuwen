/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.outline;

import com.openjiuwen.mvp.runtime.tool.freewriting.FreeOutlineHook;
import io.minio.MinioClient;
import io.minio.errors.MinioException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * {@link OutlineTemplateReader} 单测（「自由写作模板文件上传」方案 §3.3）。
 *
 * <p>MinIO 下载与 DocParser 解析是 IO 面，不在此单测覆盖（用 mock 走到「下载失败」分支即止）；
 * 这里锁住**易错的口径**：临时文件后缀必须保留（否则 DocParser 把 docx 当纯文本读成乱码）、
 * 超长截断、**多份未指定 → 不猜、返回待选择**、候选清单按上传时间倒序且稳定。
 */
class OutlineTemplateReaderTest {
    private static OutlineTemplateReader reader() {
        // 下载必失败（MinIO 实际失败即抛 MinioException）→ 走到「下载失败」分支即止
        MinioClient minio = mock(MinioClient.class, invocation -> {
            throw new MinioException("mock download failed");
        });
        return new OutlineTemplateReader(minio, "uploads");
    }

    private static Map<String, String> doc(String name, long millis) {
        return Map.of("name", name, "ref", "minio://uploads/s1_" + millis + "_" + name);
    }

    @Test
    void noUploadedFile_explicitNotFoundState() {
        FreeOutlineHook.TemplateProbe p = reader().read(List.of(), null);
        assertFalse(p.found(), "没上传文件 = found=false");
        assertFalse(p.usable());
        assertFalse(p.ambiguous());
        assertNull(p.name());
        assertNull(p.error());
        assertTrue(p.candidates().isEmpty());
    }

    @Test
    void nullRefList_notFound() {
        assertFalse(reader().read(null, null).found());
    }

    @Test
    void multipleUnspecified_returnsPendingSelectionWithoutGuessing() {
        FreeOutlineHook.TemplateProbe p = reader().read(List.of(
            doc("旧模板.docx", 1_700_000_000_000L),
            doc("新模板.docx", 1_800_000_000_000L)), null);

        assertTrue(p.found());
        assertTrue(p.ambiguous(), "多份且未指定 → 待用户选择（不猜最新）");
        assertFalse(p.usable(), "待选择态不得给出文本");
        assertNull(p.text());
        assertNull(p.error());
        assertEquals(List.of("新模板.docx", "旧模板.docx"), p.candidates(), "候选须按上传时间倒序（最新在前）");
        assertEquals("新模板.docx、旧模板.docx", p.name());
    }

    @Test
    void multipleWithFileNameSpecified_adoptsThatOne() {
        // mock 的 MinioClient 下载必失败 → 断言「已定位到用户指定的那一份」（错误里带该文件名）
        FreeOutlineHook.TemplateProbe p = reader().read(List.of(
            doc("旧模板.docx", 1_700_000_000_000L),
            doc("新模板.docx", 1_800_000_000_000L)), "旧模板.docx");

        assertFalse(p.ambiguous(), "指定了就不该再是待选择态");
        assertEquals("旧模板.docx", p.name(), "须定位到用户指定的那一份");
        assertNotNull(p.error(), "mock 下载失败 → 走解析失败态（证明已到该文件）");
    }

    @Test
    void specifiedNonExistentFileName_errorsExplicitlyNotSilently() {
        FreeOutlineHook.TemplateProbe p = reader().read(List.of(
            doc("旧模板.docx", 1_700_000_000_000L),
            doc("新模板.docx", 1_800_000_000_000L)), "没有这份.docx");

        assertNotNull(p.error());
        assertTrue(p.error().contains("不在本会话上传的文件里"), p.error());
        assertFalse(p.usable());
    }

    @Test
    void singleFile_autoAdoptedNoSpecificationNeeded() {
        FreeOutlineHook.TemplateProbe p = reader().read(List.of(
            doc("唯一模板.docx", 1_700_000_000_000L)), null);

        assertFalse(p.ambiguous(), "单份不该要求选择");
        assertEquals("唯一模板.docx", p.name());
        assertNotNull(p.error(), "mock 下载失败 → 走解析失败态（证明已到该文件）");
    }

    /**
     * 解析失败必须**分清两态**（2026-10-12 灰度事故的教训）：平台侧错误（下载/解析器异常）
     * 不是文件的问题，文案不得让模型把锅甩给文件（模型据此误报过「该 PDF 为扫描件」）。
     * 「没有可提取的文字」才是唯一允许说「可能是扫描件」的那一态。
     */
    @Test
    void platformSideError_messageHasPrefix_notBlamedOnFile() {
        FreeOutlineHook.TemplateProbe p = reader().read(List.of(
            doc("尽调报告_模板.pdf", 1_700_000_000_000L)), null);

        assertNotNull(p.error());
        assertTrue(p.error().startsWith(OutlineTemplateReader.PLATFORM_ERROR_PREFIX),
            "平台侧错误须带显式前缀：" + p.error());
        assertTrue(p.error().contains("不是文件的问题"), p.error());
        assertFalse(p.error().contains("扫描件"),
            "平台侧错误不得出现「扫描件」（那是「没有可提取的文字」态的措辞）：" + p.error());
        assertFalse(p.usable());
    }

    @Test
    void noTextStateMessage_onlyThenMayMentionScannedCopy() {
        assertTrue(OutlineTemplateReader.EMPTY_TEXT_NOTE.contains("没有可提取的文字"));
        assertTrue(OutlineTemplateReader.EMPTY_TEXT_NOTE.contains("扫描件"));
    }

    @Test
    void uploadTimeParsing_takesMillisFromObjectName_unresolvedGoesLast() {
        assertEquals(1_800_000_000_000L,
            OutlineTemplateReader.uploadMillis("minio://uploads/s1_1800000000000_a.docx"));
        assertEquals(0L, OutlineTemplateReader.uploadMillis("minio://uploads/没有时间戳.docx"));
        assertEquals(0L, OutlineTemplateReader.uploadMillis(null));

        List<Map<String, String>> ordered = OutlineTemplateReader.orderByUploadTimeDesc(List.of(
            doc("无时间戳.docx", 0L),
            doc("新.docx", 1_800_000_000_000L),
            doc("旧.docx", 1_700_000_000_000L)));
        assertEquals(List.of("新.docx", "旧.docx", "无时间戳.docx"),
            ordered.stream().map(d -> d.get("name")).toList());
    }

    @Test
    void extension_knownPreserved_unknownFallsBackToTxt() {
        assertEquals(".docx", OutlineTemplateReader.extensionOf("尽调模板.docx"));
        assertEquals(".pdf", OutlineTemplateReader.extensionOf("报告.PDF"));
        assertEquals(".md", OutlineTemplateReader.extensionOf("outline.md"));
        assertEquals(".doc", OutlineTemplateReader.extensionOf("旧格式.doc"));
        assertEquals(".txt", OutlineTemplateReader.extensionOf("没有后缀"));
        assertEquals(".txt", OutlineTemplateReader.extensionOf("怪后缀.docx.exe"));
        assertEquals(".txt", OutlineTemplateReader.extensionOf(null));
    }

    @Test
    void truncation_overBudgetAddsNoteNotSilentlyDropped() {
        String s = "字".repeat(OutlineTemplateReader.MAX_TOTAL_CHARS + 100);
        String t = OutlineTemplateReader.truncate(s).orElse(null);
        assertTrue(t.endsWith(OutlineTemplateReader.TRUNCATED_NOTE), "超长须加截断说明");
        assertEquals(OutlineTemplateReader.MAX_TOTAL_CHARS,
            t.length() - OutlineTemplateReader.TRUNCATED_NOTE.length());
    }

    @Test
    void truncation_withinBudgetReturnedAsIs() {
        assertEquals("短文本", OutlineTemplateReader.truncate("短文本").orElse(null));
    }
}
