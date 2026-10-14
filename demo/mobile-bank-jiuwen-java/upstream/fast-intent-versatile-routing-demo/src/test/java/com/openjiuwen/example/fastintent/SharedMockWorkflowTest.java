/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.example.fastintent.matcher.VersatileIntentEventExtractor;
import com.openjiuwen.example.handoff.mock.FastIntentMockWorkflows;
import com.openjiuwen.example.handoff.mock.MockControllerController;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Exercises the original controller directly, including unchanged legacy branches.
 */
class SharedMockWorkflowTest {
    private final MockControllerController controller = new MockControllerController();

    private String response(String agent, String session, String query) throws Exception {
        String body = new ObjectMapper().writeValueAsString(Map.of("inputs", Map.of("query", query)));
        var response = controller.mockVersatile(agent, session, body);
        var output = new ByteArrayOutputStream();
        response.getBody().writeTo(output);
        return output.toString(StandardCharsets.UTF_8);
    }

    @Test
    void originalL1AndL2BranchesKeepTheirWireFormat() throws Exception {
        assertThat(response(MockControllerController.L1_AGENT_ID, "legacy-local", "普通请求")).contains("一级本地业务答案",
                "node_finished", "ABCDEResponseNode");
        assertThat(response(MockControllerController.L2_AGENT_ID, "legacy-remote", "普通请求")).contains("二级本域业务答案：机票已预订");
        assertThat(response(MockControllerController.L2_AGENT_ID, "legacy-interrupt", "补充信息"))
                .contains("need_user_input", "请补充入住日期", "tok-123");
        assertSignal(response(MockControllerController.L2_AGENT_ID, "legacy-signal", "退回"));
    }

    @Test
    void originalL1ReturnJourneyStillChangesOnlyOnSecondInvocation() throws Exception {
        String first = response(MockControllerController.L1_AGENT_ID, "legacy-bounce", "退回");
        assertThat(new VersatileIntentEventExtractor("意图返回").extract(first)).isEqualTo("3");
        assertThat(response(MockControllerController.L1_AGENT_ID, "legacy-bounce", "退回")).contains("一级本地业务答案")
                .doesNotContain("\"summary\":\"3\"");
    }

    @Test
    void fastIntentUsesTheOriginalEchoThenSummaryFormat() throws Exception {
        for (String query : List.of("查余额", "我要转账", "我要定酒店")) {
            String result = response(FastIntentMockWorkflows.INTENT, UUID.randomUUID().toString(), query);
            assertThat(result).contains("\"event\":\"message\"", "\"node_name\":\"意图返回\"", "workflow_finished");
            assertThat(new VersatileIntentEventExtractor("意图返回").extract(result))
                    .isEqualTo(query.contains("余额") ? "BALANCE" : query.contains("转账") ? "TRANSFER" : "HOTEL");
        }
    }

    @Test
    void fastIntentIgnoresNegatedOldIntent() throws Exception {
        Map<String, String> cases = Map.of("不查余额了，先转账吧", "TRANSFER", "不要转账了，查余额", "BALANCE", "不想订酒店了，查余额", "BALANCE",
                "别查余额", "UNKNOWN");
        for (Map.Entry<String, String> entry : cases.entrySet()) {
            String result = response(FastIntentMockWorkflows.INTENT, UUID.randomUUID().toString(), entry.getKey());
            assertThat(new VersatileIntentEventExtractor("意图返回").extract(result)).isEqualTo(entry.getValue());
        }
    }

    @Test
    void fastIntentDoesNotChooseAKeywordPriorityForMultipleTargets() throws Exception {
        for (String query : List.of("我想先查余额，然后再转账", "同时转账并订酒店", "查余额、转账和订酒店")) {
            String result = response(FastIntentMockWorkflows.INTENT, UUID.randomUUID().toString(), query);
            assertThat(new VersatileIntentEventExtractor("意图返回").extract(result)).isEqualTo("UNKNOWN");
        }
    }

    @Test
    void cardAliasesSelectTheCorrectBalance() throws Exception {
        for (String selection : List.of("1234", "尾号为1234", "第一个", "第一张", "第1个", "选第一个", "查询第一张卡的余额")) {
            String session = UUID.randomUUID().toString();
            assertThat(response(FastIntentMockWorkflows.BALANCE, session, "查余额"))
                    .contains(FastIntentMockWorkflows.BALANCE_PROMPT).doesNotContain("100元");
            assertThat(response(FastIntentMockWorkflows.BALANCE, session, selection)).contains("1234", "100元");
        }
        for (String selection : List.of("5678", "第二个", "第二张", "第2张卡")) {
            String session = UUID.randomUUID().toString();
            response(FastIntentMockWorkflows.BALANCE, session, "查余额");
            assertThat(response(FastIntentMockWorkflows.BALANCE, session, selection)).contains("5678", "200元");
        }
    }

    @Test
    void invalidCardChoicesEmitDownstreamSummaryNotAnUpstreamEnvelope() throws Exception {
        for (String selection : List.of("9999", "123", "第三个", "1234或者5678", "第一个和第二个", "我要定酒店", "我要转账")) {
            String session = UUID.randomUUID().toString();
            response(FastIntentMockWorkflows.BALANCE, session, "查余额");
            assertSignal(response(FastIntentMockWorkflows.BALANCE, session, selection));
        }
    }

    @Test
    void fourDigitAccountThenMoneyHasTwoDistinctStages() throws Exception {
        for (String amount : List.of("100", "100.50", "100元", "100块钱", "一百元", "十二点五元", "转100元", "￥25.5", "0")) {
            String session = UUID.randomUUID().toString();
            assertThat(response(FastIntentMockWorkflows.TRANSFER, session, "转账"))
                    .contains(FastIntentMockWorkflows.ACCOUNT_PROMPT).doesNotContain("或改问余额");
            assertThat(response(FastIntentMockWorkflows.TRANSFER, session, "0000"))
                    .contains(FastIntentMockWorkflows.AMOUNT_PROMPT).doesNotContain("不执行交易");
            assertThat(response(FastIntentMockWorkflows.TRANSFER, session, amount)).contains("0000", amount, "不执行交易")
                    .doesNotContain("need_user_input");
        }
    }

    @Test
    void invalidInputsAtEitherTransferStageEmitSignal() throws Exception {
        for (String input : List.of("123", "12345", "收款账号1234", "不知道", "我要查余额", "我要订酒店")) {
            String session = UUID.randomUUID().toString();
            response(FastIntentMockWorkflows.TRANSFER, session, "转账");
            assertSignal(response(FastIntentMockWorkflows.TRANSFER, session, input));
        }
        for (String input : List.of("不知道", "第一个", "我要定酒店", "订100元的酒店")) {
            String session = UUID.randomUUID().toString();
            response(FastIntentMockWorkflows.TRANSFER, session, "转账");
            response(FastIntentMockWorkflows.TRANSFER, session, "1234");
            assertSignal(response(FastIntentMockWorkflows.TRANSFER, session, input));
        }
    }

    private static void assertSignal(String result) {
        assertThat(result)
                .contains("\"event\":\"message\"", "\"summary\":\"不在范围\"", "\"node_name\":\"不在范围\"",
                        "\"is_finished\":true")
                .doesNotContain("versatile_handoff_not_in_scope", "\"event\":\"node_finished\"");
    }
}
