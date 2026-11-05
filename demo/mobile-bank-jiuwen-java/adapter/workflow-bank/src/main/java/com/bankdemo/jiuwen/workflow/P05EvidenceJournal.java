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

/**
 * P05 服务端证据落盘：一次请求一个目录，只写真实拿得到的层。
 *
 * <p>写出点：</p>
 * <ul>
 *   <li>{@code gateway_write}：每次尝试终态一条（缺 {@code attempt_id} 时不补默认值）；</li>
 *   <li>{@code root_decision}：消费原 Root 裁定后记一条只读引用，不产生结算行；</li>
 *   <li>{@code ctrl-signal}：本适配器没有 controller/scheduler 完成信号源，不写文件——
 *       缺失就是缺失，交给求值器判 {@code missing_source}，不写 0 冒充。</li>
 * </ul>
 *
 * <p>目录为空即禁用。写失败只记日志，不影响业务响应。</p>
 */
final class P05EvidenceJournal {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(P05EvidenceJournal.class);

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
     * 一轮终态证据。{@code attemptId} / {@code modelStreamEndAtMs} 为 {@code null} 表示
     * 本轮没有真实来源（本地无重试方、无模型流结束时序），不写占位值。
     */
    record Turn(String sessionId, String turnId, String requestId, String traceId,
            String attemptId, String rootStatus, long rootAtMs,
            long gatewayWriteAtMs, Long modelStreamEndAtMs) { }

    void recordTurn(Turn turn) {
        if (root == null || blank(turn.sessionId()) || blank(turn.requestId())) {
            return;
        }
        Path dir = root.resolve(safe(turn.sessionId())).resolve(safe(turn.requestId()));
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
        if (blank(turn.attemptId())) {
            // 没有真实 attempt：不放任何行，避免把一次请求冒充成一次重试尝试。
            return attempts;
        }
        Map<String, Object> attempt = new LinkedHashMap<>();
        attempt.put("attempt_id", turn.attemptId());
        attempt.put("status", turn.rootStatus());
        if (turn.modelStreamEndAtMs() != null) {
            Map<String, Object> modelEnd = identity(turn);
            modelEnd.put("attempt_id", turn.attemptId());
            modelEnd.put("at_ms", turn.modelStreamEndAtMs());
            modelEnd.put("monotonic_ms", turn.modelStreamEndAtMs());
            modelEnd.put("clock_domain", "server");
            attempt.put("model_stream_end", modelEnd);
        }
        Map<String, Object> gateway = identity(turn);
        gateway.put("attempt_id", turn.attemptId());
        gateway.put("at_ms", turn.gatewayWriteAtMs());
        gateway.put("monotonic_ms", turn.gatewayWriteAtMs());
        gateway.put("clock_domain", "server");
        attempt.put("gateway_write", gateway);
        attempts.add(attempt);
        return attempts;
    }

    private static Map<String, Object> rootTerminal(Turn turn) {
        Map<String, Object> event = identity(turn);
        if (!blank(turn.attemptId())) {
            event.put("attempt_id", turn.attemptId());
        }
        event.put("status", turn.rootStatus());
        event.put("at_ms", turn.rootAtMs());
        event.put("monotonic_ms", turn.rootAtMs());
        event.put("clock_domain", "server");
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("events", List.of(event));
        return doc;
    }

    private static Map<String, Object> identity(Turn turn) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("session_id", turn.sessionId());
        value.put("turn_id", turn.turnId());
        value.put("request_id", turn.requestId());
        value.put("trace_id", turn.traceId());
        return value;
    }

    private static String safe(String value) {
        return value.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
