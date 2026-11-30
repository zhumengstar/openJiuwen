/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents.tools;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;
import com.openjiuwen.agents.multimodal.documents.DocumentFormats;
import com.openjiuwen.agents.multimodal.documents.edit.PdfOverlayEditor;
import com.openjiuwen.agents.multimodal.tools.ImageToolSupport;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.harness.tools.ToolOutput;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tool {@code pdf_edit}: overlay-only PDF editing publishing a new version file.
 *
 * <p>Supported operations are watermark, page numbers, page extraction, merge and
 * AcroForm filling. Reflow-style body editing is rejected at the contract level
 * because it is technically impossible for PDF.</p>
 *
 * @since 0.1.3
 */
public class PdfEditTool extends Tool {
    private static final String TOOL_NAME = "pdf_edit";
    private static final int MAX_OPS = 20;

    private final DocumentToolSupport support;

    /**
     * Create the tool.
     *
     * @param workspaceRoot workspace root for path confinement
     */
    public PdfEditTool(String workspaceRoot) {
        super(buildCard());
        this.support = new DocumentToolSupport(workspaceRoot);
    }

    /**
     * Build the tool card and input schema.
     *
     * @return the tool card
     */
    private static ToolCard buildCard() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("path", ImageToolSupport.typedProperty("string", "源 PDF 路径（workspace 内，保持不可变）"));
        properties.put("output_path", ImageToolSupport.typedProperty("string", "新版本输出路径"));
        Map<String, Object> op = ImageToolSupport.typedProperty("array",
                "操作列表：{op:watermark,text,fontSize?,opacity?,degrees?,color?,fontPath?,pages?}"
                        + " | {op:page_number,format?,fontSize?,pages?} | {op:extract,pages}"
                        + " | {op:merge,inputs:[路径]} | {op:fill_form,values:{字段:值}}；"
                        + "extract/merge 必须单独调用；非 ASCII 叠加文本必须显式 fontPath（TTF）");
        op.put("items", Map.of("type", "object"));
        properties.put("ops", op);
        properties.put("expected_version",
                ImageToolSupport.typedProperty("string", "可选，源文件 SHA-256；不匹配报 VERSION_CONFLICT"));
        properties.put("overwrite", ImageToolSupport.typedProperty("boolean", "允许覆盖已存在输出，默认 false"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("path", "output_path", "ops"));
        return ToolCard
                .builder().id(TOOL_NAME).name(TOOL_NAME).description("PDF 叠加式编辑并保存为新版本：水印、页码、抽页、合并、表单填写。"
                        + "正文重排式编辑技术不可行（PDF 无段落概念），此类请求显式拒绝；加密 PDF 一期不做修改；" + "原文件不可变，expected_version 乐观校验。")
                .inputParams(schema).build();
    }

    /**
     * Execute one overlay edit.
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
            requirePdf(detection);
            String parentVersion = support.checkExpectedVersion(source,
                    ImageToolSupport.optionalText(inputs, "expected_version"));
            List<Map<String, Object>> ops = parseOps(inputs.get("ops"));
            Path target = support.output(DocumentToolSupport.requiredText(inputs, "output_path"),
                    DocumentToolSupport.boolOr(inputs, "overwrite", false));
            Map<String, Object> facts = PdfOverlayEditor.edit(source, target, ops);
            Map<String, Object> data = new LinkedHashMap<>(facts);
            data.putAll(support.publish(target, parentVersion));
            return new ToolOutput(true, data, null);
        } catch (ImageMaterialException ex) {
            return ImageToolSupport.failure(ex);
        }
    }

    /**
     * Reject non-PDF or encrypted inputs.
     *
     * @param detection detection outcome
     * @throws ImageMaterialException with a structured reason when not editable
     */
    private static void requirePdf(DocumentFormats.Detection detection) throws ImageMaterialException {
        if (detection.format() != DocumentFormats.PDF) {
            throw new ImageMaterialException(MaterialReasons.FORMAT_UNSUPPORTED, "edit",
                    "pdf_edit 仅支持 PDF, 实际: " + detection.format());
        }
    }

    /**
     * Parse ops and resolve merge input paths inside the workspace.
     *
     * @param raw ops value
     * @return operation maps with absolute merge inputs
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on malformed input
     */
    private List<Map<String, Object>> parseOps(Object raw) throws ImageMaterialException {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate", "ops 不能为空");
        }
        if (list.size() > MAX_OPS) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_LIMIT_EXCEEDED, "validate",
                    "ops 超过单次上限 " + MAX_OPS);
        }
        List<Map<String, Object>> ops = new ArrayList<>(list.size());
        for (Object element : list) {
            if (!(element instanceof Map<?, ?> op)) {
                throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate", "op 必须是对象");
            }
            ops.add(resolveMergeInputs(ImageToolSupport.stringKeyedMap(op)));
        }
        return ops;
    }

    /**
     * Resolve merge operation input paths through the workspace guard.
     *
     * @param op one operation map
     * @return the operation with absolute merge input paths
     * @throws ImageMaterialException with a structured reason on escaping paths
     */
    private Map<String, Object> resolveMergeInputs(Map<String, Object> op) throws ImageMaterialException {
        if (!"merge".equals(String.valueOf(op.get("op"))) || !(op.get("inputs") instanceof List<?> inputs)) {
            return op;
        }
        List<String> resolved = new ArrayList<>(inputs.size());
        for (Object element : inputs) {
            resolved.add(support.input(String.valueOf(element)).toString());
        }
        Map<String, Object> copy = new LinkedHashMap<>(op);
        copy.put("inputs", resolved);
        return copy;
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
