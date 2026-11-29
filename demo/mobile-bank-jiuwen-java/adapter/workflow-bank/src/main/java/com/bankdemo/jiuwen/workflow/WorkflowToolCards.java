package com.bankdemo.jiuwen.workflow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Copies a card the server already identified. A balance map or a confirmation
 * string does not gain a card id or an operation id here.
 */
final class WorkflowToolCards {
    private static final String BINDING_PREFIX = "OBS_INTERACTION_BINDING_V1.";

    private WorkflowToolCards() {
    }

    static List<Map<String, Object>> from(Object node) {
        List<Map<String, Object>> cards = new ArrayList<>();
        walk(node, cards, new LinkedHashSet<>());
        return List.copyOf(cards);
    }

    private static void walk(Object node, List<Map<String, Object>> cards, Set<String> seen) {
        if (node instanceof Map<?, ?> map) {
            Map<String, Object> card = cardOf(map);
            if (card != null) {
                String key = card.get("card_id") + "\u0000" + card.get("operation_id");
                if (seen.add(key)) {
                    cards.add(card);
                }
            }
            for (Object child : map.values()) {
                walk(child, cards, seen);
            }
            return;
        }
        if (node instanceof List<?> list) {
            for (Object item : list) {
                walk(item, cards, seen);
            }
        }
    }

    private static Map<String, Object> cardOf(Map<?, ?> map) {
        Map<?, ?> payload = map;
        if ("tool_output".equals(String.valueOf(map.get("type"))) && map.get("payload") instanceof Map<?, ?> nested) {
            payload = nested;
        }
        String cardId = text(payload.get("card_id"));
        String operationId = text(payload.get("operation_id"));
        String kind = text(payload.get("card_kind"));
        if (cardId == null || operationId == null || (!"account".equals(kind) && !"spec".equals(kind))) {
            return null;
        }
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("kind", kind);
        card.put("card_id", cardId);
        card.put("operation_id", operationId);
        String flowId = text(payload.get("flow_id"));
        if (flowId != null) {
            card.put("flow_id", flowId);
        }
        String interaction = text(payload.get("interaction"));
        if (interaction != null && interaction.startsWith(BINDING_PREFIX)) {
            card.put("interaction", interaction);
        }
        return card;
    }

    private static String text(Object value) {
        if (!(value instanceof String text) || text.isBlank()) {
            return null;
        }
        return text;
    }
}
