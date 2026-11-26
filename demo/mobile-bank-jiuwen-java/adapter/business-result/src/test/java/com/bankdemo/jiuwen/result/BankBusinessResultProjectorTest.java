/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.bankdemo.jiuwen.result;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.example.bankintent.agent.BankTools;
import com.openjiuwen.service.spec.dto.BusinessOperationResult;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Task 2 RED/GREEN：真实工具成功投影。
 *
 * <p>投影只接受**真实工具返回值**；形状规则不满足一律不产出，
 * 不允许「缺字段也当成功」「失败也当成功」「未注册工具靠名字猜」。</p>
 */
class BankBusinessResultProjectorTest {

    private final BankBusinessResultProjector projector = new BankBusinessResultProjector();

    @Test
    @DisplayName("真实 query_balance 的 COMPLETED 结果可投影，且码源为 TOOL_STATUS")
    void realBalanceCompletedIsProjected() {
        Tool balance = BankTools.balance();
        Object actual = invoke(balance, Map.of("account", "工资卡"));

        Optional<BusinessOperationResult> projected = projector.fromExecutedTool(
                "op-1", "call-1", 1, BankTools.BALANCE, actual);

        assertThat(projected).as("真实余额查询成功应可投影").isPresent();
        BusinessOperationResult result = projected.get();
        assertThat(result.toolName()).isEqualTo(BankTools.BALANCE);
        assertThat(result.outcome()).isEqualTo("COMPLETED");
        assertThat(result.resultCode()).isEqualTo("COMPLETED");
        assertThat(result.codeSource()).isEqualTo("TOOL_STATUS");
        assertThat(result.receiptKind()).isEqualTo("DEMO_QUERY_RESULT");
        assertThat(result.receipt())
                .as("receipt 只能含白名单字段，不得携带账号")
                .containsKeys("balance", "currency")
                .doesNotContainKey("account");
        assertThat(result.operationId()).isEqualTo("op-1");
        assertThat(result.toolCallId()).isEqualTo("call-1");
        assertThat(result.attempt()).isEqualTo(1);
    }

    @Test
    @DisplayName("未注册工具不投影（不靠名字猜）")
    void unregisteredToolIsNotProjected() {
        Map<String, Object> shaped = Map.of("status", "COMPLETED", "balance", 1, "currency", "CNY");
        assertThat(projector.fromExecutedTool("op", "call", 1, "not_registered_tool", shaped)).isEmpty();
        assertThat(projector.fromExecutedTool("op", "call", 1, BankTools.ASK_USER, shaped)).isEmpty();
        assertThat(projector.fromExecutedTool("op", "call", 1, BankTools.CALCULATOR, shaped)).isEmpty();
    }

    @Test
    @DisplayName("缺数值或缺币种不投影")
    void missingRequiredFieldsIsNotProjected() {
        Map<String, Object> noBalance = new LinkedHashMap<>();
        noBalance.put("status", "COMPLETED");
        noBalance.put("account", "工资卡");
        noBalance.put("currency", "CNY");
        assertThat(projector.fromExecutedTool("op", "call", 1, BankTools.BALANCE, noBalance)).isEmpty();

        Map<String, Object> nullCurrency = new LinkedHashMap<>();
        nullCurrency.put("status", "COMPLETED");
        nullCurrency.put("account", "工资卡");
        nullCurrency.put("balance", 100.0);
        nullCurrency.put("currency", null);
        assertThat(projector.fromExecutedTool("op", "call", 1, BankTools.BALANCE, nullCurrency)).isEmpty();
    }

    @Test
    @DisplayName("ok=false 冲突投影为 FAILED（失败不能看起来像成功，也不能被丢弃）")
    void failureConflictIsProjectedAsFailure() {
        Map<String, Object> conflicting = new LinkedHashMap<>();
        conflicting.put("status", "COMPLETED");
        conflicting.put("ok", false);
        conflicting.put("code", "REMOTE_UNAVAILABLE");
        conflicting.put("account", "工资卡");
        conflicting.put("balance", 100.0);
        conflicting.put("currency", "CNY");
        BusinessOperationResult projected = projector
                .fromExecutedTool("op", "call", 1, BankTools.BALANCE, conflicting)
                .orElseThrow();
        assertThat(projected.outcome()).as("精确 ok=false + 非空 code 是可证明的失败").isEqualTo("FAILED");
        assertThat(projected.resultCode()).isEqualTo("REMOTE_UNAVAILABLE");
        assertThat(projected.codeSource()).isEqualTo("TOOL_CODE");
        assertThat(projected.receiptKind()).as("失败没有成功回执").isNull();
    }

    @Test
    @DisplayName("非 COMPLETED 状态不投影")
    void nonCompletedStatusIsNotProjected() {
        Map<String, Object> pending = new LinkedHashMap<>();
        pending.put("status", "PENDING");
        pending.put("account", "工资卡");
        pending.put("balance", 100.0);
        pending.put("currency", "CNY");
        assertThat(projector.fromExecutedTool("op", "call", 1, BankTools.BALANCE, pending)).isEmpty();
    }

    @Test
    @DisplayName("合法 0 是正控：余额为 0 仍可投影")
    void legalZeroIsProjected() {
        Map<String, Object> zero = new LinkedHashMap<>();
        zero.put("status", "COMPLETED");
        zero.put("account", "空账户");
        zero.put("balance", 0.0);
        zero.put("currency", "CNY");

        Optional<BusinessOperationResult> projected =
                projector.fromExecutedTool("op-zero", "call-zero", 1, BankTools.BALANCE, zero);

        assertThat(projected).as("0 是合法值，不是缺值").isPresent();
        assertThat(projected.get().receipt()).containsEntry("balance", 0.0);
    }

    @Test
    @DisplayName("非 Map 结果不投影")
    void nonMapResultIsNotProjected() {
        assertThat(projector.fromExecutedTool("op", "call", 1, BankTools.BALANCE, "COMPLETED")).isEmpty();
        assertThat(projector.fromExecutedTool("op", "call", 1, BankTools.BALANCE, null)).isEmpty();
        assertThat(projector.fromExecutedTool("op", "call", 1, BankTools.BALANCE, List.of("x"))).isEmpty();
    }

    @Test
    @DisplayName("转账与购买成功同样可投影，并携带真实回执单号")
    void transferAndPurchaseAreProjected() {
        Object transfer = invoke(BankTools.transfer(), Map.of("recipient", "张三", "amount", 100));
        Optional<BusinessOperationResult> transferProjected =
                projector.fromExecutedTool("op-t", "call-t", 1, BankTools.TRANSFER, transfer);
        assertThat(transferProjected).isPresent();
        assertThat(transferProjected.get().receipt()).containsEntry("transferId", "TR-DEMO-0001");
        assertThat(transferProjected.get().receipt())
                .as("receipt 不得携带收款人")
                .doesNotContainKey("recipient");
        assertThat(transferProjected.get().receiptKind())
                .as("演示资金操作只用合同批准的 kind")
                .isEqualTo("DEMO_SIMULATION_RESULT");

        Object purchase = invoke(BankTools.wealthPurchase(), Map.of("product", "稳盈90天", "amount", 1000));
        Optional<BusinessOperationResult> purchaseProjected =
                projector.fromExecutedTool("op-p", "call-p", 1, BankTools.WEALTH_PURCHASE, purchase);
        assertThat(purchaseProjected).isPresent();
        assertThat(purchaseProjected.get().receipt()).containsEntry("purchaseId", "WP-DEMO-0001");
    }

    @Test
    @DisplayName("字符串金额 / NaN / Infinity 一律不投影")
    void malformedNumbersAreNotProjected() {
        Map<String, Object> stringAmount = new LinkedHashMap<>();
        stringAmount.put("status", "COMPLETED");
        stringAmount.put("recipient", "张三");
        stringAmount.put("amount", "100");
        stringAmount.put("currency", "CNY");
        stringAmount.put("transferId", "TR-DEMO-0001");
        assertThat(projector.fromExecutedTool("op", "call", 1, BankTools.TRANSFER, stringAmount)).isEmpty();

        Map<String, Object> nan = new LinkedHashMap<>();
        nan.put("status", "COMPLETED");
        nan.put("account", "工资卡");
        nan.put("balance", Double.NaN);
        nan.put("currency", "CNY");
        assertThat(projector.fromExecutedTool("op", "call", 1, BankTools.BALANCE, nan)).isEmpty();

        Map<String, Object> infinity = new LinkedHashMap<>();
        infinity.put("status", "COMPLETED");
        infinity.put("account", "工资卡");
        infinity.put("balance", Double.POSITIVE_INFINITY);
        infinity.put("currency", "CNY");
        assertThat(projector.fromExecutedTool("op", "call", 1, BankTools.BALANCE, infinity)).isEmpty();
    }

    @Test
    @DisplayName("推荐类无合同批准的 receiptKind，不投影")
    void recommendationIsNotProjected() {
        Object recommendation = invoke(BankTools.wealthRecommendation(), Map.of("query", "推荐理财"));
        assertThat(projector.fromExecutedTool("op", "call", 1, BankTools.WEALTH_RECOMMEND, recommendation))
                .as("没有获批的 receiptKind 就不产出投影，而不是临时造一个")
                .isEmpty();
    }

    @Test
    @DisplayName("产品解读只接收正向共享知识命中，并只保留受控字段")
    void productExplanationRequiresPositiveSharedKnowledge() {
        Map<String, Object> hit = Map.ofEntries(
                Map.entry("status", "COMPLETED"),
                Map.entry("sourceTool", "shared_product_knowledge"),
                Map.entry("retrievalOutcome", "HIT"),
                Map.entry("businessOutcome", "HIT"),
                Map.entry("evidenceSource", "RAG_KNOWLEDGE_BASE"),
                Map.entry("product_code", "WLB-WJ"),
                Map.entry("document_id", "doc-1"),
                Map.entry("source_version", "src-v3"),
                Map.entry("message", "raw retrieved text"));
        var projected = projector.fromExecutedTool("op-explain", "call-explain", 1,
                BankBusinessResultBindings.SHARED_PRODUCT_KNOWLEDGE, hit).orElseThrow();

        assertThat(projected.receiptKind()).isEqualTo("DEMO_PRODUCT_EXPLANATION_RESULT_V1");
        assertThat(projected.toolName()).isEqualTo("shared_product_knowledge");
        assertThat(projected.receipt()).containsEntry("product_code", "WLB-WJ")
                .containsEntry("document_id", "doc-1")
                .containsEntry("source_version", "src-v3")
                .containsOnlyKeys("product_code", "document_id", "source_version");

        Map<String, Object> fallback = new LinkedHashMap<>(hit);
        fallback.put("retrievalOutcome", "EMPTY");
        fallback.put("businessOutcome", "FALLBACK_HIT");
        fallback.put("evidenceSource", "PRODUCT_CATALOG");
        assertThat(projector.fromExecutedTool("op-explain", "call-explain", 1,
                BankBusinessResultBindings.SHARED_PRODUCT_KNOWLEDGE, fallback)).isEmpty();
        fallback.put("retrievalOutcome", "HIT");
        assertThat(projector.fromExecutedTool("op-explain", "call-explain", 1,
                BankBusinessResultBindings.SHARED_PRODUCT_KNOWLEDGE, fallback)).isEmpty();
        hit = new LinkedHashMap<>(hit);
        hit.put("document_id", "doc-1\n");
        assertThat(projector.fromExecutedTool("op-explain", "call-explain", 1,
                BankBusinessResultBindings.SHARED_PRODUCT_KNOWLEDGE, hit)).isEmpty();
    }

    /** Invoke a real BankTools tool through its public invoke path. */
    private static Object invoke(Tool tool, Map<String, Object> inputs) {
        try {
            return tool.invoke(inputs);
        } catch (Exception e) {
            throw new IllegalStateException("tool invoke failed: " + tool.getCard().getName(), e);
        }
    }
}
