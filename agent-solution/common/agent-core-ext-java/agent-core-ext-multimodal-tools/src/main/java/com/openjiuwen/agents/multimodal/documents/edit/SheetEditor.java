/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents.edit;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;

import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.openxml4j.exceptions.InvalidFormatException;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Spreadsheet editing for xlsx/xlsm and xls: set cells, insert and delete rows.
 *
 * <p>The source file is never modified; the edited workbook is serialized to a new
 * output path. Saving goes through POI, which may drop chart caches and slicers —
 * this boundary is reported in the result facts. Formulas elsewhere keep their
 * cached values; no recalculation happens in phase one.</p>
 *
 * @since 0.1.3
 */
public final class SheetEditor {
    /**
     * Static spreadsheet editor; instantiation is not meaningful.
     */
    private SheetEditor() {
    }

    /**
     * Apply edit operations to a workbook and write the new version.
     *
     * @param source  original workbook file, stays untouched
     * @param target  new version output path
     * @param isOoxml true for xlsx/xlsm, false for xls
     * @param ops     operation list: set_cells, insert_rows, delete_rows
     * @return edit facts including the POI rewrite boundary note
     * @throws ImageMaterialException with a structured reason on invalid operations
     */
    public static Map<String, Object> edit(Path source, Path target, boolean isOoxml, List<Map<String, Object>> ops)
            throws ImageMaterialException {
        if (ops == null || ops.isEmpty()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit", "ops 不能为空");
        }
        try (Workbook workbook = openWorkbook(source, isOoxml)) {
            List<Map<String, Object>> applied = new ArrayList<>();
            for (Map<String, Object> op : ops) {
                applied.add(applyOp(workbook, op));
            }
            workbook.setForceFormulaRecalculation(false);
            try (OutputStream out = Files.newOutputStream(target)) {
                workbook.write(out);
            }
            Map<String, Object> facts = new LinkedHashMap<>();
            facts.put("applied", applied);
            facts.put("saveMode", "poi-rewrite");
            facts.put("formulaPolicy", "cached（未重算；完整重算属二期）");
            facts.put("note", "POI 全文件重写保存：图表缓存、切片器等非目标特性可能丢失（L2 §4.5.1 边界）");
            return facts;
        } catch (IOException | RuntimeException ex) {
            throw new ImageMaterialException(MaterialReasons.FILE_INVALID, "edit", "工作簿编辑失败: " + ex.getMessage(), ex);
        }
    }

    /**
     * Open a workbook read-only per container type.
     *
     * @param source  workbook file
     * @param isOoxml true for XSSF
     * @return the opened workbook
     * @throws IOException when opening fails
     */
    private static Workbook openWorkbook(Path source, boolean isOoxml) throws IOException {
        if (isOoxml) {
            // 源文件整体读入内存打开：POI 文件句柄 READ_WRITE 包在 close 时会回写源文件，违反原文件不可变承诺
            try {
                return new XSSFWorkbook(OPCPackage.open(new ByteArrayInputStream(Files.readAllBytes(source))));
            } catch (InvalidFormatException ex) {
                throw new IOException("OOXML 包格式非法: " + ex.getMessage(), ex);
            }
        }
        return new HSSFWorkbook(new POIFSFileSystem(source.toFile(), true));
    }

    /**
     * Dispatch one edit operation.
     *
     * @param workbook opened workbook
     * @param op       operation map with an {@code op} discriminator
     * @return applied operation facts
     * @throws ImageMaterialException with {@code CONTENT_INVALID} or
     *         {@code OPERATION_UNSUPPORTED} on bad operations
     */
    private static Map<String, Object> applyOp(Workbook workbook, Map<String, Object> op)
            throws ImageMaterialException {
        String type = String.valueOf(op.get("op"));
        return switch (type) {
            case "set_cells" -> setCells(workbook, op);
            case "insert_rows" -> shiftRows(workbook, op, 1);
            case "delete_rows" -> shiftRows(workbook, op, -1);
            default -> throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit",
                    "不支持的 sheet 操作: " + type + "（可用: set_cells/insert_rows/delete_rows）");
        };
    }

    /**
     * Resolve the target sheet or fail listing available names.
     *
     * @param workbook opened workbook
     * @param op       operation map
     * @return the resolved sheet
     * @throws ImageMaterialException with {@code CONTENT_INVALID} when missing
     */
    private static Sheet requireSheet(Workbook workbook, Map<String, Object> op) throws ImageMaterialException {
        Object raw = op.get("sheet");
        if (raw == null) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit", "缺少 sheet 名称");
        }
        Sheet sheet = workbook.getSheet(String.valueOf(raw));
        if (sheet == null) {
            List<String> names = new ArrayList<>();
            for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
                names.add(workbook.getSheetName(i));
            }
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit",
                    "工作表不存在: " + raw + ", 可用: " + names);
        }
        return sheet;
    }

    /**
     * Apply a set_cells operation.
     *
     * @param workbook opened workbook
     * @param op       operation map with sheet and cells
     * @return applied facts
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on malformed cells
     */
    private static Map<String, Object> setCells(Workbook workbook, Map<String, Object> op)
            throws ImageMaterialException {
        Sheet sheet = requireSheet(workbook, op);
        Object rawCells = op.get("cells");
        if (!(rawCells instanceof List<?> cells) || cells.isEmpty()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit", "cells 不能为空");
        }
        int count = 0;
        for (Object element : cells) {
            if (!(element instanceof Map<?, ?> cell)) {
                throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit", "cell 必须是对象");
            }
            setOneCell(sheet, cell);
            count++;
        }
        return Map.of("op", "set_cells", "sheet", sheet.getSheetName(), "cells", count);
    }

    /**
     * Set one cell value by A1 reference.
     *
     * @param sheet target sheet
     * @param cell  cell map with ref and value
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on malformed input
     */
    private static void setOneCell(Sheet sheet, Map<?, ?> cell) throws ImageMaterialException {
        Object ref = cell.get("ref");
        if (ref == null) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit", "cell 缺少 ref");
        }
        CellReference reference;
        try {
            reference = new CellReference(String.valueOf(ref));
        } catch (IllegalArgumentException ex) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit", "cell ref 非法: " + ref, ex);
        }
        Row row = sheet.getRow(reference.getRow());
        if (row == null) {
            row = sheet.createRow(reference.getRow());
        }
        Cell target = row.getCell(reference.getCol(), Row.MissingCellPolicy.CREATE_NULL_AS_BLANK);
        applyValue(target, cell.get("value"));
    }

    /**
     * Write one value into a cell by its Java type.
     *
     * @param target cell to write
     * @param value  value object; strings starting with = become formulas
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on unsupported types
     */
    private static void applyValue(Cell target, Object value) throws ImageMaterialException {
        if (value instanceof Number number) {
            target.setCellValue(number.doubleValue());
        } else if (value instanceof Boolean isFlag) {
            target.setCellValue(isFlag.booleanValue());
        } else if (value instanceof String text) {
            if (text.startsWith("=")) {
                target.setCellFormula(text.substring(1));
            } else {
                target.setCellValue(text);
            }
        } else {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit",
                    "value 仅支持 string/number/boolean（公式以 = 开头的字符串给出）");
        }
    }

    /**
     * Apply an insert_rows or delete_rows operation via row shifting.
     *
     * @param workbook  opened workbook
     * @param op        operation map with sheet, atRow and count
     * @param direction +1 for insert, -1 for delete
     * @return applied facts
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on bad parameters
     */
    private static Map<String, Object> shiftRows(Workbook workbook, Map<String, Object> op, int direction)
            throws ImageMaterialException {
        Sheet sheet = requireSheet(workbook, op);
        int atRow = requirePositiveInt(op, "atRow");
        int count = requirePositiveInt(op, "count");
        int start = atRow - 1;
        if (start > sheet.getLastRowNum() + 1) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit", "atRow 超出数据范围: " + atRow);
        }
        if (direction > 0) {
            sheet.shiftRows(start, Math.max(start, sheet.getLastRowNum()), count);
            return Map.of("op", "insert_rows", "sheet", sheet.getSheetName(), "atRow", atRow, "count", count);
        }
        int end = Math.min(start + count - 1, sheet.getLastRowNum());
        if (end + 1 <= sheet.getLastRowNum()) {
            sheet.shiftRows(end + 1, sheet.getLastRowNum(), -count);
        }
        return Map.of("op", "delete_rows", "sheet", sheet.getSheetName(), "atRow", atRow, "count", count);
    }

    /**
     * Read a mandatory positive integer parameter.
     *
     * @param op  operation map
     * @param key parameter name
     * @return the parsed value
     * @throws ImageMaterialException with {@code CONTENT_INVALID} when missing or non-positive
     */
    private static int requirePositiveInt(Map<String, Object> op, String key) throws ImageMaterialException {
        Object raw = op.get(key);
        int value = raw instanceof Number number ? number.intValue() : -1;
        if (value <= 0) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit", key + " 必须是正整数, 实际: " + raw);
        }
        return value;
    }
}
