package com.mobileagent.app.observability;

/** Server-accepted correlation keys only. Not a commit, delivery or business-attempt receipt. */
public record BankTurnIdentity(String sessionId, String turnId, String traceId, String actualRootTraceId) {
    public static BankTurnIdentity freezeAccepted(String session, String acceptedTurn,
            String eventTrace, String actualRootTrace) {
        return new BankTurnIdentity(normalize(session), normalize(acceptedTurn),
                normalize(eventTrace), normalize(actualRootTrace));
    }
    public boolean hasAcceptedKeys() { return sessionId != null && turnId != null; }
    public String wireTraceId() {
        return validTrace(traceId) && traceId.equals(actualRootTraceId) ? traceId : null;
    }
    private static boolean validTrace(String value) {
        return value != null && value.matches("[0-9a-f]{32}")
                && !value.equals("00000000000000000000000000000000");
    }
    private static String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
