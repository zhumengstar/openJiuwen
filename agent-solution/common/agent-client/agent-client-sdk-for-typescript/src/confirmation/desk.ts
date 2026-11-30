/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { agentError } from '../api/errors.js';
import type { ConfirmAction, ConfirmationAnswer, ConfirmationView } from '../api/types.js';
import type { Clock, TimerHandle } from '../platform/clock.js';
import type { EventBody } from '../events/dispatcher.js';
import { frozenCopy } from '../platform/values.js';
import type { ParsedConfirmation } from '../protocol/interrupt.js';

/** 超时自动拒绝的反馈文本（同 Java CONFIRMATION_TIMEOUT_FEEDBACK）。 */
export const CONFIRMATION_TIMEOUT_FEEDBACK = '用户未在规定时间内确认，已自动拒绝本次工具调用';

/** 已认领、待提交的回答。 */
export interface ClaimedAnswer {
    toolCallId: string;
    round: number;
    action: ConfirmAction;
    feedback?: string;
    claimant: 'USER' | 'TIMEOUT';
}

interface Entry {
    view: ConfirmationView;
    phase: 'OPEN' | 'CLAIMED' | 'SUBMITTED';
    timer?: TimerHandle;
}

/** Desk 依赖。 */
export interface DeskDeps {
    clock: Clock;
    timeoutMs?: number;
    emit(body: EventBody): void;
    /** 超时自动拒绝已认领，交给 SessionLoop 排队提交。 */
    onTimeoutClaim(answer: ClaimedAnswer): void;
}

/**
 * 单个调用的护栏确认表（对应 Java DefaultAgentClient 的确认部分）。
 */
export class ConfirmationDesk {
    private readonly entries = new Map<string, Entry>();
    private firstRound = 1;
    private maxRound = 0;

    /**
     * 构造确认表。
     *
     * @param deps 依赖
     */
    constructor(private readonly deps: DeskDeps) {
    }

    /**
     * 按本轮待确认集合开放 / 保持 / 重开 / 移除确认。
     *
     * @param items 本轮确认
     * @returns 被移除的确认标识
     */
    openRound(items: readonly ParsedConfirmation[]): string[] {
        const incoming = new Set(items.map((item) => item.toolCallId));
        const removed: string[] = [];
        for (const [id, entry] of [...this.entries]) {
            if (!incoming.has(id)) {
                this.deps.clock.clear(entry.timer);
                this.entries.delete(id);
                removed.push(id);
                // 同一标识可能在旧回答离开待办后再出现。旧界面的回答不能匹配新一轮。
                this.firstRound = Math.max(this.firstRound, entry.view.round + 1);
                if ('SUBMITTED' !== entry.phase) {
                    this.deps.emit({ type: 'confirmation.resolved', confirmationRef: id, reason: 'NO_LONGER_PENDING' });
                }
            }
        }
        for (const item of items) {
            const existing = this.entries.get(item.toolCallId);
            if (undefined === existing) {
                this.open(item, this.firstRound);
            } else if ('SUBMITTED' === existing.phase) {
                this.open(item, existing.view.round + 1);
            } else {
                continue;
            }
        }
        return removed;
    }

    /**
     * 同步校验并认领用户回答。
     *
     * @param answer 回答
     * @returns 认领结果；确认已不存在时返回 undefined
     */
    claim(answer: ConfirmationAnswer): ClaimedAnswer | undefined {
        const entry = this.entries.get(answer.confirmationRef);
        if (undefined === entry) {
            return undefined;
        }
        if (answer.round !== entry.view.round) {
            throw agentError('STALE_CONFIRMATION_ROUND',
                `confirmation ${answer.confirmationRef} is at round ${entry.view.round}, got ${answer.round}`);
        }
        if ('OPEN' !== entry.phase) {
            throw agentError('ROUND_ALREADY_ANSWERED', `confirmation ${answer.confirmationRef} round already answered`);
        }
        if (!entry.view.allowedActions.includes(answer.action)) {
            throw agentError('ACTION_NOT_AVAILABLE', `action ${answer.action} is not allowed`);
        }
        return this.take(entry, answer.action, answer.feedback, 'USER');
    }

    /**
     * 回答是否仍可提交（确认存在且已认领）。
     *
     * @param answer 已认领回答
     * @returns 可提交返回 true
     */
    isClaimed(answer: ClaimedAnswer): boolean {
        const entry = this.entries.get(answer.toolCallId);
        return undefined !== entry && 'CLAIMED' === entry.phase && entry.view.round === answer.round;
    }

    /**
     * 标记已提交。
     *
     * @param toolCallId 确认标识
     */
    markSubmitted(toolCallId: string): void {
        const entry = this.entries.get(toolCallId);
        if (undefined !== entry) {
            entry.phase = 'SUBMITTED';
        }
    }

    /**
     * 当前确认（只读副本）。
     *
     * @returns 确认列表
     */
    views(): ConfirmationView[] {
        return [...this.entries.values()].map((entry) => entry.view);
    }

    /**
     * 仍开放的确认。
     *
     * @returns 确认列表
     */
    openViews(): ConfirmationView[] {
        return [...this.entries.values()].filter((entry) => 'OPEN' === entry.phase).map((entry) => entry.view);
    }

    /**
     * 清空确认表与计时器。
     *
     * @param reason 原因
     */
    clearAll(reason: 'TERMINAL' | 'CLOSED' | 'OBSERVATION_ENDED'): void {
        for (const [id, entry] of this.entries) {
            this.deps.clock.clear(entry.timer);
            this.deps.emit({ type: 'confirmation.resolved', confirmationRef: id, reason });
        }
        this.entries.clear();
        // 之后的查询可能重开同一标识，旧界面的回答必须仍然过期。
        this.firstRound = this.maxRound + 1;
    }

    private open(item: ParsedConfirmation, round: number): void {
        this.maxRound = Math.max(this.maxRound, round);
        const previous = this.entries.get(item.toolCallId);
        this.deps.clock.clear(previous?.timer);
        const openedAt = this.deps.clock.now();
        const view: ConfirmationView = { ...item, round, openedAt };
        const timeoutMs = this.deps.timeoutMs;
        if (undefined !== timeoutMs) {
            view.deadline = openedAt + timeoutMs;
        }
        const entry: Entry = { view: frozenCopy(view), phase: 'OPEN' };
        this.entries.set(item.toolCallId, entry);
        if (undefined !== timeoutMs) {
            entry.timer = this.deps.clock.after(timeoutMs, () => this.onTimeout(entry, round));
        }
        this.deps.emit({ type: 'confirmation.required', confirmation: entry.view });
    }

    private onTimeout(entry: Entry, round: number): void {
        const id = entry.view.toolCallId;
        if (this.entries.get(id) !== entry || entry.view.round !== round || 'OPEN' !== entry.phase) {
            return;
        }
        entry.timer = undefined;
        if (!entry.view.allowedActions.includes('reject')) {
            this.deps.emit({ type: 'confirmation.timeout', confirmationRef: id, autoRejected: false });
            this.deps.emit({ type: 'diagnostic', code: 'ACTION_NOT_AVAILABLE',
                message: `confirmation ${id} timed out but reject is not an allowed action` });
            return;
        }
        const claimed = this.take(entry, 'reject', CONFIRMATION_TIMEOUT_FEEDBACK, 'TIMEOUT');
        this.deps.emit({ type: 'confirmation.timeout', confirmationRef: id, autoRejected: true });
        this.deps.onTimeoutClaim(claimed);
    }

    private take(entry: Entry, action: ConfirmAction, feedback: string | undefined,
        claimant: ClaimedAnswer['claimant']): ClaimedAnswer {
        entry.phase = 'CLAIMED';
        this.deps.clock.clear(entry.timer);
        entry.timer = undefined;
        const claimed: ClaimedAnswer = { toolCallId: entry.view.toolCallId, round: entry.view.round, action, claimant };
        if (undefined !== feedback) {
            claimed.feedback = feedback;
        }
        return claimed;
    }
}
