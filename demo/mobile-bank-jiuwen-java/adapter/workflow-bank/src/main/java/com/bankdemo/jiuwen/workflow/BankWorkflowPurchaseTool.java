/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.example.bankintent.agent.BankTools;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 购买工具的 adapter 侧包装：把「扣款账户」和「幂等键」变成真正的执行参数，并按幂等键派生订单号。
 *
 * <p>为什么需要包装：{@code purchase_wealth} 的 schema 由 {@code bank-acceptance-demo-common 0.1.2}
 * 提供，声明 {@code additionalProperties:false} 且只有 product/amount；编排层多传字段会被
 * {@code LocalFunction} 的 schema 校验拦下。上游源码已把这两个参数做成可选参数，但闭包仓里装的
 * 仍是接缝前的 jar，所以 adapter 以自己的扩展 schema 声明参数，调用上游时只回传它认识的字段，
 * 再在结果里补齐 account 与 purchaseId。上游 jar 重新安装后，包装层自动透传这两个参数，
 * 订单号公式两边一致（{@code WP-} + 幂等键 SHA-256 前 12 位大写十六进制），结果不变。</p>
 *
 * <p>兼容性：旧调用方只传 product/amount 时结果与原来逐字一致（含 {@code WP-DEMO-0001}）。</p>
 */
final class BankWorkflowPurchaseTool {

    /** 扣款账户执行参数。 */
    static final String ACCOUNT = "account";
    /** 幂等键执行参数；同一键重复提交得到同一订单号。 */
    static final String IDEMPOTENCY_KEY = "idempotencyKey";
    private static final String DEFAULT_ACCOUNT = "当前账户";

    private BankWorkflowPurchaseTool() { }

    /** @return 带扩展 schema 的购买工具，执行时仍调用上游 {@code BankTools.wealthPurchase()} */
    static Tool extended() {
        Tool upstream = BankTools.wealthPurchase();
        Map<String, Object> upstreamParams = upstream.getCard().getInputParams();
        Map<String, Object> properties = new LinkedHashMap<>();
        if (upstreamParams.get("properties") instanceof Map<?, ?> raw) {
            raw.forEach((key, value) -> properties.put(String.valueOf(key), value));
        }
        boolean nativeAccount = properties.containsKey(ACCOUNT);
        boolean nativeIdempotency = properties.containsKey(IDEMPOTENCY_KEY);
        properties.put(ACCOUNT, Map.of("type", "string", "description", "扣款账户标签；为空时按当前会话账户"));
        properties.put(IDEMPOTENCY_KEY, Map.of("type", "string",
                "description", "幂等键；提供时按其派生订单号，同键同号"));
        Map<String, Object> extendedParams = new LinkedHashMap<>(upstreamParams);
        extendedParams.put("properties", properties);
        ToolCard card = ToolCard.builder()
                .id(upstream.getCard().getId())
                .name(upstream.getCard().getName())
                .description(upstream.getCard().getDescription())
                .inputParams(extendedParams)
                .build();
        return new LocalFunction(card, inputs -> {
            long startedNanos = System.nanoTime();
            String outcome = "error";
            try {
                Map<String, Object> delegate = new LinkedHashMap<>();
                delegate.put("product", inputs.get("product"));
                delegate.put("amount", inputs.get("amount"));
                if (nativeAccount && inputs.get(ACCOUNT) != null) {
                    delegate.put(ACCOUNT, inputs.get(ACCOUNT));
                }
                if (nativeIdempotency && inputs.get(IDEMPOTENCY_KEY) != null) {
                    delegate.put(IDEMPOTENCY_KEY, inputs.get(IDEMPOTENCY_KEY));
                }
                Object enriched = enrich(invokeUpstream(upstream, delegate), inputs);
                outcome = BankWorkflowTools.isErrorEnvelope(enriched, "FAILED") ? "error" : "success";
                return enriched;
            } finally {
                long elapsedNanos = Math.max(0L, System.nanoTime() - startedNanos);
                WorkflowLifecycleMeters meters = WorkflowLifecycleMeters.activeOrNoop();
                meters.recordToolExecution(BankTools.WEALTH_PURCHASE, outcome);
                meters.recordExternalDependency("bank_core", outcome, elapsedNanos);
            }
        });
    }

    static Tool explicitOnly() {
        return new LocalFunction(extended().getCard(), inputs -> {
            throw new FundPurchaseSkill.Rejected("PURCHASE_PREVIEW_BINDING_INVALID");
        });
    }

    /** Bound to one server-side preview and a confirmation turn, never to user-supplied IDs. */
    static Tool shared(FundPurchaseSkill skill, FundPurchaseSkill.Preview preview, String session, String key) {
        return new LocalFunction(extended().getCard(), inputs -> {
            long started = System.nanoTime();
            String outcome = "error";
            try {
                if (preview == null || !preview.offer.product().equals(inputs.get("product"))
                        || !(inputs.get("amount") instanceof Number amount)
                        || preview.offer.amount().compareTo(new java.math.BigDecimal(amount.toString())) != 0
                        || !preview.account.label().equals(inputs.get(ACCOUNT))
                        || key == null || !key.equals(inputs.get(IDEMPOTENCY_KEY))) {
                    throw new FundPurchaseSkill.Rejected("PURCHASE_PREVIEW_BINDING_INVALID");
                }
                var receipt = skill.submit(preview, session);
                outcome = "success";
                return receipt;
            } finally {
                var meters = WorkflowLifecycleMeters.activeOrNoop();
                meters.recordToolExecution(BankTools.WEALTH_PURCHASE, outcome);
                meters.recordExternalDependency("bank_core", outcome, Math.max(0L, System.nanoTime() - started));
            }
        });
    }

    private static Object invokeUpstream(Tool upstream, Map<String, Object> inputs) {
        try {
            return upstream.invoke(inputs);
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException("PURCHASE_TOOL_EXECUTION_FAILED", failure);
        }
    }

    /** 在工具结果上补齐扣款账户与订单号；不让编排层从会话文本里拼装交易身份。 */
    private static Object enrich(Object result, Map<String, Object> inputs) {
        if (!(result instanceof Map<?, ?> raw)) {
            return result;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        raw.forEach((key, value) -> body.put(String.valueOf(key), value));
        if (!body.containsKey(ACCOUNT)) {
            String account = inputs.get(ACCOUNT) instanceof String label && !label.isBlank()
                    ? label : DEFAULT_ACCOUNT;
            body.put(ACCOUNT, account);
        }
        String key = inputs.get(IDEMPOTENCY_KEY) instanceof String value ? value.trim() : "";
        if (!key.isEmpty()) {
            body.put("purchaseId", purchaseId(key));
        } else if (!(body.get("purchaseId") instanceof String)) {
            body.put("purchaseId", purchaseId(""));
        }
        return body;
    }

    /**
     * 订单号规则：{@code WP-} + 幂等键 SHA-256 前 12 位大写十六进制；无幂等键回落到旧演示常量。
     * 与上游 {@code BankTools.purchaseId} 同式。
     */
    static String purchaseId(String idempotencyKey) {
        String key = idempotencyKey == null ? "" : idempotencyKey.trim();
        if (key.isEmpty()) {
            return "WP-DEMO-0001";
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(12);
            for (int index = 0; index < 6; index++) {
                hex.append(String.format("%02X", digest[index]));
            }
            return "WP-" + hex;
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("PURCHASE_ID_ALGORITHM_UNAVAILABLE", unavailable);
        }
    }
}
