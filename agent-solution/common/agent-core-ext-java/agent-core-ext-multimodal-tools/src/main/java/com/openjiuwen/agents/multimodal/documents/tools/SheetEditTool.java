/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents.tools;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;
import com.openjiuwen.agents.multimodal.documents.DocumentFormats;
import com.openjiuwen.agents.multimodal.documents.edit.SheetEditor;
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
 * Tool {@code sheet_edit}: cell and row editing for xlsx/xlsm/xls publishing a
 * new version file.
 *
 * <p>The source workbook stays untouched. Formulas keep cached values (no phase
 * one recalculation) and the POI full-rewrite save boundary is reported in the
 * result facts.</p>
 *
 * @since 0.1.3
 */
public class SheetEditTool extends Tool {
    private static final String TOOL_NAME = "sheet_edit";
    private static final int MAX_OPS = 100;

    private final DocumentToolSupport support;

    /**
     * Create the tool.
     *
     * @param workspaceRoot workspace root for path confinement
     */
    public SheetEditTool(String workspaceRoot) {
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
        properties.put("path", ImageToolSupport.typedProperty("string", "源工作簿路径（workspace 内，保持不可变）"));
        properties.put("output_path", ImageToolSupport.typedProperty("string", "新版本输出路径"));
        Map<String, Object> op = ImageToolSupport.typedProperty("array",
                "操作列表：{op:set_cells,sheet,cells:[{ref,value}]} | {op:insert_rows,sheet,atRow,count}"
                        + " | {op:delete_rows,sheet,atRow,count}；value 支持字符串/数字/布尔，=开头为公式");
        op.put("items", Map.of("type", "object"));
        properties.put("ops", op);
        properties.put("expected_version",
                ImageToolSupport.typedProperty("string", "可选，源文件 SHA-256；不匹配报 VERSION_CONFLICT"));
        properties.put("overwrite", ImageToolSupport.typedProperty("boolean", "允许覆盖已存在输出，默认 false"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("path", "output_path", "ops"));
        return ToolCard.builder().id(TOOL_NAME).name(TOOL_NAME)
                .description("编辑表格并保存为新版本：xlsx/xlsm/xls 单元格赋值、插入/删除行。公式按缓存值保留"
                        + "（一期不重算，完整重算属二期）；不执行宏；POI 全文件重写保存可能丢图表缓存/切片器，"
                        + "结果 facts 带 saveMode 与边界说明；原文件不可变，expected_version 乐观校验。")
                .inputParams(schema).build();
    }

    /**
     * Execute one sheet edit.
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
            requireSheetFormat(detection);
            String parentVersion = support.checkExpectedVersion(source,
                    ImageToolSupport.optionalText(inputs, "expected_version"));
            List<Map<String, Object>> ops = parseOps(inputs.get("ops"));
            Path target = support.output(DocumentToolSupport.requiredText(inputs, "output_path"),
                    DocumentToolSupport.boolOr(inputs, "overwrite", false));
            boolean isOoxml = detection.format() != DocumentFormats.XLS;
            Map<String, Object> facts = SheetEditor.edit(source, target, isOoxml, ops);
            Map<String, Object> data = new LinkedHashMap<>(facts);
            data.putAll(support.publish(target, parentVersion));
            return new ToolOutput(true, data, null);
        } catch (ImageMaterialException ex) {
            return ImageToolSupport.failure(ex);
        }
    }

    /**
     * Reject formats outside the sheet edit family.
     *
     * @param detection detection outcome
     * @throws ImageMaterialException with a structured reason when not a workbook
     */
    private static void requireSheetFormat(DocumentFormats.Detection detection) throws ImageMaterialException {
        DocumentFormats format = detection.format();
        if (detection.isEncrypted()) {
            throw new ImageMaterialException(MaterialReasons.FILE_ENCRYPTED, "edit", "加密工作簿一期不做修改");
        }
        if (format != DocumentFormats.XLSX && format != DocumentFormats.XLSM && format != DocumentFormats.XLS) {
            throw new ImageMaterialException(MaterialReasons.FORMAT_UNSUPPORTED, "edit",
                    "sheet_edit 仅支持 xlsx/xlsm/xls, 实际: " + format);
        }
    }

    /**
     * Parse the ops parameter into operation maps.
     *
     * @param raw ops value
     * @return operation maps
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on malformed input
     */
    private static List<Map<String, Object>> parseOps(Object raw) throws ImageMaterialException {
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
            ops.add(ImageToolSupport.stringKeyedMap(op));
        }
        return ops;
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
