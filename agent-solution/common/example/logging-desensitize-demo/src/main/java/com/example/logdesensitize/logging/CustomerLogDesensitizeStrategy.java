/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.example.logdesensitize.logging;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 默认日志脱敏策略（示例实现）。
 *
 * <p>脱敏规则：
 * <ul>
 *   <li>身份证号（18位）：保留后4位，其余用 {@code *} 替换</li>
 *   <li>银行账号（16-19位）：保留后4位，其余用 {@code *} 替换</li>
 *   <li>密码字段：值全部用 {@code *} 替换；支持 key=value / key:value / JSON 引号 key
 *       （{@code "password":"..."}）形态，分隔符兼容全角冒号/等号；引号包裹的含空格值整体脱敏，
 *       引号内按 JSON 转义语义处理 {@code \"} 与 {@code \\}，转义引号不作为值结束</li>
 * </ul>
 *
 * <p>已知边界：
 * <ul>
 *   <li>无引号且值含空格时按首个空白截断（纯正则无法区分值内空格与后续日志正文）</li>
 *   <li>与其它数字粘连的超长数字串（&gt;19 位纯数字）不脱敏，避免对订单号/流水号的误伤</li>
 *   <li>密码掩码固定封顶 20 个 {@code *}，不反映原始值长度（避免超长密钥撑爆日志行）；
 *       被掩码的原始字节不会出现在输出中，长度信息本身视为敏感信息一并隐藏</li>
 * </ul>
 *
 * <p>用户可按需替换为自己的实现（如接入企业密级词库、调用脱敏服务），
 * 只需实现 {@link LogDesensitizeStrategy} 并注册为 Spring Bean。
 *
 * @since 2026-09-18
 */
public class CustomerLogDesensitizeStrategy implements LogDesensitizeStrategy {
    // 身份证号：18位数字或17位数字+X/x
    private static final Pattern ID_CARD_PATTERN =
            Pattern.compile("(?<!\\d)(\\d{14})(\\d{3})([\\dXx])(?!\\d)");

    // 银行账号：16-19位连续数字（排除身份证号场景）
    private static final Pattern BANK_ACCOUNT_PATTERN =
            Pattern.compile("(?<!\\d)(\\d{12,15})(\\d{4})(?!\\d)");

    // 密码字段：key 两侧可带引号（JSON 形态），分隔符支持半角/全角冒号与等号；
    // value 优先匹配引号包裹（允许空格，引号内按 JSON 转义语义处理 \" 与 \\，不把转义引号当值结束），
    // 否则匹配到空白/常见字段分隔符为止
    private static final Pattern PASSWORD_PATTERN =
            Pattern.compile("(?i)([\"']?(?:password|pwd|passwd|密码|credential|secret)[\"']?)"
                    + "(\\s*[:=：＝]\\s*)"
                    + "(\"((?:\\\\.|[^\"\\\\])*)\"|'((?:\\\\.|[^'\\\\])*)'|([^\\s,;\\]\\}&\"']+))");

    private static final String MASK = "********************";

    @Override
    public String desensitize(String formattedLine) {
        if (formattedLine == null || formattedLine.isEmpty()) {
            return formattedLine;
        }
        String result = formattedLine;

        // 1. 密码字段脱敏（优先处理，避免被后续数字脱敏影响）
        result = maskPasswords(result);

        // 2. 身份证号脱敏（保留后4位）
        result = maskIdCards(result);

        // 3. 银行账号脱敏（保留后4位）
        result = maskBankAccounts(result);

        return result;
    }

    private String maskIdCards(String text) {
        Matcher matcher = ID_CARD_PATTERN.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (matcher.find()) {
            String last4 = matcher.group(2) + matcher.group(3);
            String mask = "*".repeat(14);
            matcher.appendReplacement(sb, mask + last4);
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private String maskBankAccounts(String text) {
        Matcher matcher = BANK_ACCOUNT_PATTERN.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (matcher.find()) {
            String maskPart = matcher.group(1);
            String last4 = matcher.group(2);
            String mask = "*".repeat(maskPart.length());
            matcher.appendReplacement(sb, Matcher.quoteReplacement(mask + last4));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private String maskPasswords(String text) {
        Matcher matcher = PASSWORD_PATTERN.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (matcher.find()) {
            String key = matcher.group(1);
            String separator = matcher.group(2);
            String replacement;
            if (matcher.group(4) != null) {
                // 双引号包裹值：掩码内部内容，保留引号
                replacement = key + separator + "\"" + mask(matcher.group(4)) + "\"";
            } else if (matcher.group(5) != null) {
                // 单引号包裹值：掩码内部内容，保留引号
                replacement = key + separator + "'" + mask(matcher.group(5)) + "'";
            } else {
                replacement = key + separator + mask(matcher.group(6));
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static String mask(String value) {
        return "*".repeat(Math.min(value.length(), MASK.length()));
    }
}
