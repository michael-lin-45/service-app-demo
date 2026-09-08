package com.mobileagent.app.observability.trace;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;

class GraphNodeIoProjectionTest {

    static Stream<Arguments> everyL2GraphBusinessKeys() {
        return Stream.of(
                Arguments.of("TransferGraph", List.of(
                        "transfer.receiver", "transfer.amount", "transfer.purpose",
                        "_latestUserInput", "_question", "_paramName",
                        "_outputContent", "_summaryContent", "_outputType", "_isFinal",
                        "_extractResult")),
                Arguments.of("BillQueryGraph", List.of(
                        "bill.timePeriod", "bill.expenseType",
                        "_outputContent", "_summaryContent")),
                Arguments.of("AccountBalanceGraph", List.of(
                        "_outputContent", "_summaryContent", "_outputType", "_isFinal")),
                Arguments.of("WealthFilterGraph", List.of(
                        "wealthFilter_riskLevel", "wealthFilter_productType", "wealthFilter_focusArea",
                        "_outputContent", "_summaryContent")),
                Arguments.of("WealthRecommendGraph", List.of(
                        "wealthRecommend_riskLevel", "wealthRecommend_investGoal",
                        "recommend_result", "_outputContent", "_summaryContent")),
                Arguments.of("WealthInterpretGraph", List.of(
                        "wealthInterpret.productName", "_outputContent", "_summaryContent")),
                Arguments.of("PortfolioCompareGraph", List.of(
                        "compare.product1", "compare.product2",
                        "_outputContent", "_summaryContent")),
                Arguments.of("RiskAssessmentGraph", List.of(
                        "risk.ageRange", "risk.incomeStability",
                        "risk.investmentExperience", "risk.lossTolerance",
                        "_outputContent", "_summaryContent")),
                Arguments.of("WealthPurchaseGraph", List.of(
                        "fundPurchase.fundName", "fundPurchase.amount",
                        "fundPurchase.orderId", "confirmation_result",
                        "risk.ageRange", "_outputContent", "_summaryContent")));
    }

    @ParameterizedTest(name = "{0} 业务键全部进入投影")
    @MethodSource("everyL2GraphBusinessKeys")
    void projectsEveryL2GraphBusinessKey(String graph, List<String> keys) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put(GraphLifecycleListener.EXECUTION_ID_KEY, "run-" + graph);
        state.put("messages", List.of("DO_NOT_DUMP"));
        state.put("_sessionId", "sess-hidden");
        state.put("_cancelSignal", true);
        state.put("streaming_output", "Flux<ChatResponse>");
        for (String key : keys) {
            state.put(key, graph + ":" + key);
        }

        String json = GraphTraceLifecycleListener.compactStateJson(state);
        for (String key : keys) {
            assertThat(json).as("%s key %s", graph, key).contains(key).contains(graph + ":" + key);
        }
        assertThat(json)
                .doesNotContain("DO_NOT_DUMP")
                .doesNotContain("_sessionId")
                .doesNotContain("_cancelSignal")
                .doesNotContain("streaming_output")
                .doesNotContain("run-" + graph);
    }

    @Test
    void newGraphFollowingConventionsDoesNotNeedListenerEdit() {
        assertThat(GraphNodeIoProjection.include("_extractResult")).isTrue();
        assertThat(GraphNodeIoProjection.include("loan.applyAmount")).isTrue();
        assertThat(GraphNodeIoProjection.include("cardFilter_level")).isTrue();
        assertThat(GraphNodeIoProjection.include("advisor_result")).isTrue();
        assertThat(GraphNodeIoProjection.include("orch_status")).isTrue();
        assertThat(GraphNodeIoProjection.include("wealth_result")).isTrue();
    }

    @Test
    void neverProjectsInternalOrBareTransferLeftovers() {
        assertThat(GraphNodeIoProjection.include("messages")).isFalse();
        assertThat(GraphNodeIoProjection.include("streaming_output")).isFalse();
        assertThat(GraphNodeIoProjection.include("_sessionId")).isFalse();
        assertThat(GraphNodeIoProjection.include("_cancelSignal")).isFalse();
        assertThat(GraphNodeIoProjection.include("__internal")).isFalse();
        assertThat(GraphNodeIoProjection.include("receiver")).isFalse();
        assertThat(GraphNodeIoProjection.include("amount")).isFalse();
        assertThat(GraphNodeIoProjection.include("purpose")).isFalse();
    }

    @Test
    void registerGraphKeysMergesCustomKeysAndSkipsInternal() {
        GraphNodeIoProjection.registerGraphKeys(Set.of(
                "messages",
                "_sessionId",
                "oddBusinessKey",
                "fundPurchase.authId"));
        assertThat(GraphNodeIoProjection.include("fundPurchase.authId")).isTrue();
        assertThat(GraphNodeIoProjection.include("oddBusinessKey")).isTrue();
        assertThat(GraphNodeIoProjection.include("messages")).isFalse();
        assertThat(GraphNodeIoProjection.include("neverRegisteredOddKey")).isFalse();
    }
}
