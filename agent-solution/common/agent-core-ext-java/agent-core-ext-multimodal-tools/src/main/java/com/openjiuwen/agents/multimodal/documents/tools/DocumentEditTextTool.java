/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents.tools;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;
import com.openjiuwen.agents.multimodal.documents.DocumentFormats;
import com.openjiuwen.agents.multimodal.documents.edit.LegacyPptTextEditor;
import com.openjiuwen.agents.multimodal.documents.ooxml.OoxmlTextReplacer;
import com.openjiuwen.agents.multimodal.documents.ooxml.ZipRewriter;
import com.openjiuwen.agents.multimodal.tools.ImageToolSupport;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.harness.tools.ToolOutput;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tool {@code document_edit_text}: fidelity text replacement for docx and pptx,
 * full-rewrite replacement for legacy ppt, explicit refusal for doc.
 *
 * <p>The original file is never modified; a successful edit publishes a new
 * version file. Zero matches publish nothing and report matched=0 so the model
 * can re-check the source text instead of receiving a silent copy.</p>
 *
 * @since 0.1.3
 */
public class DocumentEditTextTool extends Tool {
    private static final String TOOL_NAME = "document_edit_text";
    private static final int MAX_REPLACEMENTS = 200;

    private final DocumentToolSupport support;

    /**
     * Create the tool.
     *
     * @param workspaceRoot workspace root for path confinement
     */
    public DocumentEditTextTool(String workspaceRoot) {
        super(buildCard());
        this.support = new DocumentToolSupport(workspaceRoot);
    }

    /**
     * Build the tool card and input schema.
     *
     * @return the tool card
     */
    private static ToolCard buildCard() {
        Map<String, Object> replacementProps = new LinkedHashMap<>();
        replacementProps.put("search", ImageToolSupport.typedProperty("string", "要查找的文本（字面，非正则）"));
        replacementProps.put("replace", ImageToolSupport.typedProperty("string", "替换文本，空串为删除"));
        replacementProps.put("caseSensitive", ImageToolSupport.typedProperty("boolean", "区分大小写，默认 true"));

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("path", ImageToolSupport.typedProperty("string", "源文档路径（workspace 内，保持不可变）"));
        properties.put("output_path", ImageToolSupport.typedProperty("string", "新版本输出路径（不得已存在，除非 overwrite）"));
        properties.put("replacements", replacementArray(replacementProps));
        properties.put("dry_run",
                ImageToolSupport.typedProperty("boolean", "只统计命中不写文件，默认 false；建议先 dry_run 确认 matched 再落盘"));
        properties.put("expected_version",
                ImageToolSupport.typedProperty("string", "可选，源文档 SHA-256 版本；不匹配报 VERSION_CONFLICT，不覆盖"));
        properties.put("overwrite", ImageToolSupport.typedProperty("boolean", "允许覆盖已存在输出，默认 false"));

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("path", "output_path", "replacements"));
        return ToolCard.builder().id(TOOL_NAME).name(TOOL_NAME)
                .description("文档文本替换：docx（含页眉页脚/脚注尾注）与 pptx（幻灯片）走 zip/XML 直改保真替换——"
                        + "仅目标文本节点变化、其余字节零改动、支持跨 run 匹配；.ppt 为 HSLF 全文件重写（复杂元素可能丢失，"
                        + "结果中带 saveMode 与边界说明）；.doc 一期只读显式拒绝。原文件不可变，产物是新版本文件；" + "matched=0 不产出文件。不支持样式改写与排版调整。")
                .inputParams(schema).build();
    }

    /**
     * Build the replacements array schema fragment.
     *
     * @param replacementProps item property fragments
     * @return array schema
     */
    private static Map<String, Object> replacementArray(Map<String, Object> replacementProps) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "object");
        item.put("properties", replacementProps);
        item.put("required", List.of("search"));
        Map<String, Object> array = ImageToolSupport.typedProperty("array", "替换指令列表，按序应用；docx/pptx 支持跨 run 匹配，其余字节零改动");
        array.put("items", item);
        return array;
    }

    /**
     * Execute one text edit.
     *
     * @param inputs model provided parameters
     * @param kwargs additional invocation arguments
     * @return edit facts or a structured failure
     */
    @Override
    public Object invoke(Map<String, Object> inputs, Map<String, Object> kwargs) {
        try {
            Path source = support.input(DocumentToolSupport.requiredText(inputs, "path"));
            DocumentFormats.Detection detection = support.detect(source);
            requireEditable(detection);
            String parentVersion = support.checkExpectedVersion(source,
                    ImageToolSupport.optionalText(inputs, "expected_version"));
            List<OoxmlTextReplacer.Replacement> replacements = parseReplacements(inputs.get("replacements"));
            boolean isDryRun = DocumentToolSupport.boolOr(inputs, "dry_run", false);
            if (detection.format() == DocumentFormats.PPT) {
                return editLegacyPpt(source, inputs, replacements, parentVersion, isDryRun);
            }
            return editOoxml(new OoxmlEditRequest(source, inputs, detection.format() == DocumentFormats.DOCX,
                    replacements, parentVersion, isDryRun));
        } catch (ImageMaterialException ex) {
            return ImageToolSupport.failure(ex);
        }
    }

    /**
     * Reject formats without phase one text edit support.
     *
     * @param detection detection outcome
     * @throws ImageMaterialException with a structured reason when not editable
     */
    private static void requireEditable(DocumentFormats.Detection detection) throws ImageMaterialException {
        DocumentFormats format = detection.format();
        if (detection.isEncrypted()) {
            throw new ImageMaterialException(MaterialReasons.FILE_ENCRYPTED, "edit", "加密文档一期不做修改");
        }
        if (format == DocumentFormats.DOCX || format == DocumentFormats.PPTX || format == DocumentFormats.PPT) {
            return;
        }
        if (format == DocumentFormats.DOC) {
            throw new ImageMaterialException(MaterialReasons.OPERATION_UNSUPPORTED, "edit",
                    ".doc 一期只读（HWPF 写支持不完整，就地编辑有损坏风险）；编辑需求走二期 LibreOffice 转 .docx");
        }
        throw new ImageMaterialException(MaterialReasons.FORMAT_UNSUPPORTED, "edit",
                "document_edit_text 仅支持 docx/pptx/ppt, 实际: " + format);
    }

    /**
     * Bundled parameters of one OOXML fidelity edit.
     *
     * @param source        original file, stays untouched
     * @param inputs        raw tool inputs for output path resolution
     * @param isDocx        dialect selector
     * @param replacements  parsed replacement instructions
     * @param parentVersion source content digest
     * @param isDryRun      count-only mode
     */
    private record OoxmlEditRequest(Path source, Map<String, Object> inputs, boolean isDocx,
            List<OoxmlTextReplacer.Replacement> replacements, String parentVersion, boolean isDryRun) {
    }

    /**
     * Run the fidelity OOXML replacement path.
     *
     * @param request bundled edit parameters
     * @return edit facts
     * @throws ImageMaterialException with a structured reason on any failure
     */
    private ToolOutput editOoxml(OoxmlEditRequest request) throws ImageMaterialException {
        Path source = request.source();
        boolean isDocx = request.isDocx();
        List<OoxmlTextReplacer.Replacement> replacements = request.replacements();
        boolean isDryRun = request.isDryRun();
        Map<String, byte[]> parts = OoxmlTextReplacer.readCandidateParts(source, isDocx);
        OoxmlTextReplacer.Outcome outcome = OoxmlTextReplacer.apply(parts, replacements, isDocx, isDryRun);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("dryRun", isDryRun);
        data.put("matched", outcome.totalMatched());
        data.put("changedParts", partCounts(outcome));
        if (isDryRun || outcome.totalMatched() == 0) {
            data.put("note",
                    outcome.totalMatched() == 0 && !isDryRun
                            ? "matched=0：未产出新版本；先用 document_search 确认原文（注意跨段落不匹配）"
                            : "dry_run：仅统计，未写文件");
            return new ToolOutput(true, data, null);
        }
        Map<String, Object> inputs = request.inputs();
        Path target = support.output(DocumentToolSupport.requiredText(inputs, "output_path"),
                DocumentToolSupport.boolOr(inputs, "overwrite", false));
        Map<String, byte[]> changed = new LinkedHashMap<>();
        for (OoxmlTextReplacer.PartEdit edit : outcome.edits()) {
            changed.put(edit.partName(), edit.newBytes());
        }
        try {
            ZipRewriter.rewrite(source, target, changed);
        } catch (IOException ex) {
            throw new ImageMaterialException(MaterialReasons.IMAGE_PROCESS_FAILED, "write",
                    "写出新版本失败: " + ex.getMessage(), ex);
        }
        data.put("saveMode", "zip-xml-fidelity");
        data.putAll(support.publish(target, request.parentVersion()));
        return new ToolOutput(true, data, null);
    }

    /**
     * Run the legacy ppt full-rewrite replacement path.
     *
     * @param source        original file
     * @param inputs        tool inputs
     * @param replacements  parsed instructions
     * @param parentVersion source digest
     * @param isDryRun      count-only mode
     * @return edit facts
     * @throws ImageMaterialException with a structured reason on any failure
     */
    private ToolOutput editLegacyPpt(Path source, Map<String, Object> inputs,
            List<OoxmlTextReplacer.Replacement> replacements, String parentVersion, boolean isDryRun)
            throws ImageMaterialException {
        if (isDryRun) {
            throw new ImageMaterialException(MaterialReasons.OPERATION_UNSUPPORTED, "edit",
                    ".ppt 的 dry_run 一期不提供（HSLF 无只读计数通道）；请直接小批量替换并核对 matched");
        }
        Path target = support.output(DocumentToolSupport.requiredText(inputs, "output_path"),
                DocumentToolSupport.boolOr(inputs, "overwrite", false));
        Map<String, Object> facts = LegacyPptTextEditor.replaceText(source, target, replacements);
        Map<String, Object> data = new LinkedHashMap<>(facts);
        if (Integer.valueOf(0).equals(facts.get("matched"))) {
            data.put("note", "matched=0：文件已按原样产出新版本，请先用 document_search 确认原文");
        }
        data.putAll(support.publish(target, parentVersion));
        return new ToolOutput(true, data, null);
    }

    /**
     * Build per part match counts for the facts.
     *
     * @param outcome replacement outcome
     * @return part name to matched count
     */
    private static Map<String, Object> partCounts(OoxmlTextReplacer.Outcome outcome) {
        Map<String, Object> counts = new LinkedHashMap<>();
        for (OoxmlTextReplacer.PartEdit edit : outcome.edits()) {
            counts.put(edit.partName(), edit.matched());
        }
        return counts;
    }

    /**
     * Parse the replacements parameter.
     *
     * @param raw replacements value
     * @return parsed instructions
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on malformed input
     */
    private static List<OoxmlTextReplacer.Replacement> parseReplacements(Object raw) throws ImageMaterialException {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate", "replacements 不能为空");
        }
        if (list.size() > MAX_REPLACEMENTS) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_LIMIT_EXCEEDED, "validate",
                    "replacements 超过单次上限 " + MAX_REPLACEMENTS);
        }
        List<OoxmlTextReplacer.Replacement> replacements = new ArrayList<>();
        for (Object element : list) {
            if (!(element instanceof Map<?, ?> item)) {
                throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate",
                        "replacement 必须是 {search, replace?, caseSensitive?} 对象");
            }
            replacements.add(parseOneReplacement(item));
        }
        return replacements;
    }

    /**
     * Parse one replacement instruction.
     *
     * @param item replacement map
     * @return the parsed instruction
     * @throws ImageMaterialException with {@code CONTENT_INVALID} when search is missing
     */
    private static OoxmlTextReplacer.Replacement parseOneReplacement(Map<?, ?> item) throws ImageMaterialException {
        Object search = item.get("search");
        if (search == null || String.valueOf(search).isEmpty()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate", "replacement.search 不能为空");
        }
        String replace = item.get("replace") == null ? "" : String.valueOf(item.get("replace"));
        boolean isCaseSensitive = item.get("caseSensitive") == null
                || Boolean.parseBoolean(String.valueOf(item.get("caseSensitive")));
        return new OoxmlTextReplacer.Replacement(String.valueOf(search), replace, isCaseSensitive);
    }

    /**
     * Stream the complete result as a single item.
     *
     * @param inputs model provided parameters
     * @param kwargs additional invocation arguments
     * @return iterator with exactly one tool output
     */
    @Override
    public Iterator<Object> stream(Map<String, Object> inputs, Map<String, Object> kwargs) {
        return List.of(invoke(inputs, kwargs)).iterator();
    }
}
