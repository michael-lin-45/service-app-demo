package com.mobileagent.app.orchestration.security;

import lombok.Data;

@Data
public class SecurityCheckResult {
    private final boolean passed;
    private final String checkName;
    private final String message;
    private final String recommendation;  // 建议（如"请联系客服"）

    public static SecurityCheckResult pass(String checkName) {
        return new SecurityCheckResult(true, checkName, null, null);
    }

    public static SecurityCheckResult fail(String checkName, String message) {
        return new SecurityCheckResult(false, checkName, message, null);
    }

    public static SecurityCheckResult fail(String checkName, String message, String recommendation) {
        return new SecurityCheckResult(false, checkName, message, recommendation);
    }
}
