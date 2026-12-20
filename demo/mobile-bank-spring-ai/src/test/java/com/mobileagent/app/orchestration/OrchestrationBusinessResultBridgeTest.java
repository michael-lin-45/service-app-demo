package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.OverAllStateBuilder;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.data.WorkflowOutput;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class OrchestrationBusinessResultBridgeTest {

    @Test
    void preservesAcceptedBusinessResultAcrossTheOrchestrationSummaryBoundary() {
        Map<String, Object> mutableState = new LinkedHashMap<>();
        WorkflowOutput output = WorkflowOutput.completed(
                "WEALTH_PURCHASE", "submitted", "status=ACCEPTED",
                "WEALTH_PURCHASE", "ACCEPTED");

        OrchestrationBusinessResultBridge.write(mutableState, output);
        OverAllState state = state(mutableState);
        StreamChunk finalChunk = OrchestrationBusinessResultBridge.attach(
                StreamChunk.complete("ORCHESTRATION", "submitted"), state);

        assertThat(finalChunk.getBusinessType()).isEqualTo("WEALTH_PURCHASE");
        assertThat(finalChunk.getBusinessResultCode()).isEqualTo("ACCEPTED");
    }

    @Test
    void doesNotInventAResultWhenTheSubgraphDidNotProvideOne() {
        Map<String, Object> mutableState = new LinkedHashMap<>();
        OrchestrationBusinessResultBridge.write(
                mutableState, WorkflowOutput.completed("WEALTH_FILTER", "products"));

        StreamChunk finalChunk = OrchestrationBusinessResultBridge.attach(
                StreamChunk.complete("ORCHESTRATION", "products"), state(mutableState));

        assertThat(finalChunk.getBusinessType()).isNull();
        assertThat(finalChunk.getBusinessResultCode()).isNull();
    }

    private static OverAllState state(Map<String, Object> data) {
        KeyStrategyFactory strategies = () -> {
            Map<String, KeyStrategy> values = new LinkedHashMap<>();
            values.put(OrchestrationStateKeys.LAST_BUSINESS_TYPE, new ReplaceStrategy());
            values.put(OrchestrationStateKeys.LAST_BUSINESS_RESULT_CODE, new ReplaceStrategy());
            return values;
        };
        return OverAllStateBuilder.builder()
                .withKeyStrategies(strategies.apply())
                .withData(data)
                .build();
    }
}
