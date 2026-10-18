/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.acceptance;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.example.bankintent.acceptance.support.A2aServiceClient;
import com.openjiuwen.example.bankintent.acceptance.support.DriveResult;
import com.openjiuwen.example.bankintent.acceptance.support.LogTailProbe;
import com.openjiuwen.example.bankintent.acceptance.support.MockRerankerServer;
import com.openjiuwen.example.bankintent.acceptance.support.SutStack;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * FEAT-020 多候选意图消歧与用户确认 —— 黑盒 SIT 验收测试（testplan 第 11 章 MC-A1~D5）。
 *
 * <p>两个互斥换卡候选 Agent（{@code debit-agent} 借记卡换卡 / {@code credit-agent} 信用卡换卡）语义相近，
 * 各自绑定不同远端目标。入口 {@code intent-agent-runtime} 装配 mock Reranker（{@link MockRerankerServer}）
 * 钉死分数，稳定产出近分/远分/同分/阈值边界，从而确定性触发 0/1/多候选分流。</p>
 *
 * <p>策略切换：MC-A/B 组用默认 MODEL 策略（真实 LLM 仲裁），MC-C/D 组切
 * {@code INTENT_DISAMBIGUATION_STRATEGY=USER}。分数通过 {@code POST /set_scores} 按场景切换，不重启入口。</p>
 *
 * <p>断言分层：终态、结构化字段（{@code status}/{@code confirmationId}/{@code candidates}）、日志计数为硬层；
 * MODEL 策略分叉（selection / unable / 归一化 unable）依赖真实 LLM 仲裁，黑盒无法确定性触发，MC-B 组仅做
 * 「消歧收敛不变量」软断言（至多一个候选执行 + 终态非失败），其确定性分叉由框架层单测 MC-K11 与
 * {@code IntentSelectionIntegrationTest} 承接（见 testplan 11.9）。</p>
 *
 * <p><b>前置条件</b>：已 {@code mvn package} 产出含 debit/credit 的 fat jar；已配置
 * {@code application-intent_local.yml}（真实 LLM 凭据）；本机 {@code python} 可用（拉起 mock Reranker）。</p>
 *
 * @since 0.1.0
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Tag("feat-020")
class MultiCandidateDisambiguationAcceptanceTest {
    private static final String INTENT_URL = "http://127.0.0.1:18200";
    private static final String MOCK_RERANKER_URL = "http://127.0.0.1:18099";

    private static final String EXEC = "BANK_DEMO_EXECUTION tool=";
    private static final String TOOL_CALL = "BANK_DEMO_TOOL_CALL tool=";
    private static final String TOOL_RESULT = "BANK_DEMO_TOOL_RESULT tool=";

    private static final String DEBIT_ID = "a2a:debit-agent:replace_debit_card";
    private static final String CREDIT_ID = "a2a:credit-agent:replace_credit_card";

    private static final Logger LOG = Logger.getLogger(MultiCandidateDisambiguationAcceptanceTest.class.getName());

    private SutStack stack;
    private A2aServiceClient client;
    private MockRerankerServer mockReranker;
    private LogTailProbe intentLog;
    private LogTailProbe debitLog;
    private LogTailProbe creditLog;
    private boolean userStrategy;

    @BeforeAll
    void startSut() {
        Path root = Path.of(System.getProperty("bankintent.sut.root", "..")).toAbsolutePath().normalize();
        stack = new SutStack(root);
        stack.startAll();
        mockReranker = new MockRerankerServer(root);
        // 入口切到 mock Reranker（真实 LLM 保留，用于 MODEL 仲裁）。
        stack.restartIntentWithEnv(Map.of("BANK_DEMO_RERANKER_API_BASE", MOCK_RERANKER_URL));
        client = new A2aServiceClient(INTENT_URL);
        intentLog = new LogTailProbe(stack.logFile("intent"));
        debitLog = new LogTailProbe(stack.logFile("debit"));
        creditLog = new LogTailProbe(stack.logFile("credit"));
    }

    @AfterAll
    void stopSut() {
        if (mockReranker != null) {
            mockReranker.close();
            if (mockReranker.isAlive()) {
                LOG.warning("[mock-reranker] ERROR: process still alive after close(); "
                        + "port 18099 leaked, will block the next mvn clean");
            }
        }
        if (stack != null) {
            stack.close();
        }
    }

    // ==========================================================================
    // 辅助方法
    // ==========================================================================

    private String newContext(String slug) {
        return "ctx-feat020-" + slug + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private int executions(LogTailProbe log, String tool) {
        return log.count(EXEC + tool);
    }

    private int intentMatchCalls() {
        return intentLog.count(TOOL_CALL + "intent_match");
    }

    private int rerankerCalls() {
        return intentLog.count("Intent matcher decision");
    }

    /**
     * 切回 MODEL 策略（默认），保留 mock Reranker。
     */
    private void ensureModelStrategy() {
        if (userStrategy) {
            stack.restartIntentWithEnv(Map.of("BANK_DEMO_RERANKER_API_BASE", MOCK_RERANKER_URL));
            userStrategy = false;
        }
    }

    /**
     * 切 USER 消歧策略，保留 mock Reranker。
     */
    private void ensureUserStrategy() {
        if (!userStrategy) {
            stack.restartIntentWithEnv(Map.of("BANK_DEMO_RERANKER_API_BASE", MOCK_RERANKER_URL,
                    "INTENT_DISAMBIGUATION_STRATEGY", "USER"));
            userStrategy = true;
        }
    }

    /**
     * 从 {@code startLine}（含）起的日志里提取首个 confirmationId。
     *
     * @param startLine 起始日志行号（含）
     * @return 提取到的 confirmationId，未找到返回 empty
     */
    private Optional<String> confirmationIdFrom(int startLine) {
        List<String> lines = intentLog.lines();
        String needle = "\"confirmationId\":\"";
        for (int i = startLine; i < lines.size(); i++) {
            int idx = lines.get(i).indexOf(needle);
            if (idx >= 0) {
                int start = idx + needle.length();
                int end = lines.get(i).indexOf('"', start);
                if (end > start) {
                    return Optional.of(lines.get(i).substring(start, end));
                }
            }
        }
        return Optional.empty();
    }

    private static void assertCompleted(DriveResult result) {
        assertThat(result.state()).as("应 COMPLETED，事件=%s", result.rawText())
                .isEqualTo(DriveResult.TaskState.COMPLETED);
    }

    private static void assertInputRequired(DriveResult result) {
        assertThat(result.state()).as("应 INPUT_REQUIRED，事件=%s", result.rawText())
                .isEqualTo(DriveResult.TaskState.INPUT_REQUIRED);
    }

    // ==========================================================================
    // MC-A 组：mock Reranker 边界分数的 0/1/多候选分流（MODEL 策略）
    // ==========================================================================

    @Test
    @Order(1)
    @DisplayName("MC-A1 远分两候选明确命中不消歧")
    void mc_a1_distantScoresSelectTopWithoutAmbiguity() {
        ensureModelStrategy();
        mockReranker.setScores(MockRerankerServer.scores("借记卡", 0.95, "信用卡", 0.65));
        int debitBefore = executions(debitLog, "replace_debit_card");
        int creditBefore = executions(creditLog, "replace_credit_card");
        int ambiguousBefore = intentLog.count(TOOL_RESULT + "intent_match", "\"status\":\"AMBIGUOUS\"");

        DriveResult result = client.send(newContext("mc-a1"), null, "我要换卡");

        assertCompleted(result);
        assertThat(executions(debitLog, "replace_debit_card")).as("候选 A（借记卡）应执行一次").isEqualTo(debitBefore + 1);
        assertThat(executions(creditLog, "replace_credit_card")).as("候选 B 不执行").isEqualTo(creditBefore);
        assertThat(intentLog.count(TOOL_RESULT + "intent_match", "\"status\":\"AMBIGUOUS\""))
                .as("分差 0.30 > margin，不应进入消歧").isEqualTo(ambiguousBefore);
    }

    @Test
    @Order(2)
    @DisplayName("MC-A2 近分两候选进入消歧")
    void mc_a2_nearScoresEnterAmbiguity() {
        ensureModelStrategy();
        mockReranker.setScores(MockRerankerServer.scores("借记卡", 0.90, "信用卡", 0.88));
        int before = intentLog.count(TOOL_RESULT + "intent_match", "\"status\":\"AMBIGUOUS\"");

        client.send(newContext("mc-a2"), null, "我要换卡");

        intentLog.awaitCount("MC-A2 应产 AMBIGUOUS 结构化结果", before + 1, 30_000, TOOL_RESULT + "intent_match",
                "\"status\":\"AMBIGUOUS\"", "\"confirmationId\"", "\"candidates\"");
    }

    @Test
    @Order(3)
    @DisplayName("MC-A3 同分两候选进入消歧")
    void mc_a3_tiedScoresEnterAmbiguity() {
        ensureModelStrategy();
        mockReranker.setScores(MockRerankerServer.scores("借记卡", 0.90, "信用卡", 0.90));
        int before = intentLog.count(TOOL_RESULT + "intent_match", "\"status\":\"AMBIGUOUS\"");

        client.send(newContext("mc-a3"), null, "我要换卡");

        intentLog.awaitCount("MC-A3 同分（分差 0）应消歧", before + 1, 30_000, TOOL_RESULT + "intent_match",
                "\"status\":\"AMBIGUOUS\"", "\"confirmationId\"");
    }

    @Test
    @Order(4)
    @DisplayName("MC-A4 第二名低于阈值不消歧")
    void mc_a4_secondBelowThresholdSelectsTop() {
        ensureModelStrategy();
        mockReranker.setScores(MockRerankerServer.scores("借记卡", 0.90, "信用卡", 0.40));
        int debitBefore = executions(debitLog, "replace_debit_card");
        int ambiguousBefore = intentLog.count(TOOL_RESULT + "intent_match", "\"status\":\"AMBIGUOUS\"");

        DriveResult result = client.send(newContext("mc-a4"), null, "我要换卡");

        assertCompleted(result);
        assertThat(executions(debitLog, "replace_debit_card")).as("第二名 0.40 < 0.45 阈值，明确命中第一名")
                .isEqualTo(debitBefore + 1);
        assertThat(intentLog.count(TOOL_RESULT + "intent_match", "\"status\":\"AMBIGUOUS\""))
                .as("歧义条件不成立").isEqualTo(ambiguousBefore);
    }

    @Test
    @Order(5)
    @DisplayName("MC-A5 top 低于阈值走 fallback")
    void mc_a5_topBelowThresholdFallsBack() {
        ensureModelStrategy();
        mockReranker.setScores(MockRerankerServer.scores("借记卡", 0.30, "信用卡", 0.28));
        int fallbackBefore = intentLog.count(TOOL_RESULT + "intent_match", "\"status\":\"FALLBACK\"",
                "\"intentId\":\"bank-intent-fallback\"");
        int debitBefore = executions(debitLog, "replace_debit_card");
        int creditBefore = executions(creditLog, "replace_credit_card");

        DriveResult result = client.send(newContext("mc-a5"), null, "我要换卡");

        assertCompleted(result);
        assertThat(intentLog.count(TOOL_RESULT + "intent_match", "\"status\":\"FALLBACK\"",
                "\"intentId\":\"bank-intent-fallback\"")).as("top < threshold 未匹配，触发 fallback")
                .isEqualTo(fallbackBefore + 1);
        assertThat(executions(debitLog, "replace_debit_card")).as("候选未执行").isEqualTo(debitBefore);
        assertThat(executions(creditLog, "replace_credit_card")).isEqualTo(creditBefore);
    }

    // ==========================================================================
    // MC-B 组：MODEL 策略消歧收敛（真实 LLM 仲裁，软断言不变量）
    // ==========================================================================

    @Test
    @Order(6)
    @DisplayName("MC-B MODEL 策略消歧收敛（selection / unable / 归一化分叉由框架层承接）")
    @Tag("model-dependent")
    void mc_b_modelDisambiguationConverges() {
        ensureModelStrategy();
        mockReranker.setScores(MockRerankerServer.scores("借记卡", 0.90, "信用卡", 0.88));
        int ambiguousBefore = intentLog.count(TOOL_RESULT + "intent_match", "\"status\":\"AMBIGUOUS\"");
        int debitBefore = executions(debitLog, "replace_debit_card");
        int creditBefore = executions(creditLog, "replace_credit_card");

        DriveResult result = client.send(newContext("mc-b"), null, "我要换卡");

        intentLog.awaitCount("MC-B 应进入 AMBIGUOUS", ambiguousBefore + 1, 30_000, TOOL_RESULT + "intent_match",
                "\"status\":\"AMBIGUOUS\"");
        // 不变量：无论模型提交 selection / unable / 产出普通文本被归一化为 unable，都不会两个候选都执行，
        // 也不会以 FAILED 终态收场（selection 执行 → COMPLETED；unable/归一化 → INPUT_REQUIRED）。
        assertThat(result.state()).as("MODEL 消歧终态应收敛为 COMPLETED 或 INPUT_REQUIRED，事件=%s", result.rawText())
                .isIn(DriveResult.TaskState.COMPLETED, DriveResult.TaskState.INPUT_REQUIRED);
        int debitExecuted = executions(debitLog, "replace_debit_card") - debitBefore;
        int creditExecuted = executions(creditLog, "replace_credit_card") - creditBefore;
        assertThat(debitExecuted + creditExecuted).as("至多一个候选被执行，实际 debit=%d credit=%d", debitExecuted,
                creditExecuted).isLessThanOrEqualTo(1);
    }

    // ==========================================================================
    // MC-C 组：USER 策略（INPUT_REQUIRED 展示候选 → 选择执行）
    // ==========================================================================

    @Test
    @Order(7)
    @DisplayName("MC-C1 USER 策略首次匹配即 INPUT_REQUIRED 且候选零执行")
    void mc_c1_userStrategyFirstMatchInputRequired() {
        ensureUserStrategy();
        mockReranker.setScores(MockRerankerServer.scores("借记卡", 0.90, "信用卡", 0.88));
        int debitBefore = executions(debitLog, "replace_debit_card");
        int creditBefore = executions(creditLog, "replace_credit_card");

        DriveResult result = client.send(newContext("mc-c1"), null, "我要换卡");

        assertInputRequired(result);
        assertThat(result.anyContains("换卡")).as("候选编号列表应含换卡描述").isTrue();
        assertThat(executions(debitLog, "replace_debit_card")).as("候选均未执行").isEqualTo(debitBefore);
        assertThat(executions(creditLog, "replace_credit_card")).isEqualTo(creditBefore);
    }

    @Test
    @Order(8)
    @DisplayName("MC-C2 用户回复编号选择执行第 2 个候选")
    void mc_c2_userSelectsByNumber() {
        ensureUserStrategy();
        mockReranker.setScores(MockRerankerServer.scores("借记卡", 0.90, "信用卡", 0.88));
        String ctx = newContext("mc-c2");
        DriveResult first = client.send(ctx, null, "我要换卡");
        assertInputRequired(first);
        assertThat(first.taskId()).as("续接需 taskId").isNotBlank();

        int creditBefore = executions(creditLog, "replace_credit_card");
        int debitBefore = executions(debitLog, "replace_debit_card");
        DriveResult result = client.send(ctx, first.taskId(), "2");

        assertCompleted(result);
        assertThat(executions(creditLog, "replace_credit_card")).as("编号 2 选择第 2 候选（信用卡）")
                .isEqualTo(creditBefore + 1);
        assertThat(executions(debitLog, "replace_debit_card")).as("候选 A 不执行").isEqualTo(debitBefore);
    }

    @Test
    @Order(9)
    @DisplayName("MC-C3 用户回复完整 intentId 选择执行")
    void mc_c3_userSelectsByIntentId() {
        ensureUserStrategy();
        mockReranker.setScores(MockRerankerServer.scores("借记卡", 0.90, "信用卡", 0.88));
        String ctx = newContext("mc-c3");
        DriveResult first = client.send(ctx, null, "我要换卡");
        assertInputRequired(first);

        int creditBefore = executions(creditLog, "replace_credit_card");
        int debitBefore = executions(debitLog, "replace_debit_card");
        DriveResult result = client.send(ctx, first.taskId(), CREDIT_ID);

        assertCompleted(result);
        assertThat(executions(creditLog, "replace_credit_card")).as("完整 intentId 选择信用卡候选")
                .isEqualTo(creditBefore + 1);
        assertThat(executions(debitLog, "replace_debit_card")).as("候选 A 不执行").isEqualTo(debitBefore);
    }

    @Test
    @Order(10)
    @DisplayName("MC-C4 用户回复中文编号「第二个」选择执行")
    void mc_c4_userSelectsByChineseOrdinal() {
        ensureUserStrategy();
        mockReranker.setScores(MockRerankerServer.scores("借记卡", 0.90, "信用卡", 0.88));
        String ctx = newContext("mc-c4");
        DriveResult first = client.send(ctx, null, "我要换卡");
        assertInputRequired(first);

        int creditBefore = executions(creditLog, "replace_credit_card");
        int debitBefore = executions(debitLog, "replace_debit_card");
        DriveResult result = client.send(ctx, first.taskId(), "第二个");

        assertCompleted(result);
        assertThat(executions(creditLog, "replace_credit_card")).as("中文编号「第二个」解析为第 2 候选")
                .isEqualTo(creditBefore + 1);
        assertThat(executions(debitLog, "replace_debit_card")).isEqualTo(debitBefore);
    }

    @Test
    @Order(11)
    @DisplayName("MC-C5 用户无效自然语言重新追问")
    void mc_c5_userInvalidNaturalLanguageReasks() {
        ensureUserStrategy();
        mockReranker.setScores(MockRerankerServer.scores("借记卡", 0.90, "信用卡", 0.88));
        String ctx = newContext("mc-c5");
        DriveResult first = client.send(ctx, null, "我要换卡");
        assertInputRequired(first);

        int debitBefore = executions(debitLog, "replace_debit_card");
        int creditBefore = executions(creditLog, "replace_credit_card");
        DriveResult result = client.send(ctx, first.taskId(), "随便帮我选一个");

        assertInputRequired(result);
        assertThat(result.anyContains("换卡")).as("应重新展示候选编号列表").isTrue();
        assertThat(executions(debitLog, "replace_debit_card")).as("候选均未执行").isEqualTo(debitBefore);
        assertThat(executions(creditLog, "replace_credit_card")).isEqualTo(creditBefore);
    }

    // ==========================================================================
    // MC-D 组：非法/边界选择与选择续接
    // ==========================================================================

    @Test
    @Order(12)
    @DisplayName("MC-D1 越界 intentId 结构化选择拒绝")
    void mc_d1_outOfRangeIntentIdRejected() {
        ensureUserStrategy();
        mockReranker.setScores(MockRerankerServer.scores("借记卡", 0.90, "信用卡", 0.88));
        String ctx = newContext("mc-d1");
        int startLine = intentLog.lines().size();
        DriveResult first = client.send(ctx, null, "我要换卡");
        assertInputRequired(first);
        String cid = confirmationIdFrom(startLine).orElseThrow();
        assertThat(cid).as("应从候选结果里取到 confirmationId").isNotBlank();
        int failBefore = intentLog.count(TOOL_RESULT + "intent_match", "\"status\":\"FAILED\"",
                "intentId is outside the original candidates");
        int debitBefore = executions(debitLog, "replace_debit_card");
        int creditBefore = executions(creditLog, "replace_credit_card");

        String structured = "{\"intentId\":\"a2a:nonexistent:xxx\",\"confirmationId\":\"" + cid + "\"}";
        client.send(ctx, first.taskId(), structured);

        intentLog.awaitCount("MC-D1 越界 intentId 应拒绝", failBefore + 1, 30_000, TOOL_RESULT + "intent_match",
                "\"status\":\"FAILED\"", "intentId is outside the original candidates");
        assertThat(executions(debitLog, "replace_debit_card")).as("候选均未执行").isEqualTo(debitBefore);
        assertThat(executions(creditLog, "replace_credit_card")).isEqualTo(creditBefore);
    }

    @Test
    @Order(13)
    @DisplayName("MC-D2 confirmationId 不一致拒绝")
    void mc_d2_confirmationIdMismatchRejected() {
        ensureUserStrategy();
        mockReranker.setScores(MockRerankerServer.scores("借记卡", 0.90, "信用卡", 0.88));
        String ctx = newContext("mc-d2");
        DriveResult first = client.send(ctx, null, "我要换卡");
        assertInputRequired(first);
        int failBefore = intentLog.count(TOOL_RESULT + "intent_match", "\"status\":\"FAILED\"",
                "selection format or confirmationId is invalid");
        int debitBefore = executions(debitLog, "replace_debit_card");
        int creditBefore = executions(creditLog, "replace_credit_card");

        String structured = "{\"intentId\":\"" + DEBIT_ID + "\",\"confirmationId\":\"wrong-confirmation-id\"}";
        client.send(ctx, first.taskId(), structured);

        intentLog.awaitCount("MC-D2 confirmationId 不一致应拒绝", failBefore + 1, 30_000,
                TOOL_RESULT + "intent_match", "\"status\":\"FAILED\"", "selection format or confirmationId is invalid");
        assertThat(executions(debitLog, "replace_debit_card")).as("候选均未执行").isEqualTo(debitBefore);
        assertThat(executions(creditLog, "replace_credit_card")).isEqualTo(creditBefore);
    }

    @Test
    @Order(14)
    @DisplayName("MC-D3 消歧期间候选零执行（USER 分支）")
    void mc_d3_candidatesNotExecutedDuringDisambiguation() {
        ensureUserStrategy();
        mockReranker.setScores(MockRerankerServer.scores("借记卡", 0.90, "信用卡", 0.88));
        int debitBefore = executions(debitLog, "replace_debit_card");
        int creditBefore = executions(creditLog, "replace_credit_card");

        DriveResult result = client.send(newContext("mc-d3"), null, "我要换卡");

        assertInputRequired(result);
        assertThat(executions(debitLog, "replace_debit_card")).as("消歧（INPUT_REQUIRED）前候选零执行")
                .isEqualTo(debitBefore);
        assertThat(executions(creditLog, "replace_credit_card")).isEqualTo(creditBefore);
    }

    @Test
    @Order(15)
    @DisplayName("MC-D4 选择后仅执行所选候选")
    void mc_d4_onlySelectedCandidateExecutes() {
        ensureUserStrategy();
        mockReranker.setScores(MockRerankerServer.scores("借记卡", 0.90, "信用卡", 0.88));
        String ctx = newContext("mc-d4");
        DriveResult first = client.send(ctx, null, "我要换卡");
        assertInputRequired(first);
        int debitBefore = executions(debitLog, "replace_debit_card");
        int creditBefore = executions(creditLog, "replace_credit_card");

        DriveResult result = client.send(ctx, first.taskId(), "1");

        assertCompleted(result);
        assertThat(executions(debitLog, "replace_debit_card")).as("编号 1 选择第 1 候选（借记卡），仅执行所选")
                .isEqualTo(debitBefore + 1);
        assertThat(executions(creditLog, "replace_credit_card")).as("另一候选全程零执行").isEqualTo(creditBefore);
    }

    @Test
    @Order(16)
    @DisplayName("MC-D5 选择续接不重新匹配")
    void mc_d5_selectionResumeDoesNotRematch() {
        ensureUserStrategy();
        mockReranker.setScores(MockRerankerServer.scores("借记卡", 0.90, "信用卡", 0.88));
        String ctx = newContext("mc-d5");
        int rerankerBefore = rerankerCalls();
        DriveResult first = client.send(ctx, null, "我要换卡");
        assertInputRequired(first);
        int rerankerAfterFirst = rerankerCalls();
        // USER 策略首轮：intent_match 触发 Reranker 匹配（近分两候选）进入 AMBIGUOUS，随后 begin() 的
        // askUser 抛 ToolInterruptException 中断（INPUT_REQUIRED）。首轮 Reranker 恰好调用 1 次。
        assertThat(rerankerAfterFirst).as("首轮一次意图匹配").isEqualTo(rerankerBefore + 1);

        DriveResult result = client.send(ctx, first.taskId(), "2");

        assertCompleted(result);
        // 选择续接复用快照重建动作、不重新匹配。resume 时框架重放首轮未完成的 intent_match 工具调用
        // （checkpoint 恢复，同一 toolCallId），IntentRoutingRail 识别 pending 已恢复（WAITING_USER）后走
        // select() 而非 suite.resolve()，因此 Reranker 调用次数不增量（仍为 rerankerAfterFirst）。
        // 注意：intent_match 工具本身会被 checkpoint 重放 +1（BANK_DEMO_TOOL_CALL tool=intent_match 出现
        // 2 次），但那是框架重放未完成 tool call 的标准行为，语义是「选择」而非「重新匹配」；
        // 「不重新匹配」的正确指标是 Reranker 调用次数，而非 intent_match 工具调用次数。
        assertThat(rerankerCalls()).as("选择续接复用快照重建动作，不重新匹配、不增量 Reranker 调用")
                .isEqualTo(rerankerAfterFirst);
    }
}