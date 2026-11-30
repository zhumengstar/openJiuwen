/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DeepAnalyze 宿主配置绑定（deepanalyze.*）。
 *
 * <p>core 机制配置项（超时分层、弹性轮次）以对应 core 特性合入为生效前置；
 * 前置未满足时配置项存在但不生效，且不改变现状行为。</p>
 *
 * @since 0.1.1
 */
@ConfigurationProperties(prefix = "deepanalyze")
public class DaProperties {
    private final Model model = new Model();
    private final TurnBudget turnBudget = new TurnBudget();
    private final Skills skills = new Skills();
    private final Plugins plugins = new Plugins();
    private final Tools tools = new Tools();
    private final Security security = new Security();
    private final TaskLoop taskLoop = new TaskLoop();
    private final LoopGuard loopGuard = new LoopGuard();
    private final Workflow workflow = new Workflow();
    private final ProgressiveTool progressiveTool = new ProgressiveTool();
    private final EmbeddedTools embeddedTools = new EmbeddedTools();
    private final AskUser askUser = new AskUser();
    private final ToolContext toolContext = new ToolContext();
    private final Workspace workspace = new Workspace();
    private final Push push = new Push();
    private final Compression compression = new Compression();

    private List<McpServerConfig> mcps = new ArrayList<>();
    private List<McpServerConfig> toolServices = new ArrayList<>();
    private String mcpsFile = "";

    /**
     * 服务化工具的服务清单（工具组服务、知识服务；OpenAPI 描述文件 + params[base_url]，
     * 工具以原名挂成 DA 工具，见 DaServiceTools）。
     *
     * @return 服务清单
     */
    public List<McpServerConfig> getToolServices() {
        return toolServices;
    }

    /**
     * 设置服务化工具的服务清单。
     *
     * @param toolServices 服务清单
     */
    public void setToolServices(List<McpServerConfig> toolServices) {
        this.toolServices = toolServices;
    }

    /**
     * mcps yaml 文件路径（classpath: 或 file:；工具组 MVP 联调的管道形态）。
     *
     * @return 路径（空=不加载文件）
     */
    public String getMcpsFile() {
        return mcpsFile;
    }

    /**
     * 设置 mcps yaml 文件路径。
     *
     * @param mcpsFile 路径
     */
    public void setMcpsFile(String mcpsFile) {
        this.mcpsFile = mcpsFile;
    }

    /**
     * MCP/OpenAPI 外部工具服务清单（透传 DeepAgentConfig.mcps——core 侧消费面在场，
     * 本属性即 yaml→config 的绑定层；OpenAPI 外部服务形态 clientType=openapi +
     * serverPath=spec URL）。
     *
     * @return 外部工具服务清单
     */
    public List<McpServerConfig> getMcps() {
        return mcps;
    }

    /**
     * 设置外部工具服务清单。
     *
     * @param mcps 服务清单
     */
    public void setMcps(List<McpServerConfig> mcps) {
        this.mcps = mcps;
    }

    /**
     * 模型接入配置。
     *
     * @return 模型配置
     */
    public Model getModel() {
        return model;
    }

    /**
     * 轮次预算配置。
     *
     * @return 轮次预算配置
     */
    public TurnBudget getTurnBudget() {
        return turnBudget;
    }

    /**
     * 技能配置。
     *
     * @return 技能配置
     */
    public Skills getSkills() {
        return skills;
    }

    /**
     * 插件配置。
     *
     * @return 插件配置
     */
    public Plugins getPlugins() {
        return plugins;
    }

    /**
     * 工具装配面配置。
     *
     * @return 工具配置
     */
    public Tools getTools() {
        return tools;
    }

    /**
     * 安全配置。
     *
     * @return 安全配置
     */
    public Security getSecurity() {
        return security;
    }

    /**
     * 任务循环配置。
     *
     * @return 任务循环配置
     */
    public TaskLoop getTaskLoop() {
        return taskLoop;
    }

    /**
     * 循环收敛护栏配置。
     *
     * @return 护栏配置
     */
    public LoopGuard getLoopGuard() {
        return loopGuard;
    }

    /**
     * 请求级工具上下文配置（tool-context）。
     *
     * @return 上下文配置
     */
    public ToolContext getToolContext() {
        return toolContext;
    }

    /**
     * 会话工作区配置（workspace）。
     *
     * @return 工作区配置
     */
    public Workspace getWorkspace() {
        return workspace;
    }

    /**
     * 推送族配置（push）。
     *
     * @return 推送配置
     */
    public Push getPush() {
        return push;
    }

    /**
     * 压缩取回配置（compression）。
     *
     * @return 压缩配置
     */
    public Compression getCompression() {
        return compression;
    }

    /**
     * 确定性工作流配置（1030 §二.7 workflow_run 挂载门控）。
     *
     * @return 工作流配置
     */
    public Workflow getWorkflow() {
        return workflow;
    }

    /**
     * 渐进工具披露配置（延迟加载 rail 装配门控，默认关）。
     *
     * @return 渐进披露配置
     */
    public ProgressiveTool getProgressiveTool() {
        return progressiveTool;
    }

    /**
     * 内嵌工具装配配置（文件五件 + 技能八件的聚合上架门控）。
     *
     * @return 内嵌工具配置
     */
    public EmbeddedTools getEmbeddedTools() {
        return embeddedTools;
    }

    /**
     * ask_user 提问件装配配置（工具卡＋中断 rail）。
     *
     * @return ask_user 配置
     */
    public AskUser getAskUser() {
        return askUser;
    }

    /**
     * 模型接入配置（透传 DeepAgentConfig.model/backend）。
     *
     * @since 0.1.1
     */
    public static class Model {
        private Map<String, Object> model = new LinkedHashMap<>();
        private Map<String, Object> backend = new LinkedHashMap<>();
        private int maxIterations = 60;
        private final Timeout timeout = new Timeout();
        private final Retry retry = new Retry();

        /**
         * 模型请求参数 map（消费键以 core applyModelConfig 为准，不放连接参数）。
         *
         * @return 模型 map
         */
        public Map<String, Object> getModel() {
            return model;
        }

        /**
         * 设置模型 map。
         *
         * @param model 模型 map
         */
        public void setModel(Map<String, Object> model) {
            this.model = model;
        }

        /**
         * 连接参数 map（snake_case：client_provider/api_key/base_url）。
         *
         * @return 连接参数 map
         */
        public Map<String, Object> getBackend() {
            return backend;
        }

        /**
         * 设置连接参数 map。
         *
         * @param backend 连接参数 map
         */
        public void setBackend(Map<String, Object> backend) {
            this.backend = backend;
        }

        /**
         * 最大轮次（DeepAgentConfig.maxIterations，硬截断语义不动）。
         *
         * @return 最大轮次
         */
        public int getMaxIterations() {
            return maxIterations;
        }

        /**
         * 设置最大轮次。
         *
         * @param maxIterations 最大轮次
         */
        public void setMaxIterations(int maxIterations) {
            this.maxIterations = maxIterations;
        }

        /**
         * 超时分层配置（前置：core 特性合入，前置未满足不生效）。
         *
         * @return 超时配置
         */
        public Timeout getTimeout() {
            return timeout;
        }

        /**
         * 模型调用重试配置（分类重试消费面）。
         *
         * @return 重试配置
         */
        public Retry getRetry() {
            return retry;
        }
    }

    /**
     * 模型调用重试配置（core 分类重试消费面；null = 未声明，不写 backend map，
     * 取 core ModelClientConfig 默认值）。
     *
     * @since 0.1.4
     */
    public static class Retry {
        private Integer maxRetries;

        /**
         * 单任务模型调用最大重试次数（null = core 默认 2）。
         *
         * @return 最大重试次数（未声明为 null）
         */
        public Integer getMaxRetries() {
            return maxRetries;
        }

        /**
         * 设置最大重试次数。
         *
         * @param maxRetries 最大重试次数（非负；null 表示未声明）
         */
        public void setMaxRetries(Integer maxRetries) {
            if (maxRetries != null && maxRetries < 0) {
                throw new IllegalArgumentException("maxRetries must be nonnegative");
            }
            this.maxRetries = maxRetries;
        }
    }

    /**
     * 超时分层配置（core 特性前置，现状单层超时语义不动）。
     *
     * @since 0.1.1
     */
    public static class Timeout {
        private int connectSeconds = 10;
        private int streamIdleSeconds = 600;

        /**
         * 连接超时秒数。
         *
         * @return 连接超时
         */
        public int getConnectSeconds() {
            return connectSeconds;
        }

        /**
         * 设置连接超时秒数（正数，非法值绑定期 fail-fast）。
         *
         * @param connectSeconds 连接超时
         */
        public void setConnectSeconds(int connectSeconds) {
            if (connectSeconds <= 0) {
                throw new IllegalArgumentException("connectSeconds must be positive");
            }
            this.connectSeconds = connectSeconds;
        }

        /**
         * 数据段空闲超时秒数。
         *
         * @return 空闲超时
         */
        public int getStreamIdleSeconds() {
            return streamIdleSeconds;
        }

        /**
         * 设置数据段空闲超时秒数（正数，非法值绑定期 fail-fast）。
         *
         * @param streamIdleSeconds 空闲超时
         */
        public void setStreamIdleSeconds(int streamIdleSeconds) {
            if (streamIdleSeconds <= 0) {
                throw new IllegalArgumentException("streamIdleSeconds must be positive");
            }
            this.streamIdleSeconds = streamIdleSeconds;
        }
    }

    /**
     * 轮次预算配置。
     *
     * @since 0.1.1
     */
    public static class TurnBudget {
        private boolean isElasticEnabled;
        private int suggestedRounds = 0;
        private int defaultGuaranteedRounds = 30;
        private int hardLimit = 0;
        private int firstCheckpoint = 0;
        private final Estimation estimation = new Estimation();

        /**
         * 弹性预算开关（前置：core 特性合入）。
         *
         * @return true 表示开启
         */
        public boolean isElasticEnabled() {
            return isElasticEnabled;
        }

        /**
         * 设置弹性预算开关。
         *
         * @param isElasticEnabled 开关值
         */
        public void setElasticEnabled(boolean isElasticEnabled) {
            this.isElasticEnabled = isElasticEnabled;
        }

        /**
         * 建议轮数（0 = 未声明，回落 default-guaranteed-rounds）。
         *
         * @return 建议轮数
         */
        public int getSuggestedRounds() {
            return suggestedRounds;
        }

        /**
         * 设置建议轮数。
         *
         * @param suggestedRounds 建议轮数（非负，0 表示未声明）
         */
        public void setSuggestedRounds(int suggestedRounds) {
            if (suggestedRounds < 0) {
                throw new IllegalArgumentException("suggestedRounds must be nonnegative");
            }
            this.suggestedRounds = suggestedRounds;
        }

        /**
         * 兜底保底轮数（建议轮数未声明时的保底值）。
         *
         * @return 保底轮数
         */
        public int getDefaultGuaranteedRounds() {
            return defaultGuaranteedRounds;
        }

        /**
         * 设置兜底保底轮数。
         *
         * @param defaultGuaranteedRounds 保底轮数（正数）
         */
        public void setDefaultGuaranteedRounds(int defaultGuaranteedRounds) {
            if (defaultGuaranteedRounds <= 0) {
                throw new IllegalArgumentException("defaultGuaranteedRounds must be positive");
            }
            this.defaultGuaranteedRounds = defaultGuaranteedRounds;
        }

        /**
         * 预算硬上限（0 = 未声明，按 max(保底×2, 200) 推导）。
         *
         * @return 硬上限
         */
        public int getHardLimit() {
            return hardLimit;
        }

        /**
         * 设置预算硬上限。
         *
         * @param hardLimit 硬上限（非负，0 表示未声明）
         */
        public void setHardLimit(int hardLimit) {
            if (hardLimit < 0) {
                throw new IllegalArgumentException("hardLimit must be nonnegative");
            }
            this.hardLimit = hardLimit;
        }

        /**
         * 首个检查点轮次（0 = 未声明，按 max(10, 保底) 推导）。
         *
         * @return 首检查点
         */
        public int getFirstCheckpoint() {
            return firstCheckpoint;
        }

        /**
         * 设置首个检查点轮次。
         *
         * @param firstCheckpoint 首检查点（非负，0 表示未声明）
         */
        public void setFirstCheckpoint(int firstCheckpoint) {
            if (firstCheckpoint < 0) {
                throw new IllegalArgumentException("firstCheckpoint must be nonnegative");
            }
            this.firstCheckpoint = firstCheckpoint;
        }

        /**
         * 宿主侧复杂度估算配置。
         *
         * @return 估算配置
         */
        public Estimation getEstimation() {
            return estimation;
        }
    }

    /**
     * 复杂度估算配置（宿主侧启发式，core 不接收该能力）。
     *
     * @since 0.1.1
     */
    public static class Estimation {
        private boolean isEnabled = true;
        private int simpleRounds = 15;
        private int mediumRounds = 30;
        private int complexRounds = 60;
        private final Thresholds thresholds = new Thresholds();

        /**
         * 估算开关。
         *
         * @return true 表示开启
         */
        public boolean isEnabled() {
            return isEnabled;
        }

        /**
         * 设置估算开关。
         *
         * @param isEnabled 开关值
         */
        public void setEnabled(boolean isEnabled) {
            this.isEnabled = isEnabled;
        }

        /**
         * 简单档建议轮次。
         *
         * @return 建议轮次
         */
        public int getSimpleRounds() {
            return simpleRounds;
        }

        /**
         * 设置简单档建议轮次。
         *
         * @param simpleRounds 建议轮次
         */
        public void setSimpleRounds(int simpleRounds) {
            this.simpleRounds = simpleRounds;
        }

        /**
         * 中等档建议轮次。
         *
         * @return 建议轮次
         */
        public int getMediumRounds() {
            return mediumRounds;
        }

        /**
         * 设置中等档建议轮次。
         *
         * @param mediumRounds 建议轮次
         */
        public void setMediumRounds(int mediumRounds) {
            this.mediumRounds = mediumRounds;
        }

        /**
         * 复杂档建议轮次。
         *
         * @return 建议轮次
         */
        public int getComplexRounds() {
            return complexRounds;
        }

        /**
         * 设置复杂档建议轮次。
         *
         * @param complexRounds 建议轮次
         */
        public void setComplexRounds(int complexRounds) {
            this.complexRounds = complexRounds;
        }

        /**
         * 档位阈值（打分因子边界）。
         *
         * @return 阈值配置
         */
        public Thresholds getThresholds() {
            return thresholds;
        }
    }

    /**
     * 复杂度估算档位阈值配置。
     *
     * @since 0.1.1
     */
    public static class Thresholds {
        private int scoreMedium = 2;
        private int scoreComplex = 4;

        /**
         * 中等档总分阈值。
         *
         * @return 阈值
         */
        public int getScoreMedium() {
            return scoreMedium;
        }

        /**
         * 设置中等档总分阈值。
         *
         * @param scoreMedium 阈值
         */
        public void setScoreMedium(int scoreMedium) {
            this.scoreMedium = scoreMedium;
        }

        /**
         * 复杂档总分阈值。
         *
         * @return 阈值
         */
        public int getScoreComplex() {
            return scoreComplex;
        }

        /**
         * 设置复杂档总分阈值。
         *
         * @param scoreComplex 阈值
         */
        public void setScoreComplex(int scoreComplex) {
            this.scoreComplex = scoreComplex;
        }
    }

    /**
     * 技能配置。
     *
     * @since 0.1.1
     */
    public static class Skills {
        /**
         * 技能注册等待上限缺省值（秒）——LOCAL 扫描亚秒级；取偏紧值使 SANDBOX 网关挂起时每任务装配
         * 的固定延迟可承受。
         */
        public static final long DEFAULT_REGISTRATION_TIMEOUT_SECONDS = 10L;

        private String localFallbackDir = "./skills/local";
        private long registrationTimeoutSeconds = DEFAULT_REGISTRATION_TIMEOUT_SECONDS;

        /**
         * 离线兜底本地目录。
         *
         * @return 目录路径
         */
        public String getLocalFallbackDir() {
            return localFallbackDir;
        }

        /**
         * 设置离线兜底本地目录。
         *
         * @param localFallbackDir 目录路径
         */
        public void setLocalFallbackDir(String localFallbackDir) {
            this.localFallbackDir = localFallbackDir;
        }

        /**
         * agent 装配期同步等待 core 技能注册的上限（秒）——LOCAL sysop 模式扫本地目录很快；
         * SANDBOX 模式经网络网关，无界等待会挂死 per-task 装配线程（#472 整改）。
         *
         * @return 秒数
         */
        public long getRegistrationTimeoutSeconds() {
            return registrationTimeoutSeconds;
        }

        /**
         * 设置技能注册等待上限。
         *
         * @param registrationTimeoutSeconds 秒数（不大于 0 时取缺省 10）
         */
        public void setRegistrationTimeoutSeconds(long registrationTimeoutSeconds) {
            this.registrationTimeoutSeconds = registrationTimeoutSeconds > 0
                    ? registrationTimeoutSeconds : DEFAULT_REGISTRATION_TIMEOUT_SECONDS;
        }
    }

    /**
     * 声明式插件启动加载配置。
     *
     * @since 0.1.4
     */
    public static class Plugins {
        private String root = "./plugins";
        private String runtimeExecutable = "node";
        private long startupTimeoutSeconds = 10L;
        private long toolTimeoutSeconds = 120L;

        /**
         * 插件根目录，启动时扫描其直接子目录。
         *
         * @return 插件根目录
         */
        public String getRoot() {
            return root;
        }

        /**
         * 设置插件根目录。
         *
         * @param root 插件根目录
         */
        public void setRoot(String root) {
            this.root = root;
        }

        /**
         * JS 工具运行时命令或可信可执行文件路径。
         *
         * @return 运行时命令或路径
         */
        public String getRuntimeExecutable() {
            return runtimeExecutable;
        }

        /**
         * 设置 JS 工具运行时。
         *
         * @param runtimeExecutable Node/Bun 命令或路径
         */
        public void setRuntimeExecutable(String runtimeExecutable) {
            this.runtimeExecutable = runtimeExecutable;
        }

        /**
         * 工具运行时启动和发现上限（秒）。
         *
         * @return 启动超时秒数
         */
        public long getStartupTimeoutSeconds() {
            return startupTimeoutSeconds;
        }

        /**
         * 设置工具运行时启动上限。
         *
         * @param startupTimeoutSeconds 启动超时秒数
         */
        public void setStartupTimeoutSeconds(long startupTimeoutSeconds) {
            this.startupTimeoutSeconds = startupTimeoutSeconds > 0 ? startupTimeoutSeconds : 10L;
        }

        /**
         * 单次插件工具调用上限（秒）。
         *
         * @return 调用超时秒数
         */
        public long getToolTimeoutSeconds() {
            return toolTimeoutSeconds;
        }

        /**
         * 设置单次插件工具调用上限。
         *
         * @param toolTimeoutSeconds 调用超时秒数
         */
        public void setToolTimeoutSeconds(long toolTimeoutSeconds) {
            this.toolTimeoutSeconds = toolTimeoutSeconds > 0 ? toolTimeoutSeconds : 120L;
        }
    }

    /**
     * 工具装配面配置。
     *
     * @since 0.1.1
     */
    public static class Tools {
        private String metadata = "classpath:tools/tool-metadata.yaml";

        /**
         * 工具元数据总表位置（工具团队交付，装配面消费）。
         *
         * @return 资源位置
         */
        public String getMetadata() {
            return metadata;
        }

        /**
         * 设置工具元数据总表位置。
         *
         * @param metadata 资源位置
         */
        public void setMetadata(String metadata) {
            this.metadata = metadata;
        }
    }

    /**
     * 安全配置。
     *
     * @since 0.1.1
     */
    public static class Security {
        private List<String> fileWhitelist = new ArrayList<>();

        /**
         * 文件输入业务白名单（扩展名，不含点）。
         *
         * @return 扩展名列表
         */
        public List<String> getFileWhitelist() {
            return fileWhitelist;
        }

        /**
         * 设置文件输入业务白名单。
         *
         * @param fileWhitelist 扩展名列表
         */
        public void setFileWhitelist(List<String> fileWhitelist) {
            this.fileWhitelist = fileWhitelist;
        }
    }

    /**
     * 任务循环配置（core 侧默认 false，DA 侧默认开是有意差异）。
     *
     * @since 0.1.1
     */
    public static class TaskLoop {
        private boolean isEnabled = true;
        private boolean isPlanningEnabled = true;
        private String todoStorage = "file";
        private int todoTtlSeconds = 0;
        private long runTimeoutSeconds = DaRunTimeout.DEFAULT_SECONDS;

        /**
         * 单轮运行时长上限（秒）：core 任务循环等一轮完成的总时长（DeepAgentConfig.completionTimeout，
         * 不设时 core 按 600 秒）；流式输出的帧间隔上限随之放到它再加 60 秒（见 {@link DaRunTimeout}）。
         *
         * @return 秒数
         */
        public long getRunTimeoutSeconds() {
            return runTimeoutSeconds;
        }

        /**
         * 设置单轮运行时长上限。
         *
         * @param runTimeoutSeconds 秒数（不大于 0 时取缺省 1920）
         */
        public void setRunTimeoutSeconds(long runTimeoutSeconds) {
            this.runTimeoutSeconds = runTimeoutSeconds > 0 ? runTimeoutSeconds : DaRunTimeout.DEFAULT_SECONDS;
        }

        /**
         * 待办存储类型（file 现状 | da_own_pg——FEAT-069 D1 生效条件）。
         *
         * @return 类型名
         */
        public String getTodoStorage() {
            return todoStorage;
        }

        /**
         * 设置待办存储类型。
         *
         * @param todoStorage 类型名
         */
        public void setTodoStorage(String todoStorage) {
            this.todoStorage = todoStorage;
        }

        /**
         * 待办 TTL 秒数（大于 0 透传 core；0 不启用）。
         *
         * @return 秒数
         */
        public int getTodoTtlSeconds() {
            return todoTtlSeconds;
        }

        /**
         * 设置待办 TTL 秒数。
         *
         * @param todoTtlSeconds 秒数
         */
        public void setTodoTtlSeconds(int todoTtlSeconds) {
            this.todoTtlSeconds = todoTtlSeconds;
        }

        /**
         * 任务循环开关（真实执行链路前提）。
         *
         * @return true 表示开启
         */
        public boolean isEnabled() {
            return isEnabled;
        }

        /**
         * 设置任务循环开关。
         *
         * @param isEnabled 开关值
         */
        public void setEnabled(boolean isEnabled) {
            this.isEnabled = isEnabled;
        }

        /**
         * 任务规划开关（Todolist 前提）。
         *
         * @return true 表示开启
         */
        public boolean isPlanningEnabled() {
            return isPlanningEnabled;
        }

        /**
         * 设置任务规划开关。
         *
         * @param isPlanningEnabled 开关值
         */
        public void setPlanningEnabled(boolean isPlanningEnabled) {
            this.isPlanningEnabled = isPlanningEnabled;
        }
    }

    /**
     * Deterministic workflow configuration.
     *
     * @since 0.1.3
     */
    public static class Workflow {
        private boolean isEnabled = true;
        private int parallelism = 4;
        private int memberTimeoutSeconds = 300;
        private int runTimeoutSeconds = 1800;

        /**
         * 成员单次模型调用的超时（秒）。成员走非流式调用（max_tokens 4000），推理模型生成长回答常超过
         * core 模型客户端缺省的 60 秒；超时后不重试（重试只会把总时长翻倍）。
         *
         * @return 超时秒数
         */
        public int getMemberTimeoutSeconds() {
            return memberTimeoutSeconds;
        }

        /**
         * 设置成员模型调用超时。
         *
         * @param memberTimeoutSeconds 超时秒数
         */
        public void setMemberTimeoutSeconds(int memberTimeoutSeconds) {
            this.memberTimeoutSeconds = memberTimeoutSeconds;
        }

        /**
         * workflow_run 单次运行的工具超时（秒，经工具卡 resilience.timeout_s 交给 core；core 缺省 300 秒）。
         *
         * @return 超时秒数
         */
        public int getRunTimeoutSeconds() {
            return runTimeoutSeconds;
        }

        /**
         * 设置 workflow_run 运行超时。
         *
         * @param runTimeoutSeconds 超时秒数
         */
        public void setRunTimeoutSeconds(int runTimeoutSeconds) {
            this.runTimeoutSeconds = runTimeoutSeconds;
        }

        /**
         * workflow_run tool mounting switch.
         *
         * @return true when enabled
         */
        public boolean isEnabled() {
            return isEnabled;
        }

        /**
         * Set whether workflow_run is mounted.
         *
         * @param enabled switch value
         */
        public void setEnabled(boolean enabled) {
            this.isEnabled = enabled;
        }

        /**
         * Maximum concurrency for parallel workflow steps.
         *
         * @return concurrency limit
         */
        public int getParallelism() {
            return parallelism;
        }

        /**
         * Set maximum concurrency for parallel workflow steps.
         *
         * @param parallelism concurrency limit (at least 1)
         */
        public void setParallelism(int parallelism) {
            this.parallelism = parallelism;
        }
    }

    /**
     * 循环收敛护栏配置（deepanalyze.loop-guard.*——DaLoopGuardRail 挂载门控）。
     */
    public static class LoopGuard {
        private boolean isEnabled = true;

        /**
         * 护栏开关（停滞/饱和/循环检测提示 + 到限强制作答过渡安全阀）。
         *
         * @return true 表示开启
         */
        public boolean isEnabled() {
            return isEnabled;
        }

        /**
         * 设置护栏开关。
         *
         * @param isEnabled 开关值
         */
        public void setEnabled(boolean isEnabled) {
            this.isEnabled = isEnabled;
        }
    }

    /**
     * 渐进工具披露配置（deepanalyze.progressive-tool.*——延迟加载 rail 装配门控）。
     *
     * <p>开启后模型初始只见白名单工具集，其余经发现/装载 meta 工具按需上架
     * （会话级可见集持久化）。可见集过滤是白名单制：两个列表同时为空会把
     * 全部真工具隐藏，装配期 fail-fast 拒绝此配置。</p>
     *
     * @since 0.1.3
     */
    public static class ProgressiveTool {
        private boolean isEnabled = false;
        private List<String> defaultVisibleTools = new ArrayList<>();
        private List<String> alwaysVisibleTools = new ArrayList<>();
        private int maxLoadedTools = 20;

        /**
         * 装配开关（默认关——渐进披露改变模型可见工具面，按部署显式启用）。
         *
         * @return true 表示装配延迟加载 rail
         */
        public boolean isEnabled() {
            return isEnabled;
        }

        /**
         * 设置装配开关。
         *
         * @param enabled 开关值
         */
        public void setEnabled(boolean enabled) {
            this.isEnabled = enabled;
        }

        /**
         * 会话初始可见工具名单（白名单基线；未列入的工具默认延迟，经发现装载上架）。
         *
         * @return 名单（可能为空，但开启时与常显名单不可同时为空）
         */
        public List<String> getDefaultVisibleTools() {
            return defaultVisibleTools;
        }

        /**
         * 设置会话初始可见工具名单。
         *
         * @param defaultVisibleTools 名单
         */
        public void setDefaultVisibleTools(List<String> defaultVisibleTools) {
            this.defaultVisibleTools = defaultVisibleTools;
        }

        /**
         * 常显工具名单（会话全程直接可见，不经装载动作，也不占装载上限）。
         *
         * @return 名单
         */
        public List<String> getAlwaysVisibleTools() {
            return alwaysVisibleTools;
        }

        /**
         * 设置常显工具名单。
         *
         * @param alwaysVisibleTools 名单
         */
        public void setAlwaysVisibleTools(List<String> alwaysVisibleTools) {
            this.alwaysVisibleTools = alwaysVisibleTools;
        }

        /**
         * 单会话最大已装载工具数（超出即拒载，防上下文膨胀）。
         *
         * @return 上限
         */
        public int getMaxLoadedTools() {
            return maxLoadedTools;
        }

        /**
         * 设置单会话最大已装载工具数。
         *
         * @param maxLoadedTools 上限
         */
        public void setMaxLoadedTools(int maxLoadedTools) {
            this.maxLoadedTools = maxLoadedTools;
        }
    }

    /**
     * ask_user 提问件配置（deepanalyze.ask-user.enabled——工具卡与中断 rail 同门控）。
     *
     * @since 0.1.3
     */
    public static class AskUser {
        private boolean isEnabled = true;

        /**
         * 装配开关（默认开——提问是任务推进的正向能力，事件面/应答端点已就位）。
         *
         * @return true 表示上架 ask_user 工具卡并挂载中断 rail
         */
        public boolean isEnabled() {
            return isEnabled;
        }

        /**
         * 设置装配开关。
         *
         * @param enabled 开关值
         */
        public void setEnabled(boolean enabled) {
            this.isEnabled = enabled;
        }
    }

    /**
     * 内嵌工具装配配置（deepanalyze.embedded-tools.*——内嵌工具经 DaToolEnv
     * 聚合入口上架，技能件经注册表装配面上架）。
     *
     * <p>默认开：内嵌工具受工作目录边界约束、技能检索件只读注册表；管理件
     * 的危险度由治理元数据（actrule 按 name 匹配）承载，不在开关层重复。</p>
     *
     * @since 0.1.3
     */
    public static class EmbeddedTools {
        /**
         * LOCAL 模式命令首词白名单缺省值：core LocalWorkConfig 缺省集 + DA 只读分析常用命令
         * （排序、行数、文本检索、分页查看）与 PowerShell 只读 cmdlet。首词精确匹配、区分大小写。
         */
        static final List<String> DEFAULT_SHELL_ALLOWLIST = List.of(
                "echo", "rg", "ls", "dir", "cd", "pwd", "python", "python3", "pip", "pip3", "npm", "node", "git",
                "cat", "type", "mkdir", "md", "rm", "rd", "cp", "copy", "mv", "move", "grep", "find", "curl", "wget",
                "ps", "df", "ping",
                "sort", "findstr", "wc", "head", "tail", "more", "tree", "where", "uniq", "cut", "diff", "fc",
                "sed", "awk", "tr", "touch", "date", "basename", "dirname", "du", "stat", "tee", "printf", "seq",
                "sleep", "exit",
                "Get-ChildItem", "Get-Content", "Get-Item", "Get-Location", "Get-Date", "Test-Path",
                "Select-String", "Measure-Object", "Sort-Object", "Select-Object", "Format-Table", "Format-List",
                "Write-Output", "Write-Host", "ConvertTo-Json", "ConvertFrom-Json", "Start-Sleep",
                "gci", "gc", "sls");

        private boolean isEnabled = true;
        private boolean powershellEnabled = false;
        private List<String> shellAllowlist = new ArrayList<>(DEFAULT_SHELL_ALLOWLIST);

        /**
         * 装配开关（默认开——验收判据"全部工具完成注册"的承载面）。
         *
         * @return true 表示上架内嵌工具与技能件
         */
        public boolean isEnabled() {
            return isEnabled;
        }

        /**
         * 设置装配开关。
         *
         * @param enabled 开关值
         */
        public void setEnabled(boolean enabled) {
            this.isEnabled = enabled;
        }

        /**
         * powershell 上架开关（默认关——原版口径为延迟上架件，按部署显式启用）。
         *
         * @return true 表示上架 powershell 包装
         */
        public boolean isPowershellEnabled() {
            return powershellEnabled;
        }

        /**
         * 设置 powershell 上架开关。
         *
         * @param powershellEnabled 开关值
         */
        public void setPowershellEnabled(boolean powershellEnabled) {
            this.powershellEnabled = powershellEnabled;
        }

        /**
         * LOCAL 模式 bash / powershell 命令首词白名单（空表 = 不限制，沙箱模式不读本项）。
         *
         * @return 白名单（可修改副本）
         */
        public List<String> getShellAllowlist() {
            return shellAllowlist;
        }

        /**
         * 设置命令首词白名单。
         *
         * @param shellAllowlist 白名单（null 视为空表）
         */
        public void setShellAllowlist(List<String> shellAllowlist) {
            this.shellAllowlist = shellAllowlist == null ? new ArrayList<>() : new ArrayList<>(shellAllowlist);
        }
    }

    /**
     * 请求级工具上下文配置（DA 会话/租户/KB 作用域 → OpenAPI 工具上下文头链路；
     * core OpenApiClient 上下文头缺口修复前由宿主 openapi-da 客户端承载）。
     *
     * @since 0.1.1
     */
    public static class ToolContext {
        private boolean isEnabled = true;
        private List<String> conditionalTools = new ArrayList<>(List.of("kb_search", "expand", "doc_grep",
                "wiki_browse", "db_query", "timeline_build", "graph_build"));
        private List<String> webTools = new ArrayList<>(List.of("web_search", "web_fetch", "wikipedia",
                "scholar_search", "archive_org_lookup", "pubchem_query"));

        /**
         * 上下文链路开关（建档/解析/窗口置入/条件展示一体）。
         *
         * @return true 表示开启
         */
        public boolean isEnabled() {
            return isEnabled;
        }

        /**
         * 设置上下文链路开关。
         *
         * @param isEnabled 开关值
         */
        public void setEnabled(boolean isEnabled) {
            this.isEnabled = isEnabled;
        }

        /**
         * 无 KB 作用域时对模型隐藏的工具名清单（平台 requiresKbScope 工具空
         * 作用域必 400，展示只会制造废调用；清单内工具须已在 tool-metadata.yaml
         * 与 actrule.yaml 登记）。
         *
         * @return 条件工具名列表
         */
        public List<String> getConditionalTools() {
            return conditionalTools;
        }

        /**
         * 设置条件工具名清单。
         *
         * @param conditionalTools 工具名列表
         */
        public void setConditionalTools(List<String> conditionalTools) {
            this.conditionalTools = conditionalTools;
        }

        /**
         * 请求 scope.webSearch 显式为 false 时对模型隐藏的联网工具名清单（DA 的
         * requiresWebScope 工具；pdf_read、pubchem_query 在 DA 里不受该开关约束）。
         *
         * @return 联网工具名列表
         */
        public List<String> getWebTools() {
            return webTools;
        }

        /**
         * 设置联网工具名清单。
         *
         * @param webTools 工具名列表
         */
        public void setWebTools(List<String> webTools) {
            this.webTools = webTools;
        }
    }

    /**
     * 会话工作区配置（deepanalyze.workspace.*——文件/执行/推送工具的统一根）。
     *
     * <p>root 指向会话目录的父目录（部署时对齐 TS dataDir 下的 sessions/）；
     * 生效根 = {root}/{sessionId}/，无会话上下文的链路维持基础根（root 空
     * 时即 agent 工作目录）。环境变量 DA_WORKSPACE_ROOT 等价注入。</p>
     *
     * @since 0.1.3
     */
    public static class Workspace {
        private String root = "";

        private boolean sessionSegmentEnabled = true;

        /**
         * 会话工作区基础根（空 = 沿用 agent 工作目录为基础根；会话段按
         * session-segment-enabled 开关与会话身份另行挂载）。
         *
         * @return 基础根路径
         */
        public String getRoot() {
            return root;
        }

        /**
         * 设置会话工作区基础根。
         *
         * @param root 基础根路径
         */
        public void setRoot(String root) {
            this.root = root;
        }

        /**
         * 会话段开关（默认 true——裁决〇要求行为；false 不挂段用于逐字节基线）。
         *
         * @return true 表示启用会话段
         */
        public boolean isSessionSegmentEnabled() {
            return sessionSegmentEnabled;
        }

        /**
         * 设置会话段开关。
         *
         * @param sessionSegmentEnabled 开关值
         */
        public void setSessionSegmentEnabled(boolean sessionSegmentEnabled) {
            this.sessionSegmentEnabled = sessionSegmentEnabled;
        }
    }

    /**
     * 推送族配置（deepanalyze.push.*——push_file 下载链接模板与 push_file/push_content 文件模式的大小上限）。
     *
     * @since 0.1.3
     */
    public static class Push {
        private String downloadUrlTemplate = "/api/sessions/{sessionId}/output/{fileName}";

        private long maxFileBytes = 104_857_600L;

        /**
         * 下载链接模板（{sessionId}/{fileName} 占位；fileName 按 encodeURIComponent
         * 编码后替换——路由格式由部署注入，代码不写死）。
         *
         * @return 模板
         */
        public String getDownloadUrlTemplate() {
            return downloadUrlTemplate;
        }

        /**
         * 设置下载链接模板。
         *
         * @param downloadUrlTemplate 模板
         */
        public void setDownloadUrlTemplate(String downloadUrlTemplate) {
            this.downloadUrlTemplate = downloadUrlTemplate;
        }

        /**
         * push_file 与 push_content 文件模式的单文件字节上限（默认 100 MB，超限返回 error）。
         *
         * @return 上限（字节）
         */
        public long getMaxFileBytes() {
            return maxFileBytes;
        }

        /**
         * 设置单文件字节上限。
         *
         * @param maxFileBytes 上限（字节）
         */
        public void setMaxFileBytes(long maxFileBytes) {
            this.maxFileBytes = maxFileBytes;
        }
    }

    /**
     * 压缩取回配置（deepanalyze.compression.*——reload 工具与可逆 offload 的宿主开关）。
     *
     * <p>开启后：注册 core reload_original_context_messages 工具（压缩段可取回）、
     * 追加 ToolResultBudgetProcessor（工具结果走可逆 offload）；关闭时工具被移除且
     * 系统提示不引用 reload（提示与工具面同源，无悬空引用）。默认关——保守口径。
     * structured 子树为结构化压缩开关与参数面（默认关，与压缩提示词装配线互斥）。</p>
     *
     * @since 0.1.3
     */
    public static class Compression {
        private boolean enableReload = false;
        private final Structured structured = new Structured();

        /**
         * reload 工具开关（复用 core reload_original_context_messages，不自建分段账本）。
         *
         * @return true 表示开启
         */
        public boolean isEnableReload() {
            return enableReload;
        }

        /**
         * 设置 reload 工具开关。
         *
         * @param enableReload 开关值
         */
        public void setEnableReload(boolean enableReload) {
            this.enableReload = enableReload;
        }

        /**
         * 结构化压缩配置（deepanalyze.compression.structured.*）。
         *
         * @return 结构化压缩配置
         */
        public Structured getStructured() {
            return structured;
        }

        /**
         * 结构化压缩配置（默认关——开启后压缩处理器切换为 StructuredCompactProcessor，
         * 与 DialogueCompressor 装配线为替代关系，两路线不并存）。
         *
         * <p>开启态接受处理器自带摘要章节模板，压缩提示词装配线不再生效；
         * 摘要模型缺省复用 Agent 模型配置（处理器配置面不显式指定时由 rail 回填）。</p>
         *
         * @since 0.1.4
         */
        public static class Structured {
            private boolean enabled = false;
            private int triggerTotalTokens = 180000;
            private int compressionCallMaxTokens = 200000;
            private int messagesToKeep = 10;
            private int identifierLimit = 300;
            private double minMiddleRetentionRatio = 0.10;

            /**
             * 结构化压缩开关。
             *
             * @return true 表示开启
             */
            public boolean isEnabled() {
                return enabled;
            }

            /**
             * 设置结构化压缩开关。
             *
             * @param enabled 开关值
             */
            public void setEnabled(boolean enabled) {
                this.enabled = enabled;
            }

            /**
             * 触发压缩的上下文总 token 阈值。
             *
             * @return 触发阈值
             */
            public int getTriggerTotalTokens() {
                return triggerTotalTokens;
            }

            /**
             * 设置触发压缩的上下文总 token 阈值（正数，绑定期 fail-fast）。
             *
             * @param triggerTotalTokens 触发阈值
             */
            public void setTriggerTotalTokens(int triggerTotalTokens) {
                if (triggerTotalTokens <= 0) {
                    throw new IllegalArgumentException("triggerTotalTokens must be positive");
                }
                this.triggerTotalTokens = triggerTotalTokens;
            }

            /**
             * 单次压缩调用的输入 token 上限（估值口径，非模型容量声明）。
             *
             * @return 输入上限
             */
            public int getCompressionCallMaxTokens() {
                return compressionCallMaxTokens;
            }

            /**
             * 设置单次压缩调用的输入 token 上限（正数，绑定期 fail-fast）。
             *
             * @param compressionCallMaxTokens 输入上限
             */
            public void setCompressionCallMaxTokens(int compressionCallMaxTokens) {
                if (compressionCallMaxTokens <= 0) {
                    throw new IllegalArgumentException("compressionCallMaxTokens must be positive");
                }
                this.compressionCallMaxTokens = compressionCallMaxTokens;
            }

            /**
             * 压缩后保留的尾部消息条数。
             *
             * @return 保留条数
             */
            public int getMessagesToKeep() {
                return messagesToKeep;
            }

            /**
             * 设置压缩后保留的尾部消息条数（非负，绑定期 fail-fast）。
             *
             * @param messagesToKeep 保留条数
             */
            public void setMessagesToKeep(int messagesToKeep) {
                if (messagesToKeep < 0) {
                    throw new IllegalArgumentException("messagesToKeep must be nonnegative");
                }
                this.messagesToKeep = messagesToKeep;
            }

            /**
             * 锚点保护限额（超限锚点仅计数不保护）。
             *
             * @return 保护限额
             */
            public int getIdentifierLimit() {
                return identifierLimit;
            }

            /**
             * 设置锚点保护限额（正数，绑定期 fail-fast）。
             *
             * @param identifierLimit 保护限额
             */
            public void setIdentifierLimit(int identifierLimit) {
                if (identifierLimit <= 0) {
                    throw new IllegalArgumentException("identifierLimit must be positive");
                }
                this.identifierLimit = identifierLimit;
            }

            /**
             * 中段内容最低保留比例（(0, 1) 开区间）。
             *
             * @return 保留比例
             */
            public double getMinMiddleRetentionRatio() {
                return minMiddleRetentionRatio;
            }

            /**
             * 设置中段内容最低保留比例（(0, 1) 开区间，绑定期 fail-fast）。
             *
             * @param minMiddleRetentionRatio 保留比例
             */
            public void setMinMiddleRetentionRatio(double minMiddleRetentionRatio) {
                if (Double.isNaN(minMiddleRetentionRatio) || minMiddleRetentionRatio <= 0.0
                        || minMiddleRetentionRatio >= 1.0) {
                    throw new IllegalArgumentException("minMiddleRetentionRatio must be in (0, 1)");
                }
                this.minMiddleRetentionRatio = minMiddleRetentionRatio;
            }
        }
    }
}
