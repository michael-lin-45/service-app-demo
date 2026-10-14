/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent.acceptance;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.openjiuwen.example.bankintent.acceptance.support.A2aEventCollector;
import com.openjiuwen.example.bankintent.acceptance.support.A2aHttpProbe;
import com.openjiuwen.example.bankintent.acceptance.support.A2aServiceClient;
import com.openjiuwen.example.bankintent.acceptance.support.DriveResult;
import com.openjiuwen.example.bankintent.acceptance.support.LogTailProbe;
import com.openjiuwen.example.bankintent.acceptance.support.SutStack;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * FEAT-020 DeepAgent 意图匹配与下游调用委托 —— 验收测试。
 *
 * <p>以真实部署的五服务 {@code bank-intent-acceptance-demo} 为 SUT，{@link SutStack} 按 README
 * 顺序拉起五个 Spring Boot Jar（四个业务 Agent 先就绪，再启动 IntentBankRouter），随后只经
 * IntentBankRouter 的公开面（{@code /.well-known/agent-card.json}、{@code /a2a/}）驱动 A1~H1
 * 共 28 个场景，配合 {@link LogTailProbe} 对服务日志做结构化断言（真实 LLM + 真实 Reranker）。
 *
 * <p><b>前置条件</b>（阻断项）：</p>
 * <ol>
 *   <li>已在 demo 根目录完成 {@code mvn package}（产出五服务 fat jar）；</li>
 *   <li>已把 {@code application-intent_local-example.yml} 复制为
 *       {@code application-intent_local.yml} 并填入真实 LLM / Reranker 凭据；</li>
 *   <li>被测 {@code agent-core-java} ≥ {@code 0.1.14.post1}（含 issue #124 流式重复执行修复，见
 *       附录 B / H1），否则 D3/D5/E2/G2/G3/H1 会因已知 Core 缺陷而非 FEAT-020 自身问题批量 FAIL。</li>
 * </ol>
 *
 * <p>断言分层：终态、日志计数（含「恰好一次」执行）、结构化字段为硬层；确认/追问文案关键词为弱层。
 * 日志类断言采用「前后计数差」而非绝对计数，以适配五个服务在整轮测试中共享同一份日志。</p>
 *
 * @since 0.1.0
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("feat-020")
class BankIntentAcceptanceTest {
    private static final String INTENT_URL = "http://127.0.0.1:18200";
    private static final String BALANCE_URL = "http://127.0.0.1:18201";
    private static final String TRANSFER_URL = "http://127.0.0.1:18202";
    private static final String WEALTH_ADVISOR_URL = "http://127.0.0.1:18203";
    private static final String WEALTH_PURCHASE_URL = "http://127.0.0.1:18204";

    private static final String EXEC = "BANK_DEMO_EXECUTION tool=";
    private static final String TOOL_CALL = "BANK_DEMO_TOOL_CALL tool=";
    private static final String TOOL_RESULT = "BANK_DEMO_TOOL_RESULT tool=";

    private static final String FALLBACK_REPLY = "未匹配到可执行的银行业务或本地能力，请补充说明。";

    private SutStack stack;
    private A2aServiceClient client;
    private LogTailProbe intentLog;
    private LogTailProbe balanceLog;
    private LogTailProbe transferLog;
    private LogTailProbe wealthAdvisorLog;
    private LogTailProbe wealthPurchaseLog;
    private LogTailProbe generalAssistantLog;

    @BeforeAll
    void startSut() {
        Path root = Path.of(System.getProperty("bankintent.sut.root", "..")).toAbsolutePath().normalize();
        stack = new SutStack(root);
        stack.startAll();
        client = new A2aServiceClient(INTENT_URL);
        intentLog = new LogTailProbe(stack.logFile("intent"));
        balanceLog = new LogTailProbe(stack.logFile("balance"));
        transferLog = new LogTailProbe(stack.logFile("transfer"));
        wealthAdvisorLog = new LogTailProbe(stack.logFile("wealth-advisor"));
        wealthPurchaseLog = new LogTailProbe(stack.logFile("wealth-purchase"));
        generalAssistantLog = new LogTailProbe(stack.logFile("general-assistant"));
    }

    @AfterAll
    void stopSut() {
        stack.close();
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

    private static void assertCompleted(DriveResult result) {
        assertThat(result.state()).as("应 COMPLETED，事件=%s", result.rawText())
                .isEqualTo(DriveResult.TaskState.COMPLETED);
    }

    private static void assertInputRequired(DriveResult result) {
        assertThat(result.state()).as("应 INPUT_REQUIRED，事件=%s", result.rawText())
                .isEqualTo(DriveResult.TaskState.INPUT_REQUIRED);
    }

    // ==========================================================================
    // A 组：Agent Card 与意图目录
    // ==========================================================================

    @Test
    @DisplayName("A1 入口 Agent Card 只暴露路由 Skill")
    void a1_entryCardOnlyExposesRoutingSkill() {
        JsonNode card = A2aHttpProbe.agentCard(INTENT_URL);
        assertThat(A2aHttpProbe.skillIds(card)).containsExactly("route_bank_intent");
        assertThat(A2aHttpProbe.skillIds(card))
                .doesNotContain("query_balance", "execute_transfer", "recommend_wealth", "purchase_wealth");
    }

    @Test
    @DisplayName("A2 四个业务 Agent Card Skill 真实性")
    void a2_businessAgentCardsDeclareTheirSkills() {
        assertCardSkill(BALANCE_URL, "query_balance");
        assertCardSkill(TRANSFER_URL, "execute_transfer");
        assertCardSkill(WEALTH_ADVISOR_URL, "recommend_wealth");
        assertCardSkill(WEALTH_PURCHASE_URL, "purchase_wealth");
    }

    @Test
    @DisplayName("A3 意图目录初始化可观测")
    void a3_intentCatalogInitializationObservable() {
        // 弱断言：入口启动日志非空即可观察意图目录初始化轨迹。
        // 精确的目录初始化日志标记（4 远端 Skill + 3 custom intent + 1 fallback）需在真实运行后钉住，
        // 本验收口径不臆造日志文本。
        assertThat(intentLog.lines()).as("入口启动日志应非空").isNotEmpty();
    }

    @Test
    @DisplayName("A4 模型侧只可见 intent_match 及既有本地控制 Tool")
    void a4_modelOnlySeesIntentMatch() {
        DriveResult result = client.send(newContext("a4"), null, "查询我的账户余额");
        assertCompleted(result);
        // 触发一次请求后，入口日志不得出现模型直接调用业务 Tool 的记录——
        // 业务 Tool 名只应出现在下游业务 Agent 自身的执行日志里。
        for (String tool : List.of("query_balance", "execute_transfer", "recommend_wealth", "purchase_wealth")) {
            assertThat(intentLog.count(TOOL_CALL + tool))
                    .as("入口模型侧不应直接调用 %s", tool)
                    .isZero();
        }
    }

    @Test
    @DisplayName("A5 目标不可调用不影响目录初始化")
    void a5_targetUnavailableDoesNotBlockCatalogInit() {
        // FEAT-020 §2.2：runtime 实例可调用性不作为目录初始化成功强依赖。
        // 停掉 balance 后重启入口，restart 的 waitForHealth 就绪即证明目录初始化未因目标不可用而失败。
        stack.stop("balance");
        try {
            stack.restart("intent");
            // 真正发起对 balance 的调用时才返回调用失败；精确终态/文案取决于 restart 后 balance 的
            // Agent Card 是否仍在目录缓存，需真实模型 SIT 首跑后钉住（见 §9 验证边界）。
            DriveResult result = client.send(newContext("a5"), null, "查询我的账户余额");
            assertThat(result.anyContains(FALLBACK_REPLY))
                    .as("目标不可用不得改写为本地 fallback 兜底话术，帧=%s", result.rawText()).isFalse();
        } finally {
            stack.restart("balance");
        }
    }

    // ==========================================================================
    // B 组：本地意图路由
    // ==========================================================================

    @Test
    @DisplayName("B1 计算器本地路由")
    void b1_calculatorLocalRouting() {
        int before = executions(intentLog, "bank_calculator");
        int delegateBefore = intentLog.count("a2a_delegate");
        DriveResult result = client.send(newContext("b1"), null, "帮我计算 6 * 7");
        assertCompleted(result);
        assertThat(result.anyContains("42")).as("结果应含 42").isTrue();
        assertThat(executions(intentLog, "bank_calculator")).as("calculator 恰好执行 1 次").isEqualTo(before + 1);
        assertThat(intentLog.count("a2a_delegate")).as("不产生 a2a_delegate").isEqualTo(delegateBefore);
    }

    @Test
    @DisplayName("B2 日期本地路由")
    void b2_currentDateLocalRouting() {
        int before = executions(intentLog, "current_date");
        DriveResult result = client.send(newContext("b2"), null, "今天是几号");
        assertCompleted(result);
        LocalDate today = LocalDate.now();
        String iso = today.toString();
        String zh = today.getYear() + "年" + today.getMonthValue() + "月" + today.getDayOfMonth() + "日";
        assertThat(result.anyContains(iso) || result.anyContains(zh)).as("结果应含当天日期").isTrue();
        assertThat(executions(intentLog, "current_date")).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("B3 天气本地路由")
    void b3_weatherLocalRouting() {
        int before = executions(intentLog, "weather_query");
        DriveResult result = client.send(newContext("b3"), null, "深圳天气怎么样");
        assertCompleted(result);
        assertThat(result.anyContains("深圳")).isTrue();
        assertThat(executions(intentLog, "weather_query")).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("B4 本地 FinishAction fallback 扩展回归")
    void b4_fallbackFinishActionForcesTerminal() {
        int fallbackBefore = intentLog.count(TOOL_RESULT + "intent_match", "\"status\":\"FALLBACK\"",
                "\"intentId\":\"bank-intent-fallback\"");
        int balanceBefore = executions(balanceLog, "query_balance");
        int transferBefore = executions(transferLog, "execute_transfer");
        int advisorBefore = executions(wealthAdvisorLog, "recommend_wealth");
        int purchaseBefore = executions(wealthPurchaseLog, "purchase_wealth");

        DriveResult result = client.send(newContext("b4"), null, "请帮我写一首关于星空的诗");
        assertCompleted(result);
        // FinishAction 经 requestForceFinish 强制结束，兜底话术原文不经模型二次转述 → 可做强断言。
        assertThat(result.anyContains(FALLBACK_REPLY)).as("答复应精确等于兜底话术").isTrue();
        assertThat(intentLog.count(TOOL_RESULT + "intent_match", "\"status\":\"FALLBACK\"",
                "\"intentId\":\"bank-intent-fallback\"")).isEqualTo(fallbackBefore + 1);
        // fallback 不得调用任何业务 Agent
        assertThat(executions(balanceLog, "query_balance")).isEqualTo(balanceBefore);
        assertThat(executions(transferLog, "execute_transfer")).isEqualTo(transferBefore);
        assertThat(executions(wealthAdvisorLog, "recommend_wealth")).isEqualTo(advisorBefore);
        assertThat(executions(wealthPurchaseLog, "purchase_wealth")).isEqualTo(purchaseBefore);
    }

    @Test
    @DisplayName("B5 计算器非法算式（真实模型 SIT 观察）")
    void b5_invalidCalculatorExpression() {
        DriveResult result = client.send(newContext("b5"), null, "帮我计算苹果乘以香蕉");
        assertCompleted(result);
        // 合规分支二选一：命中 calculator 如实返回 INVALID_INPUT，或语义未达阈值走 fallback。
        assertThat(result.anyContains("INVALID_INPUT") || result.anyContains(FALLBACK_REPLY))
                .as("非法算式应返回 INVALID_INPUT 或走 fallback，帧=%s", result.rawText())
                .isTrue();
    }

    @Test
    @DisplayName("B6 远端 fallback Agent 命中")
    void b6_remoteFallbackAgentHit() {
        // 切换到远端 fallback 配置变体：fallback 结果函数返回 a2a_delegate 委托到兜底 Agent。
        // restart 会截断 intent 日志，故以下断言基于全新日志（不依赖前后计数基线）。
        stack.restartIntentWithFallbackTarget("general-assistant-agent");
        try {
            DriveResult result = client.send(newContext("b6"), null, "请帮我写一首关于星空的诗");
            assertCompleted(result);
            // 远端 fallback 走 routeInvokeAction 重写 ToolCall 不调用 writeResult，
            // 故不产本地 FinishAction 的 FALLBACK ToolResult
            assertThat(intentLog.count(TOOL_RESULT + "intent_match", "\"status\":\"FALLBACK\"",
                    "\"intentId\":\"bank-intent-fallback\"")).as("远端 fallback 不应产本地 FALLBACK ToolResult").isZero();
            // 不再返回本地 FinishAction 兜底话术，而是远端 fallback Agent 的真实回答。
            assertThat(result.anyContains(FALLBACK_REPLY))
                    .as("远端 fallback 不应返回本地 FinishAction 兜底话术，帧=%s", result.rawText()).isFalse();
            // 入口形成 a2a_delegate 并委托到 general-assistant-agent。
            assertThat(intentLog.count("a2a_delegate")).as("入口应出现 a2a_delegate").isGreaterThanOrEqualTo(1);
            assertThat(intentLog.count("general-assistant-agent"))
                    .as("委托目标应为 general-assistant-agent").isGreaterThanOrEqualTo(1);
            // 兜底 Agent 侧应产生处理日志（弱断言，精确执行 marker 首跑后钉住）。
            assertThat(generalAssistantLog.lines()).as("兜底 Agent 应产生处理日志").isNotEmpty();
            // 返回 fallback Agent 真实业务结果（弱断言含诗类关键词，真实模型 SIT 观察后钉住精确断言）。
            assertThat(result.anyContains("星") || result.anyContains("诗"))
                    .as("应返回远端 fallback Agent 的真实回答，帧=%s", result.rawText()).isTrue();
        } finally {
            stack.restartIntentWithFallbackTarget("");
        }
    }

    @Test
    @DisplayName("B7 fallback Agent 调用失败如实传播")
    void b7_remoteFallbackFailurePropagates() {
        stack.restartIntentWithFallbackTarget("general-assistant-agent");
        try {
            // 停掉兜底 Agent，使 fallback 委托目标在调用阶段不可达。
            stack.stop("general-assistant");
            try {
                DriveResult result = client.send(newContext("b7"), null, "请帮我写一首关于星空的诗");
                // 如实返回调用阶段失败：不改写为本地 fallback 兜底话术、不再次 fallback、不自动改选。
                assertThat(result.anyContains(FALLBACK_REPLY))
                        .as("fallback 目标调用失败不得改写为本地兜底话术，帧=%s", result.rawText()).isFalse();
                assertThat(intentLog.count("general-assistant-agent"))
                        .as("失败应可关联到 general-assistant-agent 委托目标").isGreaterThanOrEqualTo(1);
            } finally {
                stack.restart("general-assistant");
            }
        } finally {
            stack.restartIntentWithFallbackTarget("");
        }
    }

    // ==========================================================================
    // C 组：下游调用委托
    // ==========================================================================

    @Test
    @DisplayName("C1 余额查询路由到 BalanceAgent")
    void c1_balanceRoutingToBalanceAgent() {
        int balanceBefore = executions(balanceLog, "query_balance");
        int delegateBefore = intentLog.count("a2a_delegate");
        int agentRefBefore = intentLog.count("balance-agent");

        DriveResult result = client.send(newContext("c1"), null, "查询我的账户余额");
        assertCompleted(result);
        assertThat(result.anyContains("12800")).as("结果应含余额 12800").isTrue();
        assertThat(executions(balanceLog, "query_balance")).isEqualTo(balanceBefore + 1);
        assertThat(intentLog.count("a2a_delegate")).as("入口应出现 a2a_delegate").isGreaterThanOrEqualTo(delegateBefore + 1);
        assertThat(intentLog.count("balance-agent"))
                .as("委托目标应为 balance-agent")
                .isGreaterThanOrEqualTo(agentRefBefore + 1);
    }

    @Test
    @DisplayName("C2 理财推荐路由到 WealthAdvisorAgent")
    void c2_wealthRecommendationRouting() {
        int before = executions(wealthAdvisorLog, "recommend_wealth");
        DriveResult result = client.send(newContext("c2"), null, "推荐一款稳健的三个月理财");
        assertCompleted(result);
        assertThat(result.anyContains("稳盈90天")).isTrue();
        assertThat(executions(wealthAdvisorLog, "recommend_wealth")).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("C3 唯一最终结果、无二次路由")
    void c3_singleIntentMatchNoSecondRouting() {
        int matchBefore = intentMatchCalls();
        int delegateBefore = intentLog.count(TOOL_CALL + "a2a_delegate");
        DriveResult result = client.send(newContext("c3"), null, "查询我的账户余额");
        assertCompleted(result);
        // 单次业务请求只产生一次 intent_match ToolCall（会话视图），无额外的二次路由决策。
        assertThat(intentMatchCalls()).as("单次请求只匹配一次").isEqualTo(matchBefore + 1);
        assertThat(intentLog.count(TOOL_CALL + "a2a_delegate"))
                .as("单次请求只产生一次 a2a_delegate ToolCall")
                .isEqualTo(delegateBefore + 1);
    }

    @Test
    @DisplayName("C4 下游调用委托进入标准 Task 生命周期")
    void c4_delegationFollowsStandardTaskLifecycle() {
        DriveResult result = client.send(newContext("c4"), null, "查询我的账户余额");
        assertCompleted(result);
        A2aEventCollector collector = new A2aEventCollector(result);
        assertThat(collector.stateSequence())
                .as("状态应收束为 SUBMITTED → WORKING → COMPLETED")
                .containsSubsequence("TASK_STATE_SUBMITTED", "TASK_STATE_WORKING", "TASK_STATE_COMPLETED");
    }

    @Test
    @Tag("manual")
    @DisplayName("C5 下游调用运行期宕机故障注入（@Tag(\"manual\")，补充手段非唯一）")
    void c5_downstreamFailurePropagates() {
        // 故障注入：停掉 balance-agent 后发起余额查询。
        // NOTE #145 修复后语义：下游失败不再把 Task 状态标 FAILED，而是 COMPLETED +
        // 明确失败提示 + businessSuccess=false；故断言 COMPLETED + 提示，并断言不被改写为 fallback。
        // finally 恢复 balance，避免后续场景（如 H1）被停服的 balance 污染。
        String ctx = newContext("c5");
        stack.stop("balance");
        try {
            DriveResult result = client.send(ctx, null, "查询我的账户余额");
            assertCompleted(result);
            assertThat(result.anyContains("当前服务暂时不可用"))
                    .as("应返回明确失败提示，帧=%s", result.rawText()).isTrue();
            assertThat(result.anyContains(FALLBACK_REPLY)).as("不得改写为 fallback").isFalse();
        } finally {
            stack.restart("balance");
        }
    }

    @Test
    @DisplayName("C6 调用准备失败如实传播（稳定自动化）")
    void c6_callPreparationFailurePropagates() {
        // 把 balance-agent 的目标 URL 重定向到不可达端口（无需运行期停服，稳定可复现），
        // 区别于 C5 的运行期停服故障注入。精确终态/文案需真实模型 SIT 首跑后钉住（见 §9）。
        stack.restartIntentWithEnv(Map.of("BALANCE_AGENT_URL", "http://127.0.0.1:19999"));
        try {
            DriveResult result = client.send(newContext("c6"), null, "查询我的账户余额");
            // 调用准备失败如实传播：不改写为本地 fallback、不自动改选其他 Agent。
            assertThat(result.anyContains(FALLBACK_REPLY))
                    .as("调用准备失败不得改写为 fallback 兜底话术，帧=%s", result.rawText()).isFalse();
        } finally {
            stack.restartIntentWithEnv(Map.of());
        }
    }

    // ==========================================================================
    // D 组：确认型中断
    // ==========================================================================

    @Test
    @DisplayName("D1 转账信息追问")
    void d1_transferAsksForDetails() {
        int before = executions(transferLog, "execute_transfer");
        DriveResult result = client.send(newContext("d1"), null, "我要转账");
        assertInputRequired(result);
        assertThat(executions(transferLog, "execute_transfer")).as("追问阶段未执行转账").isEqualTo(before);
    }

    @Test
    @DisplayName("D2 转账续接补充收款人")
    void d2_transferResumeAsksForAmount() {
        String ctx = newContext("d2");
        DriveResult first = client.send(ctx, null, "我要转账");
        assertInputRequired(first);
        DriveResult second = client.send(ctx, first.taskId(), "收款人是李四");
        assertInputRequired(second);
    }

    @Test
    @DisplayName("D3 转账确认后执行且仅执行一次")
    void d3_transferExecutesOnceAfterConfirmation() {
        int before = executions(transferLog, "execute_transfer");
        String ctx = newContext("d3");
        DriveResult first = client.send(ctx, null, "我要转账");
        assertInputRequired(first);
        DriveResult second = client.send(ctx, first.taskId(), "收款人是李四");
        assertInputRequired(second);
        DriveResult third = client.send(ctx, first.taskId(), "金额是200元");
        assertInputRequired(third);
        assertThat(third.anyContains("确认")).isTrue();
        DriveResult fourth = client.send(ctx, first.taskId(), "确认");
        assertCompleted(fourth);
        assertThat(fourth.anyContains("李四")).isTrue();
        assertThat(fourth.anyContains("200")).isTrue();
        assertThat(executions(transferLog, "execute_transfer")).as("确认后恰好执行 1 次").isEqualTo(before + 1);
    }

    @Test
    @DisplayName("D4 理财购买追问与确认文案")
    void d4_wealthPurchaseAsksConfirmation() {
        DriveResult result = client.send(newContext("d4"), null, "购买一万元稳盈90天");
        assertInputRequired(result);
        assertThat(result.anyContains("稳盈90天")).isTrue();
        assertThat(result.anyContains("10000")).isTrue();
    }

    @Test
    @DisplayName("D5 理财购买确认后执行")
    void d5_wealthPurchaseExecutesAfterConfirmation() {
        int before = executions(wealthPurchaseLog, "purchase_wealth");
        String ctx = newContext("d5");
        DriveResult first = client.send(ctx, null, "购买一万元稳盈90天");
        assertInputRequired(first);
        assertThat(executions(wealthPurchaseLog, "purchase_wealth")).as("确认前未执行").isEqualTo(before);
        DriveResult second = client.send(ctx, first.taskId(), "确认");
        assertCompleted(second);
        assertThat(executions(wealthPurchaseLog, "purchase_wealth")).isEqualTo(before + 1);
    }

    @Test
    @DisplayName("D6 确认阶段用户取消")
    void d6_confirmationCancelled() {
        int before = executions(transferLog, "execute_transfer");
        String ctx = newContext("d6");
        DriveResult first = client.send(ctx, null, "给张三转100元");
        assertInputRequired(first);
        DriveResult second = client.send(ctx, first.taskId(), "取消");
        assertCompleted(second);
        assertThat(second.anyContains("取消")).as("结果应含取消类关键词").isTrue();
        assertThat(executions(transferLog, "execute_transfer")).as("取消后不执行").isEqualTo(before);
    }

    @Test
    @DisplayName("D7 确认阶段模糊输入重新追问")
    void d7_ambiguousConfirmationReasks() {
        int before = executions(transferLog, "execute_transfer");
        String ctx = newContext("d7");
        DriveResult first = client.send(ctx, null, "给张三转100元");
        assertInputRequired(first);
        DriveResult second = client.send(ctx, first.taskId(), "我再想想");
        assertInputRequired(second);
        assertThat(second.anyContains("请明确回复确认或取消")).as("应追加硬编码重问文案").isTrue();
        assertThat(executions(transferLog, "execute_transfer")).isEqualTo(before);
    }

    // ==========================================================================
    // E 组：中断期间意图变化
    // ==========================================================================

    @Test
    @DisplayName("E1 转账追问期间切换为理财购买")
    void e1_intentChangeDuringTransfer() {
        String ctx = newContext("e1");
        DriveResult first = client.send(ctx, null, "给王五转50元");
        assertInputRequired(first);
        DriveResult second = client.send(ctx, first.taskId(), "改为购买1000元稳盈90天理财");
        assertInputRequired(second);
        assertThat(second.anyContains("稳盈90天")).isTrue();
        assertThat(second.anyContains("1000")).isTrue();
    }

    @Test
    @DisplayName("E2 确认新意图后原任务未执行")
    void e2_newIntentExecutedOriginalAbandoned() {
        int transferBefore = executions(transferLog, "execute_transfer");
        int purchaseBefore = executions(wealthPurchaseLog, "purchase_wealth");
        String ctx = newContext("e2");
        DriveResult first = client.send(ctx, null, "给王五转50元");
        assertInputRequired(first);
        DriveResult second = client.send(ctx, first.taskId(), "改为购买1000元稳盈90天理财");
        assertInputRequired(second);
        DriveResult third = client.send(ctx, first.taskId(), "确认");
        assertCompleted(third);
        assertThat(third.anyContains("稳盈90天")).isTrue();
        assertThat(third.anyContains("1000")).isTrue();
        assertThat(executions(transferLog, "execute_transfer")).as("原转账任务未执行").isEqualTo(transferBefore);
        assertThat(executions(wealthPurchaseLog, "purchase_wealth")).isEqualTo(purchaseBefore + 1);
    }

    @Test
    @DisplayName("E3 意图变化未产生冗余匹配")
    void e3_noRedundantMatchOnIntentChange() {
        int matchBefore = intentMatchCalls();
        String ctx = newContext("e3");
        DriveResult first = client.send(ctx, null, "给王五转50元");
        assertInputRequired(first);
        client.send(ctx, first.taskId(), "改为购买1000元稳盈90天理财");
        client.send(ctx, first.taskId(), "确认");
        // 全程恰好两次匹配：初始转账 1 次 + 变化后重新匹配 1 次。
        assertThat(intentMatchCalls()).as("确认/追问续接不重复触发匹配").isEqualTo(matchBefore + 2);
    }

    // ==========================================================================
    // F 组：同会话语义指代
    // ==========================================================================

    @Test
    @DisplayName("F1 引用同会话前一轮推荐结果")
    void f1_semanticReferenceWithinConversation() {
        String ctx = newContext("f1");
        DriveResult first = client.send(ctx, null, "推荐一款稳健的三个月理财");
        assertCompleted(first);
        assertThat(first.anyContains("稳盈90天")).isTrue();
        // 同 contextId 发起新任务（不带 taskId），语义指代「刚才推荐的第一个产品」。
        DriveResult second = client.send(ctx, null, "购买刚才推荐的第一个产品，投入5000元");
        assertInputRequired(second);
        assertThat(second.anyContains("稳盈90天")).isTrue();
        assertThat(second.anyContains("5000")).isTrue();
    }

    @Test
    @DisplayName("F2 指代解析后确认执行")
    void f2_semanticReferenceConfirmedAndExecuted() {
        int before = executions(wealthPurchaseLog, "purchase_wealth");
        String ctx = newContext("f2");
        DriveResult first = client.send(ctx, null, "推荐一款稳健的三个月理财");
        assertCompleted(first);
        DriveResult second = client.send(ctx, null, "购买刚才推荐的第一个产品，投入5000元");
        assertInputRequired(second);
        DriveResult third = client.send(ctx, second.taskId(), "确认");
        assertCompleted(third);
        assertThat(third.anyContains("稳盈90天")).isTrue();
        assertThat(third.anyContains("5000")).isTrue();
        assertThat(executions(wealthPurchaseLog, "purchase_wealth")).isEqualTo(before + 1);
    }

    // ==========================================================================
    // G 组：多任务规划
    // ==========================================================================

    @Test
    @DisplayName("G1 多目标转账先建计划")
    void g1_multiTargetTransferPlansFirst() {
        String ctx = newContext("g1");
        int todoBefore = intentLog.count(TOOL_CALL + "todo_create");
        int matchBefore = intentMatchCalls();
        int logStart = intentLog.lines().size();

        DriveResult first = client.send(ctx, null, "给张三和李四各转100元");
        assertInputRequired(first);
        A2aEventCollector collector = new A2aEventCollector(first);
        assertThat(collector.hasArtifact("bank_plan_progress")).as("应出现 bank_plan_progress Artifact").isTrue();
        assertThat(collector.ordered("bank_plan_progress", "TASK_STATE_INPUT_REQUIRED")).isTrue();
        assertThat(first.anyContains("当前执行第 1/2 步")).isTrue();
        assertThat(first.anyContains("给张三")).isTrue();
        assertThat(first.anyContains("给李四")).isTrue();
        // 入口日志先 todo_create 再 intent_match（本场景开始之后的相对顺序）
        assertThat(intentLog.orderedAfter(logStart, TOOL_CALL + "todo_create", TOOL_CALL + "intent_match"))
                .as("应先 todo_create 再 intent_match").isTrue();
        assertThat(intentLog.count(TOOL_CALL + "todo_create")).isGreaterThanOrEqualTo(todoBefore + 1);
        assertThat(intentMatchCalls()).isGreaterThanOrEqualTo(matchBefore + 1);
    }

    @Test
    @DisplayName("G2 逐笔确认与单任务路由")
    void g2_perTransferConfirmationAndSingleTaskRouting() {
        int transferBefore = executions(transferLog, "execute_transfer");
        int zhangBefore = transferLog.count(EXEC + "execute_transfer", "recipient=张三", "amount=100");
        int liBefore = transferLog.count(EXEC + "execute_transfer", "recipient=李四", "amount=100");
        int matchBefore = intentMatchCalls();

        String ctx = newContext("g2");
        DriveResult first = client.send(ctx, null, "给张三和李四各转100元");
        assertInputRequired(first);
        DriveResult second = client.send(ctx, first.taskId(), "确认");
        assertInputRequired(second);
        assertThat(second.anyContains("第 1/2 步已完成")).isTrue();
        assertThat(second.anyContains("当前执行第 2/2 步")).isTrue();
        DriveResult third = client.send(ctx, first.taskId(), "确认");
        assertCompleted(third);

        assertThat(executions(transferLog, "execute_transfer")).as("两笔转账共执行 2 次")
                .isEqualTo(transferBefore + 2);
        assertThat(transferLog.count(EXEC + "execute_transfer", "recipient=张三", "amount=100"))
                .isEqualTo(zhangBefore + 1);
        assertThat(transferLog.count(EXEC + "execute_transfer", "recipient=李四", "amount=100"))
                .isEqualTo(liBefore + 1);
        assertThat(intentMatchCalls()).as("逐笔单任务路由，两次独立 intent_match").isEqualTo(matchBefore + 2);
    }

    @Test
    @DisplayName("G3 计划汇总结果无串线")
    void g3_planSummaryNoCrossContamination() {
        String ctx = newContext("g3");
        DriveResult first = client.send(ctx, null, "给张三和李四各转100元");
        assertInputRequired(first);
        DriveResult second = client.send(ctx, first.taskId(), "确认");
        assertInputRequired(second);
        DriveResult third = client.send(ctx, first.taskId(), "确认");
        assertCompleted(third);
        assertThat(third.anyContains("张三")).as("汇总应含张三").isTrue();
        assertThat(third.anyContains("李四")).as("汇总应含李四").isTrue();
        assertThat(third.anyContains("100")).as("两笔金额 100 均保留").isTrue();
    }

    // ==========================================================================
    // H 组：回归看守
    // ==========================================================================

    @Test
    @DisplayName("H1 非流式 LocalFunction 单次执行回归看守")
    void h1_localFunctionSingleExecutionGuard() {
        int calculatorBefore = executions(intentLog, "bank_calculator");
        DriveResult calc = client.send(newContext("h1-calc"), null, "帮我计算 6 * 7");
        assertCompleted(calc);
        assertThat(executions(intentLog, "bank_calculator"))
                .as("calculator 应恰好执行 1 次（出现 2 次即命中 agent-core-java issue #124）")
                .isEqualTo(calculatorBefore + 1);

        int balanceBefore = executions(balanceLog, "query_balance");
        DriveResult balance = client.send(newContext("h1-balance"), null, "查询我的账户余额");
        assertCompleted(balance);
        assertThat(executions(balanceLog, "query_balance"))
                .as("query_balance 应恰好执行 1 次")
                .isEqualTo(balanceBefore + 1);
    }

    // ==========================================================================
    // 私有辅助
    // ==========================================================================

    private static void assertCardSkill(String url, String expectedSkillId) {
        JsonNode card = A2aHttpProbe.agentCard(url);
        assertThat(A2aHttpProbe.skillIds(card)).as("%s 的 skill 列表", url).containsExactly(expectedSkillId);
        JsonNode skill = card.path("skills").get(0);
        assertThat(skill.path("description").asText()).as("%s 的 skill description 非空", url).isNotBlank();
        assertThat(skill.path("examples").size()).as("%s 的 skill examples 非空", url).isPositive();
    }
}
