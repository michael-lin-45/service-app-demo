package com.bankdemo.jiuwen.workflow;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Private FE-11 catalog and the effective assessment of the server-bound account customer. */
final class P10FixtureCatalog {
    private static final Map<String, String> LEVEL_CODES = Map.of("保守", "R1", "稳健", "R2", "平衡", "R3", "进取", "R4", "激进", "R5");

    private P10FixtureCatalog() { }

    static final String ENGLISH_COMMAND = "View all wealth products";

    static boolean matches(String message) {
        return "查看全部理财产品".equals(message) || ENGLISH_COMMAND.equals(message);
    }

    static List<Map<String, Object>> read(P10FixtureSeam fixture, Clock clock, boolean english) {
        if (fixture == null || fixture.account() == null || fixture.catalog() == null) {
            throw new WorkflowAgentHost.Failure("OUT_OF_SCOPE");
        }
        String customer = AccountTruthProvider.configuredCustomerId();
        if (customer == null) {
            throw new WorkflowAgentHost.Failure("P10_CATALOG_CUSTOMER_REQUIRED");
        }
        try {
            String configuredDb = AccountTruthProvider.configuredLocation();
            if (configuredDb == null || !Path.of(configuredDb).toRealPath().equals(fixture.catalog().database())) {
                throw new WorkflowAgentHost.Failure("P10_CATALOG_ACCOUNT_MISMATCH");
            }
            fixture.catalog().verify();
            var account = AccountTruthProvider.lookup(null, fixture.account());
            if (!account.ok() || !customer.equals(account.facts().customerId())) {
                throw new WorkflowAgentHost.Failure("P10_CATALOG_ACCOUNT_MISMATCH");
            }
            Map<String, Object> risk = assessment(fixture, account.facts(), clock);
            fixture.catalog().verify();
            var card = new LinkedHashMap<>(WorkflowReadonlyCards.products(fixture.products()).get(0));
            card.put("risk", risk);
            Object level = risk.get("level");
            card.put("subtitle", level == null
                    ? (english ? "Current risk rating is unavailable" : "当前风险评级不可用")
                    : (english ? "Current risk rating: " : "当前风险评级：") + level);
            return List.of(Map.copyOf(card));
        } catch (IOException failure) {
            throw new WorkflowAgentHost.Failure("P10_CATALOG_DB_BINDING_INVALID");
        } catch (SQLException failure) {
            throw new WorkflowAgentHost.Failure("P10_CATALOG_RISK_UNAVAILABLE");
        }
    }

    private static Map<String, Object> assessment(P10FixtureSeam fixture, AccountTruthProvider.AccountFacts account,
                                                   Clock clock) throws SQLException {
        String sql = "SELECT r.risk_level, r.assessment_status, r.expires_at FROM customer_account a"
                + " LEFT JOIN customer_risk_assessment r ON r.customer_id = a.customer_id"
                + " WHERE a.customer_id = ? AND a.account_id = ? AND a.status = 'ACTIVE'";
        try (var connection = AccountTruthProvider.openReadOnly(fixture.catalog().database().toString());
             var query = connection.prepareStatement(sql)) {
            query.setString(1, account.customerId());
            query.setString(2, account.accountId());
            try (var row = query.executeQuery()) {
                if (!row.next()) {
                    throw new WorkflowAgentHost.Failure("P10_CATALOG_ACCOUNT_MISMATCH");
                }
                String level = row.getString("risk_level");
                String status = row.getString("assessment_status");
                String expiry = row.getString("expires_at");
                if (row.next()) {
                    throw new WorkflowAgentHost.Failure("P10_CATALOG_ACCOUNT_MISMATCH");
                }
                if (level == null || !"valid".equals(status) || !isCurrent(expiry, clock)) {
                    return risk(null, "unavailable");
                }
                String code = LEVEL_CODES.get(level);
                if (!fixture.risk().equals(code)) {
                    throw new WorkflowAgentHost.Failure("P10_CATALOG_RISK_MISMATCH");
                }
                return risk(code, "valid");
            }
        }
    }

    private static boolean isCurrent(String expiry, Clock clock) {
        if (expiry == null) {
            return false;
        }
        try {
            return LocalDateTime.parse(expiry).isAfter(LocalDateTime.now(clock));
        } catch (DateTimeParseException invalid) {
            return false;
        }
    }

    private static Map<String, Object> risk(String level, String status) {
        var risk = new LinkedHashMap<String, Object>();
        risk.put("level", level);
        risk.put("assessmentNote", null);
        risk.put("assessmentNoteStatus", "not_provided");
        risk.put("status", status);
        return Collections.unmodifiableMap(risk);
    }
}
