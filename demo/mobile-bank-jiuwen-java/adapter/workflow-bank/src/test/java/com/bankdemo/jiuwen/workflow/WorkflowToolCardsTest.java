package com.bankdemo.jiuwen.workflow;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WorkflowToolCardsTest {

    @Test
    void aBalanceResultWithoutIdsIsNotTurnedIntoACard() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("account", "当前账户");
        data.put("balance", "12800.50");
        data.put("currency", "CNY");
        Map<String, Object> tool = Map.of("errCode", "0", "data", data);
        assertThat(WorkflowToolCards.from(tool)).isEmpty();
    }

    @Test
    void anEnvelopeKeepsTheServerCardIdAndOperationId() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tool_name", "execute_transfer");
        payload.put("tool_call_id", "call-1");
        payload.put("card_id", "card-1");
        payload.put("flow_id", "flow-1");
        payload.put("card_kind", "spec");
        payload.put("operation_id", "op-1");
        payload.put("interaction", "OBS_INTERACTION_BINDING_V1.payload.mac");
        payload.put("content", "请确认以下交易信息");
        Map<String, Object> envelope = Map.of("type", "tool_output", "payload", payload);

        List<Map<String, Object>> cards = WorkflowToolCards.from(envelope);
        assertThat(cards).hasSize(1);
        assertThat(cards.get(0).get("card_id")).isEqualTo("card-1");
        assertThat(cards.get(0).get("operation_id")).isEqualTo("op-1");
        assertThat(cards.get(0).get("interaction")).isEqualTo("OBS_INTERACTION_BINDING_V1.payload.mac");
    }

    @Test
    void aCardIdWithoutAnOperationIdIsLeftOffThePage() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("card_id", "card-1");
        payload.put("card_kind", "account");
        payload.put("tool_name", "query_balance");
        assertThat(WorkflowToolCards.from(Map.of("type", "tool_output", "payload", payload))).isEmpty();
    }
}
