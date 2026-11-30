/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SmartResearch 专属 rail 族：
 * <ul>
 *   <li>{@link WfdPinRail}——会话级 URL 归档（researcher 与 writer 共享
 *       同一实例）</li>
 *   <li>{@link ResearchCitationVeto}——引用证据验证门（附录 URL ⊆ 共享归档，
 *       含逃生门）</li>
 *   <li>{@link CitationFormatGuard}——引用标记格式验证（非 [n] 形式的标记拒绝
 *       并纠正，含逃生门）</li>
 *   <li>{@link MalformedToolCallGuard}——畸形工具调用防御（空工具名保护）</li>
 * </ul>
 *
 * @since 2026-09
 */
final class SmartResearchRails {
    /** URL 候选抓取正则——归档 rail / 证据门 / {@link ReportChecker} 三处共用（抓取与归一必须同源）。 */
    static final Pattern URL_PAT = Pattern.compile("https?://\\S+");

    /**
     * URL 尾终止符集。
     */
    static final String URL_TAIL = ")）]】}＞>\"'。．，,、；;";

    private SmartResearchRails() {
    }

    /**
     * 拒绝通道（三个 rail 共用同一形状）：置 {@code _skip_tool} 让框架跳过本次工具执行，
     * 预填 {@code toolResult}（错误 Map）与 {@code toolMsg}（回给模型的纠正消息）。
     *
     * @param ctx 回调上下文
     * @param ti 工具调用输入
     * @param msg 纠正文案
     */
    static void rejectToolCall(final AgentCallbackContext ctx, final ToolCallInputs ti,
            final String msg) {
        Map<String, Object> extra = ctx.getExtra();
        if (extra != null) {
            extra.put("_skip_tool", Boolean.TRUE);
        }
        ti.setToolResult(Map.of("error", msg));
        String callId = (ToolCall.class.cast(ti.getToolCall())) != null
                ? (ToolCall.class.cast(ti.getToolCall())).getId() : null;
        ti.setToolMsg(new com.openjiuwen.core.foundation.llm.schema
                .ToolMessage(msg, callId, ti.getToolName()));
    }

    /**
     * 写门事件行（前缀 {@code [srveto]}，机器可按行计数——运行日志里「门开过几次火」
     * 的唯一口径；不用子串计数）。
     *
     * @param gate 门名（citation / format / malformed）
     * @param outcome rejected / escaped
     * @param rejections 该门累计拒绝次数
     * @param hits 本次命中数（未归档 URL 数 / 非标标记数 / 畸形调用恒 1）
     */
    static void vetoEvent(final String gate, final String outcome,
            final int rejections, final int hits) {
        java.util.logging.Logger.getLogger(SmartResearchRails.class.getName())
                .info("[srveto] {\"gate\":\"" + gate + "\",\"outcome\":\"" + outcome
                        + "\",\"rejections\":" + rejections + ",\"hits\":" + hits + "}");
    }

    /**
     * 工具入参归一为 Map。{@code ToolCallInputs.toolArgs} 声明为 {@code Object}，但 agent-core 唯一的生产构造点
     * （{@code AbilityManager.buildToolCallbackContext}）填的是 {@code ToolCall.getArguments()}——<b>恒为 JSON
     * 字符串</b>；Map 形态只出现在单测直接构造的 {@code ToolCallInputs} 里。两道写门与所有按 path/content
     * 取值的地方都经这里：此前格式门只认 {@code instanceof Map}、从不解析字符串，在<b>全部</b>真实工具调用上
     * 路径比较恒假而静默直通（不是「JSON 字符串入参下」才失效的部分场景）。
     *
     * @param args 原始 toolArgs
     * @return Map 视图；解析失败与非 Map/非 String 形态返回<b>空 Map</b>（G.MET.05/06 合规：不以 null
     *         表缺失）；唯一返回 null 的路径是入参恰为 JSON {@code null} 字面量（Jackson 语义）——
     *         调用方（argsPath/argsContent）以 {@code m == null || m.get(...) == null} 判空兜底，
     *         两种形态都归一到空串 → fail-open
     */
    static Map<?, ?> argsMap(final Object args) {
        if (args instanceof Map<?, ?> m) {
            return m;
        }
        if (args instanceof String raw) {
            try {
                return new com.fasterxml.jackson.databind.ObjectMapper().readValue(raw, Map.class);
            } catch (java.io.IOException e) {
                return java.util.Collections.emptyMap(); // G.MET.05/06 合规：空 Map 代替 null
            }
        }
        return java.util.Collections.emptyMap();
    }

    /**
     * 入参里的目标路径（无则空串）。
     *
     * @param args 原始 toolArgs
     * @return path 值或 ""
     */
    static String argsPath(final Object args) {
        Map<?, ?> m = argsMap(args);
        return m == null || m.get("path") == null ? "" : String.valueOf(m.get("path"));
    }

    /**
     * 入参里的写入内容。两道写门都先经 {@link #argsPath} 与报告路径比对才会走到这里，
     * 解析不出 Map 的入参在那一步已直通（空串 ≠ 报告路径）——所以这里不再为不可达的形状退回整段入参，
     * 解析失败或 content 键缺失都返回空串（与 {@link #argsPath} 对 null 的处理同构：
     * 缺键不得物化为四字符面值 {@code "null"} 参与门评估）。
     *
     * @param args 原始 toolArgs
     * @return content 文本；无法解析为 Map 或键缺失时空串
     */
    static String argsContent(final Object args) {
        Map<?, ?> m = argsMap(args);
        return m == null || m.get("content") == null ? "" : String.valueOf(m.get("content"));
    }

    /**
     * 写门路径比对用的最小路径归一：先折叠重复 {@code /}、再剥前导 {@code ./}、
     * 再折叠中段 {@code /./} 段。模型写入 {@code ./out/rpt1.md}、{@code out//rpt1.md}、
     * {@code .//out/rpt1.md}、{@code out/./rpt1.md} 与 {@code out/rpt1.md} 指向同一文件，
     * 而两道写门的字面比对会放行（fail-open）。
     *
     * <p><b>顺序不变量</b>：必须先折叠 {@code //} 再剥前导 {@code ./}——
     * {@code .//out/x} 若先剥会剩 {@code /out/x}（绝对形态）永不匹配。{@code ..}
     * 段<b>不做</b>词法消解（{@code out/../out/x} 仍 fail-open 残余）：消解有逃逸语义
     * （{@code ../} 逃出 work 根的形态交给文件工具的 rooted 解析拒绝），且工具端
     * {@code resolve+normalize} 后果有界——ReportChecker 按落盘文件评分，漏判只少
     * 运行时纠正、不损离线口径。<b>绝对路径形态</b>（{@code /abs/work/out/rpt1.md}
     * 指向同一文件）同样是已知 fail-open 残余：门的比对是纯函数不触文件系统，折绝对
     * 形态需要 work 根入参（门目前只有报告相对路径）；实际暴露面有限——list_dir 输出
     * 已 relativize（模型无正常渠道得知 work 绝对路径），且文件工具的 rooted 解析仍
     * 会把越界绝对路径拒绝在落盘层。尾随 {@code /} 与 {@code /.} 段已折叠（写工具端 normalize 会归一到同一物理文件）。不做符号链接 / CWD 解析（不触文件系统，保持纯函数）。
     *
     * @param p 原始路径串（可为 null）
     * @return 归一后路径；null / 空串 / 单个 {@code .} 返回空串
     */
    static String normalizePathForCompare(final String p) {
        if (p == null || p.isEmpty()) {
            return "";
        }
        String r = p;
        while (r.contains("//")) {
            r = r.replace("//", "/");
        }
        while (r.startsWith("./")) {
            r = r.substring(2);
        }
        while (r.contains("/./")) {
            r = r.replace("/./", "/");
        }
        // 尾随分隔符与尾随 "." 段：写工具端 resolve+normalize 会把它们归一到同一物理
        // 文件（out/rpt1.md/ 与 out/rpt1.md/. 都落在 out/rpt1.md），字面比对则直通
        while (r.endsWith("/") || r.endsWith("/.")) {
            r = r.endsWith("/") ? r.substring(0, r.length() - 1) : r.substring(0, r.length() - 2);
        }
        return ".".equals(r) ? "" : r;
    }

    /**
     * 附录节标题判据（门与 {@link ReportChecker} 共用<b>同一份</b>实现）：
     * 标题文本（去 {@code #} 前缀与空白后）以「附录」<b>开头</b>。
     * 曾经的判据是「标题含『附录』子串」——正文标题如 {@code ## 各厂商附录对比}
     * 也含该词，会把其后正文整段当附录扫描：正文 URL 通常未归档 → 门误拒、
     * 无谓消耗逃生配额（ReportChecker 同步把这类行误计入附录评分面）。
     * 收紧后实测两轮矩阵的标准附录标题（{@code ## 附录} …）不受影响；
     * 判据变更的评分分界批次按 架构文档诚实边界清单 惯例记 实验证据记录。
     *
     * @param headingLine 原始标题行（可含 {@code #} 前缀）
     * @return 是否附录节标题
     */
    static boolean isAppendixHeading(final String headingLine) {
        return headingLine.replaceFirst("^#+\\s*", "").trim().startsWith("附录");
    }

    /**
     * URL 归一（右侧剥尾 + 容错解码）。归档 rail、证据门与 {@link ReportChecker} 共用<b>同一份</b>实现。
     *
     * <p>规则：① 只从 URL <b>末尾</b>向左剥除终止符（{@link #URL_TAIL}——模型在 URL 后紧贴的
     * 句读 / 括号 / 引号）。URL 中段的 {@code '} {@code ,} {@code )} 是合法路径字符，不得触碰——
     * 从左扫到第一个终止符就切的做法会把 {@code Alzheimer's_disease} 腰斩成 {@code Alzheimer}，
     * 撇号前缀相同的不同条目在归档里碰撞，门会把从未检索过的引用当已归档放行。
     * ② 末尾的 {@code )} 只在括号不平衡时剥（{@code (https://x/y)} 抓成 {@code https://x/y)} 要剥；
     * 条目 {@code Foo_(bar)} 自带的 {@code )} 要留）。③ 解码最多两轮（双重编码），对不完整的
     * {@code %} 转义返回当前值而不抛——{@code URLDecoder} 抛的是 {@code IllegalArgumentException}，
     * 未检异常从 beforeToolCall 穿出会经 agent-core 的 rail 执行器原样重抛、炸掉整次工具派发。
     *
     * @param raw 原始字符串
     * @return 归一后的 URL
     */
    static String normalizeUrl(final String raw) {
        String url = raw;
        for (int i = 0; i < 2; i++) {
            String cut = stripTail(url);
            String decoded;
            try {
                decoded = java.net.URLDecoder.decode(cut, "UTF-8");
            } catch (java.io.IOException | IllegalArgumentException e) {
                return cut;
            }
            if (decoded.equals(cut)) {
                return cut;
            }
            url = decoded;
        }
        return stripTail(url);
    }

    private static String stripTail(final String s) {
        String cut = s;
        while (!cut.isEmpty()) {
            char last = cut.charAt(cut.length() - 1);
            if (URL_TAIL.indexOf(last) < 0) {
                break;
            }
            if (last == ')' && count(cut, '(') >= count(cut, ')')) {
                break;
            }
            cut = cut.substring(0, cut.length() - 1);
        }
        return cut;
    }

    private static int count(final String s, final char c) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == c) {
                n++;
            }
        }
        return n;
    }

    /**
     * URL 归档：会话级真检索来源集合的真源，供后续引用合法性判定。
     *
     * <p><b>契约（结构化优先）</b>：检索工具的结果 Map 若携带
     * {@code WikipediaSearchTool.SOURCES_KEY}（{@code List<String>} 规范 URL），只归档它——
     * 这是工具对「我返回了哪些来源」的显式声明。结果里没有该键时才回退为从结果文本抓
     * {@code https?://} 串（过渡期兼容尚未履约的上游检索工具），并把回退记成
     * {@code [srpin] mode=scrape} 事件——回退是可观测的，不是静默的。
     */
    static final class WfdPinRail extends AgentRail {
        private final Set<String> urls = java.util.Collections
                .synchronizedSet(new HashSet<>());

        @Override
        public void afterToolCall(final AgentCallbackContext ctx) {
            if (!(ctx.getInputs() instanceof ToolCallInputs ti)
                    || !SmartResearchBridge.SEARCH_TOOL_ID.equals(ti.getToolName())) {
                return;
            }
            Object result = ti.getToolResult();
            Object declared = result instanceof Map<?, ?> m
                    ? m.get(com.openjiuwen.agents.smartresearch.tools.WikipediaSearchTool.SOURCES_KEY) : null;
            if (declared instanceof java.util.Collection<?> sources) {
                for (Object s : sources) {
                    if (s != null) {
                        urls.add(normalizeUrl(String.valueOf(s)));
                    }
                }
                pinEvent("structured", sources.size());
                return;
            }
            Matcher m = URL_PAT.matcher(String.valueOf(result));
            int n = 0;
            while (m.find()) {
                urls.add(normalizeUrl(m.group()));
                n++;
            }
            pinEvent("scrape", n);
        }

        Set<String> urls() {
            return urls;
        }
    }

    /**
     * 归档事件行（前缀 {@code [srpin]}）：本次检索结果按哪种通道归档了几个 URL。
     * {@code scrape} 出现即说明有检索工具未履行 sources 契约。
     *
     * @param mode structured / scrape
     * @param count 本次归档 URL 数
     */
    static void pinEvent(final String mode, final int count) {
        java.util.logging.Logger.getLogger(SmartResearchRails.class.getName())
                .info("[srpin] {\"mode\":\"" + mode + "\",\"urls\":" + count + "}");
    }

    /**
     * 引用证据验证门（写入报告时）：附录中的 URL ⊆ 会话级 URL 归档——防止
     * 幻觉引用。逃生门（2 次拒后放行+escaped 标记）防永不交卷。
     */
    static final class ResearchCitationVeto extends AgentRail {
        private static final int MAX_REJECTIONS = 2;

        private final WfdPinRail pin;
        private final String reportPath;
        private int rejections;
        private boolean escaped;

        ResearchCitationVeto(final WfdPinRail pin, final String reportPath) {
            this.pin = pin;
            this.reportPath = reportPath;
        }

        @Override
        public void beforeToolCall(final AgentCallbackContext ctx) {
            if (!(ctx.getInputs() instanceof ToolCallInputs ti)
                    || !SmartResearchBridge.WRITE_TOOL_ID.equals(ti.getToolName())
                    || !reportPath.equals(normalizePathForCompare(argsPath(ti.getToolArgs())))) {
                return;
            }
            Set<String> unarchived = unarchivedUrls(argsContent(ti.getToolArgs()));
            if (unarchived.isEmpty()) {
                return;
            }
            rejections++;
            if (rejections > MAX_REJECTIONS) {
                escaped = true;
                vetoEvent("citation", "escaped", rejections, unarchived.size());
                return;
            }
            vetoEvent("citation", "rejected", rejections, unarchived.size());
            reject(ctx, ti, unarchived.size());
        }

        private Set<String> unarchivedUrls(final String content) {
            Set<String> bad = new HashSet<>();
            boolean inAppendix = false;
            for (String ln : content.split("\\n")) {
                // 只有 #/## 级标题切换「是否在附录」；### 子标题不切换——模型常用
                // 「## 附录 / ### 参考文献」组织附录，若 ### 也切换，子标题之后的
                // 引用行会整段逃出证据门（与 ReportChecker.splitSections 同口径）。
                if (ln.startsWith("#") && !ln.startsWith("###")) {
                    inAppendix = isAppendixHeading(ln);
                } else if (inAppendix && !ln.startsWith("#")) {
                    collectUnarchived(ln, bad);
                } else {
                    java.util.logging.Logger.getLogger(SmartResearchRails.class.getName())
                            .fine("[unarchivedUrls] 行不在附录扫描面：" + ln);
                }
            }
            return bad;
        }

        private void collectUnarchived(final String ln, final Set<String> bad) {
            Matcher m = URL_PAT.matcher(ln);
            while (m.find()) {
                String url = normalizeUrl(m.group());
                if (!pin.urls().contains(url)) {
                    bad.add(url);
                }
            }
        }

        private static void reject(final AgentCallbackContext ctx,
                final ToolCallInputs ti, final int count) {
            rejectToolCall(ctx, ti, "write rejected: the appendix contains " + count
                    + " URL(s) not from this session's web_search results. "
                    + "Cite retrieved sources only — fix and resubmit.");
        }

        int rejections() {
            return rejections;
        }

        boolean escaped() {
            return escaped;
        }
    }

    /**
     * 畸形工具调用防御：空工具名保护——框架在解析某些模型的输出时如果
     * 得到空工具名会抛异常。本门在前置阶段拦截并纠正，防异常穿透。
     *
     * <p>与两道写门的<b>有意不对称</b>：不设 {@code MAX_REJECTIONS} / {@code escaped} 逃生门——空工具名不是
     * 模型的合法策略选择，没有「拒太多次就放行」的理由；计数字段叫 {@code deflections} 而非 {@code rejections}，
     * 因为它记的是被弹回纠正的次数、没有配额语义。事件行里它仍填 {@code rejections} 槽位（累计），
     * {@code hits} 恒 1（哨兵，不是命中数）。
     */
    static final class MalformedToolCallGuard extends AgentRail {
        private int deflections;

        @Override
        public void beforeToolCall(final AgentCallbackContext ctx) {
            if (!(ctx.getInputs() instanceof ToolCallInputs ti)) {
                return;
            }
            String name = ti.getToolName();
            if (name != null && !name.isBlank()) {
                return;
            }
            deflections++;
            vetoEvent("malformed", "rejected", deflections, 1);
            rejectToolCall(ctx, ti, deflectMessage());
        }

        /**
         * 纠正文案（纯函数，供单测锁定）。
         *
         * @return 回给模型的错误信息
         */
        static String deflectMessage() {
            return "malformed tool call: the tool name is empty (the name "
                    + "was probably placed as a key inside the arguments). "
                    + "Re-issue the call with the tool name in its dedicated "
                    + "field and the parameters as plain arguments, e.g. "
                    + SmartResearchBridge.WRITE_TOOL_ID
                    + " with {\"path\": ..., \"content\": ...}.";
        }

        /**
         * 拦截计数（mutation-lock 靶）。
         *
         * @return 结果值
         */
        int deflections() {
            return deflections;
        }
    }

    /**
     * 引用标记格式验证门（writer 写入时）：非 [n] 阿拉伯数字标记的引用
     * 无法映射到附录条目，会破坏引用的可追溯性。拒绝+纠正，含逃生门。
     * <p>执法范围：仅检查标记语义形态（全角括号数字、中文数字），不检查
     * 排版格式（有序列表等）。附录缺失由其他检查负责。
     */
    static final class CitationFormatGuard extends AgentRail {
        /**
         * 非标标记：全角括号含数字（阿拉伯或中文）。
         */
        static final Pattern BAD_MARKER = Pattern.compile(
                "【[0-9一二三四五六七八九十百千万廿卅两]+】"
                + "|\\[[一二三四五六七八九十百千万廿卅两]+]");

        private static final int MAX_REJECTIONS = 2;

        private final String reportPath;
        private int rejections;
        private boolean escaped;

        CitationFormatGuard(final String reportPath) {
            this.reportPath = reportPath;
        }

        @Override
        public void beforeToolCall(final AgentCallbackContext ctx) {
            // 先发 rail 已拒时让路，避免重复拒绝或覆盖前一个 rail 的消息
            Map<String, Object> prior = ctx.getExtra();
            if (prior != null
                    && Boolean.TRUE.equals(prior.get("_skip_tool"))) {
                return;
            }
            if (!(ctx.getInputs() instanceof ToolCallInputs ti)
                    || !SmartResearchBridge.WRITE_TOOL_ID.equals(ti.getToolName())) {
                return;
            }
            if (!reportPath.equals(normalizePathForCompare(argsPath(ti.getToolArgs())))) {
                return;
            }
            String content = argsContent(ti.getToolArgs());
            int bad = countBadMarkers(content);
            if (bad == 0) {
                return;
            }
            rejections++;
            if (rejections > MAX_REJECTIONS) {
                escaped = true;
                vetoEvent("format", "escaped", rejections, bad);
                return;
            }
            vetoEvent("format", "rejected", rejections, bad);
            rejectToolCall(ctx, ti, rejectMessage(bad));
        }

        /**
         * 数非标标记（纯函数，供单测与 mutation-lock）。
         *
         * @param content 内容文本
         * @return 结果值
         */
        static int countBadMarkers(final String content) {
            Matcher m = BAD_MARKER.matcher(content);
            int n = 0;
            while (m.find()) {
                n++;
            }
            return n;
        }

        /**
         * 纠正文案（纯函数，供单测锁定）。
         *
         * @param count 数量
         * @return 结果值
         */
        static String rejectMessage(final int count) {
            return "write rejected: " + count + " citation marker(s) use a "
                    + "non-standard form (full-width brackets or Chinese "
                    + "numerals, e.g. 【17】/[十七]). Citation markers MUST "
                    + "be [n] with Arabic numerals so they map to appendix "
                    + "entries. Rewrite every marker as [n] and resubmit.";
        }

        int rejections() {
            return rejections;
        }

        boolean escaped() {
            return escaped;
        }
    }
}