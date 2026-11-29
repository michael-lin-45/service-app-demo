package com.bankdemo.jiuwen.workflow;

import java.util.Map;

/** Outer business publications only; never feed provider/model chunks into this adapter. */
record WorkflowTurnBusinessEvent(Type type, String content, String question, String errorMessage) {
    enum Type { CHUNK, COMPLETE, INTERRUPTED, DISAMBIGUATION, ERROR, THINK, REROUTE, UNKNOWN }

    static WorkflowTurnBusinessEvent fromPublishedMap(Map<String, ?> event) {
        if (event == null) return null;
        Type type;
        try { type = Type.valueOf(text(event.get("type")) == null ? "UNKNOWN" : text(event.get("type"))); }
        catch (IllegalArgumentException unknown) { type = Type.UNKNOWN; }
        return new WorkflowTurnBusinessEvent(type, text(event.get("content")),
                text(event.get("question")), text(event.get("errorMessage")));
    }

    boolean visible() {
        if (type == null) return false;
        return switch (type) {
            case CHUNK, COMPLETE -> hasText(content);
            case INTERRUPTED, DISAMBIGUATION -> hasText(question);
            case ERROR -> hasText(errorMessage);
            case THINK, REROUTE, UNKNOWN -> false;
        };
    }

    private static String text(Object value) { return value instanceof String text ? text : null; }
    private static boolean hasText(String value) { return value != null && !value.isBlank(); }
}
