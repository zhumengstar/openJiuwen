/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multimodal.tools;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import javax.imageio.ImageIO;

/**
 * 生成示例页面图片，未指定 --image 时使用，让 demo 不依赖外部数据即可运行。
 *
 * <p>页面是一张大幅面上的小字号销售表（整页看时数字偏小，适合裁剪放大或投票核对），
 * 右侧另有一行竖排文字（适合旋转后阅读）。只用 ASCII 文本，避免无中文字体的环境画出方框。</p>
 *
 * @since 2026-10-22
 */
public final class SampleImages {
    /** 示例问题。 */
    public static final String SAMPLE_QUESTION = "What is the Q3 sales of the East region in the table? "
            + "And what does the vertical note on the right side say?";

    /** 示例问题的标准答案，便于对照 Agent 输出。 */
    public static final String SAMPLE_ANSWER = "East Q3 = 4,286; "
            + "vertical note: \"Audited 2026-10-22 by Finance Dept.\"";

    /** 示例页面上销售表所在区域（原图像素），自测时用作裁剪区域。 */
    public static final Map<String, Integer> TABLE_REGION = Map.of("x", 1480, "y", 1160, "width", 660, "height",
            200);

    private static final int WIDTH = 2400;
    private static final int HEIGHT = 1600;
    private static final String[] REGIONS = {"North", "South", "East", "West", "Central"};
    private static final String[] QUARTERS = {"Q1", "Q2", "Q3", "Q4"};
    private static final int[][] SALES = {
        {3120, 3388, 3507, 3961},
        {2875, 2914, 3068, 3302},
        {3986, 4105, 4286, 4519},
        {2410, 2563, 2498, 2744},
        {1893, 2017, 2136, 2251}
    };
    private static final String VERTICAL_NOTE = "Audited 2026-10-22 by Finance Dept.";

    /**
     * 静态工具类，不可实例化。
     */
    private SampleImages() {
    }

    /**
     * 在目录下写出示例页面 PNG。
     *
     * @param dir 输出目录
     * @return 图片路径
     * @throws IOException 写文件失败时抛出
     */
    public static Path writeSamplePage(Path dir) throws IOException {
        Files.createDirectories(dir);
        Path out = dir.resolve("sample-sales-page.png");
        ImageIO.write(render(), "png", out.toFile());
        return out;
    }

    /**
     * 绘制示例页面。
     *
     * @return 页面图片
     */
    static BufferedImage render() {
        BufferedImage image = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, WIDTH, HEIGHT);
            g.setColor(Color.DARK_GRAY);
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 36));
            g.drawString("Regional Sales Report 2026 (unit: thousand USD)", 120, 120);
            g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 18));
            g.drawString("Figures are preliminary and subject to year-end adjustment.", 120, 160);
            drawTable(g, 1500, 1180);
            drawVerticalNote(g);
        } finally {
            g.dispose();
        }
        return image;
    }

    /**
     * 在页面右下区域画小字号表格。
     *
     * @param g 画笔
     * @param x 表格左上角 x
     * @param y 表格左上角 y
     */
    private static void drawTable(Graphics2D g, int x, int y) {
        int cellWidth = 120;
        int cellHeight = 26;
        int columns = QUARTERS.length + 1;
        int rows = REGIONS.length + 1;
        g.setStroke(new BasicStroke(1f));
        g.setColor(Color.GRAY);
        for (int r = 0; r <= rows; r++) {
            g.drawLine(x, y + r * cellHeight, x + columns * cellWidth, y + r * cellHeight);
        }
        for (int c = 0; c <= columns; c++) {
            g.drawLine(x + c * cellWidth, y, x + c * cellWidth, y + rows * cellHeight);
        }
        g.setColor(Color.BLACK);
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
        g.drawString("Region", x + 8, y + 18);
        for (int c = 0; c < QUARTERS.length; c++) {
            g.drawString(QUARTERS[c], x + (c + 1) * cellWidth + 8, y + 18);
        }
        for (int r = 0; r < REGIONS.length; r++) {
            int rowY = y + (r + 1) * cellHeight + 18;
            g.drawString(REGIONS[r], x + 8, rowY);
            for (int c = 0; c < QUARTERS.length; c++) {
                g.drawString(String.format("%,d", SALES[r][c]), x + (c + 1) * cellWidth + 8, rowY);
            }
        }
    }

    /**
     * 在页面右侧画一行逆时针旋转 90 度的竖排文字。
     *
     * @param g 画笔
     */
    private static void drawVerticalNote(Graphics2D g) {
        AffineTransform saved = g.getTransform();
        try {
            g.setColor(new Color(0x8B0000));
            g.setFont(new Font(Font.SANS_SERIF, Font.ITALIC, 22));
            // 按象限旋转：-1 即逆时针 90 度
            g.transform(AffineTransform.getQuadrantRotateInstance(-1, WIDTH - 80, 900));
            g.drawString(VERTICAL_NOTE, WIDTH - 80, 900);
        } finally {
            g.setTransform(saved);
        }
    }
}
