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
import com.openjiuwen.agents.intent.model.IntentDecision;
import com.openjiuwen.agents.intent.model.IntentDecisionStatus;
import com.openjiuwen.agents.intent.model.IntentSuiteConfig;
import com.openjiuwen.agents.intent.model.ReturnAction;
import com.openjiuwen.agents.intent.spi.IntentResultFunction;
import com.openjiuwen.core.retrieval.common.RetrievalResult;
import com.openjiuwen.core.retrieval.reranker.Reranker;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * FEAT-020 运行时契约补充测试（单元测试，落在 bank-demo-common）。
 *
 * <p>对应测试计划 §9.3 新增的 S-L1~S-L3。覆盖 Reranker 阈值边界语义（§2.4 MUST「有效阈值」的
 * 比较算子）与并发 resolve 的结果关联（§2.5 MUST「调用结果关联」）。均为防御正确钉桩，期望 PASS。
 */
class IntentSuiteRuntimeContractTest {
    private static final IntentResultFunction RETURN_OK = context -> new ReturnAction("ok");

    // ---------------------------------------------------------------------------------------------
    // S-L1：Reranker 阈值边界（score == matchThreshold 的 >= 语义）
    // ---------------------------------------------------------------------------------------------

    /**
     * S-L1：score 恰好等于 matchThreshold 时命中，钉住 {@code top.score() >= threshold} 的闭区间语义。
     */
    @Test
    void scoreEqualThresholdMatchesByInclusiveComparison() {
        IntentSuite suite = suiteWithReranker(
                (query, candidates, topK) -> List.of(rescored(candidates.get(0), 0.65D)));
        suite.replaceCatalog(new IntentCatalogInput(List.of(),
                List.of(new CustomIntentRegistration("intent", "intent description", RETURN_OK)), null));

        IntentDecision decision = suite.resolve(Map.of("semantic", "query"), Map.of());

        assertThat(decision.status())
                .as("score == threshold 应命中（>= 闭区间语义）")
                .isEqualTo(IntentDecisionStatus.MATCHED);
    }

    /**
     * S-L1 对照：score 略低于 matchThreshold 不命中（无 fallback 时转 UNMATCHED）。
     */
    @Test
    void scoreBelowThresholdDoesNotMatch() {
        IntentSuite suite = suiteWithReranker(
                (query, candidates, topK) -> List.of(rescored(candidates.get(0), 0.64D)));
        suite.replaceCatalog(new IntentCatalogInput(List.of(),
                List.of(new CustomIntentRegistration("intent", "intent description", RETURN_OK)), null));

        IntentDecision decision = suite.resolve(Map.of("semantic", "query"), Map.of());

        assertThat(decision.status())
                .as("score < threshold 应不命中，且无 fallback 时转 UNMATCHED")
                .isEqualTo(IntentDecisionStatus.UNMATCHED);
    }

    // ---------------------------------------------------------------------------------------------
    // S-L2：并发 resolve 结果关联（不同 semantic 的结果不回串）
    // ---------------------------------------------------------------------------------------------

    /**
     * S-L2：多个不同 semantic 并发 resolve 时，每个结果函数收到的 semantic 与其 selectedIntent
     * 严格对应，不跨线程串线。
     *
     * @throws Exception
     *            future.get 超时或执行异常
     */
    @Test
    void concurrentResolvesDoNotCrossContaminateSemanticAndIntent() throws Exception {
        int count = 40;
        ConcurrentMap<String, String> semanticToIntent = new ConcurrentHashMap<>();
        IntentResultFunction balance = recordingResult(semanticToIntent, "balance-ok");
        IntentResultFunction transfer = recordingResult(semanticToIntent, "transfer-ok");
        IntentSuite suite = IntentSuite.builder(IntentSuiteConfig.defaults())
                .initializer(new DefaultIntentInitializer())
                .matcher(context -> {
                    String id = context.routingSemantic().startsWith("balance") ? "balance" : "transfer";
                    return context.catalogSnapshot().initializedIntents().matchableIntents().stream()
                            .filter(intent -> intent.id().equals(id)).limit(1).toList();
                })
                .build();
        suite.replaceCatalog(new IntentCatalogInput(List.of(), List.of(
                new CustomIntentRegistration("balance", "balance description", balance),
                new CustomIntentRegistration("transfer", "transfer description", transfer)), null));

        ExecutorService pool = new ThreadPoolExecutor(8, 8, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<IntentDecision>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                String semantic = (i % 2 == 0 ? "balance" : "transfer") + "-req-" + i;
                futures.add(pool.submit(() -> {
                    start.await();
                    return suite.resolve(Map.of("semantic", semantic), Map.of());
                }));
            }
            start.countDown();
            for (Future<IntentDecision> future : futures) {
                assertThat(future.get(30, TimeUnit.SECONDS).status())
                        .as("所有并发 resolve 均应命中各自意图")
                        .isEqualTo(IntentDecisionStatus.MATCHED);
            }
        } finally {
            pool.shutdownNow();
        }

        for (int i = 0; i < count; i++) {
            String semantic = (i % 2 == 0 ? "balance" : "transfer") + "-req-" + i;
            String expected = i % 2 == 0 ? "balance" : "transfer";
            assertThat(semanticToIntent.get(semantic))
                    .as("semantic %s 应关联到意图 %s，不得跨线程串线", semantic, expected)
                    .isEqualTo(expected);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------------------------------------

    private static IntentResultFunction recordingResult(ConcurrentMap<String, String> semanticToIntent,
            String resultValue) {
        return context -> {
            semanticToIntent.put(context.routingSemantic(), context.selectedIntent().orElseThrow().id());
            return new ReturnAction(resultValue);
        };
    }

    private static IntentSuite suiteWithReranker(Reranker reranker) {
        IntentSuiteConfig config = IntentSuiteConfig.builder().matchThreshold(0.65D).build();
        return IntentSuite.builder(config)
                .initializer(new DefaultIntentInitializer())
                .matcher(new RerankerIntentMatcher(reranker))
                .build();
    }

    private static RetrievalResult rescored(RetrievalResult candidate, double score) {
        return new RetrievalResult(candidate.getText(), score, candidate.getMetadata(),
                candidate.getDocId(), candidate.getChunkId());
    }
}
