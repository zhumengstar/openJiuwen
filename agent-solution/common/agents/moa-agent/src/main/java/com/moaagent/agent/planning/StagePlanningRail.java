/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.planning;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.moaagent.agent.carryout.SessionLedger;
import com.moaagent.agent.continuation.IntentSwitch;
import com.moaagent.agent.continuation.SuspendedTasks;
import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.discovery.CapabilityDiscovery;
import com.moaagent.agent.discovery.HandoffSpec;
import com.moaagent.agent.execution.ExecutionEngine;
import com.moaagent.agent.execution.ExecutionResources;
import com.moaagent.agent.execution.LocalExecutionRequest;
import com.moaagent.agent.execution.OperationCompletion;
import com.moaagent.agent.execution.OperationCompletionContext;
import com.moaagent.agent.execution.OperationCompletionListener;
import com.moaagent.agent.execution.OperationCompletionPublisher;
import com.moaagent.agent.interaction.CandidateSelection;
import com.moaagent.agent.interaction.ConfirmationResponses;
import com.moaagent.agent.interaction.EventEmitters;
import com.moaagent.agent.interaction.FrontendEventType;
import com.moaagent.agent.interaction.narration.NarrationStage;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.leadout.ServiceLeadOutCoordinator;
import com.moaagent.agent.leadout.ServiceLeadOutDiagnostics;
import com.moaagent.agent.leadout.ServiceLeadOutMetadata;
import com.moaagent.agent.leadout.followup.ServiceLeadOutRoutingContext;
import com.moaagent.agent.planning.StagePlan.Phase;
import com.moaagent.agent.planning.StagePlan.Status;
import com.moaagent.agent.planning.StagePlan.Todo;
import com.moaagent.agent.planning.condition.ConditionDecision;
import com.moaagent.agent.planning.condition.ConditionEvaluator;
import com.moaagent.agent.routing.context.IntentHandoff;
import com.moaagent.agent.routing.context.RoutingAnalysisInput;
import com.moaagent.agent.routing.selection.CandidateChoices;
import com.moaagent.agent.support.Cancellations;
import com.moaagent.agent.support.InterruptRequests;
import com.moaagent.agent.support.Json;
import com.moaagent.agent.support.LogFields;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.interrupt.AskUserRail.AskUserRequest;
import com.openjiuwen.harness.rails.interrupt.BaseInterruptRail;
import com.openjiuwen.harness.rails.interrupt.InterruptDecision;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 驱动任务规划、候选绑定、最终确认及串行执行，并发出前端任务事件。
 *
 * @since 0.1.0
 */
public final class StagePlanningRail extends BaseInterruptRail {
    /**
     * 会话持久化状态使用的字段键。
     */
    public static final String STATE_KEY = "__moa_stage_plan__";

    /**
     * 规划状态机管理的工具名称集合。
     */
    public static final List<String> TOOLS = List.of("stage_plan", "stage_bind_next", "stage_finalize",
            "stage_execute_next", "stage_status");

    private static final Logger LOGGER = LoggerFactory.getLogger(StagePlanningRail.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ProgressNarrationCoordinator progress;

    private final ExecutionEngine engine;

    private final CapabilityDiscovery discovery;

    private final ConditionEvaluator conditionEvaluator;

    private final OperationCompletionPublisher completions;

    private final ServiceLeadOutCoordinator leadOut;

    private final List<Object> locks = java.util.stream.IntStream.range(0, 64)
            .mapToObj(index -> new Object()).toList();

    public StagePlanningRail(CandidatePack pack, ExecutionResources resources) {
        this(pack, CapabilityDiscovery.catalog(pack), new ExecutionEngine(resources), List.of());
    }

    public StagePlanningRail(CandidatePack pack, CapabilityDiscovery discovery, ExecutionEngine engine) {
        this(pack, discovery, engine, List.of());
    }

    public StagePlanningRail(CandidatePack pack, CapabilityDiscovery discovery, ExecutionEngine engine,
            List<OperationCompletionListener> completionListeners) {
        this(discovery, engine, completionListeners,
                (request, session) -> ConditionDecision.blocked("CONDITION_EVALUATOR_NOT_CONFIGURED"));
    }

    /**
     * 使用独立的能力召回和条件判断组件创建规划轨道。
     *
     * @param discovery 能力召回实现
     * @param engine 执行引擎
     * @param completionListeners 操作结束监听器
     * @param conditionEvaluator 只读条件判断实现
     */
    public StagePlanningRail(CapabilityDiscovery discovery, ExecutionEngine engine,
            List<OperationCompletionListener> completionListeners, ConditionEvaluator conditionEvaluator) {
        this(discovery, engine, new Services(conditionEvaluator,
                ProgressNarrationCoordinator.disabled(), ServiceLeadOutCoordinator.disabled(), completionListeners));
    }

    /**
     * 使用业务扩展和统一进度组件创建规划轨道。
     *
     * @param discovery 整请求能力召回
     * @param engine 执行引擎
     * @param services 规划使用的扩展服务
     */
    public StagePlanningRail(CapabilityDiscovery discovery, ExecutionEngine engine, Services services) {
        super(TOOLS);
        ConditionEvaluator conditionEvaluatorService = services.conditionEvaluator();
        this.progress = services.progress();
        setPriority(1000);
        this.engine = engine;
        this.discovery = discovery;
        this.conditionEvaluator = Objects.requireNonNull(conditionEvaluatorService, "conditionEvaluator");
        this.completions = new OperationCompletionPublisher(services.completionListeners());
        this.leadOut = services.leadOut() == null ? ServiceLeadOutCoordinator.disabled() : services.leadOut();
    }

    /**
     * 规划使用的业务 SPI 及展示服务，不改变核心状态机的所有权。
     *
     * @param conditionEvaluator 条件判断
     * @param progress 统一进度服务
     * @since 0.1.0
     */
    public record Services(ConditionEvaluator conditionEvaluator, ProgressNarrationCoordinator progress,
            ServiceLeadOutCoordinator leadOut,
            List<OperationCompletionListener> completionListeners) {
        public Services {
            completionListeners = List.copyOf(completionListeners);
        }

        public Services(ConditionEvaluator conditionEvaluator, ProgressNarrationCoordinator progress,
                ServiceLeadOutCoordinator leadOut) {
            this(conditionEvaluator, progress, leadOut, List.of());
        }
        public Services(ConditionEvaluator conditionEvaluator, ProgressNarrationCoordinator progress) {
            this(conditionEvaluator, progress,
                    ServiceLeadOutCoordinator.disabled());
        }
    }

    /**
     * 创建由规划状态机管理的工具定义。
     *
     * @return 创建由规划状态机管理的工具定义
     */
    public static List<Object> tools() {
        Map<String, Object> tasks = Map.of("type", "array", "minItems", 1, "maxItems", 32,
                "items", Map.of("type", "object", "properties", Map.of(
                        "query", Map.of("type", "string", "description",
                                ("当前子任务独立的动作、对象、参数与适用约束，直接用于清单展示及执行输入。"
                                        + "多任务不得逐项复制完整复合请求；单任务保留用户原文")),
                        "key", Map.of("type", "string", "description",
                                "本计划唯一 key，供后序任务引用；默认 task-序号"),
                        "depends_on", Map.of("type", "array", "items", Map.of("type", "string"), "maxItems", 32),
                        "when", Map.of("$ref", "#/$defs/condition"),
                        "candidate_ids", Map.of("type", "array", "minItems", 1, "uniqueItems", true,
                                "items", Map.of("type", "string", "minLength", 1)),
                        "risk", Map.of("type", "string", "enum", List.of("LOW", "HIGH"))),
                        "required", List.of("query", "candidate_ids"), "additionalProperties", false));
        List<String> descriptions = List
                .of(("一次登记有序 draft todo，每项 query 必须是当前子任务独立的执行请求，"
                        + "每项必须显式提供非空 candidate_ids，且全部来自本轮召回；"
                        + "不得用不同候选绑定代替任务内容拆分；保留用户全部约束；依赖用 "
                        + "depends_on 显式列出所有结果来源，when.condition 用自然语言完整保留用户条件，"
                        + "不得只写入 query，不需要 outputs 或字段路径；风险只能升不能降"),
                "从已规划的候选中绑定下一个 draft todo；必要的候选澄清由工具自动中断发起，不是执行授权；模型勿重复提问",
                ("全部绑定后锁定完整最终规划；高风险整单确认仅由本工具自动中断发起，"
                        + "模型勿另行询问或复述确认；返回 READY 后直接执行，REJECTED 后终止"),
                ("按冻结策略执行下一个任务；运行时先检查依赖与条件，再准备资源和委派；"
                        + "SKIP 跳过，NEEDS_CLARIFICATION 阻塞；不得传入或改写执行参数"),
                "查看阶段、正式/草稿标记、所有 todo、绑定策略与执行结果");
        List<Object> tools = new ArrayList<>();
        for (int index = 0; index < TOOLS.size(); index++) {
            Map<String, Object> schema = index == 0
                    ? Map.of("type", "object", "properties", Map.of("tasks", tasks),
                            "required", List.of("tasks"), "additionalProperties", false, "$defs", TaskConditions
                                    .definitions())
                    : Map.of("type", "object", "properties", Map.of(), "additionalProperties", false);
            tools.add(new LocalFunction(ToolCard.builder().name(TOOLS.get(index))
                    .description(descriptions.get(index)).inputParams(schema).build(), inputs -> {
                        throw new IllegalStateException("阶段工具必须由 StagePlanningRail 接管");
                    }));
        }
        return tools;
    }

    @Override
    public void afterModelCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ModelCallInputs inputs)
                || !(inputs.getResponse() instanceof AssistantMessage message)
                || (message.getToolCalls() != null && !message.getToolCalls().isEmpty())) {
            return;
        }
        StagePlan plan = load(ctx.getSession());
        if (plan.getPendingCall() != null) {
            return;
        }
        String nextTool = switch (plan.getPhase()) {
            case BINDING -> "stage_bind_next";
            case BOUND -> "stage_finalize";
            case READY -> "stage_execute_next";
            default -> null;
        };
        if (nextTool == null) {
            return;
        }
        message.setContent("");
        message.setReasoningContent("");
        message.setFinishReason("tool_calls");
        message.setToolCalls(List.of(ToolCall.builder().id("moa-stage-v" + plan.getRevision() + "-" + java.util
                .UUID.randomUUID())
                .name(nextTool).arguments("{}").build()));
        LOGGER.info("[MOA-PLAN] session={} revision={} action=replace_premature_answer phase={} nextTool={}",
                LogFields.session(ctx.getSession()), plan.getRevision(), plan.getPhase(), nextTool);
    }

    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        if (Boolean.TRUE.equals(ctx.getExtra().get("_skip_tool"))) {
            return;
        }
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        if (!TOOLS.contains(inputs.getToolName())) {
            throw new IllegalStateException("阶段闸门拒绝旁路工具: " + inputs.getToolName());
        }
        if (ctx.getSession() == null || ctx.getSession().getSessionId() == null) {
            throw new IllegalStateException("阶段编排必须有独立 session");
        }
        synchronized (locks.get(Math.floorMod(ctx.getSession().getSessionId().hashCode(), locks.size()))) {
            super.beforeToolCall(ctx);
        }
    }

    @Override
    protected Object getUserInput(AgentCallbackContext ctx, ToolCall call) {
        return InterruptRequests.userInput(ctx, call, railId()).orElse(null);
    }

    @Override
    protected InterruptDecision resolveInterrupt(AgentCallbackContext ctx, ToolCall call, Object userInput) {
        if (call == null || call.getId() == null || call.getId().isBlank()) {
            throw new IllegalArgumentException("缺少 tool call id");
        }
        StagePlan plan = load(ctx.getSession());
        if (plan.getReceipts().containsKey(call.getId())) {
            LOGGER.debug("[MOA-PLAN] session={} action=replay_receipt revision={} callId={}",
                    LogFields.session(ctx.getSession()), plan.getRevision(), LogFields.text(call.getId()));
            return reject(json(plan.getReceipts().get(call.getId())));
        }
        if ("stage_status".equals(call.getName())) {
            return reject(json(plan.statusView()));
        }
        if (plan.getPendingCall() != null && (!plan.getPendingCall().equals(call.getId())
                || !Objects.equals(plan.getPendingTool(), call.getName()))) {
            return reject(json(Map.of("error", "先完成当前中断，禁止并发推进", "status", plan.statusView())));
        }
        Object answer = plan.getPendingCall() == null ? null : userInput;
        Phase previousPhase = plan.getPhase();
        String previousSnapshot = stateJson(plan);
        try {
            Optional<InterruptRequest> pending = advancePlan(plan, call, answer, ctx.getSession());
            LOGGER.info(("[MOA-PLAN] session={} revision={} tool={} phaseBefore={} phaseAfter={} "
                    + "todoCount={} formal={} interrupted={}"),
                    LogFields.session(ctx.getSession()), plan.getRevision(), LogFields.text(call.getName()),
                    previousPhase, plan.getPhase(), plan.getTodos().size(), plan.getFormal(), pending.isPresent());
            if (pending.isPresent()) {
                InterruptRequest request = pending.orElseThrow();
                plan.setPendingCall(call.getId());
                plan.setPendingTool(call.getName());
                request.putExtraField("interrupt_id", call.getId());
                save(ctx.getSession(), plan);
                emitPlanningChanges(ctx, call, plan, previousSnapshot);
                return interrupt(request);
            }
            plan.setPendingCall(null);
            plan.setPendingTool(null);
            Map<String, Object> status = plan.statusView();
            plan.getReceipts().put(call.getId(), status);
            save(ctx.getSession(), plan);
            emitPlanningChanges(ctx, call, plan, previousSnapshot);
            return reject(json(status));
        } catch (IllegalArgumentException | IllegalStateException exception) {
            LOGGER.warn("[MOA-PLAN] session={} action=rejected revision={} tool={} phase={} errorType={}",
                    LogFields.session(ctx.getSession()), plan.getRevision(), LogFields.text(call.getName()),
                    plan.getPhase(), exception.getClass().getSimpleName());
            return reject(json(Map.of("error", exception.getMessage(), "status", plan.statusView())));
        }
    }

    private Optional<InterruptRequest> advancePlan(StagePlan plan, ToolCall call, Object answer,
            AgentSessionApi session) {
        Map<String, Object> args = args(call);
        if (!"stage_plan".equals(call.getName()) && !args.isEmpty()) {
            throw new IllegalArgumentException("阶段推进工具不接受执行参数；只能使用冻结策略");
        }
        return switch (call.getName()) {
            case "stage_plan" -> create(plan, args, session);
            case "stage_bind_next" -> bind(plan, answer, session);
            case "stage_finalize" -> finalizePlan(plan, answer, session);
            case "stage_execute_next" -> execute(plan, call, answer, session);
            default -> throw new IllegalArgumentException("未知阶段工具");
        };
    }

    private Optional<InterruptRequest> create(StagePlan plan, Map<String, Object> args, AgentSessionApi session) {
        require(plan.getPhase() != Phase.BLOCKED, "条件检查已阻塞本计划；须由用户发起新请求，不得删除条件重新规划");
        require(plan.getPhase() == Phase.EMPTY || plan.terminal(), "已有计划不可替换；执行期间禁止增删改 todo");
        require(plan.getTodos().stream().noneMatch(todo -> !todo.getWhen().isEmpty() || !todo.getDependsOn().isEmpty()),
                "条件计划已处理；须由用户发起新请求，不得删除条件重新规划");
        require(args.keySet().equals(java.util.Set.of("tasks")), "stage_plan 只接受 tasks");
        require(args.get("tasks") instanceof List<?>, "缺少 tasks");
        List<?> tasks = (List<?>) args.get("tasks");
        require(!tasks.isEmpty() && tasks.size() <= 32, "tasks 数量必须为 1..32");
        require(!plan.getRequest().isBlank(), "须先按用户原始 query 初始化请求并召回候选，再调用 stage_plan");
        List<Todo> todos = new ArrayList<>();
        for (Object raw : tasks) {
            Todo todo = createTodo(plan, raw, todos, tasks.size());
            todos.add(todo);
        }
        if (todos.size() > 1 && !plan.getRequest().isBlank()) {
            String original = plan.getRequest().replaceAll("\\s+", "");
            long copied = todos.stream().filter(todo -> todo.getQuery().replaceAll("\\s+", "").equals(original))
                    .count();
            if (copied > 1) {
                LOGGER.warn(("[MOA-PLAN] session={} action=rejected reason=repeated_request_query "
                        + "taskCount={} copiedTaskCount={}"),
                        LogFields.session(session), todos.size(), copied);
                throw new IllegalArgumentException(
                        "UNSCOPED_SUBTASK_QUERY: 多个子任务的 query 重复了完整用户请求，尚未完成拆分。"
                        + ("请将每项 query 改为当前子任务的独立动作、对象、参数及适用约束，"
                                + "再重新调用 stage_plan；不得仅修改 key 或 candidate_ids。"));
            }
        }
        for (Todo todo : todos) {
            require(!todo.getCandidates().isEmpty(), "NO_MATCHING_CANDIDATE: 任务「" + todo.getQuery()
                    + "」无法关联本次召回的候选，整份规划未提交；不得跳过用户目标继续执行");
        }
        plan.setTodos(todos);
        plan.setRevision(plan.getRevision() + 1);
        plan.setFormal(false);
        plan.setFast(false);
        plan.setPhase(Phase.BINDING);
        return Optional.empty();
    }

    private Todo createTodo(StagePlan plan, Object raw, List<Todo> todos, int taskCount) {
        if (!(raw instanceof Map<?, ?> item)) {
            throw new IllegalArgumentException("todo 必须是对象");
        }
        require(java.util.Set.of("query", "key", "depends_on", "when", "candidate_ids", "risk").containsAll(item
                .keySet()),
                "todo 包含未支持的字段");
        if (!(item.get("query") instanceof String query) || query.isBlank() || query.length() > 4000) {
            throw new IllegalArgumentException("todo query 必须非空且不超过 4000 字符");
        }
        Todo todo = new Todo();
        todo.setId("v" + (plan.getRevision() + 1) + "-todo-" + (todos.size() + 1));
        todo.setQuery(query);
        TaskConditions.configure(todo, item, todos);
        todo.setRisk(item.get("risk") == null ? CandidateCard.Risk.LOW
                : CandidateCard.Risk.valueOf(String.valueOf(item.get("risk"))));
        require(item.get("candidate_ids") instanceof List<?>, "candidate_ids 必须显式提供非空 ID 列表");
        List<?> ids = (List<?>) item.get("candidate_ids");
        require(!ids.isEmpty(), "NO_MATCHING_CANDIDATE: 任务「" + query + "」的 candidate_ids 不得为空，整份规划未提交");
        require(ids.stream().allMatch(id -> id instanceof String text && !text.isBlank()),
                "candidate_ids 必须全部为非空字符串");
        require(ids.stream().distinct().count() == ids.size(), "candidate_ids 不得重复");
        require(ids.stream().allMatch(id -> plan.getRecalled().stream().anyMatch(card -> card.id().equals(id))),
                "只能绑定本次召回的候选 ID");
        todo.setCandidates(plan.getRecalled().stream().filter(card -> ids.contains(card.id())).toList());
        if (taskCount == 1 && !plan.getRequest().isBlank()) {
            todo.setQuery(plan.getRequest());
        }
        return todo;
    }

    private Optional<InterruptRequest> bind(StagePlan plan, Object answer, AgentSessionApi session) {
        require(plan.getPhase() == Phase.BINDING, "仅 BINDING 可绑定候选");
        Todo todo = plan.getTodos().stream().filter(item -> item.getStatus() == Status.DRAFT).findFirst().orElseThrow();
        return progress.call(session, NarrationStage.TASK_BINDING,
                PlanningNarrationContext.operation(plan, todo, answer == null ? "select" : "resume"),
                () -> bindTask(plan, answer, session, todo));
    }

    private Optional<InterruptRequest> bindTask(StagePlan plan, Object answer, AgentSessionApi session, Todo todo) {
        require(!todo.getCandidates().isEmpty(), "NO_MATCHING_CANDIDATE: todo 未关联召回候选，禁止绑定和执行");
        String selected = CandidateSelection.answer(answer);
        var selection = todo.getCandidates().size() == 1
                ? java.util.Optional.of(todo.getCandidates().get(0))
                : CandidateSelection.resolve(todo.getCandidates(), selected);
        if (selection.isEmpty()) {
            LOGGER.info(("[MOA-BIND] session={} revision={} todoId={} candidateCount={} "
                    + "outcome=WAITING_SELECTION candidates={}"),
                    LogFields.session(session), plan.getRevision(), LogFields.text(todo.getId()),
                    todo.getCandidates().size(), LogFields.candidates(todo.getCandidates()));
            return Optional.of(question("candidate_binding", "为任务「" + todo.getQuery()
                    + "」选择业务（回复编号或完整名称；同名时请回复编号）：",
                    CandidateSelection.options(todo.getCandidates()), plan));
        }
        CandidateCard binding = selection.orElseThrow();
        todo.setBinding(binding);
        if (plan.getTodos().size() == 1 && plan.getPendingCall() != null && answer != null && todo
                .getCandidates().size() > 1) {
            CandidateChoices.remember(session, plan.getRequest(), binding);
        }
        if (binding.risk() == CandidateCard.Risk.HIGH) {
            todo.setRisk(CandidateCard.Risk.HIGH);
        }
        todo.setStatus(Status.BOUND);
        LOGGER.info("[MOA-BIND] session={} revision={} todoId={} candidateCount={} outcome=BOUND selected={}",
                LogFields.session(session), plan.getRevision(), LogFields.text(todo.getId()), todo
                        .getCandidates().size(), LogFields.candidate(binding));
        if (plan.getTodos().stream().noneMatch(item -> item.getStatus() == Status.DRAFT)) {
            plan.setPhase(Phase.BOUND);
        }
        return Optional.empty();
    }

    private static boolean validateConditionBindings(StagePlan plan, AgentSessionApi session) {
        for (int index = 0; index < plan.getTodos().size(); index++) {
            Todo todo = plan.getTodos().get(index);
            try {
                TaskConditions.validateBindings(todo, plan.getTodos().subList(0, index));
            } catch (IllegalArgumentException exception) {
                todo.setStatus(Status.BLOCKED);
                todo.setConditionOutcome("UNKNOWN");
                todo.setConditionReason("INVALID_CONDITION_CONTRACT");
                todo.setConditionEvaluation(ConditionDecision.blocked("INVALID_CONDITION_CONTRACT"));
                todo.setResult("规划条件不可执行：" + exception.getMessage());
                plan.setPhase(Phase.BLOCKED);
                LOGGER.warn(("[MOA-CONDITION] session={} revision={} todoId={} outcome=UNKNOWN "
                        + "reason=INVALID_CONDITION_CONTRACT"),
                        LogFields.session(session), plan.getRevision(), LogFields.text(todo.getId()));
                return false;
            }
        }
        return true;
    }

    private Optional<InterruptRequest> finalizePlan(StagePlan plan, Object answer, AgentSessionApi session) {
        require(plan.getPhase() == Phase.BOUND || plan.getPhase() == Phase.CONFIRMING, "必须先逐项完成全部候选绑定");
        if (!validateConditionBindings(plan, session)) {
            return Optional.empty();
        }
        if (plan.getTodos().stream().noneMatch(todo -> todo.getBinding() != null)) {
            plan.setPhase(Phase.NO_EXECUTABLE);
            return Optional.empty();
        }
        boolean highRisk = plan.getTodos().stream().anyMatch(todo -> todo.getRisk() == CandidateCard.Risk.HIGH);
        if (highRisk) {
            String response = CandidateSelection.answer(answer);
            if ("拒绝".equals(response)) {
                plan.setPhase(Phase.REJECTED);
                return Optional.empty();
            }
            if (!ConfirmationResponses.approved(response)) {
                plan.setPhase(Phase.CONFIRMING);
                StringBuilder summary = new StringBuilder("最终任务规划 v" + plan.getRevision()
                        + " 含高风险事项。确认后按以下顺序执行，清单与策略不可修改：\n");
                for (Todo todo : plan.getTodos()) {
                    summary.append(todo.getId()).append(" (").append(todo.getKey()).append(") | ").append(todo
                            .getQuery()).append(" | ")
                            .append(todo.getRisk()).append(" | ")
                            .append(todo.getBinding() == null ? "无候选，跳过"
                                    : todo.getBinding().name() + " / " + todo.getBinding().adapter() + " / " + todo
                                            .getBinding().intent())
                            .append(TaskConditions.describe(todo)).append('\n');
                }
                summary.append(ConfirmationResponses.hint()).append('\n');
                return Optional.of(question("plan_confirmation", summary.toString(), List.of(
                        Map.of("label", "确认执行", "description", "批准整份最终规划并开始串行执行"),
                        Map.of("label", "拒绝", "description", "不执行任何任务")), plan));
            }
        }
        plan.setFormal(true);
        plan.getTodos().stream().filter(todo -> todo.getStatus() == Status.BOUND).forEach(todo -> todo
                .setStatus(Status.PENDING));
        plan.setPhase(Phase.READY);
        return Optional.empty();
    }

    private Optional<InterruptRequest> execute(StagePlan plan, ToolCall call, Object answer, AgentSessionApi session) {
        require(plan.getFormal() && (plan.getPhase() == Phase.READY || plan.getPhase() == Phase.EXECUTING),
                "正式规划尚未批准，或计划已终止；禁止执行");
        Todo running = plan.getTodos().stream().filter(todo -> todo.getStatus() == Status.RUNNING).findFirst()
                .orElse(null);
        if (running != null) {
            return resumeExecution(plan, call, answer, session, running);
        }
        Todo next = plan.getTodos().stream().filter(todo -> todo.getStatus() == Status.PENDING).findFirst()
                .orElseThrow();
        if (!canExecute(session, plan, next)) {
            return Optional.empty();
        }
        return startExecution(plan, call, session, next);
    }

    private boolean canExecute(AgentSessionApi session, StagePlan plan, Todo next) {
        if (!plan.getFast() && (!next.getWhen().isEmpty() || !next.getDependsOn().isEmpty())) {
            ConditionDecision decision = TaskConditions.evaluate(next, plan.getTodos().subList(0, plan
                    .getTodos().indexOf(next)), plan.getRequest(), (request, currentSession) -> progress.call(
                            currentSession, NarrationStage.CONDITION_EVALUATE,
                            PlanningNarrationContext.operation(plan, next, "evaluate"),
                            () -> conditionEvaluator.evaluate(request, currentSession)), session);
            next.setConditionOutcome(decision.outcome());
            next.setConditionReason(decision.reason());
            next.setConditionEvaluation(decision);
            save(session, plan);
            LOGGER.info("[MOA-CONDITION] session={} revision={} todoId={} outcome={} dependencyCount={}",
                    LogFields.session(session), plan.getRevision(), LogFields.text(next.getId()), decision.outcome(),
                    next.getDependsOn().size());
            if (decision.decision() != ConditionDecision.Action.PROCEED) {
                boolean skipped = decision.decision() == ConditionDecision.Action.SKIP;
                next.setStatus(skipped ? Status.SKIPPED : Status.BLOCKED);
                next.setResult(skipped ? "执行条件未满足或前置任务已跳过，未调用下游"
                        : "无法可靠判断执行条件，需澄清后发起新请求；未调用下游，后续执行已停止");
                plan.setPhase(!skipped ? Phase.BLOCKED
                        : plan.getTodos().stream().anyMatch(todo -> todo.getStatus() == Status.PENDING) ? Phase
                                .READY : Phase.COMPLETED);
                emitTodo(session, plan, next, skipped ? FrontendEventType.TODO_SKIPPED : FrontendEventType
                        .TODO_BLOCKED);
                return false;
            }
        }
        return true;
    }

    private Optional<InterruptRequest> startExecution(StagePlan plan, ToolCall call,
            AgentSessionApi session, Todo next) {
        next.setStatus(Status.RUNNING);
        plan.setPhase(Phase.EXECUTING);
        emitTodo(session, plan, next, FrontendEventType.TODO_START);
        InterruptRequest request = null;
        LocalExecutionRequest localRequest = null;
        try {
            logPreparation(plan, session, next);
            if (next.getBinding().kind() == CandidateCard.Kind.SKILL) {
                localRequest = engine.prepareLocal(next.getBinding(), next.getQuery(), session.getSessionId(), next
                        .getId(), plan.getRevision());
            } else {
                request = prepareRemoteRequest(plan, session, next);
            }
        } catch (InterruptedException exception) {
            failPreparation(plan, session, next, exception);
            throw Cancellations.propagate("MOA-EXEC prepare interrupted", exception);
        } catch (IOException | IllegalArgumentException | IllegalStateException exception) {
            failPreparation(plan, session, next, exception);
            return Optional.empty();
        }
        SessionLedger.started(session, next.getId(), next.getBinding(), next.getQuery());
        // 条件已通过且执行资源已准备好；不能在仅收到 execute 工具调用时宣称开始办理。
        if (localRequest == null) {
            progress.announce(session, NarrationStage.TASK_DISPATCH,
                    PlanningNarrationContext.operation(plan, next, "start"));
        }
        // 本地 Skill 接手后自己输出业务提示，父任务不重复播报“准备／继续办理”。
        if (localRequest != null) {
            var step = engine.startLocal(session, call.getId(), localRequest);
            if (step.interruption() == null) {
                completeExecution(session, plan, next,
                        new Completion(step.result(), step.responseMetadata(), step.completionFacts()));
                return Optional.empty();
            }
            request = step.interruption();
        }
        LOGGER.info("[MOA-EXEC] session={} revision={} todoId={} action=await_result interrupted={}",
                LogFields.session(session), plan.getRevision(), LogFields.text(next.getId()), request != null);
        return Optional.ofNullable(request);
    }

    private void logPreparation(StagePlan plan, AgentSessionApi session, Todo next) {
        LOGGER.info("[MOA-EXEC] session={} revision={} todoId={} action=prepare candidate={}",
                LogFields.session(session), plan.getRevision(), LogFields.text(next.getId()), LogFields
                        .candidate(next.getBinding()));
    }

    private void failPreparation(StagePlan plan, AgentSessionApi session, Todo next, Exception exception) {
        next.setStatus(Status.FAILED);
        LOGGER.warn("[MOA-EXEC] session={} revision={} todoId={} action=prepare_failed errorType={}",
                LogFields.session(session), plan.getRevision(), LogFields.text(next.getId()), exception
                        .getClass().getSimpleName());
        next.setResult("执行资源准备失败: " + exception.getMessage());
        plan.setPhase(Phase.FAILED);
        leadOut.clear(session);
        emitTodo(session, plan, next, FrontendEventType.TODO_END);
    }

    private InterruptRequest prepareRemoteRequest(StagePlan plan, AgentSessionApi session, Todo next)
            throws IOException, InterruptedException {
        InterruptRequest request = engine.dispatch(next.getBinding(), next.getQuery(), session.getSessionId(),
                next.getId(), plan.getRevision());
        Map<String, Object> switchContext = new LinkedHashMap<>(request.getExtraFields());
        switchContext.put(IntentSwitch.COUNT_METADATA, IntentSwitch.count(session));
        request.getExtraFields().putAll(switchContext);
        Map<String, Object> followUp = ServiceLeadOutRoutingContext.current(session);
        if (followUp.isEmpty()) {
            followUp = IntentHandoff.visibleLeadOut(session, plan.getRequest());
        }
        if (!followUp.isEmpty() || next.getBinding().handoff().mode() != HandoffSpec.Mode.TARGET
                || IntentHandoff.incoming(session, plan.getRequest()).isPresent()) {
            Map<String, Object> visible = new LinkedHashMap<>(followUp);
            if (!visible.isEmpty()) {
                visible.putIfAbsent("reply", plan.getRequest());
            }
            IntentHandoff handoff = IntentHandoff.outgoing(next.getBinding(), next.getQuery(), visible);
            Map<String, Object> context = new LinkedHashMap<>(request.getExtraFields());
            context.put(IntentHandoff.METADATA_KEY, handoff.context());
            request.getExtraFields().putAll(context);
            if (handoff.mode() != HandoffSpec.Mode.TARGET) {
                Map<String, Object> envelope = new LinkedHashMap<>(Json.object(request.getMessage()));
                envelope.put("intent", "");
                request.setMessage(Json.write(envelope));
            }
        }
        return request;
    }

    private Optional<InterruptRequest> resumeExecution(StagePlan plan, ToolCall call, Object answer, AgentSessionApi
            session, Todo
            running) {
        require(Objects.equals(plan.getPendingCall(), call.getId()), "已有执行中的 todo，禁止重复委派");
        require(answer != null, "等待远端执行回调，禁止重发");
        Object result = answer;
        Map<String, Object> responseMetadata;
        Map<String, Object> completionFacts = Map.of();
        if (running.getBinding().kind() == CandidateCard.Kind.SKILL) {
            var step = engine.resumeLocal(session, call.getId(), answer);
            if (step.interruption() != null) {
                return Optional.of(step.interruption());
            }
            result = step.result();
            responseMetadata = step.responseMetadata();
            completionFacts = step.completionFacts();
        } else {
            Map<String, Object> remoteMetadata = com.openjiuwen.service.adapters.agentcore.ext.context
                    .RemoteResponseMetadataAccessor.forToolCall(session, call.getId());
            responseMetadata = ServiceLeadOutMetadata.project(remoteMetadata);
            Object remoteItems = com.moaagent.agent.support.Json.object(
                    responseMetadata.get(ServiceLeadOutMetadata.KEY)).get("items");
            LOGGER.info("[MOA-LEAD-OUT] session={} action=a2a_metadata rawPresent={} leadOutItems={}"
                            + " callId={} raw={} projected={}",
                    LogFields.session(session), !remoteMetadata.isEmpty(),
                    remoteItems instanceof List<?> items ? items.size() : 0, LogFields.text(call.getId()),
                    ServiceLeadOutDiagnostics.summary(
                            remoteMetadata.get(ServiceLeadOutMetadata.KEY)),
                    ServiceLeadOutDiagnostics.summary(
                            responseMetadata.get(ServiceLeadOutMetadata.KEY)));
        }
        completeExecution(session, plan, running, new Completion(result, responseMetadata, completionFacts));
        return Optional.empty();
    }

    private void completeExecution(AgentSessionApi session, StagePlan plan, Todo todo, Completion completion) {
        if (IntentSwitch.detected(completion.answer())) {
            IntentSwitch.pending(session, completion.answer());
            return;
        }
        todo.setResult(engine.normalizeResult(todo.getBinding(), completion.answer()));
        Map<String, Object> skillOutcome = todo.getBinding().kind() == CandidateCard.Kind.SKILL
                ? com.moaagent.agent.skill.SkillOutput.result(todo.getResult()) : Map.of();
        boolean cancelled = "cancelled".equals(skillOutcome.get("status")) && Boolean.FALSE.equals(skillOutcome
                .get("success"));
        todo.setStatus(cancelled ? Status.CANCELLED : remoteFailed(todo.getResult()) ? Status.FAILED : Status
                .SUCCEEDED);
        todo.setResponseMetadata(todo.getStatus() == Status.SUCCEEDED ? completion.responseMetadata() : Map.of());
        todo.setCompletionFacts(todo.getStatus() == Status.SUCCEEDED ? completion.facts() : Map.of());
        SessionLedger.finished(session, todo.getId(), todo.getStatus().name());
        LOGGER.info("[MOA-EXEC] session={} revision={} todoId={} action=result status={}",
                LogFields.session(session), plan.getRevision(), LogFields.text(todo.getId()), todo.getStatus());
        plan.setPhase(cancelled ? Phase.CANCELLED : todo.getStatus() == Status.FAILED ? Phase.FAILED
                : plan.getTodos().stream().anyMatch(item -> item.getStatus() == Status.PENDING) ? Phase.READY
                        : Phase.COMPLETED);
        boolean directDelegate = todo.getBinding().kind() != CandidateCard.Kind.SKILL;
        if (directDelegate) {
            String callId = plan.getPendingCall();
            plan.setPendingCall(null);
            plan.setPendingTool(null);
            if (callId != null) {
                plan.getReceipts().put(callId, plan.statusView());
            }
            save(session, plan);
        }
        if (directDelegate) {
            publishDelegateCompletion(session, plan, todo, completion);
        }
        emitTodo(session, plan, todo, FrontendEventType.TODO_END);
        if (cancelled) {
            skipCancelledRemainder(session, plan);
        }
        if (plan.getPhase() == Phase.COMPLETED) {
            leadOut.publish(session, plan);
        } else {
            leadOut.clear(session);
        }
    }

    private void publishDelegateCompletion(AgentSessionApi session, StagePlan plan, Todo todo, Completion completion) {
        String invocationId = session.getSessionId() + ":" + todo.getId();
        completions.publish(() -> new OperationCompletion(
                new OperationCompletion.Identity(invocationId, invocationId, null, todo.getId()),
                new OperationCompletion.Operation(todo.getBinding().id(), OperationCompletion.Source.DIRECT_A2A),
                new OperationCompletion.Result(OperationCompletion.ExecutionStatus.valueOf(todo.getStatus().name()),
                        completion.answer(), Map.of("status", todo.getStatus().name(),
                                "planRevision", plan.getRevision(), "capabilityId", todo.getBinding().id())),
                com.moaagent.agent.support.RequestContextAccessor.metadata(session)),
                () -> new OperationCompletionContext(session, todo.getQuery()));
    }

    private static void skipCancelledRemainder(AgentSessionApi session, StagePlan plan) {
        for (Todo remaining : plan.getTodos()) {
            if (remaining.getStatus() != Status.PENDING) {
                continue;
            }
            remaining.setStatus(Status.SKIPPED);
            remaining.setResult("当前任务已取消，未执行后续任务");
            emitTodo(session, plan, remaining, FrontendEventType.TODO_SKIPPED);
        }
    }

    private record Completion(Object answer, Map<String, Object> responseMetadata, Map<String, Object> facts) {
    }

    private static boolean remoteFailed(String result) {
        try {
            Map<String, Object> payload = MAPPER.readValue(result, new TypeReference<>() { });
            return Boolean.FALSE.equals(payload.get("success")) || Boolean.FALSE.equals(payload.get("ok"))
                    || payload.get("error") != null
                    || "failed".equalsIgnoreCase(String.valueOf(payload.get("status")));
        } catch (JsonProcessingException exception) {
            return false;
        }
    }

    private static AskUserRequest question(String kind, String text, List<Map<String, Object>> options, StagePlan
            plan) {
        AskUserRequest request = new AskUserRequest();
        boolean candidateBinding = "candidate_binding".equals(kind);
        String optionSeparator = candidateBinding ? "\n\n" : "\n";
        String descriptionPrefix = candidateBinding ? "\n   说明：" : ": ";
        request.setMessage(text + optionSeparator + options.stream().map(option -> option.get("label")
                + descriptionPrefix + option.get("description"))
                .collect(java.util.stream.Collectors.joining(optionSeparator)));
        request.setQuestions(List.of(Map.of("question", text, "options", options)));
        request.getExtraFields().putAll(Map.of("stage_kind", kind));
        request.setPayloadSchema(Map.of("type", "object", "properties", Map.of("answer", Map.of("type", "string"))));
        return request;
    }

    /**
     * 恢复会话中的任务规划，缺失时创建空规划。
     *
     * @param session 当前请求所属会话
     * @return 恢复会话中的任务规划，缺失时创建空规划
     */
    public static StagePlan load(AgentSessionApi session) {
        Object persisted = session.getState(STATE_KEY);
        if (persisted == null) {
            return new StagePlan();
        }
        if (!(persisted instanceof String text)) {
            throw new IllegalStateException("持久化会话状态必须为 JSON 字符串");
        }
        try {
            return MAPPER.readValue(text, StagePlan.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("阶段状态损坏，拒绝重建或执行", exception);
        }
    }

    /**
     * 将任务规划序列化后保存到会话状态。
     *
     * @param session 当前请求所属会话
     * @param plan 当前请求的任务规划
     */
    public static void save(AgentSessionApi session, StagePlan plan) {
        session.updateState(Map.of(STATE_KEY, json(plan.snapshot())));
    }

    /**
     * 使用用户原始请求召回候选并初始化规划，隔离上一请求的候选和执行状态。
     *
     * @param session 当前请求所属会话
     * @param query 本次用户请求文本
     */
    public void beginRequest(AgentSessionApi session, String query) {
        require(!query.isBlank(), "用户原始 query 不得为空");
        StagePlan previous = load(session);
        require(previous.getPhase() == Phase.EMPTY || previous.terminal(), "旧计划尚未结束，不能开始新计划");
        List<CandidateCard> candidates = progress.call(session, NarrationStage.CAPABILITY_DISCOVERY,
                Map.of("action", "recall"), () -> discovery.recall(
                        new RoutingAnalysisInput(query,
                                IntentHandoff.visibleLeadOut(session, query)), List.of()));
        beginRequest(session, query, candidates);
    }

    /**
     * 使用路由层已经确定的候选快照初始化请求，不再次召回。
     *
     * @param session 当前请求所属会话
     * @param query 本次用户请求原文
     * @param candidates 路由层确定的候选快照
     */
    public void beginRequest(AgentSessionApi session, String query, List<CandidateCard> candidates) {
        StagePlan previous = load(session);
        require(previous.getPhase() == Phase.EMPTY || previous.terminal(), "旧计划尚未结束，不能开始新计划");
        leadOut.clear(session);
        StagePlan plan = new StagePlan();
        plan.setRevision(previous.getRevision());
        plan.setRequest(query);
        plan.setRecalled(List.copyOf(candidates));
        save(session, plan);
        LOGGER.info("[MOA-REQUEST] session={} action=begin_request previousRevision={} candidateCount={}",
                LogFields.session(session), previous.getRevision(), candidates.size());
    }

    /**
     * clearServiceLeadOut
     *
     * @param session session
     */
    public void clearServiceLeadOut(AgentSessionApi session) {
        leadOut.clear(session);
    }

    /**
     * 为快路径候选建立单任务并发出执行开始事件。
     *
     * @param session 当前请求所属会话
     * @param candidate 已选择的能力候选
     * @param query 本次用户请求文本
     * @return 原生委派中断；同步完成或准备失败时为空，由调用方读取规划终态
     */
    public Optional<InterruptRequest> startFast(AgentSessionApi session, CandidateCard candidate, String query) {
        StagePlan plan = load(session);
        require(plan.getPhase() == Phase.EMPTY, "快路径不能替换活动计划");
        Todo todo = new Todo();
        plan.setRevision(plan.getRevision() + 1);
        todo.setId("v" + plan.getRevision() + "-todo-1");
        todo.setKey("task-1");
        todo.setQuery(query);
        todo.setRisk(candidate.risk());
        todo.setBinding(candidate);
        todo.setCandidates(List.of(candidate));
        todo.setStatus(Status.PENDING);
        plan.setTodos(new ArrayList<>(List.of(todo)));
        plan.setFormal(true);
        plan.setFast(true);
        plan.setPhase(Phase.READY);
        emitList(AgentCallbackContext.builder().session(session).build(), plan);
        ToolCall call = ToolCall.builder().id(todo.getId()).name("moa_fast_delegate").arguments("{}").build();
        Optional<InterruptRequest> request = execute(plan, call, null, session);
        plan.setPendingCall(request.isEmpty() ? null : todo.getId());
        plan.setPendingTool(request.isEmpty() ? null : call.getName());
        save(session, plan);
        return request;
    }

    /**
     * 记录快路径执行结果并发出对应终态事件。
     *
     * @param session 当前请求所属会话
     * @param call 当前工具调用
     * @param result 已获得的执行结果
     * @return 续接所需的原生中断；任务不再等待输入时为空
     */
    public Optional<InterruptRequest> finishFast(AgentSessionApi session, ToolCall call, Object result) {
        synchronized (locks.get(Math.floorMod(session.getSessionId().hashCode(), locks.size()))) {
            StagePlan plan = load(session);
            Optional<InterruptRequest> request = execute(plan, call, result, session);
            if (request.isEmpty()) {
                plan.setPendingCall(null);
                plan.setPendingTool(null);
            }
            save(session, plan);
            return request;
        }
    }

    /**
     * 挂起尚未完成的规划，保留已完成业务结果。
     *
     * @param session 当前请求所属会话
     */
    public void suspend(AgentSessionApi session) {
        leadOut.clear(session);
        StagePlan plan = load(session);
        List<Todo> running = plan.getTodos().stream().filter(todo -> todo.getStatus() == Status.RUNNING).toList();
        long unfinished = plan.getTodos().stream().filter(todo -> List.of(Status.DRAFT, Status.BOUND, Status
                .PENDING, Status.RUNNING)
                .contains(todo.getStatus())).count();
        SuspendedTasks.suspend(session, plan);
        plan.setPhase(Phase.SUSPENDED);
        plan.setPendingCall(null);
        plan.setPendingTool(null);
        save(session, plan);
        running.forEach(todo -> emitTodo(session, plan, todo, FrontendEventType.TODO_END));
        LOGGER.info("[MOA-SUSPEND] session={} revision={} suspendedCount={} todoCount={}",
                LogFields.session(session), plan.getRevision(), unfinished, plan.getTodos().size());
    }

    private static Map<String, Object> args(ToolCall call) {
        try {
            Map<String, Object> parsed = MAPPER.readValue(call.getArguments(), new TypeReference<>() { });
            if (parsed == null) {
                throw new IllegalArgumentException("工具参数必须为 JSON 对象");
            }
            return parsed;
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("非法工具 JSON 参数", exception);
        }
    }

    private static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("阶段状态序列化失败", exception);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }

    private static String stateJson(StagePlan plan) {
        return json(plan);
    }

    private static void emitPlanningChanges(AgentCallbackContext ctx, ToolCall call, StagePlan plan,
            String previousSnapshot) {
        if (!"stage_execute_next".equals(call.getName()) && !previousSnapshot.equals(stateJson(plan))) {
            emitList(ctx, plan);
        }
    }

    private static void emitTodo(AgentSessionApi session, StagePlan plan, Todo todo, FrontendEventType type) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", todo.getId());
        data.put("status", todo.getStatus().name());
        data.put("result", todo.getResult());
        if (!todo.getConditionOutcome().isEmpty()) {
            data.put("condition_outcome", todo.getConditionOutcome());
            data.put("condition_reason", todo.getConditionReason());
            data.put("condition_decision", todo.getConditionEvaluation() == null ? ""
                    : todo.getConditionEvaluation().decision().name());
        }
        var output = com.moaagent.agent.interaction.OutputEvent.of(type,
                Map.of("revision", plan.getRevision(), "phase", plan.getPhase().name(),
                        "formal", plan.getFormal(), "data", data));
        EventEmitters.emit(AgentCallbackContext.builder().session(session).build(), output, output.type(),
                Map.of("todoId", todo.getId(), "responseMetadata", todo.getResponseMetadata()));
    }

    private static void emitList(AgentCallbackContext ctx, StagePlan plan) {
        EventEmitters.emit(ctx, FrontendEventType.TODOLIST_START,
                Map.of("phase", plan.getPhase().name(), "revision", plan.getRevision(), "formal", plan.getFormal()));
        for (Object item : plan.todoViews()) {
            EventEmitters.emit(ctx, FrontendEventType.TODOLIST_ITEM, Map.of("data", item));
        }
        EventEmitters.emit(ctx, FrontendEventType.TODOLIST_END,
                Map.of("phase", plan.getPhase().name(), "revision", plan.getRevision(), "formal", plan.getFormal()));
    }
}
