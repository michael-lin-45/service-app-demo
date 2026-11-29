/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.service.spec.spi.ServeInputSettlementReceipt;
import com.openjiuwen.service.spec.spi.ServeRootResult;
import java.util.function.Function;

/**
 * Root 裁定消费与终态传输的唯一顺序点。
 *
 * <p>顺序固定为：持久结算（拿到真实回执）→ 采裁定时间 → 写出终态 → 采写出时间。
 * 只有拿到回执才算“已消费原裁定”；回执缺失或持久化抛错都不得写 root 终态，
 * 分别记 {@code receipt_missing} / {@code persistence_failed}。</p>
 *
 * <p>已结算后传输失败只记传输故障，不改写已确认的 Root 状态。</p>
 */
final class P05RootDelivery {

    enum Stage { DELIVERED, TRANSPORT_FAILED, SETTLEMENT_FAILED, UNSETTLED }

    interface Transport {
        /** 已取得持久裁定：按原裁定发出终态（成功/失败语义由调用方实现）。 */
        void confirmed() throws Exception;

        /** 未取得持久裁定：只允许发失败/未确认语义，禁止发成功终态。 */
        void unconfirmed(String reason) throws Exception;
    }

    record Result(Stage stage, ServeInputSettlementReceipt receipt,
            P05EvidenceJournal.ClockStamp rootStamp,
            P05EvidenceJournal.ClockStamp gatewayStamp, Throwable transportFailure) {

        /** 拿到真实持久回执才算已消费原裁定。 */
        boolean settled() {
            return receipt != null && receipt.eventId() != null && !receipt.eventId().isBlank();
        }
    }

    /** 先持久结算拿回执，再执行传输；传输失败不回滚也不改写 Root。 */
    static Result deliver(Function<ServeRootResult, ServeInputSettlementReceipt> settler,
            ServeRootResult rootResult, Transport transport) {
        ServeInputSettlementReceipt receipt;
        try {
            receipt = settler.apply(rootResult);
        } catch (RuntimeException persistenceFailure) {
            // 没有已确认的持久裁定 ⇒ 只许发未确认语义；成功回调节点一次也不得触发。
            Throwable transportFailure = runUnconfirmed(transport, "settlement_failed");
            return new Result(Stage.SETTLEMENT_FAILED, null, null, null, transportFailure);
        }
        if (receipt == null || receipt.eventId() == null || receipt.eventId().isBlank()) {
            Throwable transportFailure = runUnconfirmed(transport, "receipt_missing");
            return new Result(Stage.UNSETTLED, receipt, null, null, transportFailure);
        }
        P05EvidenceJournal.ClockStamp rootStamp = P05EvidenceJournal.ClockStamp.now();
        Throwable transportFailure = runConfirmed(transport);
        if (transportFailure != null) {
            // 已结算后的传输失败：保持原裁定，不重结算、不降级成失败终态。
            return new Result(Stage.TRANSPORT_FAILED, receipt, rootStamp, null, transportFailure);
        }
        return new Result(Stage.DELIVERED, receipt, rootStamp,
                P05EvidenceJournal.ClockStamp.now(), null);
    }

    /**
     * 按结果落证据：未结算只留 settlement 不可用痕；已结算写 root 终态（带回执），
     * 传输失败再单列传输故障，不动已确认的 Root。
     */
    static void record(P05EvidenceJournal journal, P05EvidenceJournal.Turn base, Result result) {
        if (!result.settled()) {
            journal.recordSettlementUnavailable(base, result.stage() == Stage.SETTLEMENT_FAILED
                    ? "persistence_failed" : "receipt_missing");
            return;
        }
        journal.recordTurn(settledTurn(base, result));
        if (result.stage() == Stage.TRANSPORT_FAILED) {
            journal.recordTransportFailure(base, "sse_write");
        }
    }

    static P05EvidenceJournal.Turn settledTurn(P05EvidenceJournal.Turn base, Result result) {
        return new P05EvidenceJournal.Turn(base.sessionId(), base.turnId(), base.requestId(),
                base.traceId(), base.attemptId(), base.rootStatus(), result.receipt().eventId(),
                result.receipt().sequence(), result.rootStamp(), result.gatewayStamp(),
                base.modelEndStamp(), base.modelAttempts());
    }

    private static Throwable runConfirmed(Transport transport) {
        try {
            transport.confirmed();
            return null;
        } catch (Exception failure) {
            return failure;
        }
    }

    private static Throwable runUnconfirmed(Transport transport, String reason) {
        try {
            transport.unconfirmed(reason);
            return null;
        } catch (Exception failure) {
            return failure;
        }
    }
}
