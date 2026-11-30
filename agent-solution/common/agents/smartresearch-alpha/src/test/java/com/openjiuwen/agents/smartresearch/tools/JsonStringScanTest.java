/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch.tools;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.Optional;

/**
 * {@link JsonStringScan#decode(String, int)} 与
 * {@link WikipediaSearchTool#extractFirstTitle(String)} 的转义矩阵直接锁
 * ——C-012 修复（转义感知解码）此前没有任何含 {@code \"} 转义的载荷用例：
 * 退回「见 " 即闭」的旧语义全套件仍绿（承重断言恒真）。
 *
 * <p>mutation：decode 删掉 {@code c == '\\'} 分支（退回旧语义）→ 前四条全红。
 */
class JsonStringScanTest {
    private static Optional<JsonStringScan.Decoded> dec(String s) {
        return JsonStringScan.decode(s, 0);
    }

    @Test
    void escapedQuoteIsDecodedNotTerminating() {
        assertThat(dec("\"say \\\"hi\\\"\""))
                .as("转义引号是内容不是终止符（C-012 核心形态）")
                .map(JsonStringScan.Decoded::value)
                .contains("say \"hi\"");
    }

    @Test
    void escapedBackslashAndUnicodeAreDecoded() {
        assertThat(dec("\"a\\\\b\"")).map(JsonStringScan.Decoded::value)
                .contains("a\\b");
        assertThat(dec("\"\\u4e2d\"")).map(JsonStringScan.Decoded::value)
                .contains("中");
    }

    @Test
    void danglingEscapeAndIllegalEscapeAreRejected() {
        assertThat(dec("\"abc\\")).as("转义悬挂必须拒绝").isEmpty();
        assertThat(dec("\"\\x\"")).as("非法转义字符必须拒绝").isEmpty();
    }

    @Test
    void unclosedStringIsRejected() {
        assertThat(dec("\"abc")).as("未闭合必须拒绝（截断载荷不产半值）").isEmpty();
    }

    @Test
    void extractFirstTitleSurvivesEscapedQuotesInEchoAndTitle() {
        // 真实端点形态：查询含双引号时回显 query 与 title 都带 \" 转义——
        // 旧正则在 query 的转义引号处提前止步，把真实标题假报为无结果（C-012）
        String body = "[\"5\\\" floppy\",[\"5\\\" floppy disk\"],[\"\"],"
                + "[\"https://en.wikipedia.org/wiki/Floppy_disk\"]]";
        assertThat(WikipediaSearchTool.extractFirstTitle(body))
                .contains("5\" floppy disk");
    }

    @Test
    void truncatedTitleArrayIsNotATitle() {
        // 前缀保持型截断（中间盒截断在标题串中途）：query 串完整闭合、titles 数组
        // 未闭合——decode 拒绝，不产出半截标题
        assertThat(WikipediaSearchTool.extractFirstTitle("[\"GDP\",[\"Eco"))
                .as("截断载荷必须返回 empty（无标题），不得把残串当标题").isEmpty();
    }

    @Test
    void zeroResultWellFormedRequiresCompleteTailShape() {
        // 合法零结果：闭合空 titles + 其后 descs/urls 数组与外层括号完整
        assertThat(WikipediaSearchTool.zeroResultIsWellFormed(
                "[\"q\",[],[],[]]")).isTrue();
        assertThat(WikipediaSearchTool.zeroResultIsWellFormed(
                "[\"q\",[],[\"d\"],[\"https://e.org/x\"]]")).isTrue();
        // 断在空 titles 之后的截断/畸形（只看 titles 闭括号会误判成合法零结果）
        assertThat(WikipediaSearchTool.zeroResultIsWellFormed("[\"q\",[]"))
                .as("断在 titles 后的载荷是截断，不是零结果").isFalse();
        assertThat(WikipediaSearchTool.zeroResultIsWellFormed("[\"q\",[],[],[]"))
                .as("缺最外层闭括号是截断").isFalse();
        assertThat(WikipediaSearchTool.zeroResultIsWellFormed("[\"q\",[],[],[]x"))
                .as("尾随垃圾不是零结果").isFalse();
        assertThat(WikipediaSearchTool.zeroResultIsWellFormed("[\"q\",[],[\"unclosed\",[],[]"))
                .as("descs 内未闭合字符串是截断").isFalse();
        // 断在首标题串内（另一侧的截断形态）
        assertThat(WikipediaSearchTool.zeroResultIsWellFormed("[\"q\",[\"Eco")).isFalse();
    }

    @Test
    void nestedArrayInsideDescsIsAcceptedByDesign() {
        // 自觉选择的宽容面：expectArray 支持嵌套数组（depth 游走），descs/urls 里出现
        // 嵌套结构的载荷按「闭合完整」归为合法零结果（真实端点不产此形状——本用例
        // 钉住这是自觉选择而非疏漏；若要收紧为「扁平数组才合法」，改此用例先行）
        assertThat(WikipediaSearchTool.zeroResultIsWellFormed(
                "[\"q\",[],[[\"x\"]],[]]")).isTrue();
    }
}
