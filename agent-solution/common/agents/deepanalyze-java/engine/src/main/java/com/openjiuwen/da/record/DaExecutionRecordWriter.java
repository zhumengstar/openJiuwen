/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.record;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.da.ownstore.DaWorkflowLogRepo;
import com.openjiuwen.da.ownstore.DaWorkflowLogRow;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 执行记录写者（FEAT-069 设计变更 v3 落地）——单队列 FIFO＋按类淘汰＋
 * 免丢弃类内限量＋原位重试＋SQLState 三分类分诊。一个线程、一条队列、
 * 一条时间线：writer 是记录面唯一串行化点，事件流与损失证据共享同一
 * 时间顺序（事故取证无需 mentally 合并多队列）。
 *
 * <p>队列结构（L2 §3.2，同构仓内 DaTaskEventBuffer 双类分级先例）：
 * 单队列 FIFO 保证 started→logs→finished 顺序（无跨队列乱序与 FK 时序
 * 问题）；溢出淘汰只作用于可丢弃项，<b>三级</b>偏好——第一级 delta 类
 * （llm_reasoning/llm_output/llm_usage，可再生的解释性细节）先逐，第二级
 * 遥测 op 与非清单类型居中，第三级受护五类（answer/tool_call/tool_result/
 * interaction/drop_marker——叙事骨架，最后逐而非永不逐；全受护时逐最旧
 * ＝TS 原版 buffer shift 同构）。免丢弃项（终态/会话记忆/报告——结构性
 * 永不淘汰，与受护五类的「最后逐」是两个概念）按类内上界
 * （protected-queue-capacity，须小于总容量——构造期校验）准入，击穿记
 * ERROR＋放弃＋计数，不回压执行线程。</p>
 *
 * <p>批次失败三分类分诊（L2 §3.2）：永久类（22xxx/23xxx/42xxx 含 42501
 * GRANT 拒绝）隔离该行＋ERROR＋计数＋继续
 * 排空；未分类（SQLState 为 null）有界重试（30 次、≈30 秒预算，实现
 * 常量不入配置面）超出按永久；其余一切按瞬态（非永久即瞬态宽集合）
 * <b>原位</b>退避重试——失败批次不回队尾，写序结构性成立，无重排队
 * 机器；瞬态不设次数上界，以队头阻塞为声明代价（持续故障下吞吐本为
 * 零，短暂抖动挡数秒；期间可丢弃类溢出照常分级丢弃＋drop_marker）。
 * 关停期（running=false）重试循环放弃当次并计丢失——不残留僵尸线程
 * 事后写成功造成双计。</p>
 *
 * <p>自记账原则：produced＝written＋dropped_counted 任意时刻可对账——
 * 丢弃按租户×类×workflow×原因记账（入队丢弃与写失败丢失分列），恢复后
 * 首次成功写按 workflow 补 drop_marker 行（turn＝该 workflow 既有最大
 * turn+1，content 含窗口与分类计数），marker 落库即销账。<b>记账系统的
 * 自引用断路</b>：marker 自身被隔离（FK 撞击等永久失败）只记 ERROR 不
 * 再开窗——否则隔离损失再生 marker、marker 再隔离，恢复后热循环不终止；
 * system 桶（报告等无 workflow 维的损失）不发 marker（其计数在 ERROR
 * 日志可见，marker 是 workflow_logs 读面的 per-workflow 证据）。持续饱和
 * 下 marker 入队可再逐最旧 delta 并级联补记——排空后自限的诚实级联。
 * 已知误报噪声（L2 §7.3 登记）：免丢弃上界击穿且 started 被拒时，该
 * workflow 后续 logs 撞 FK 进 23xxx 隔离（语义正确的丢失、分类上的已知
 * 误报）——不为该边角新增孤儿标记机器。</p>
 *
 * <p>连续 3 次失败尝试置 degraded 旗（可丢弃类快速丢弃省重试 CPU）；JVM
 * 关停经 {@link #shutdown(long)} 带 deadline 优雅排空（未排空量入计数，
 * 在途项由 writer 线程自身的放弃路径计——关停侧不重复计）；writer 死亡
 * 经存活监视自动重建（在途未决项计崩溃丢失，已写前缀经游标剔除）。</p>
 *
 * <p>执行线程契约：本类全部入队方法不阻塞（锁内 O(1) 追加或三级头扫
 * 淘汰——淘汰仅在饱和时发生）、不做 DB I/O——「记录面不得打挂执行面」
 * 的无条件承载。</p>
 *
 * @since 0.1.4
 */
public class DaExecutionRecordWriter {
    /**
     * 事故门开启的 WARN 模板前缀。
     */
    static final String DROP_WARN = "record queue full -- droppable events being dropped "
            + "(preference-evict), tenant*class*workflow counts via counters";

    /**
     * drop_marker 事件类型；载荷映射由设计文档登记，展示面知悉在联调前确认。
     */
    static final String DROP_MARKER_EVENT = "drop_marker";

    private static final Logger LOGGER = LoggerFactory.getLogger(DaExecutionRecordWriter.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final int DEGRADED_THRESHOLD = 3;

    private static final long RETRY_BACKOFF_MS = 1000L;

    /**
     * 未分类失败的有界重试上限（L2 §3.2 三分类——实现常量不入配置面）。
     */
    private static final int UNCLASSIFIED_RETRY_LIMIT = 30;

    /**
     * 淘汰第一级：delta 类事件（可再生的解释性细节，先逐）。
     */
    private static final Set<String> DELTA_EVENT_TYPES =
            Set.of("llm_reasoning", "llm_output", "llm_usage");

    /**
     * 淘汰第三级：受护事件（叙事骨架——L2 §3.2 枚举，最后逐）。
     */
    private static final Set<String> PROTECTED_EVENT_TYPES =
            Set.of("answer", "tool_call", "tool_result", "interaction", "drop_marker");

    private final DaWorkflowLogRepo logRepo;

    private final DaRecordCounters counters;

    private final int queueCapacity;

    private final int protectedCapacity;

    private final int flushBatchSize;

    private final long flushIntervalMs;

    private final List<DaRecordItem> queue = new ArrayList<>();

    private int protectedCount;

    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);

    private final AtomicBoolean degraded = new AtomicBoolean(false);

    private final List<DaRecordItem> inFlight = new ArrayList<>();

    private final LinkedHashMap<String, DaRecordCounters.DropWindow> emissionBacklog =
            new LinkedHashMap<>();

    private boolean emissionRequested;

    private final ThreadPoolExecutor writerPool;

    private volatile boolean running = true;

    /**
     * 构造写者并启动后台线程。
     *
     * @param logRepo 事件行仓储
     * @param counters 降级计量
     * @param limits 容量与节拍参数（类内上界须小于总容量——溢出腾位与
     *               淘汰偏好的结构保证，误配 fail-fast）
     */
    public DaExecutionRecordWriter(final DaWorkflowLogRepo logRepo, final DaRecordCounters counters,
            final Limits limits) {
        this.logRepo = logRepo;
        this.counters = counters;
        this.queueCapacity = Math.max(1, limits.queueCapacity());
        this.protectedCapacity = Math.max(1, limits.protectedCapacity());
        if (this.protectedCapacity >= this.queueCapacity) {
            throw new IllegalStateException("protected-queue-capacity (" + this.protectedCapacity
                    + ") must be smaller than queue-capacity (" + this.queueCapacity + ")"
                    + " -- droppable eviction headroom guarantee");
        }
        this.flushBatchSize = Math.max(1, limits.flushBatchSize());
        this.flushIntervalMs = Math.max(50, limits.flushIntervalMs());
        this.writerPool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        this.writerPool.execute(this::writerLoop);
    }

    /**
     * 写者容量与节拍参数（构造器收拢——参数不超过 5）。
     *
     * @param queueCapacity 队列总容量（可丢弃淘汰的触发面）
     * @param protectedCapacity 免丢弃类内上界（须小于总容量）
     * @param flushBatchSize 批量 flush 条数阈值
     * @param flushIntervalMs 批量 flush 节拍（毫秒）
     */
    public record Limits(int queueCapacity, int protectedCapacity,
            int flushBatchSize, long flushIntervalMs) {
    }

    /**
     * 免丢弃操作（幂等——重试安全；started 行 id 在入队前固化）。
     */
    @FunctionalInterface
    public interface NonDroppableOp {
        /**
         * 执行写操作。
         *
         * @throws SQLException 数据库失败（分诊依据）
         */
        void execute() throws SQLException;
    }

    /**
     * 队列项（单一时间线的成员——日志行与操作混排，FIFO 顺序即写序）。
     */
    private sealed interface DaRecordItem permits LogItem, OpItem {
    }

    /**
     * 可丢弃日志行（workflow_logs 事件行；淘汰偏好经 eventType 判 delta）。
     */
    private record LogItem(DaWorkflowLogRow row, String tenantId) implements DaRecordItem {
    }

    /**
     * 写操作项（免丢弃终态/记忆/报告，或可丢弃的 skill_usage 遥测）。
     */
    private record OpItem(NonDroppableOp op, String tenantId, String workflowId,
            boolean droppable) implements DaRecordItem {
    }

    /**
     * 可丢弃日志行入队（执行线程调用；锁内 O(1) 或饱和时三级头扫淘汰）。
     * degraded 期直接丢弃＋计数（快速丢弃省重试 CPU）。
     *
     * @param row 事件行
     * @param tenantId 租户（记账维度）
     */
    public void enqueueLog(final DaWorkflowLogRow row, final String tenantId) {
        if (rejectIfShutdown(row.workflowId(), tenantId, DaRecordCounters.CLASS_DROPPABLE)) {
            return;
        }
        if (degraded.get()) {
            dropFast(row.workflowId(), tenantId);
            return;
        }
        synchronized (queue) {
            if (!running) {
                // 跨停摆窗口：外层检查后被 shutdown drain——锁内复查防无痕丢
                rejectIfShutdown(row.workflowId(), tenantId, DaRecordCounters.CLASS_DROPPABLE);
                return;
            }
            if (queue.size() >= queueCapacity) {
                // 不变量（构造期校验承载）：满队列必有可淘汰项；false 兜底丢新项
                if (!evictOneDroppable()) {
                    dropFast(row.workflowId(), tenantId);
                    return;
                }
                warnIncidentOnce(tenantId);
            }
            queue.add(new LogItem(row, tenantId));
            queue.notifyAll();
        }
    }

    /**
     * 可丢弃操作入队（skill_usage 遥测——L2 v2 第 6 点：遥测计数允许丢失，
     * 归可丢弃类，不占免丢弃类内容量）。
     *
     * @param op 幂等写操作
     * @param tenantId 租户（记账维度）
     * @param workflowId 观察时刻所属 workflow（记账维度）
     */
    public void enqueueDroppableOp(final NonDroppableOp op, final String tenantId,
            final String workflowId) {
        if (rejectIfShutdown(workflowId, tenantId, DaRecordCounters.CLASS_DROPPABLE)) {
            return;
        }
        if (degraded.get()) {
            dropFast(workflowId, tenantId);
            return;
        }
        synchronized (queue) {
            if (!running) {
                rejectIfShutdown(workflowId, tenantId, DaRecordCounters.CLASS_DROPPABLE);
                return;
            }
            if (queue.size() >= queueCapacity) {
                // 不变量（构造期校验承载）：满队列必有可淘汰项；false 兜底丢新项
                if (!evictOneDroppable()) {
                    dropFast(workflowId, tenantId);
                    return;
                }
                warnIncidentOnce(tenantId);
            }
            queue.add(new OpItem(op, tenantId, workflowId, true));
            queue.notifyAll();
        }
    }

    /**
     * 免丢弃操作入队（终态/会话记忆/报告；类内上界准入——击穿记 ERROR＋
     * 放弃＋计数，不回压执行线程；终态兜底面见 L2 §3.2：僵尸收口/下次
     * 压缩/推送本体已成功）。
     *
     * @param op 幂等写操作
     * @param tenantId 租户（记账维度）
     * @param workflowId 所属 workflow（可空——报告面落 system 桶）
     */
    public void enqueueNonDroppable(final NonDroppableOp op, final String tenantId,
            final String workflowId) {
        if (rejectIfShutdown(workflowId, tenantId, DaRecordCounters.CLASS_NON_DROPPABLE)) {
            return;
        }
        synchronized (queue) {
            if (!running) {
                rejectIfShutdown(workflowId, tenantId, DaRecordCounters.CLASS_NON_DROPPABLE);
                return;
            }
            if (protectedCount >= protectedCapacity) {
                LOGGER.error("protected record class cap exceeded ({}): tenant={} workflow={} "
                        + "-- op abandoned + counted", protectedCapacity, tenantId, workflowId);
                counters.recordDrop(tenantId, DaRecordCounters.CLASS_NON_DROPPABLE,
                        workflowId, DaRecordCounters.REASON_REJECTED);
                return;
            }
            if (queue.size() >= queueCapacity) {
                // 免丢弃不淘汰：总容量满则逐出一个可丢弃项腾位（不变量下必有；
                // 被逐项与另两个入队门同样出事故 WARN——同一「队列满」事故的
                // 观测面不因触发门不同而不同）。免丢弃的拒绝面只有类内上界
                if (evictOneDroppable()) {
                    warnIncidentOnce(tenantId);
                } else {
                    LOGGER.warn("queue full without droppable item to evict "
                            + "(invariant protected<queue broken?) -- protected op still enqueued");
                }
            }
            protectedCount++;
            queue.add(new OpItem(op, tenantId, workflowId, false));
            queue.notifyAll();
        }
    }

    /**
     * 优雅关停（带 deadline 排空单队列；超时则放弃剩余并按项计丢失）。
     * 在途未决项不由本方法计——writer 线程的重试循环感知 running 后
     * 自行放弃并计一次（双计防护）；队列残留由本方法计。deadline 超时
     * 经 shutdownNow 催排（中断卡在退避/DB 调用上的写者——中断语义就此
     * 定义：等待/退避路径收到中断即收口退出，在途按 running 放弃路径计）。
     *
     * @param deadlineMs 排空时限（毫秒）
     */
    public void shutdown(final long deadlineMs) {
        running = false;
        synchronized (queue) {
            queue.notifyAll();
        }
        writerPool.shutdown();
        try {
            if (!writerPool.awaitTermination(deadlineMs, TimeUnit.MILLISECONDS)) {
                // 催排：中断卡在退避/DB 调用上的写者——重试循环按 running 放弃计损
                writerPool.shutdownNow();
            }
        } catch (InterruptedException ex) {
            writerPool.shutdownNow();
        }
        List<DaRecordItem> leftover;
        synchronized (queue) {
            leftover = new ArrayList<>(queue);
            queue.clear();
            protectedCount = 0;
        }
        if (!leftover.isEmpty()) {
            LOGGER.warn("record writer shutdown drain timeout: leftover={}", leftover.size());
        }
        countAsLoss(leftover);
        counters.closeDropIncident();
    }

    /**
     * 迟到入队收口：writer 已退出（shutdown 完成后生产者仍调用）——计数
     * ＋WARN 并短路（返回 true＝调用方放弃入队；单次计数由本方法独占——
     * 外层与锁内复查口均命中即 return，无双计）。
     *
     * @param workflowId 所属 workflow
     * @param tenantId 租户
     * @param eventClass 事件类
     * @return true＝已 shutdown 短路（调用方放弃入队）；false＝正常运行
     */
    private boolean rejectIfShutdown(final String workflowId, final String tenantId,
            final String eventClass) {
        if (running) {
            return false;
        }
        LOGGER.warn("record enqueue after shutdown (writer exited): workflow={} tenant={}",
                workflowId, tenantId);
        counters.recordDrop(tenantId, eventClass, workflowId, DaRecordCounters.REASON_WRITE_LOSS);
        return true;
    }

    private void dropFast(final String workflowId, final String tenantId) {
        counters.recordDrop(tenantId, DaRecordCounters.CLASS_DROPPABLE,
                workflowId, DaRecordCounters.REASON_ENQUEUE_DROP);
        warnIncidentOnce(tenantId);
    }

    private void warnIncidentOnce(final String tenantId) {
        if (counters.tryOpenDropIncident()) {
            LOGGER.warn("{}: first dropped tenant={}", DROP_WARN, tenantId);
        }
    }

    /**
     * 溢出淘汰（队列锁内调用——三级偏好）：第一级最旧 delta、第二级遥测
     * op 与非清单类型、第三级受护五类；免丢弃项三级均不触碰。
     *
     * @return true＝已淘汰一项腾出容量
     */
    private boolean evictOneDroppable() {
        // 三级偏好（L2 §3.2/issue 454 M-1）：delta 先逐 → 遥测 op/非清单类型
        // 居中 → 受护五类最后（方向不可倒——叙事骨架先于遥测被逐即反向）
        int index = scanDroppable(1);
        if (index < 0) {
            index = scanDroppable(2);
        }
        if (index < 0) {
            index = scanDroppable(3);
        }
        if (index < 0) {
            return false;
        }
        if (queue.get(index) instanceof LogItem log) {
            counters.recordDrop(log.tenantId(), DaRecordCounters.CLASS_DROPPABLE,
                    log.row().workflowId(), DaRecordCounters.REASON_ENQUEUE_DROP);
        } else if (queue.get(index) instanceof OpItem op) {
            counters.recordDrop(op.tenantId(), DaRecordCounters.CLASS_DROPPABLE,
                    op.workflowId(), DaRecordCounters.REASON_ENQUEUE_DROP);
        } else {
            // 两型已穷尽——不可达兜底（与 countAsLoss 同款防御）
            LOGGER.debug("evict skips unknown record item type");
        }
        queue.remove(index);
        return true;
    }

    /**
     * 按级扫描首个可淘汰项（三级偏好承载）。
     *
     * @param level 1＝delta 类／2＝遥测 op 与非清单类型／3＝受护事件类
     * @return 命中下标（本级无目标 -1）
     */
    private int scanDroppable(final int level) {
        for (int index = 0; index < queue.size(); index++) {
            if (queue.get(index) instanceof LogItem log) {
                String type = log.row().eventType();
                boolean level1 = DELTA_EVENT_TYPES.contains(type);
                boolean level3 = PROTECTED_EVENT_TYPES.contains(type);
                // 非清单类型（level1/level3 均非）归第二级
                if (level == 1 && level1) {
                    return index;
                }
                if (level == 2 && !level1 && !level3) {
                    return index;
                }
                if (level == 3 && level3) {
                    return index;
                }
            } else if (queue.get(index) instanceof OpItem op && op.droppable() && level == 2) {
                // 遥测 op 归第二级（非受护面——第三级不命中）
                return index;
            } else {
                // 本级不命中（遥测 op 仅第二级、免丢弃项全级不触碰）——继续
                LOGGER.debug("scan item not targeted at level {} index {}", level, index);
            }
        }
        return -1;
    }

    private void writerLoop() {
        // 存活监视＋自动重建：意外 Throwable（OOM/linkage/逃逸异常）不静默
        // 终结写线程——经 FutureTask 桥捕获（run() 当前线程同步执行、异常
        // 封装为 ExecutionException，捕获面具体化），在途未决项计丢失（已写
        // 前缀经游标剔除）后自重启循环
        while (true) {
            FutureTask<Void> round = new FutureTask<>(this::runOnce, null);
            round.run();
            try {
                round.get();
                return;
            } catch (ExecutionException fatal) {
                countAsLoss(inFlight);
                inFlight.clear();
                LOGGER.error("record writer crashed, restarting loop", fatal.getCause());
                try {
                    Thread.sleep(RETRY_BACKOFF_MS);
                } catch (InterruptedException interrupted) {
                    // 关停催排：收口退出（不恢复中断标志）
                    return;
                }
            } catch (InterruptedException interrupted) {
                // get() 在 run() 后即返——此分支不可达，签名完备性承载
                return;
            }
        }
    }

    private void runOnce() {
        while (running || !queue.isEmpty()) {
            List<DaRecordItem> slice = takeSlice();
            if (slice.isEmpty()) {
                continue;
            }
            processSlice(slice);
        }
    }

    /**
     * 取批（队列锁内）：空队等待首项（关停即返）；首项到手后在同一节拍
     * 窗内继续积累至批量阈值（L2 §3.2「≥50 条或 200ms 节拍」的攒批语义
     * ——低速率流不再逐行 INSERT；关停期跳过积累直取速排）。
     *
     * <p>中断语义（已定义）：shutdown 超时经 shutdownNow 催排——等待/
     * 退避路径收到中断即收口退出（不恢复标志），在途按 running 放弃路径
     * 计。空队等待与积累等待两环的 InterruptedException 均走收口分支。</p>
     *
     * @return 切片（空队列超时或关停收口为空列表）
     */
    private List<DaRecordItem> takeSlice() {
        synchronized (queue) {
            long deadline = System.currentTimeMillis() + flushIntervalMs;
            while (queue.isEmpty() && running) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    return List.of();
                }
                try {
                    queue.wait(remaining);
                } catch (InterruptedException ex) {
                    // 关停催排：收口退出（不恢复中断标志——协作式中断由业务态承载）
                    return List.of();
                }
            }
            if (queue.isEmpty()) {
                return List.of();
            }
            while (running && queue.size() < flushBatchSize) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    break;
                }
                try {
                    queue.wait(remaining);
                } catch (InterruptedException ex) {
                    // 关停催排：跳过积累直取（不恢复中断标志）
                    break;
                }
            }
            int count = Math.min(flushBatchSize, queue.size());
            List<DaRecordItem> slice = new ArrayList<>(queue.subList(0, count));
            queue.subList(0, count).clear();
            for (DaRecordItem item : slice) {
                if (item instanceof OpItem op && !op.droppable()) {
                    protectedCount--;
                }
            }
            return slice;
        }
    }

    /**
     * 按序处理切片：连续日志行合并成批、操作逐个执行——FIFO 顺序即写序
     * （started 先于其 logs 的 FK 时序由队列顺序结构性承载）。已决单元由
     * 各解决点（写成功/隔离逐行/放弃）即时出在途面（settle）——崩溃计损
     * 只计未决，记账点与游标推进之间无窗口。marker 补记押后到切片尾统一
     * 触发：emission 只看队列（当前切片已全决），押后判定无在途盲区。
     *
     * @param slice 待处理切片（FIFO 序）
     */
    private void processSlice(final List<DaRecordItem> slice) {
        inFlight.clear();
        inFlight.addAll(slice);
        List<LogItem> batch = new ArrayList<>();
        try {
            for (DaRecordItem item : slice) {
                if (item instanceof LogItem log) {
                    batch.add(log);
                    continue;
                }
                flushBatch(batch);
                batch.clear();
                if (item instanceof OpItem op) {
                    executeOp(op);
                }
            }
            flushBatch(batch);
        } finally {
            if (emissionRequested) {
                emissionRequested = false;
                emitDropMarkersIfPending();
            }
        }
    }

    /**
     * 已决单元出在途面（写成功/隔离/放弃均算已决——损失已在对应路径记账）。
     *
     * @param count 单元内项数
     */
    private void settle(final int count) {
        if (count > 0 && !inFlight.isEmpty()) {
            inFlight.subList(0, Math.min(count, inFlight.size())).clear();
        }
    }

    private void flushBatch(final List<LogItem> batch) {
        if (batch.isEmpty()) {
            return;
        }
        List<DaWorkflowLogRow> rows = batch.stream().map(LogItem::row).toList();
        int attempts = 0;
        while (true) {
            attempts++;
            try {
                logRepo.batchInsert(rows);
                settle(batch.size());
                noteSuccess();
                return;
            } catch (DataAccessException ex) {
                // Spring JDBC 异常面（getCause 为 SQLException——SQLState 三分类依据）
                Optional<String> state = sqlStateOf(ex);
                if (state.isPresent() && isPermanentDataError(state.get())) {
                    quarantinePoisonRows(batch, ex);
                    noteSuccess();
                    return;
                }
                if (state.isEmpty() && attempts >= UNCLASSIFIED_RETRY_LIMIT) {
                    LOGGER.error("droppable batch abandoned after {} unclassified attempts: rows={}",
                            attempts, rows.size());
                    countBatchLoss(batch);
                    settle(batch.size());
                    noteSuccess();
                    return;
                }
                LOGGER.warn("droppable batch {} retry ({}): rows={} -- in-place backoff",
                        state.isEmpty() ? "unclassified" : "transient", ex.getMessage(), rows.size());
                // 连败按失败尝试计（issue 454 M-2 复核：批级计数会让降级门在
                // 持续故障下结构性不可达——单批原位重试钉死 count=1；attempt
                // 计数保持三环一致语义，degraded 触发即省 CPU＋观测）
                noteFailure();
                if (abandonOnShutdown(batch)) {
                    return;
                }
                backoff(state.isEmpty() ? attempts : 0);
            }
        }
    }

    private void executeOp(final OpItem item) {
        int attempts = 0;
        while (true) {
            attempts++;
            try {
                item.op().execute();
                settle(1);
                noteSuccess();
                return;
            } catch (SQLException ex) {
                if (!handleOpFailure(item, Optional.ofNullable(ex.getSQLState()),
                        ex.getMessage(), attempts)) {
                    return;
                }
            } catch (DataAccessException ex) {
                if (!handleOpFailure(item, sqlStateOf(ex), ex.getMessage(), attempts)) {
                    return;
                }
            }
        }
    }

    /**
     * 操作失败分诊（返回 true＝继续原位重试；关停期放弃并计丢失——
     * 不残留僵尸线程事后写成功造成双计）。
     *
     * @param item 操作项
     * @param state SQLState 分类（空为未分类）
     * @param message 失败消息
     * @param attempts 当前尝试序号
     * @return true＝继续原位重试
     */
    private boolean handleOpFailure(final OpItem item, final Optional<String> state,
            final String message, final int attempts) {
        String eventClass = item.droppable() ? DaRecordCounters.CLASS_DROPPABLE
                : DaRecordCounters.CLASS_NON_DROPPABLE;
        if (state.isPresent() && isPermanentDataError(state.get())) {
            abandonOp(item, eventClass, message);
            return false;
        }
        if (state.isEmpty() && attempts >= UNCLASSIFIED_RETRY_LIMIT) {
            abandonOp(item, eventClass, message);
            return false;
        }
        LOGGER.warn("record op {} retry ({}): in-place backoff",
                state.isEmpty() ? "unclassified" : "transient", message);
        noteFailure();
        if (!running) {
            abandonOp(item, eventClass, "shutdown deadline exceeded");
            return false;
        }
        backoff(state.isEmpty() ? attempts : 0);
        return true;
    }

    private void abandonOp(final OpItem item, final String eventClass, final String message) {
        LOGGER.error("record op permanently failed: tenant={} workflow={} -- {}",
                item.tenantId(), item.workflowId(), message);
        counters.recordDrop(item.tenantId(), eventClass,
                item.workflowId(), DaRecordCounters.REASON_WRITE_LOSS);
        settle(1);
        // 不计不复位——连败只统计瞬态重试浪费（issue 454 M-2 复核：按
        // 失败尝试计），永久放弃不中断也不累积计数；跨放弃连败存续属预期
    }

    /**
     * 关停期放弃批次并计丢失（重试循环的 running 感知出口）。
     *
     * @param batch 未决批次
     * @return true＝已放弃（调用方返回）
     */
    private boolean abandonOnShutdown(final List<LogItem> batch) {
        if (running) {
            return false;
        }
        LOGGER.error("droppable batch abandoned at shutdown: rows={}", batch.size());
        countBatchLoss(batch);
        settle(batch.size());
        return true;
    }

    private void quarantinePoisonRows(final List<LogItem> batch, final RuntimeException cause) {
        LOGGER.error("batch failed permanently ({}): quarantining rows one-by-one, batchSize={}",
                cause.getMessage(), batch.size());
        for (LogItem log : batch) {
            writeRowIndividually(log);
            // 行级已决（写成功或隔离/放弃+计损）——即时出在途面，Error 中途
            // 逃逸时已决行不双计
            settle(1);
        }
    }

    /**
     * 单行写（批次永久失败后的逐行定位）：同受三分类分诊——瞬态原位重试、
     * 未分类有界、永久/耗尽才隔离计损（隔离期恰逢瞬态抖动不再把好行误归
     * 毒行）。
     *
     * @param log 单行项
     */
    private void writeRowIndividually(final LogItem log) {
        int attempts = 0;
        while (true) {
            attempts++;
            try {
                logRepo.batchInsert(List.of(log.row()));
                return;
            } catch (DataAccessException ex) {
                Optional<String> state = sqlStateOf(ex);
                if (state.isPresent() && isPermanentDataError(state.get())) {
                    LOGGER.error("poison row quarantined: type={} -- {}",
                            log.row().eventType(), ex.getMessage());
                    countRowLoss(log);
                    return;
                }
                if (state.isEmpty() && attempts >= UNCLASSIFIED_RETRY_LIMIT) {
                    LOGGER.error("row abandoned after {} unclassified attempts: type={}",
                            attempts, log.row().eventType());
                    countRowLoss(log);
                    return;
                }
                LOGGER.warn("row {} retry ({}): in-place backoff",
                        state.isEmpty() ? "unclassified" : "transient", ex.getMessage());
                noteFailure();
                if (!running) {
                    countRowLoss(log);
                    return;
                }
                backoff(state.isEmpty() ? attempts : 0);
            }
        }
    }

    /**
     * 单行计损（记账自引用断路：marker 行不再生窗口——否则隔离损失再生
     * marker、marker 再隔离，恢复后热循环不终止）。
     *
     * @param log 单行项
     */
    private void countRowLoss(final LogItem log) {
        if (!DROP_MARKER_EVENT.equals(log.row().eventType())) {
            counters.recordDrop(log.tenantId(), DaRecordCounters.CLASS_DROPPABLE,
                    log.row().workflowId(), DaRecordCounters.REASON_WRITE_LOSS);
        }
    }

    private void countBatchLoss(final List<LogItem> batch) {
        for (LogItem log : batch) {
            countRowLoss(log);
        }
    }

    private void countAsLoss(final List<DaRecordItem> items) {
        for (DaRecordItem item : items) {
            if (item instanceof LogItem log) {
                countRowLoss(log);
            } else if (item instanceof OpItem op) {
                counters.recordDrop(op.tenantId(), op.droppable()
                        ? DaRecordCounters.CLASS_DROPPABLE : DaRecordCounters.CLASS_NON_DROPPABLE,
                        op.workflowId(), DaRecordCounters.REASON_WRITE_LOSS);
            } else {
                // sealed 两型已穷尽——不可达兜底（编译器无法证明，运行期防御）
                LOGGER.debug("loss accounting skips unknown record item type");
            }
        }
    }

    private void noteSuccess() {
        consecutiveFailures.set(0);
        if (degraded.compareAndSet(true, false)) {
            LOGGER.info("record writer recovered; drop incident closed");
        }
        // 补记押后到切片尾统一触发（emission 只看队列面——当前切片已全决，
        // 押后判定无在途盲区；DB 读也移出批次成功的关键路径）
        emissionRequested = true;
    }

    /**
     * 恢复补记（自记账销账）：有未销账丢失窗口且 DB 刚成功——按 workflow
     * 生成 drop_marker 行（turn＝既有最大 turn+1），入队走同一时间线
     * （marker 自身受保护偏好；若恢复途中再降级，marker 丢失也会被记账，
     * 下次恢复再补）。逐窗口容错：单个窗口补记失败留积压，下次成功重试
     * ——补记失败不外抛（在途切片已写成功，不得按崩溃计丢失）。system
     * 桶（无 workflow 维）只销账不发 marker；队列中仍有该 workflow 待写
     * 项的窗口押后（marker 的 max turn+1 以排空后读数为准）。查询既有
     * 最大 turn 属 DB 读面，writer 线程承载（执行线程零 DB I/O 契约不破）。
     */
    private void emitDropMarkersIfPending() {
        if (!running) {
            return;
        }
        if (counters.totalDropped() <= 0 && emissionBacklog.isEmpty()) {
            return;
        }
        List<DaRecordCounters.DropWindow> drained = counters.drainPending();
        if (!drained.isEmpty()) {
            // 一轮事故处理完毕（含只含 system 桶的轮）——关事故门备下次突发
            counters.closeDropIncident();
        }
        for (DaRecordCounters.DropWindow window : drained) {
            if (DaRecordCounters.SYSTEM_WORKFLOW.equals(window.workflowId())) {
                continue;
            }
            // 按 workflow 合并进积压（押后场景跨轮叠加——窗口数不随轮数增长）
            emissionBacklog.merge(window.workflowId(), window,
                    DaRecordCounters.DropWindow::mergeInto);
        }
        List<String> settled = new ArrayList<>();
        for (DaRecordCounters.DropWindow window : emissionBacklog.values()) {
            if (queueHasPendingFor(window.workflowId())) {
                continue;
            }
            if (emitMarker(window)) {
                settled.add(window.workflowId());
            }
        }
        settled.forEach(emissionBacklog::remove);
    }

    private boolean emitMarker(final DaRecordCounters.DropWindow window) {
        try {
            int turn = currentMaxTurn(window.workflowId()) + 1;
            DaWorkflowLogRow marker = new DaWorkflowLogRow(UUID.randomUUID().toString(),
                    window.workflowId(), "system", null, turn, DROP_MARKER_EVENT, null,
                    markerContent(window), null, null, null, null);
            LOGGER.warn("drop marker emitted: workflow={} window=[{}-{}] dropped={}",
                    window.workflowId(), window.windowStartMs(), window.windowEndMs(),
                    window.totalCount());
            enqueueLog(marker, window.tenantId());
            return true;
        } catch (DataAccessException ex) {
            LOGGER.error("drop marker emission failed (kept in backlog): workflow={} -- {}",
                    window.workflowId(), ex.getMessage());
            return false;
        }
    }

    /**
     * 队列中是否仍有该 workflow 的待写项（marker 押后判定——保证
     * max turn+1 以排空后读数为准）。
     *
     * @param workflowId workflow 行 id
     * @return true＝仍有待写项
     */
    private boolean queueHasPendingFor(final String workflowId) {
        synchronized (queue) {
            for (DaRecordItem item : queue) {
                if (item instanceof LogItem log && workflowId.equals(log.row().workflowId())) {
                    return true;
                }
                if (item instanceof OpItem op && workflowId.equals(op.workflowId())) {
                    return true;
                }
            }
        }
        return false;
    }

    private int currentMaxTurn(final String workflowId) {
        return logRepo.findMaxTurn(workflowId).orElse(0);
    }

    private static String markerContent(final DaRecordCounters.DropWindow window) {
        Map<String, Long> counts = window.countsSnapshot();
        try {
            return MAPPER.writeValueAsString(Map.of(
                    "windowStart", window.windowStartMs(),
                    "windowEnd", window.windowEndMs(),
                    "droppedCount", window.totalCount(),
                    "classes", counts));
        } catch (JsonProcessingException ex) {
            return "{\"event\":\"drop_window\",\"droppedCount\":" + window.totalCount() + "}";
        }
    }

    private void noteFailure() {
        if (consecutiveFailures.incrementAndGet() >= DEGRADED_THRESHOLD
                && degraded.compareAndSet(false, true)) {
            LOGGER.warn("record writer degraded after {} consecutive failures -- "
                    + "droppable events drop-fast until recovery", DEGRADED_THRESHOLD);
        }
    }

    /**
     * 退避（未分类按尝试序递升 200ms→1s——L2 §3.2，issue 454；瞬态用
     * degraded 感知常值）。
     *
     * @param attempts 当前尝试序号（0＝无递升语义的常值调用）
     */
    private void backoff(final int attempts) {
        long base = RETRY_BACKOFF_MS / 5;
        long escalated = Math.min(base * (1L << Math.min(attempts - 1, 3)), RETRY_BACKOFF_MS);
        long sleepMs = degraded.get() || attempts <= 0 ? (degraded.get() ? RETRY_BACKOFF_MS : base)
                : escalated;
        try {
            Thread.sleep(sleepMs);
        } catch (InterruptedException ex) {
            LOGGER.debug("record writer backoff interrupted (shutdown drain)");
        }
    }

    /**
     * 永久类判别（L2 §3.2 三分类——22 数据/23 完整性/42 语法权限含 42501
     * GRANT 拒绝；其余一切按瞬态宽集合，issue 454 M-3 裁定收敛）。
     *
     * @param sqlState SQLState 分类码
     * @return true＝永久类数据错误（重试无意义）
     */
    private static boolean isPermanentDataError(final String sqlState) {
        // L2 三分类收敛（issue 454 M-3）：22 数据/23 完整性/42 语法权限——
        // 其余一切瞬态宽集合（28xxx 认证在密码轮换可自愈，且坏密码在启动期
        // 被 schema 初始化器 fail-fast 拦截，writer 级不可达）
        return sqlState.startsWith("22") || sqlState.startsWith("23") || sqlState.startsWith("42");
    }

    /**
     * 从 Spring JDBC 异常提取 SQLState（三分类依据）。
     *
     * @param ex Spring JDBC 异常（cause 为驱动 SQLException）
     * @return SQLState（cause 非 SQLException 或驱动未分类为空）
     */
    private static Optional<String> sqlStateOf(final DataAccessException ex) {
        if (ex.getCause() instanceof SQLException sql) {
            return Optional.ofNullable(sql.getSQLState());
        }
        return Optional.empty();
    }
}
