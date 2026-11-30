/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents.tools;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.documents.DocumentFormats;
import com.openjiuwen.agents.multimodal.documents.read.DocumentSearcher;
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
 * Tool {@code document_search}: full-scope literal search with located hits.
 *
 * <p>The whole document is scanned regardless of {@code maxResults}; the cap only
 * limits returned hits so the completeness fact stays true.</p>
 *
 * @since 0.1.3
 */
public class DocumentSearchTool extends Tool {
    private static final String TOOL_NAME = "document_search";
    private static final int DEFAULT_MAX_RESULTS = 50;

    private final DocumentToolSupport support;

    /**
     * Create the tool.
     *
     * @param workspaceRoot workspace root for path confinement
     */
    public DocumentSearchTool(String workspaceRoot) {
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
        properties.put("query", ImageToolSupport.typedProperty("string", "字面查询文本（非正则）"));
        properties.put("maxResults",
                ImageToolSupport.typedProperty("integer", "返回命中上限，默认 50；不改变搜索范围事实（totalHits 为全量计数）"));
        properties.put("caseSensitive", ImageToolSupport.typedProperty("boolean", "区分大小写，默认 false"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("path", "query"));
        return ToolCard.builder().id(TOOL_NAME).name(TOOL_NAME)
                .description("在文档中搜索字面文本并返回命中位置：docx 段落/表格单元格、表格 sheet+单元格引用、"
                        + "pdf 页+行、幻灯片页+形状。全文档扫描，返回上限不改变 totalHits 与 complete 事实。")
                .inputParams(schema).build();
    }

    /**
     * Execute one search.
     *
     * @param inputs model provided parameters
     * @param kwargs additional invocation arguments
     * @return search facts or a structured failure
     */
    @Override
    public Object invoke(Map<String, Object> inputs, Map<String, Object> kwargs) {
        try {
            Path file = support.input(DocumentToolSupport.requiredText(inputs, "path"));
            String query = DocumentToolSupport.requiredText(inputs, "query");
            int maxResults = inputs.get("maxResults") instanceof Number number
                    ? number.intValue()
                    : DEFAULT_MAX_RESULTS;
            boolean isCaseSensitive = DocumentToolSupport.boolOr(inputs, "caseSensitive", false);
            DocumentFormats.Detection detection = support.detect(file);
            Map<String, Object> facts = DocumentSearcher.search(file, detection, query, Math.max(1, maxResults),
                    isCaseSensitive);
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
