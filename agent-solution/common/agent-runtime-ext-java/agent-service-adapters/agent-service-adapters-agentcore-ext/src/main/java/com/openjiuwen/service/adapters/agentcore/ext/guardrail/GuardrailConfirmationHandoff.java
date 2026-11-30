/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.guardrail;

import com.openjiuwen.agents.toolguardrail.interrupt.ConfirmOutcome;
import com.openjiuwen.agents.toolguardrail.interrupt.GuardrailCancelResponse;
import com.openjiuwen.agents.toolguardrail.interrupt.PermissionAskInterruptMapper;
import com.openjiuwen.agents.toolguardrail.interrupt.PermissionConfirmResume;
import com.openjiuwen.service.spec.dto.ServeRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把客户端回传的确认载荷交给护栏插件受理，并按处置意图执行传输动作。
 *
 * <p>四步：从入站归一分片中定位确认载荷、从模型输入中剥除、校验来路、交插件受理并按意图落通道。
 * 动作是否合法由插件判定，本类不参与。</p>
 *
 * <p><strong>来路校验</strong>是本类自己的职责，插件做不了：它拿到的只是一张中立的 Map，看不到
 * 请求对象。确认应答是唯一一种携带"授权"而非"数据"的恢复输入——它让护栏刚判定要拦下的调用放行，
 * 因此不能像普通数据那样照单全收。校验三条：必须是服务端认定的续跑、挂起的必须是权限确认、
 * 指向的调用必须在服务端记录的待确认清单里。三条的事实来源都是 runtime 回填的挂起信息，
 * 客户端伪造不了——runtime 会先删掉客户端写的同名内容再回填服务端存的那份。</p>
 *
 * <p>与客户端工具的回传相比只差在集合语义：那边要求回传的调用标识集合与待处理集合完全相等，
 * 因为多个工具必须一次答完；确认是用户一次点一个，因此这里只要求属于。</p>
 *
 * <p>「取消整个 Task」与允许、拒绝走同一条恢复通道，本类不区分：取消作为一次恢复送回 agent，
 * core 进入恢复分支时先清掉挂起中断，护栏在重放里以拒绝给这次调用补上结果并请求强制结束，
 * 循环在调模型前停下。runtime 的通用取消信号不能替代这条路——它不进入 agent，挂起中断会残留并劫持
 * 同一会话的下一轮提问。但 agent 跑完之后仍要发出取消信号，Task 才会迁到取消终态，因此受理结果
 * 会告诉调用方这是一次取消，由 {@link GuardrailCancelSignal} 在本轮结束时补发。</p>
 *
 * <p>剥除必发生在受理之前：无论受理结果如何，确认动作都不得进入模型上下文。</p>
 *
 * <p>本类落在运行时通用入口而不是某个 agent 里：来路校验是安全动作，放在单个 agent 中意味着
 * 下一个接入护栏的 agent 要么复制它、要么漏掉它，而漏掉的后果是可复现的越权放行。</p>
 *
 * @since 2026-09-07
 */

public final class GuardrailConfirmationHandoff {
    /** 父类既有的定向恢复通道：按 tool_call_id 投递恢复输入。 */
    private static final String RESUME_INPUTS_KEY = "runtime.remoteToolResults";

    /** runtime 回填的挂起信息所在的 metadata 键；客户端写的同名内容会被 runtime 先行删除。 */
    private static final String INTERRUPT_KEY = "_interrupt";

    /** 同轮多个中断时，各中断退到该键之下。 */
    private static final String ITEMS_KEY = "items";

    /** 中断上下文所在键，分派标记与载荷都挂在它下面。 */
    private static final String CONTEXT_KEY = "context";

    /** 中断请求摊平后的工具调用标识键。 */
    private static final String TOOL_CALL_ID_KEY = "toolCallId";

    private static final Logger LOGGER = LoggerFactory.getLogger(GuardrailConfirmationHandoff.class);

    private GuardrailConfirmationHandoff() {
    }

    /**
     * 受理确认载荷。
     *
     * @param request 恢复请求；无确认载荷时原样返回，不产生任何副作用
     * @return 受理结果；只有校验通过并交给了护栏的确认才会是 {@link Outcome#RESUMED} 或 {@link Outcome#CANCELLED}
     */
    public static Outcome apply(ServeRequest request) {
        if (request == null) {
            return Outcome.NONE;
        }
        // 剥除先于一切判断：无论来路是否可信、载荷是否受理，确认动作都不得进入模型上下文。
        Map<String, Object> confirmPayload = takeConfirmPayload(request);
        if (confirmPayload.isEmpty() || !fromPendingAsk(request, confirmPayload)) {
            return Outcome.NONE;
        }
        if (!(PermissionConfirmResume.accept(confirmPayload) instanceof ConfirmOutcome.Proceed proceed)) {
            return Outcome.NONE;
        }
        publishResumeInputs(request, proceed.resumeInputs());
        boolean isCancel = proceed.resumeInputs().values().stream()
                .anyMatch(GuardrailCancelResponse.class::isInstance);
        return isCancel ? Outcome.CANCELLED : Outcome.RESUMED;
    }

    /**
     * 校验这份确认确实是在回答服务端当前挂起的那次权限确认。
     *
     * <p>不校验会怎样：本方法在每个请求上都会执行，而入站分片是客户端可控的，某些接入形态还会
     * 把请求体里的普通字段自动包成数据分片。于是一条普通请求就能产出一条恢复输入，落到会话里
     * 尚未消费的挂起调用上——用户没点允许，命令却执行了。</p>
     *
     * @param request 当前请求
     * @param confirmPayload 已剥除的确认载荷
     * @return 三条校验全部通过返回 true
     */
    private static boolean fromPendingAsk(ServeRequest request, Map<String, Object> confirmPayload) {
        Set<String> pending = pendingPermissionAsks(request);
        if (pending.isEmpty()) {
            LOGGER.warn("Ignoring a guardrail confirmation: this request is not resuming a pending permission ask");
            return false;
        }
        Object rawToolCallId = confirmPayload.get(PermissionConfirmResume.TOOL_CALL_ID);
        String toolCallId = rawToolCallId == null ? "" : String.valueOf(rawToolCallId).trim();
        if (!pending.contains(toolCallId)) {
            LOGGER.warn("Ignoring a guardrail confirmation for '{}': the pending permission asks are {}",
                    toolCallId, pending);
            return false;
        }
        return true;
    }

    /**
     * 取服务端记录的待确认调用标识。
     *
     * <p>取自 runtime 回填的挂起信息：单条中断在顶层，同轮多个中断在 {@code items} 之下。
     * 只收中断种类为权限确认的那些——委托类或问用户类中断挂着时收到一份确认，同样不受理。</p>
     *
     * @param request 当前请求
     * @return 待确认调用标识集合；非续跑或挂起的不是权限确认时为空
     */
    private static Set<String> pendingPermissionAsks(ServeRequest request) {
        if (request.getMetadata() == null
                || !(request.getMetadata().get(INTERRUPT_KEY) instanceof Map<?, ?> interrupt)) {
            return Set.of();
        }
        Set<String> pending = new LinkedHashSet<>();
        if (interrupt.get(ITEMS_KEY) instanceof List<?> items) {
            for (Object item : items) {
                collectPermissionAsk(item, pending);
            }
            return pending;
        }
        collectPermissionAsk(interrupt, pending);
        return pending;
    }

    private static void collectPermissionAsk(Object candidate, Set<String> pending) {
        if (!(candidate instanceof Map<?, ?> item)
                || !(item.get(CONTEXT_KEY) instanceof Map<?, ?> context)
                || !PermissionAskInterruptMapper.TOOL_PERMISSION_ASK
                        .equals(context.get(PermissionAskInterruptMapper.INTERRUPT_KIND_KEY))) {
            return;
        }
        if (item.get(TOOL_CALL_ID_KEY) instanceof String toolCallId && !toolCallId.isBlank()) {
            pending.add(toolCallId);
        }
    }

    /**
     * 定位并剥除**全部**确认载荷。
     *
     * <p>剥除无条件执行：即使载荷非法、插件判定不受理，它也不能留在模型输入里。因此这里遍历
     * 完所有分片再返回，而不是命中第一个就停——只剥一个会让重复提交的第二份原样进入模型上下文。</p>
     *
     * <p>出现多于一份确认载荷视为非法报文：无法判断以哪一份为准，一律不受理，由调用方重新提交。</p>
     *
     * @param request 恢复请求
     * @return 唯一的确认载荷；报文未携带或携带多份时返回空 Map
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> takeConfirmPayload(ServeRequest request) {
        List<Map<String, Object>> payloads = new ArrayList<>();
        Iterator<Map<String, Object>> it = request.lastUserParts().iterator();
        while (it.hasNext()) {
            Map<String, Object> part = it.next();
            if (part == null || !"data".equals(part.get("kind")) || !(part.get("data") instanceof Map<?, ?> data)) {
                continue;
            }
            if (!(data.get(PermissionConfirmResume.CONFIRM_KEY) instanceof Map<?, ?> payload)) {
                continue;
            }
            payloads.add((Map<String, Object>) payload);
            try {
                it.remove();
            } catch (UnsupportedOperationException e) {
                LOGGER.warn("Confirmation part could not be stripped from an immutable part list");
            }
        }
        if (payloads.size() > 1) {
            LOGGER.warn("Rejecting a resume carrying {} confirmation payloads; exactly one is expected",
                    payloads.size());
            return Map.of();
        }
        return payloads.isEmpty() ? Map.of() : payloads.get(0);
    }

    private static void publishResumeInputs(ServeRequest request, Map<String, Object> resumeInputs) {
        Map<String, Object> metadata = new LinkedHashMap<>(request.getMetadata());
        Map<String, Object> merged = new LinkedHashMap<>();
        if (metadata.get(RESUME_INPUTS_KEY) instanceof Map<?, ?> existing) {
            existing.forEach((key, value) -> merged.put(String.valueOf(key), value));
        }
        merged.putAll(resumeInputs);
        metadata.put(RESUME_INPUTS_KEY, merged);
        request.setMetadata(metadata);
        LOGGER.info("Guardrail confirmation handed to the permission rail: toolCallIds={}", resumeInputs.keySet());
    }

    /**
     * 一次受理的结果。
     *
     * @since 0.1.2
     */
    public enum Outcome {
        /** 请求未携带确认，或确认未通过校验、未被受理。 */
        NONE,
        /** 允许或拒绝已交给护栏，本轮照常续跑。 */
        RESUMED,
        /** 取消已交给护栏，本轮结束后 Task 应迁到取消终态。 */
        CANCELLED
    }
}
