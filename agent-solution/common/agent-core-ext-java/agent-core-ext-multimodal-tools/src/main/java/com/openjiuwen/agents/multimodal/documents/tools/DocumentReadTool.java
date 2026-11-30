/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents.tools;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.documents.DocumentFormats;
import com.openjiuwen.agents.multimodal.documents.read.DocumentReaders;
import com.openjiuwen.agents.multimodal.tools.ImageToolSupport;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.harness.tools.ToolOutput;

import java.nio.file.Path;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tool {@code document_read}: range-based reading of office documents with
 * honest coverage facts (read, unread, unrecognized and truncated ranges).
 *
 * @since 0.1.3
 */
public class DocumentReadTool extends Tool {
    private static final String TOOL_NAME = "document_read";

    private final DocumentToolSupport support;

    /**
     * Create the tool.
     *
     * @param workspaceRoot workspace root for path confinement
     */
    public DocumentReadTool(String workspaceRoot) {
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
        properties.put("path", ImageToolSupport.typedProperty("string", "文档路径（workspace 内）"));
        properties.put("sheet", ImageToolSupport.typedProperty("string", "表格：工作表名（配合 range 或 rows）"));
        properties.put("range", ImageToolSupport.typedProperty("string", "表格：A1 范围如 A1:C50"));
        properties.put("rows", ImageToolSupport.typedProperty("array", "表格：行范围 [start,end]，1 开始含端点"));
        properties.put("paragraphs", ImageToolSupport.typedProperty("array", "文档：段落范围 [start,end)，0 开始"));
        properties.put("pages", ImageToolSupport.typedProperty("array", "PDF：页范围 [start,end]，1 开始含端点"));
        properties.put("slides", ImageToolSupport.typedProperty("array", "幻灯片：页范围 [start,end)，0 开始"));
        properties.put("tables", ImageToolSupport.typedProperty("boolean",
                "docx 返回表格网格，默认 false；pdf 一期不支持表格提取，请求会在 unsupportedOptions 中如实标注"));
        properties.put("includeFormulas", ImageToolSupport.typedProperty("boolean", "表格返回公式文本（值仍为缓存值，一期不重算），默认 true"));
        properties.put("maxRows", ImageToolSupport.typedProperty("integer", "行预算，默认 1000"));
        properties.put("maxItems", ImageToolSupport.typedProperty("integer", "段落/幻灯片预算，默认 500"));
        properties.put("maxPages", ImageToolSupport.typedProperty("integer", "页预算，默认 50"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("path"));
        return ToolCard.builder().id(TOOL_NAME).name(TOOL_NAME)
                .description("按范围读取文档内容并返回位置事实：docx 段落/表格、xlsx/xls 工作表与 A1 区域"
                        + "（公式按缓存值）、pdf 逐页文本（扫描页标 unrecognizedRanges；表格提取一期不提供，" + "请求时在 unsupportedOptions 中如实标注）、"
                        + "pptx/ppt 逐页形状文本、doc 段落。返回 readRanges/unreadRanges/truncatedRanges；"
                        + "Word 页码不可用会说明原因，不伪造页码。渲染/重算属二期，显式 OPERATION_UNSUPPORTED。")
                .inputParams(schema).build();
    }

    /**
     * Execute one ranged read.
     *
     * @param inputs model provided parameters
     * @param kwargs additional invocation arguments
     * @return content facts or a structured failure
     */
    @Override
    public Object invoke(Map<String, Object> inputs, Map<String, Object> kwargs) {
        try {
            Path file = support.input(DocumentToolSupport.requiredText(inputs, "path"));
            DocumentFormats.Detection detection = support.detect(file);
            Map<String, Object> facts = DocumentReaders.read(file, detection, inputs);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("path", file.toString());
            data.put("version", support.versionOf(file));
            data.putAll(facts);
            return new ToolOutput(true, data, null);
        } catch (ImageMaterialException ex) {
            return ImageToolSupport.failure(ex);
        }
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
