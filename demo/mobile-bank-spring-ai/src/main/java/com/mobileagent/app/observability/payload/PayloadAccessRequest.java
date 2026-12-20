package com.mobileagent.app.observability.payload;

/** Tokenized operator identity plus mandatory business justification for a payload read. */
public record PayloadAccessRequest(
        String operatorIdToken,
        String role,
        String reasonCode,
        String caseId,
        String clientId) {

    /** Convenience constructor for the isolated DEMO until bank IAM supplies role/client claims. */
    public PayloadAccessRequest(String operatorIdToken, String reasonCode, String caseId) {
        this(operatorIdToken, "DEMO_OPERATOR", reasonCode, caseId, "demo-ui");
    }
}
