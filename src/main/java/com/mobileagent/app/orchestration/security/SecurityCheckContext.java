package com.mobileagent.app.orchestration.security;

import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.util.Map;

@Data
@Builder
public class SecurityCheckContext {
    private String domain;           // "TRANSFER" / "BILL" / "WEALTH"
    private String toolName;         // L2GraphTool的tool名
    private String sessionId;
    private String userInput;        // Tool的输入参数
    private Map<String, Object> parsedParams;  // 解析后的参数
    // Convenience fields for common checks
    private BigDecimal transferAmount;
    private String receiver;
}
