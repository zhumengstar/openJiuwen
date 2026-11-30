/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multimodal.audit;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 提额解控审核的确定性流水线主控类。
 *
 * <p>用 Java 代码硬编码 5 步审核流程（图片分类→合规审核→数据合并→完整性审核→相关性审核），
 * 用 context 字典结构化存储每一步结果，取代"主模型通过 task_tool 自主编排"的模型主导方式。</p>
 *
 * <p>与 {@link AuditAgentFactory} 的关系：本类复用其创建的主 DeepAgent 作为子 agent 容器，
 * 通过 {@link DeepAgent#createSubagent(String, String)} 按名字获取子 agent 实例，再顺序调用
 * 各子 agent 的 {@code invoke}。流程控制由本类代码负责，不再依赖主模型的记忆与转述。</p>
 *
 * @since 2026-09-07
 */
public class AuditPipeline {
    private static final Logger LOG = LoggerFactory.getLogger(AuditPipeline.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Pattern POSITION_LABEL = Pattern.compile("图片(\\d+)");

    private final DeepAgent orchestrator;

    /**
     * 构造审核流水线。
     *
     * @param config 模型配置
     */
    public AuditPipeline(AuditModelConfig config) {
        this.orchestrator = AuditAgentFactory.create(config);
    }

    /**
     * 执行完整审核流水线。
     *
     * @param query 标准输入 JSON 字符串，字段：images / risk_level /
     *              control_duration_months / applicant / transactions
     * @return 最终审核报告（结构化 Map）
     */
    public Map<String, Object> run(String query) {
        return run(query, null);
    }

    /**
     * 执行完整审核流水线，并在每一步完成后通过 listener 回调推送结构化结果。
     *
     * @param query    标准输入 JSON 字符串，字段：images / risk_level /
     *                 control_duration_months / applicant / transactions
     * @param listener 步骤回调监听器，可为 null
     * @return 最终审核报告（结构化 Map）
     */
    public Map<String, Object> run(String query, AuditStepListener listener) {
        try {
            Map<String, Object> input = parseInput(query);
            Map<String, Object> context = new LinkedHashMap<>();
            context.put("input", input);
            LOG.info("[PIPELINE] input parsed, context keys={}", context.keySet());
            LOG.info("[PIPELINE] input JSON={}", toJson(input));

            // 预处理：图片统一压缩并缓存一次，三个视觉子 agent 共享（省去各自重复读盘+压缩）
            AuditImageCache.preload(imageList(input));

            // Step 1：图片分类
            Map<String, Object> parse = invokeSubAgent("1/5", "image-classifier", buildClassifyTask(input));
            context.put("parse", parse);
            printContextKeys(context, "parse");
            notifyStep(listener, "图片分类", parse);

            // Step 2：合规性审核（依赖 Step1 分类结果 + 图片路径）
            Map<String, Object> compliance = invokeSubAgent("2/5", "compliance-reviewer",
                    buildComplianceTask(input, parse));
            context.put("compliance", compliance);
            printContextKeys(context, "compliance");
            notifyStep(listener, "合规性审核", compliance);

            // Step 3：数据合并（依赖 Step1 + Step2 结果）
            // 纯确定性规则，替代 data-merger 子 agent 的 LLM 调用（性能优化：省一次完整模型调用）
            LOG.info("==================== [3/5] data-merger(java-rules) start ====================");
            Map<String, Object> merged = mergeImages(input, parse, compliance);
            LOG.info("[PARSED] data-merger(java-rules) merged JSON:");
            LOG.info("{}", toJson(merged));
            LOG.info("==================== [3/5] data-merger(java-rules) done ====================");
            context.put("merged", merged);
            printContextKeys(context, "merged");
            notifyStep(listener, "数据合并", merged);

            // Step 4/5：完整性与相关性并行执行（两者都只依赖 Step3 合并结果，无相互依赖）。
            // 各子 agent 独立 sessionId/workspace/Model 实例，无共享可变状态；结果按原顺序写回与回调。
            LOG.info("[PIPELINE] Step4/Step5 start in parallel");
            Map<String, Map<String, Object>> parallel = runParallel(input, merged);
            Map<String, Object> completeness = parallel.get("completeness");
            Map<String, Object> relevance = parallel.get("relevance");

            context.put("completeness", completeness);
            printContextKeys(context, "completeness");
            notifyStep(listener, "完整性审核", completeness);

            context.put("relevance", relevance);
            printContextKeys(context, "relevance");
            notifyStep(listener, "相关性审核", relevance);

            LOG.info("[PIPELINE] all 5 steps finished, context keys={}", context.keySet());
            Map<String, Object> report = buildReport(context);
            notifyDone(listener, report);
            return report;
        } catch (InterruptedException e) {
            notifyError(listener, e);
            throw new IllegalStateException("流水线执行被中断", e);
        } catch (RuntimeException e) {
            notifyError(listener, e);
            throw e;
        }
    }

    /**
     * 并行执行 Step4（完整性）与 Step5（相关性）子 agent。
     *
     * @param input  标准输入
     * @param merged 数据合并结果
     * @return 含 completeness 与 relevance 两键的结果Map
     * @throws InterruptedException 任务被中断时抛出
     */
    private Map<String, Map<String, Object>> runParallel(Map<String, Object> input,
                                                         Map<String, Object> merged) throws InterruptedException {
        ExecutorService pool = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        Map<String, Map<String, Object>> results = new LinkedHashMap<>();
        try {
            Future<Map<String, Object>> f4 = pool.submit(() ->
                    invokeSubAgent("4/5", "completeness-reviewer", buildCompletenessTask(input, merged)));
            Future<Map<String, Object>> f5 = pool.submit(() ->
                    invokeSubAgent("5/5", "relevance-reviewer", buildRelevanceTask(input, merged)));
            results.put("completeness", f4.get());
            results.put("relevance", f5.get());
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            throw cause instanceof RuntimeException runtimeException
                    ? runtimeException : new IllegalStateException(cause);
        } finally {
            pool.shutdownNow();
        }
        return results;
    }

    /**
     * 通知监听器步骤完成（可为null）。
     *
     * @param listener 监听器
     * @param step     步骤名
     * @param result   步骤结果
     */
    private void notifyStep(AuditStepListener listener, String step, Map<String, Object> result) {
        if (listener != null) {
            listener.onStep(step, result);
        }
    }

    /**
     * 通知监听器流水线完成（可为null）。
     *
     * @param listener 监听器
     * @param report   最终报告
     */
    private void notifyDone(AuditStepListener listener, Map<String, Object> report) {
        if (listener != null) {
            listener.onDone(report);
        }
    }

    /**
     * 通知监听器流水线异常（可为null）。
     *
     * @param listener 监听器
     * @param error    异常
     */
    private void notifyError(AuditStepListener listener, Exception error) {
        if (listener != null) {
            listener.onError(error);
        }
    }

    // ==================== 子 agent 调用 ====================

    /**
     * 调用指定类型的子 agent 并解析其JSON输出。
     *
     * @param stepNo          步骤编号（如"1/5"）
     * @param type            子 agent 类型标识
     * @param taskDescription 任务描述
     * @return 解析后的结构化结果
     */
    private Map<String, Object> invokeSubAgent(String stepNo, String type, String taskDescription) {
        String sessionId = "audit_sub_" + type + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        LOG.info("==================== [{}] {} start ====================", stepNo, type);
        LOG.info("[TASK] {} input task_description:", type);
        LOG.info("{}", taskDescription);
        LOG.info("[CALL] {} invoke in progress...", type);

        DeepAgent sub = orchestrator.createSubagent(type, sessionId);
        Map<String, Object> result = sub.invoke(Map.of(
                "query", taskDescription,
                "conversation_id", sessionId
        ));

        String output = String.valueOf(result == null ? "" : result.getOrDefault("output", ""));
        LOG.info("[RAW] {} raw output:", type);
        LOG.info("{}", output);

        Map<String, Object> parsed = parseJson(output, type);
        LOG.info("[PARSED] {} parsed JSON:", type);
        LOG.info("{}", toJson(parsed));
        LOG.info("==================== [{}] {} done ====================", stepNo, type);
        return parsed;
    }

    /**
     * 打印当前context键集合（定位新增键）。
     *
     * @param context   上下文
     * @param justAdded 刚写入的键名
     */
    private void printContextKeys(Map<String, Object> context, String justAdded) {
        LOG.info("[CONTEXT] stored into context[\"{}\"], current context keys={}", justAdded, context.keySet());
    }

    // ==================== 输入解析 ====================

    /**
     * 解析标准输入query JSON。
     *
     * @param query 标准输入 JSON 字符串
     * @return 结构化输入
     */
    private Map<String, Object> parseInput(String query) {
        try {
            return MAPPER.readValue(query, new TypeReference<Map<String, Object>>() { });
        } catch (IOException e) {
            throw new IllegalStateException("输入 JSON 解析失败: " + e.getMessage(), e);
        }
    }

    /**
     * 从子 agent 文本输出中提取并解析JSON对象。
     *
     * @param text 子 agent 原始输出
     * @param step 步骤标识（用于错误信息）
     * @return 解析后的结构化结果
     */
    private Map<String, Object> parseJson(String text, String step) {
        String cleaned = stripCodeFence(text);
        int start = cleaned.indexOf('{');
        int end = cleaned.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new IllegalStateException("[" + step + "] 未找到 JSON 对象，原始输出: " + truncate(text));
        }
        String json = cleaned.substring(start, end + 1);
        try {
            return MAPPER.readValue(json, new TypeReference<Map<String, Object>>() { });
        } catch (IOException e) {
            throw new IllegalStateException("[" + step + "] JSON 解析失败: " + e.getMessage()
                    + "，原始输出: " + truncate(json), e);
        }
    }

    /**
     * 去掉Markdown代码围栏。
     *
     * @param text 原始文本
     * @return 去围栏后的文本
     */
    private String stripCodeFence(String text) {
        String cleaned = text == null ? "" : text.trim();
        if (cleaned.startsWith("```")) {
            int firstNewline = cleaned.indexOf('\n');
            if (firstNewline >= 0) {
                cleaned = cleaned.substring(firstNewline + 1);
            }
            int lastFence = cleaned.lastIndexOf("```");
            if (lastFence >= 0) {
                cleaned = cleaned.substring(0, lastFence);
            }
        }
        return cleaned.trim();
    }

    /**
     * 截断超长文本（用于日志与错误信息）。
     *
     * @param text 原始文本
     * @return 截断后的文本（最多500字符）
     */
    private String truncate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() > 500 ? text.substring(0, 500) + "...(截断)" : text;
    }

    // ==================== task_description 构造 ====================

    /**
     * 构造图片分类任务的描述文本。
     *
     * @param input 标准输入
     * @return 任务描述
     */
    private String buildClassifyTask(Map<String, Object> input) {
        List<String> images = imageList(input);
        Map<String, Object> applicant = mapValue(input.get("applicant"));
        StringBuilder sb = new StringBuilder();
        sb.append("请对以下图片进行分类。图片路径列表：\n");
        appendNumberedImages(sb, images);
        // 提供申请人/交易对手参照信息，用于判定转账记录的付款人/收款人方向
        sb.append("\n申请人信息：姓名=").append(str(applicant.get("name")))
                .append("，身份证号=").append(str(applicant.get("id_number")))
                .append("，银行卡号=").append(str(applicant.get("bank_card"))).append("\n");
        sb.append("可疑交易流水（含交易对手信息）：\n").append(toJson(input.get("transactions"))).append("\n");
        sb.append("\n请加载所有图片后分类，严格按 JSON 格式输出，不要添加任何额外说明文字。");
        return sb.toString();
    }

    /**
     * 构造合规性审核任务的描述文本。
     *
     * @param input 标准输入
     * @param parse 图片分类结果
     * @return 任务描述
     */
    private String buildComplianceTask(Map<String, Object> input, Map<String, Object> parse) {
        List<String> images = imageList(input);
        StringBuilder sb = new StringBuilder();
        sb.append("以下是已分类的图片，请逐张进行合规性审核。\n");
        sb.append("图片分类结果：\n").append(toJson(parse)).append("\n\n");
        sb.append("图片路径列表：\n");
        appendNumberedImages(sb, images);
        sb.append("\n请加载所有图片后审核，严格按 JSON 格式输出，不要添加任何额外说明文字。");
        return sb.toString();
    }

    // ==================== 数据合并（Java 规则实现） ====================

    /**
     * 数据合并：遍历合规性审核结果，保留"通过"图片，剔除"不通过"/"待人工审核"图片。
     * 输出 schema 与原 data-merger 子 agent（LLM）完全一致，消费方零改动。
     *
     * @param input      标准输入
     * @param parse      图片分类结果
     * @param compliance 合规性审核结果
     * @return 数据合并结果
     */
    private Map<String, Object> mergeImages(Map<String, Object> input, Map<String, Object> parse,
                                            Map<String, Object> compliance) {
        List<String> imagePaths = imageList(input);
        Map<String, Map<String, Object>> classificationByBaseName = classificationByBaseName(parse);

        List<Map<String, Object>> passed = new ArrayList<>();
        List<Map<String, Object>> rejected = new ArrayList<>();
        Object resultsRaw = compliance.get("合规性审核结果");
        List<?> results = resultsRaw instanceof List<?> list ? list : List.of();

        for (Object item : results) {
            if (!(item instanceof Map<?, ?> entry)) {
                continue;
            }
            String image = str(entry.get("image"));
            String result = str(entry.get("result"));
            String path = resolveImagePath(imagePaths, image);
            String fileName = path.isEmpty() ? image : fileNameOf(path);
            // 分类索引优先按解析后的路径主名查（兼容合规结果使用"图片N"位置标签的命名风格）
            Map<String, Object> classification = classificationByBaseName.get(
                    path.isEmpty() ? baseName(image) : baseName(path));
            String type = classification == null
                    ? ""
                    : str(classification.get("category")) + "-" + str(classification.get("subcategory"));

            Map<String, Object> detail = new LinkedHashMap<>();
            if ("通过".equals(result)) {
                detail.put("类型", type);
                detail.put("图片名称", fileName);
                detail.put("路径", path);
                Map<String, Object> wrapper = new LinkedHashMap<>();
                wrapper.put("图片" + (passed.size() + 1), detail);
                passed.add(wrapper);
            } else {
                detail.put("结论", result);
                detail.put("类型", type);
                detail.put("图片名称", fileName);
                detail.put("路径", path);
                Map<String, Object> wrapper = new LinkedHashMap<>();
                wrapper.put("图片" + (rejected.size() + 1), detail);
                rejected.add(wrapper);
            }
        }

        Map<String, Object> merged = new LinkedHashMap<>();
        merged.put("通过图片列表", passed);
        merged.put("被剔除图片", rejected);
        merged.put("总结", "共" + results.size() + "张图片，通过" + passed.size() + "张，"
                + "剔除" + rejected.size() + "张");
        return merged;
    }

    /**
     * 分类结果按图片主名（去扩展名）建索引。
     *
     * @param parse 图片分类结果
     * @return 主名到分类条目的索引
     */
    private Map<String, Map<String, Object>> classificationByBaseName(Map<String, Object> parse) {
        Map<String, Map<String, Object>> index = new LinkedHashMap<>();
        Object resultsRaw = parse.get("overall_result");
        List<?> results = resultsRaw instanceof List<?> list ? list : List.of();
        for (Object item : results) {
            if (item instanceof Map<?, ?> entry) {
                index.put(baseName(str(entry.get("image"))), mapValue(entry));
            }
        }
        return index;
    }

    /**
     * 在原始图片路径列表中查找与合规结果图片名匹配的完整路径。
     * 兼容两种命名风格：文件名（如"合同1.jpg"）按主名匹配；位置标签（如"图片1"）按下标映射回原始路径列表。
     *
     * @param imagePaths 原始图片路径列表
     * @param image      合规结果中的图片名
     * @return 匹配的完整路径（未匹配返回空串）
     */
    private String resolveImagePath(List<String> imagePaths, String image) {
        if (image == null || image.isBlank()) {
            return "";
        }
        // 位置标签风格："图片N" → 第N张原始图片
        Matcher label = POSITION_LABEL.matcher(image.trim());
        if (label.matches()) {
            int index = Integer.parseInt(label.group(1)) - 1;
            return index >= 0 && index < imagePaths.size() ? imagePaths.get(index) : "";
        }
        for (String path : imagePaths) {
            if (baseName(path).equals(baseName(image))) {
                return path;
            }
        }
        // 兜底：合规结果中的 image 已是完整路径
        return Files.exists(Path.of(image)) ? image : "";
    }

    /**
     * 取路径的文件名部分。
     *
     * @param path 路径
     * @return 文件名
     */
    private String fileNameOf(String path) {
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    /**
     * 取文件主名（去扩展名）。
     *
     * @param name 文件名或路径
     * @return 主名
     */
    private String baseName(String name) {
        if (name == null) {
            return "";
        }
        String fileName = fileNameOf(name.trim());
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    /**
     * 构造完整性审核任务的描述文本。
     *
     * @param input  标准输入
     * @param merged 数据合并结果
     * @return 任务描述
     */
    private String buildCompletenessTask(Map<String, Object> input, Map<String, Object> merged) {
        StringBuilder sb = new StringBuilder();
        sb.append("请对以下通过合规审核的图片进行完整性审核。\n");
        sb.append("通过图片分类信息：\n").append(toJson(merged)).append("\n\n");
        sb.append("风险分类：").append(str(input.get("risk_level"))).append("\n");
        sb.append("管控时间（月）：").append(str(input.get("control_duration_months"))).append("\n");
        sb.append("是否大于4个月：").append(isGreaterThan4Months(input) ? "是" : "否").append("\n");
        sb.append("严格按 JSON 格式输出，不要添加任何额外说明文字。");
        return sb.toString();
    }

    /**
     * 构造相关性审核任务的描述文本。
     *
     * @param input  标准输入
     * @param merged 数据合并结果
     * @return 任务描述
     */
    private String buildRelevanceTask(Map<String, Object> input, Map<String, Object> merged) {
        Map<String, Object> applicant = mapValue(input.get("applicant"));
        StringBuilder sb = new StringBuilder();
        sb.append("请对以下通过合规审核的图片进行相关性审核。\n\n");
        // 输入格式与提示词"二、输入数据固定结构"逐字段对齐，避免格式差异引起误读
        sb.append("系统参考信息\n");
        sb.append("风险分类打标：").append(str(input.get("risk_level")))
                .append("；管控时间是否大于 4 个月：").append(isGreaterThan4Months(input) ? "是" : "否").append("\n");
        sb.append("申请人信息\n");
        sb.append("姓名：").append(str(applicant.get("name")))
                .append("；身份证号码：").append(str(applicant.get("id_number")))
                .append("；银行卡号：").append(str(applicant.get("bank_card"))).append("\n");
        sb.append("可疑交易流水\n");
        List<?> transactions = input.get("transactions") instanceof List<?> list ? list : List.of();
        for (int i = 0; i < transactions.size(); i++) {
            Map<String, Object> txn = mapValue(transactions.get(i));
            sb.append("交易流水 ").append(i + 1).append("：交易时间 ").append(str(txn.get("time")))
                    .append("、交易金额 ").append(str(txn.get("amount")))
                    .append("、交易对手姓名 ").append(str(txn.get("counterparty_name")))
                    .append("、交易对手账号 ").append(str(txn.get("counterparty_account"))).append("\n");
        }
        sb.append("待审核图片\n");
        appendMergedImages(sb, merged);
        sb.append("\n图片路径列表：\n").append(toJson(extractPassedImagePaths(merged))).append("\n");
        sb.append("严格按 JSON 格式输出，不要添加任何额外说明文字。");
        return sb.toString();
    }

    /**
     * 按"图片 X：{类型：大类，图片名称：小类}"格式输出待审核图片（与相关性提示词的输入结构对齐）。
     *
     * @param sb      目标StringBuilder
     * @param merged  数据合并结果
     */
    private void appendMergedImages(StringBuilder sb, Map<String, Object> merged) {
        Object passedRaw = merged.get("通过图片列表");
        List<?> passed = passedRaw instanceof List<?> list ? list : List.of();
        int index = 1;
        for (Object item : passed) {
            if (item instanceof Map<?, ?> wrapper && !wrapper.isEmpty()) {
                Object detailRaw = wrapper.values().iterator().next();
                if (detailRaw instanceof Map<?, ?> detail) {
                    String type = str(detail.get("类型"));
                    int dash = type.indexOf('-');
                    String category = dash > 0 ? type.substring(0, dash) : type;
                    String subcategory = dash > 0 ? type.substring(dash + 1) : "";
                    sb.append("图片").append(index++).append("：{类型：").append(category)
                            .append("，图片名称：").append(subcategory).append("}\n");
                }
            }
        }
    }

    // ==================== 报告生成 ====================

    /**
     * 由各步骤结果组装最终审核报告。
     *
     * @param context 流水线上下文
     * @return 最终审核报告
     */
    private Map<String, Object> buildReport(Map<String, Object> context) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("图片分类结果", context.get("parse"));
        report.put("合规性审核结果", context.get("compliance"));
        report.put("数据合并结果", context.get("merged"));
        report.put("完整性审核结果", context.get("completeness"));
        report.put("相关性审核结果", context.get("relevance"));

        Map<String, Object> conclusion = new LinkedHashMap<>();
        conclusion.put("完整性", fieldOf(context.get("completeness"), "完整性审核结果"));
        conclusion.put("相关性", fieldOf(context.get("relevance"), "推导结论"));
        conclusion.put("建议", "根据完整性与相关性审核结果综合判断");
        report.put("最终结论", conclusion);
        return report;
    }

    // ==================== 工具方法 ====================

    /**
     * 按编号追加图片路径列表。
     *
     * @param sb     目标StringBuilder
     * @param images 图片路径列表
     */
    private void appendNumberedImages(StringBuilder sb, List<String> images) {
        for (int i = 0; i < images.size(); i++) {
            sb.append("图片").append(i + 1).append(": ").append(images.get(i)).append("\n");
        }
    }

    /**
     * 从标准输入提取图片路径列表。
     *
     * @param input 标准输入
     * @return 图片路径列表
     */
    private List<String> imageList(Map<String, Object> input) {
        Object images = input.get("images");
        List<String> result = new ArrayList<>();
        if (images instanceof List<?> list) {
            for (Object item : list) {
                result.add(String.valueOf(item));
            }
        }
        return result;
    }

    /**
     * 判断管控时间是否大于4个月。
     *
     * @param input 标准输入
     * @return 是否大于4个月
     */
    private boolean isGreaterThan4Months(Map<String, Object> input) {
        Object value = input.get("control_duration_months");
        if (value instanceof Number number) {
            return number.doubleValue() > 4;
        }
        try {
            return Double.parseDouble(String.valueOf(value)) > 4;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    /**
     * 从数据合并结果中提取"通过图片"的路径列表。
     * 数据结构约定：{"通过图片列表":[{"图片X":{"类型":..., "图片名称":..., "路径":...}}]}
     *
     * @param merged 数据合并结果
     * @return 通过图片的路径列表
     */
    private List<String> extractPassedImagePaths(Map<String, Object> merged) {
        List<String> paths = new ArrayList<>();
        Object passed = merged.get("通过图片列表");
        if (passed instanceof List<?> list) {
            for (Object item : list) {
                collectPath(item, paths);
            }
        }
        return paths;
    }

    /**
     * 从单个"图片X"包装条目中收集路径。
     *
     * @param item  包装条目（如{"图片1":{...}}）
     * @param paths 收集目标列表
     */
    private void collectPath(Object item, List<String> paths) {
        if (!(item instanceof Map<?, ?> entry)) {
            return;
        }
        for (Object value : entry.values()) {
            if (value instanceof Map<?, ?> info && info.get("路径") != null) {
                paths.add(String.valueOf(info.get("路径")));
            }
        }
    }

    /**
     * 读取Map指定字段（非Map返回空串）。
     *
     * @param map 待读取对象
     * @param key 字段名
     * @return 字段值（缺失返回空串）
     */
    private Object fieldOf(Object map, String key) {
        if (map instanceof Map<?, ?> m) {
            return m.get(key);
        }
        return "";
    }

    /**
     * 将对象安全转换为Map。
     *
     * @param obj 待转换对象
     * @return Map（非Map时返回空Map）
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> mapValue(Object obj) {
        if (obj instanceof Map) {
            return (Map<String, Object>) obj;
        }
        return new LinkedHashMap<>();
    }

    /**
     * 将对象转为字符串（null转为空串）。
     *
     * @param obj 待转换对象
     * @return 字符串
     */
    private String str(Object obj) {
        return obj == null ? "" : String.valueOf(obj);
    }

    /**
     * 将对象序列化为JSON字符串（失败时返回toString结果）。
     *
     * @param obj 待序列化对象
     * @return JSON字符串
     */
    private String toJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (IOException e) {
            return String.valueOf(obj);
        }
    }
}
