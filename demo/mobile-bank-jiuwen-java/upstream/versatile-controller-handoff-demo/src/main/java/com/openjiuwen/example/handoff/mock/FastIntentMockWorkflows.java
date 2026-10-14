/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.handoff.mock;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * FEAT-020 fixtures; legacy controller agent IDs keep their original behavior.
 *
 * @since 0.1.1
 */
public final class FastIntentMockWorkflows {
    /**
     * Workflow ID for the intent-matching fixture.
     */
    public static final String INTENT = "agent_fast_intent";

    /**
     * Workflow ID for the balance-query fixture.
     */
    public static final String BALANCE = "agent_fast_balance";

    /**
     * Workflow ID for the transfer fixture.
     */
    public static final String TRANSFER = "agent_fast_transfer";

    /**
     * Workflow ID for the hotel fixture.
     */
    public static final String HOTEL = "agent_fast_hotel";

    /**
     * Question asking the user to select a balance-query card.
     */
    public static final String BALANCE_PROMPT = "请问您是查询尾号为1234的卡余额？还是尾号为5678的卡余额？";

    /**
     * Question requesting the transfer recipient account.
     */
    public static final String ACCOUNT_PROMPT = "请输入转账收款账号";

    /**
     * Question requesting the transfer amount.
     */
    public static final String AMOUNT_PROMPT = "请问您要转账多少元？";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern NEGATED_BALANCE = Pattern.compile("(?:不(?:再|要|想)?|别(?:再)?|取消)(?:查(?:询)?|看)?余额(?:了)?");
    private static final Pattern NEGATED_TRANSFER = Pattern.compile("(?:不(?:再|要|想)?|别(?:再)?|取消)(?:进行)?(?:转账|汇款)(?:了)?");
    private static final Pattern NEGATED_HOTEL = Pattern.compile("(?:不(?:再|要|想)?|别(?:再)?|取消)(?:订|定|预订)?酒店(?:了)?");
    private static final Pattern ACCOUNT = Pattern.compile("[0-9]{4}");
    private static final Pattern AMOUNT = Pattern
            .compile("(?:我要)?(?:转账?|金额(?:是|为)?)?\\s*[￥¥]?\\s*(?:[+-]?[0-9]+(?:\\.[0-9]+)?"
                    + "|[零〇一二两三四五六七八九十百千万亿]+(?:点[零〇一二两三四五六七八九]+)?)(?:\\s*(?:元|块钱?|人民币))?");

    private final Map<String, String> pending = new ConcurrentHashMap<>();

    /**
     * Checks whether the agent ID belongs to a fast-intent fixture.
     *
     * @param agentId workflow agent identifier
     * @return true if the agent ID belongs to a fast-intent fixture
     */
    public boolean supports(String agentId) {
        return Set.of(INTENT, BALANCE, TRANSFER, HOTEL).contains(agentId);
    }

    /**
     * Writes the fixture response and advances the conversation workflow stage.
     *
     * @param out destination for the workflow SSE response
     * @param agentId workflow agent identifier
     * @param conversationId conversation identifier for the workflow invocation
     * @param query current user business input
     * @param invocation invocation sequence number used by the mock response
     * @throws IOException if writing the workflow response fails
     */
    public void write(OutputStream out, String agentId, String conversationId, String query, int invocation)
            throws IOException {
        String text = query == null ? "" : query.strip();
        if (INTENT.equals(agentId)) {
            String intent = recognizeIntent(text);
            MockControllerController.sseLines(out, MockControllerController.echoMessageEvent(intent, invocation),
                    MockControllerController.intentHandoffEvent(intent, invocation),
                    MockControllerController.workflowEndEvent());
            return;
        }
        if (HOTEL.equals(agentId)) {
            answer(out, "酒店预订请求已收到（模拟，不执行预订）。");
            return;
        }
        String key = agentId + "|" + conversationId;
        // Runtime serializes continuation of one task. Distinct conversations have independent state.
        if (BALANCE.equals(agentId)) {
            if (pending.putIfAbsent(key, "card") == null) {
                ask(out, BALANCE_PROMPT, "card");
                return;
            }
            Optional<String> selectedCard = selectedCard(text);
            pending.remove(key);
            if (selectedCard.isEmpty()) {
                notInScope(out, invocation);
                return;
            }
            String card = selectedCard.orElseThrow();
            answer(out, "尾号为" + card + "的卡余额为" + ("1234".equals(card) ? "100" : "200") + "元（模拟）。");
            return;
        }
        if (TRANSFER.equals(agentId)) {
            String state = pending.putIfAbsent(key, "account");
            if (state == null) {
                ask(out, ACCOUNT_PROMPT, "account");
                return;
            }
            if ("account".equals(state) && ACCOUNT.matcher(text).matches()) {
                pending.put(key, "amount:" + text);
                ask(out, AMOUNT_PROMPT, "amount");
                return;
            }
            pending.remove(key);
            if (state.startsWith("amount:") && AMOUNT.matcher(text).matches()) {
                answer(out, "向收款账号" + state.substring(7) + "转账" + text + "的信息已收到（模拟，不执行交易）。");
            } else {
                notInScope(out, invocation);
            }
            return;
        }
        throw new IllegalArgumentException("Unsupported fast mock workflow");
    }

    private static String recognizeIntent(String input) {
        Set<String> intents = positiveIntents(input);
        // The intent workflow represents one routing decision. Returning the first
        // keyword for a multi-target request would silently turn task ordering into
        // a fixed BALANCE > TRANSFER > HOTEL priority.
        if (intents.size() != 1) {
            return "UNKNOWN";
        }
        if (intents.contains("BALANCE")) {
            return "BALANCE";
        }
        if (intents.contains("TRANSFER")) {
            return "TRANSFER";
        }
        if (intents.contains("HOTEL")) {
            return "HOTEL";
        }
        return "UNKNOWN";
    }

    /**
     * Finds business intents after removing explicitly negated requests.
     *
     * @param input business input to inspect after excluding negated requests
     * @return business intent IDs remaining after removing negated requests
     */
    public static Set<String> positiveIntents(String input) {
        String text = input == null ? "" : input;
        String positiveText = NEGATED_HOTEL
                .matcher(NEGATED_TRANSFER.matcher(NEGATED_BALANCE.matcher(text).replaceAll("")).replaceAll(""))
                .replaceAll("");
        Set<String> intents = new LinkedHashSet<>();
        if (positiveText.contains("余额")) {
            intents.add("BALANCE");
        }
        if (positiveText.contains("转账")) {
            intents.add("TRANSFER");
        }
        if (positiveText.contains("酒店")) {
            intents.add("HOTEL");
        }
        return Set.copyOf(intents);
    }

    private static Optional<String> selectedCard(String input) {
        String text = input.replaceAll("\\s+", "").replaceAll("[。！？!?]$", "");
        if (text.matches("(?:请)?(?:查(?:询)?|选(?:择)?)?(?:尾号(?:为)?|卡号)?1234(?:的?卡)?(?:的?余额)?")
                || text.matches("(?:请)?(?:查(?:询)?|选(?:择)?)?第[一1](?:个|张)(?:卡)?(?:的?余额)?")) {
            return Optional.of("1234");
        }
        if (text.matches("(?:请)?(?:查(?:询)?|选(?:择)?)?(?:尾号(?:为)?|卡号)?5678(?:的?卡)?(?:的?余额)?")
                || text.matches("(?:请)?(?:查(?:询)?|选(?:择)?)?第[二2](?:个|张)(?:卡)?(?:的?余额)?")) {
            return Optional.of("5678");
        }
        return Optional.empty();
    }

    private static void ask(OutputStream out, String question, String stage) throws IOException {
        String event = JSON.writeValueAsString(Map.of("event", "need_user_input", "data",
                Map.of("question", question, "input_schema", stage, "resume_token", "fast-" + stage)));
        MockControllerController.sseLines(out, event, MockControllerController.workflowEndEvent());
    }

    private static void answer(OutputStream out, String answer) throws IOException {
        MockControllerController.sseLines(out, MockControllerController.answerEvent(answer),
                MockControllerController.workflowEndEvent());
    }

    private static void notInScope(OutputStream out, int invocation) throws IOException {
        // This is a downstream workflow SSE signal, not an upstream envelope or business answer.
        MockControllerController.sseLines(out, MockControllerController.notInScopeEvent(invocation),
                MockControllerController.workflowEndEvent());
    }
}
