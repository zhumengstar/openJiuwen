/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents.tools;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.documents.DocumentFormats;
import com.openjiuwen.agents.multimodal.documents.read.DocumentInspector;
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
 * Tool {@code document_inspect}: format, structure, version and supported
 * operations of one document without reading its full content.
 *
 * @since 0.1.3
 */
public class DocumentInspectTool extends Tool {
    private static final String TOOL_NAME = "document_inspect";

    private final DocumentToolSupport support;

    /**
     * Create the tool.
     *
     * @param workspaceRoot workspace root for path confinement
     */
    public DocumentInspectTool(String workspaceRoot) {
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
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("path"));
        return ToolCard.builder().id(TOOL_NAME).name(TOOL_NAME)
                .description("探查文档：格式、大小、内容摘要版本、结构（工作表/段落数/页数或页数不可用原因、加密标记）"
                        + "与一期支持的操作清单。支持 docx/xlsx/xlsm/xls/doc/pptx/ppt/pdf；" + "WPS 原生格式与渲染/重算/生成显式标注不支持及归属轨道。")
                .inputParams(schema).build();
    }

    /**
     * Execute one inspection.
     *
     * @param inputs model provided parameters
     * @param kwargs additional invocation arguments
     * @return inspection facts or a structured failure
     */
    @Override
    public Object invoke(Map<String, Object> inputs, Map<String, Object> kwargs) {
        try {
            Path file = support.input(DocumentToolSupport.requiredText(inputs, "path"));
            DocumentFormats.Detection detection = support.detect(file);
            Map<String, Object> facts = DocumentInspector.inspect(file, detection);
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
