/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * P05 服务端证据落盘：一次请求一个目录，只写真实拿得到的层。
 *
 * <p>写出点：</p>
 * <ul>
 *   <li>{@code gateway_write}：每次尝试终态一条（缺 {@code attempt_id} 时不补默认值；
 *       传输失败没有写出时间就不写该层）；</li>
 *   <li>{@code root_decision}：消费原 Root 裁定并拿到持久回执后才记，
 *       记录带 {@code receipt_event_id} / {@code receipt_sequence} 只读引用，不产生结算行；</li>
 *   <li>{@code ctrl-signal}：本适配器没有 controller/scheduler 完成信号源，不写文件——
 *       缺失就是缺失，交给求值器判 {@code missing_source}，不写 0 冒充。</li>
 * </ul>
 *
 * <p>墙钟（{@code at_ms}）与单调时钟（{@code monotonic_ms}）分别独立采样，
 * 不用一个值冒充另一个。目录为空即禁用。写失败只记日志，不影响业务响应。</p>
 */
final class P05EvidenceJournal {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(P05EvidenceJournal.class);

    /** 一次采样：墙钟毫秒与单调毫秒是两条独立时间线，字段名与语义对齐。 */
    record ClockStamp(long wallClockMs, long monotonicMs) {
        static ClockStamp now() {
            return new ClockStamp(System.currentTimeMillis(),
                    java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime()));
        }
    }

    private final Path root;

    private P05EvidenceJournal(Path root) {
        this.root = root;
    }

    static P05EvidenceJournal disabled() {
        return new P05EvidenceJournal(null);
    }

    static P05EvidenceJournal of(Path root) {
        return new P05EvidenceJournal(root);
    }

    /**
     * 一轮终态证据。{@code attemptId} / {@code *Stamp} 为 {@code null} 表示本轮没有真实来源
     * （本地无重试方、没有模型流结束时序、传输没成功），不写占位值。
     *
     * <p>{@code receiptEventId} 是消费原 Root 裁定拿到的持久回执；缺失即未确认结算，
     * 不得写 root 终态。</p>
     */
    record ModelAttempt(String attemptId, String model, String outcome, String reason,
            Long startedAtEpochMillis, Long startedAtMonotonicNanos,
            Long endedAtEpochMillis, Long endedAtMonotonicNanos, Long durationNanos) { }

    record Turn(String sessionId, String turnId, String requestId, String traceId,
            String attemptId, String rootStatus, String receiptEventId, long receiptSequence,
            ClockStamp rootStamp, ClockStamp gatewayStamp, ClockStamp modelEndStamp,
            List<ModelAttempt> modelAttempts) {
        Turn {
            modelAttempts = modelAttempts == null ? List.of() : List.copyOf(modelAttempts);
        }
        Turn(String sessionId, String turnId, String requestId, String traceId,
                String attemptId, String rootStatus, String receiptEventId, long receiptSequence,
                ClockStamp rootStamp, ClockStamp gatewayStamp, ClockStamp modelEndStamp) {
            this(sessionId, turnId, requestId, traceId, attemptId, rootStatus, receiptEventId,
                    receiptSequence, rootStamp, gatewayStamp, modelEndStamp, List.of());
        }
    }

    /** 拿到回执后才写 root 终态；没有回执的记录一律不写（由 {@link #recordSettlementUnavailable} 留痕）。 */
    void recordTurn(Turn turn) {
        if (root == null || blank(turn.sessionId()) || blank(turn.requestId())) {
            return;
        }
        if (!settled(turn)) {
            return;
        }
        Path dir = directory(turn);
        try {
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("timeline.json"),
                    MAPPER.writeValueAsString(timeline(turn)), StandardCharsets.UTF_8);
            Files.writeString(dir.resolve("root-terminal.json"),
                    MAPPER.writeValueAsString(rootTerminal(turn)), StandardCharsets.UTF_8);
        } catch (Exception failure) {
            LOG.warn("P05_EVIDENCE_WRITE_FAILED {}", failure.toString());
        }
    }

    /** Root 裁定/持久化没拿到回执：单独留痕，不写 root 终态，也不冒充 failed。 */
    void recordSettlementUnavailable(Turn turn, String reason) {
        if (root == null || blank(turn.sessionId()) || blank(turn.requestId())) {
            return;
        }
        Map<String, Object> event = identity(turn);
        event.put("status", "unavailable");
        event.put("reason", reason);
        event.put("requested_root_status", turn.rootStatus());
        event.put("attempts", attempts(turn));
        write(turn, "settlement-unavailable.json", event);
    }

    /** 已确认 Root 裁定后传输失败：只记传输故障，不改写已写出的 Root 状态。 */
    void recordTransportFailure(Turn turn, String stage) {
        if (root == null || blank(turn.sessionId()) || blank(turn.requestId())) {
            return;
        }
        Map<String, Object> event = identity(turn);
        event.put("stage", stage);
        event.put("root_status", turn.rootStatus());
        event.put("receipt_event_id", turn.receiptEventId());
        event.put("receipt_sequence", turn.receiptSequence());
        write(turn, "transport-failure.json", event);
    }

    private void write(Turn turn, String name, Map<String, Object> event) {
        Path dir = directory(turn);
        try {
            Files.createDirectories(dir);
            Map<String, Object> doc = new LinkedHashMap<>();
            doc.put("events", List.of(event));
            Files.writeString(dir.resolve(name), MAPPER.writeValueAsString(doc), StandardCharsets.UTF_8);
        } catch (Exception failure) {
            LOG.warn("P05_EVIDENCE_WRITE_FAILED {}", failure.toString());
        }
    }

    private static boolean settled(Turn turn) {
        return !blank(turn.receiptEventId()) && turn.rootStamp() != null;
    }

    private Path directory(Turn turn) {
        return root.resolve(safe(turn.sessionId())).resolve(safe(turn.requestId()));
    }

    private static Map<String, Object> timeline(Turn turn) {
        Map<String, Object> turnDoc = identity(turn);
        turnDoc.put("attempts", attempts(turn));
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("session_id", turn.sessionId());
        doc.put("turns", List.of(turnDoc));
        return doc;
    }

    private static List<Map<String, Object>> attempts(Turn turn) {
        List<Map<String, Object>> attempts = new ArrayList<>();
        if (!turn.modelAttempts().isEmpty()) {
            for (ModelAttempt source : turn.modelAttempts()) {
                if (blank(source.attemptId())) continue;
                Map<String, Object> attempt = new LinkedHashMap<>();
                attempt.put("attempt_id", source.attemptId());
                putIfPresent(attempt, "model", source.model());
                putIfPresent(attempt, "status", status(source.outcome()));
                putIfPresent(attempt, "reason", source.reason());
                if (source.endedAtEpochMillis() != null && source.endedAtMonotonicNanos() != null) {
                    Map<String, Object> end = identity(turn);
                    end.put("attempt_id", source.attemptId());
                    end.put("at_ms", source.endedAtEpochMillis());
                    end.put("monotonic_ms", java.util.concurrent.TimeUnit.NANOSECONDS
                            .toMillis(source.endedAtMonotonicNanos()));
                    end.put("clock_domain", "server");
                    putIfPresent(end, "status", status(source.outcome()));
                    putIfPresent(end, "reason", source.reason());
                    putIfPresent(end, "model", source.model());
                    putIfPresent(end, "started_at_ms", source.startedAtEpochMillis());
                    if (source.startedAtMonotonicNanos() != null) {
                        end.put("started_monotonic_ms", java.util.concurrent.TimeUnit.NANOSECONDS
                                .toMillis(source.startedAtMonotonicNanos()));
                    }
                    putIfPresent(end, "duration_nanos", source.durationNanos());
                    attempt.put("model_stream_end", end);
                }
                if (Objects.equals(turn.attemptId(), source.attemptId()) && turn.gatewayStamp() != null) {
                    attempt.put("gateway_write", layerEvent(turn, source.attemptId(), turn.gatewayStamp()));
                }
                attempts.add(attempt);
            }
            return attempts;
        }
        if (blank(turn.attemptId())) {
            // 没有真实 attempt：不放任何行，避免把一次请求冒充成一次重试尝试。
            return attempts;
        }
        Map<String, Object> attempt = new LinkedHashMap<>();
        attempt.put("attempt_id", turn.attemptId());
        attempt.put("status", turn.rootStatus());
        if (turn.modelEndStamp() != null) {
            attempt.put("model_stream_end", layerEvent(turn, turn.attemptId(), turn.modelEndStamp()));
        }
        if (turn.gatewayStamp() != null) {
            attempt.put("gateway_write", layerEvent(turn, turn.attemptId(), turn.gatewayStamp()));
        }
        attempts.add(attempt);
        return attempts;
    }

    private static Map<String, Object> layerEvent(Turn turn, String attemptId, ClockStamp stamp) {
        Map<String, Object> event = identity(turn);
        event.put("attempt_id", attemptId);
        event.put("at_ms", stamp.wallClockMs());
        event.put("monotonic_ms", stamp.monotonicMs());
        event.put("clock_domain", "server");
        return event;
    }

    private static void putIfPresent(Map<String, Object> value, String key, Object item) {
        if (item != null && (!(item instanceof String text) || !text.isBlank())) value.put(key, item);
    }

    private static String status(String outcome) {
        return blank(outcome) ? null : outcome.toLowerCase(java.util.Locale.ROOT);
    }

    private static Map<String, Object> rootTerminal(Turn turn) {
        Map<String, Object> event = identity(turn);
        if (!blank(turn.attemptId())) {
            event.put("attempt_id", turn.attemptId());
        }
        event.put("status", turn.rootStatus());
        event.put("at_ms", turn.rootStamp().wallClockMs());
        event.put("monotonic_ms", turn.rootStamp().monotonicMs());
        event.put("clock_domain", "server");
        event.put("receipt_event_id", turn.receiptEventId());
        event.put("receipt_sequence", turn.receiptSequence());
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("events", List.of(event));
        return doc;
    }

    private static Map<String, Object> identity(Turn turn) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("session_id", turn.sessionId());
        value.put("turn_id", turn.turnId());
        value.put("request_id", turn.requestId());
        putIfPresent(value, "trace_id", turn.traceId());
        return value;
    }

    private static String safe(String value) {
        return value.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
