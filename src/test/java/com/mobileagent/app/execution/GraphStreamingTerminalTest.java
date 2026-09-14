package com.mobileagent.app.execution;

import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.OverAllStateBuilder;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.mobileagent.app.data.StreamChunk;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class GraphStreamingTerminalTest {

    @Test
    void streamingCompleteCarriesPurchaseReceiptAndAcceptedResult() {
        StreamChunk chunk = GraphStreamingTerminal.fromState(state(Map.of(
                "_outputContent", "您的基金购买申请已受理。",
                "_summaryContent", "WEALTH_PURCHASE: ACCEPTED",
                "_businessType", "WEALTH_PURCHASE",
                "_businessResultCode", "ACCEPTED"
        )), "WEALTH_PURCHASE");

        assertThat(chunk.getContent()).contains("您的基金购买申请已受理");
        assertThat(chunk.getBusinessType()).isEqualTo("WEALTH_PURCHASE");
        assertThat(chunk.getBusinessResultCode()).isEqualTo("ACCEPTED");
        assertThat(chunk.toWorkflowOutput().getContent()).contains("您的基金购买申请已受理");
        assertThat(chunk.toWorkflowOutput().getBusinessResultCode()).isEqualTo("ACCEPTED");
    }

    @Test
    void doesNotInventBusinessSuccessWhenStateHasOnlyText() {
        StreamChunk chunk = GraphStreamingTerminal.fromState(state(Map.of(
                "_outputContent", "请选择扣款账户"
        )), "WEALTH_PURCHASE");

        assertThat(chunk.getContent()).isEqualTo("请选择扣款账户");
        assertThat(chunk.getBusinessResultCode()).isNull();
    }

    private static OverAllState state(Map<String, Object> data) {
        KeyStrategyFactory strategies = () -> {
            Map<String, KeyStrategy> values = new LinkedHashMap<>();
            data.keySet().forEach(key -> values.put(key, new ReplaceStrategy()));
            return values;
        };
        return OverAllStateBuilder.builder()
                .withKeyStrategies(strategies.apply())
                .withData(data)
                .build();
    }
}
