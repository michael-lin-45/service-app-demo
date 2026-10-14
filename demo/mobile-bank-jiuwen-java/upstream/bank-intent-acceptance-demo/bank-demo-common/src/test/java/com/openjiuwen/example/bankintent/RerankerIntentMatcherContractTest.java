/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.bankintent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.intent.api.IntentSuite;
import com.openjiuwen.agents.intent.initializer.DefaultIntentInitializer;
import com.openjiuwen.agents.intent.matcher.RerankerIntentMatcher;
import com.openjiuwen.agents.intent.model.CustomIntentRegistration;
import com.openjiuwen.agents.intent.model.IntentCatalogInput;
import com.openjiuwen.agents.intent.model.IntentDecisionStatus;
import com.openjiuwen.agents.intent.model.IntentSuiteConfig;
import com.openjiuwen.agents.intent.model.ReturnAction;
import com.openjiuwen.core.retrieval.reranker.Reranker;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * FEAT-020 {@code RerankerIntentMatcher} SPI 异常兜底补充测试（单元测试，落在 bank-demo-common）。
 *
 * <p>对应测试计划 §9.3 新增的 S-O1~S-O2。钉住 matcher 对 reranker 故障的兜底：reranker 抛
 * {@code BaseError | IllegalArgumentException} 或返回 null 时，均应包装为 {@code IntentMatchException}
 * 并由 suite 转 FAILED，不得误判为未匹配或触发 fallback。
 */
class RerankerIntentMatcherContractTest {
    @Test
    void rerankerExceptionIsWrappedAsFailed() {
        IntentSuite suite = suiteWithReranker((query, candidates, topK) -> {
            throw new IllegalArgumentException("reranker defect");
        });
        suite.replaceCatalog(catalog());

        assertThat(suite.resolve(Map.of("semantic", "x"), Map.of()).status())
                .as("reranker 抛异常应包装为 IntentMatchException 并转 FAILED")
                .isEqualTo(IntentDecisionStatus.FAILED);
    }

    @Test
    void rerankerNullResultIsFailed() {
        IntentSuite suite = suiteWithReranker((query, candidates, topK) -> null);
        suite.replaceCatalog(catalog());

        assertThat(suite.resolve(Map.of("semantic", "x"), Map.of()).status())
                .as("reranker 返回 null 应抛 IntentMatchException 并转 FAILED")
                .isEqualTo(IntentDecisionStatus.FAILED);
    }

    private static IntentSuite suiteWithReranker(Reranker reranker) {
        IntentSuiteConfig config = IntentSuiteConfig.builder().matchThreshold(0.65D).build();
        return IntentSuite.builder(config)
                .initializer(new DefaultIntentInitializer())
                .matcher(new RerankerIntentMatcher(reranker))
                .build();
    }

    private static IntentCatalogInput catalog() {
        return new IntentCatalogInput(List.of(),
                List.of(new CustomIntentRegistration("intent", "intent description",
                        context -> new ReturnAction("ok"))), null);
    }
}
