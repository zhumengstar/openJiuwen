/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multimodal.audit.demo;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.example.multimodal.audit.AuditAgentFactory;
import com.openjiuwen.example.multimodal.audit.AuditModelConfig;
import com.openjiuwen.example.multimodal.audit.AuditPipeline;
import com.openjiuwen.harness.deep_agent.DeepAgent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 提额解控审核Agent Demo 入口。
 *
 * <p>运行前请设置环境变量：
 * <ul>
 *   <li>DEEPSEEK_API_KEY / DEEPSEEK_BASE_URL / DEEPSEEK_MODEL (DeepSeek文本编排模型)</li>
 *   <li>VISION_API_KEY / VISION_BASE_URL / VISION_MODEL (qwen视觉模型)</li>
 * </ul>
 * </p>
 *
 * <p>传入 JSON 文件路径作为参数，格式与 Excel 数据集"信息输入（总）"列一致。
 * 不传参数则使用内置示例数据。</p>
 *
 * @since 2026-09-07
 */
public class AuditDemo {
    private static final Logger LOG = LoggerFactory.getLogger(AuditDemo.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Demo入口：组装流水线并执行一次示例审核。
     *
     * @param args 可选的输入JSON文件路径
     * @throws Exception 执行异常
     */
    public static void main(String[] args) throws Exception {
        LOG.info("=== credit-limit audit assistant demo ===");

        // 1. 构建模型配置（从环境变量读取）
        AuditModelConfig config = AuditModelConfig.fromEnv();
        LOG.info("textModel: {} @ {}", config.getTextModel(), config.getTextApiBase());
        LOG.info("visionModel: {} @ {}", config.getVisionModel(), config.getVisionApiBase());

        // 2. 检查API Key
        if (config.getTextApiKey().isBlank()) {
            LOG.warn("[WARN] DEEPSEEK_API_KEY not detected, please set it and retry.");
            LOG.warn("example (PowerShell):");
            LOG.warn("  $env:DEEPSEEK_API_KEY='sk-xxx'");
            LOG.warn("agent assembly verification only, no actual model call.");
            try {
                DeepAgent agent = AuditAgentFactory.create(config);
                LOG.info("[OK] agent assembled: {}", agent.getCard().getName());
            } catch (IllegalStateException e) {
                LOG.error("[FAIL] agent assembly failed: {}", e.getMessage());
            }
            return;
        }

        // 3. 创建确定性流水线
        AuditPipeline pipeline = new AuditPipeline(config);
        LOG.info("[OK] audit pipeline created");

        // 4. 构造示例query
        String query = buildSampleQuery(args);
        LOG.info("=== input ===");
        LOG.info("{}", query);

        // 5. 执行
        LOG.info("=== audit start ===");
        long start = System.currentTimeMillis();
        Map<String, Object> report = pipeline.run(query);
        long elapsed = (System.currentTimeMillis() - start) / 1000;

        // 6. 输出
        LOG.info("=== audit result (cost {}s) ===", elapsed);
        String reportJson = MAPPER.writeValueAsString(report);
        LOG.info("{}", reportJson);
    }

    /**
     * 构造示例query：优先从命令行指定的JSON文件读取，否则使用内置示例数据。
     *
     * @param args 命令行参数
     * @return 标准输入query JSON字符串
     */
    private static String buildSampleQuery(String[] args) {
        if (args != null && args.length > 0) {
            return buildQueryFromJsonFile(args[0]);
        }
        return buildSampleQueryFallback();
    }

    /**
     * 从JSON文件构造标准query。
     *
     * @param jsonPath 输入JSON文件路径
     * @return 标准输入query JSON字符串
     */
    private static String buildQueryFromJsonFile(String jsonPath) {
        try {
            String content = Files.readString(Path.of(jsonPath));
            Map<String, Object> root = MAPPER.readValue(content,
                    new TypeReference<Map<String, Object>>() { });

            String caseId = String.valueOf(root.get("case_id"));
            Map<String, Object> app = mapValue(root.get("applicant"));
            Map<String, Object> cpty = mapValue(root.get("counterparty"));
            Map<String, Object> txn = mapValue(root.get("transaction"));
            Map<String, Object> sysParams = mapValue(root.get("system_params"));
            List<Map<String, Object>> imgList = listValue(root.get("image"));

            // 构建图片完整路径：图片基目录从环境变量 AUDIT_IMAGE_BASE 读取（本机数据集位置）
            String imageBase = System.getenv("AUDIT_IMAGE_BASE");
            if (imageBase == null || imageBase.isBlank()) {
                throw new IllegalStateException("请设置环境变量 AUDIT_IMAGE_BASE 指向图片数据集根目录"
                        + "（该目录下按 case_id 分子目录存放图片），示例（PowerShell）："
                        + " $env:AUDIT_IMAGE_BASE='D:/dataset/images'");
            }
            imageBase = imageBase.endsWith("/") || imageBase.endsWith("\\") ? imageBase : imageBase + "/";
            List<String> images = new ArrayList<>();
            if (imgList != null) {
                for (Map<String, Object> img : imgList) {
                    images.add(imageBase + caseId + "/" + String.valueOf(img.get("name")));
                }
            }

            Map<String, Object> applicant = new LinkedHashMap<>();
            applicant.put("name", app.getOrDefault("name", ""));
            applicant.put("id_number", app.getOrDefault("id_number", ""));
            applicant.put("bank_card", app.getOrDefault("card No", ""));

            Map<String, Object> transaction = new LinkedHashMap<>();
            transaction.put("time", txn.getOrDefault("time", ""));
            transaction.put("amount", txn.getOrDefault("amount", ""));
            transaction.put("counterparty_name", cpty.getOrDefault("name", ""));
            transaction.put("counterparty_account", cpty.getOrDefault("account_number", ""));

            String riskLevel = String.valueOf(sysParams.getOrDefault("risk_classification", "普通"));
            boolean within4Months = "是".equals(String.valueOf(sysParams.getOrDefault("time_limit_4_months", "否")));

            Map<String, Object> input = new LinkedHashMap<>();
            input.put("images", images);
            input.put("risk_level", riskLevel);
            input.put("control_duration_months", within4Months ? 3 : 6);
            input.put("applicant", applicant);
            input.put("transactions", List.of(transaction));

            StringBuilder sb = new StringBuilder();
            appendJson(sb, input, 0);
            return sb.toString();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read JSON input: " + jsonPath, e);
        }
    }

    /**
     * 构造内置示例query（未传参数时使用）。
     *
     * @return 标准输入query JSON字符串
     */
    private static String buildSampleQueryFallback() {
        List<String> images = List.of(
                "D:/audit/sample_id_card.jpg",
                "D:/audit/sample_contract.jpg"
        );

        Map<String, Object> applicant = new LinkedHashMap<>();
        applicant.put("name", "张三");
        applicant.put("id_number", "110101199001011234");
        applicant.put("bank_card", "6222021234567890123");

        Map<String, Object> txn = new LinkedHashMap<>();
        txn.put("time", "2026-07-01 14:30:00");
        txn.put("amount", "50000");
        txn.put("counterparty_name", "李四");
        txn.put("counterparty_account", "6222029876543210987");

        Map<String, Object> input = new LinkedHashMap<>();
        input.put("images", images);
        input.put("risk_level", "普通");
        input.put("control_duration_months", 3);
        input.put("applicant", applicant);
        input.put("transactions", List.of(txn));

        StringBuilder sb = new StringBuilder();
        appendJson(sb, input, 0);
        return sb.toString();
    }

    /**
     * 将对象安全转换为Map。
     *
     * @param obj 待转换对象
     * @return Map（非Map时返回空Map）
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapValue(Object obj) {
        if (obj instanceof Map) {
            return (Map<String, Object>) obj;
        }
        return new LinkedHashMap<>();
    }

    /**
     * 将对象安全转换为Map列表。
     *
     * @param obj 待转换对象
     * @return Map列表（非List时返回空列表）
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listValue(Object obj) {
        if (obj instanceof List) {
            return (List<Map<String, Object>>) obj;
        }
        return List.of();
    }

    /**
     * 将对象以带缩进的JSON格式追加到StringBuilder。
     *
     * @param sb     目标StringBuilder
     * @param value  待序列化对象
     * @param indent 当前缩进层级
     */
    private static void appendJson(StringBuilder sb, Object value, int indent) {
        String pad = "  ".repeat(indent);
        String padNext = "  ".repeat(indent + 1);
        if (value == null) {
            sb.append("null");
        } else if (value instanceof Map<?, ?> map) {
            sb.append("{\n");
            int i = 0;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (i++ > 0) {
                    sb.append(",\n");
                }
                sb.append(padNext).append("\"").append(e.getKey()).append("\": ");
                appendJson(sb, e.getValue(), indent + 1);
            }
            sb.append("\n").append(pad).append("}");
        } else if (value instanceof List<?> list) {
            sb.append("[\n");
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    sb.append(",\n");
                }
                sb.append(padNext);
                appendJson(sb, list.get(i), indent + 1);
            }
            sb.append("\n").append(pad).append("]");
        } else if (value instanceof Number || value instanceof Boolean) {
            sb.append(value);
        } else {
            sb.append("\"").append(value.toString().replace("\"", "\\\"")).append("\"");
        }
    }
}
