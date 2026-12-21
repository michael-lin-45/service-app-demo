package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.slf4j.LoggerFactory;

/** Server-only adapter for the FUND_PURCHASE actions also used by the Spring purchase graph. */
final class FundPurchaseSkill {
    static final Path SCRIPT = Path.of("scripts/wealth/FUND_PURCHASE/fund_purchase.py");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(FundPurchaseSkill.class);
    private static final Pattern LAST4 = Pattern.compile("(?<!\\d)\\d{4}(?!\\d)");

    static final class Rejected extends RuntimeException {
        Rejected(String code) { super(code); }
    }

    record Account(String id, String label, String last4, String type) { }

    record Offer(String sessionId, String code, String product, BigDecimal amount, List<Account> accounts) {
        Offer {
            accounts = List.copyOf(accounts);
        }

        Account select(String input) {
            String text = input == null ? "" : input.strip();
            var exact = accounts.stream().filter(account -> account.label().equals(text) || account.id().equals(text)).toList();
            if (!exact.isEmpty()) return exact.size() == 1 ? exact.get(0) : null;
            var captured = LAST4.matcher(text);
            if (captured.find()) {
                String last4 = captured.group();
                if (captured.find()) return null;
                var matches = accounts.stream().filter(account -> account.last4().equals(last4)).toList();
                return matches.size() == 1 ? matches.get(0) : null;
            }
            if (text.matches("[1-9][0-9]?")) {
                int index = Integer.parseInt(text) - 1;
                return index < accounts.size() ? accounts.get(index) : null;
            }
            var matches = accounts.stream().filter(account -> account.type().equals(text)).toList();
            return matches.size() == 1 ? matches.get(0) : null;
        }
    }

    static final class Preview {
        final Offer offer;
        final Account account;
        final String ref;
        private final FundPurchaseSkill owner;
        private final AtomicBoolean submitted = new AtomicBoolean();

        private Preview(FundPurchaseSkill owner, Offer offer, Account account, String ref) {
            this.owner = owner;
            this.offer = offer;
            this.account = account;
            this.ref = ref;
        }
    }

    private record Result(JsonNode data, JsonNode updates) { }
    private final Path root;
    private final Path database;
    private final String customer;
    private final String python;

    FundPurchaseSkill(Path root, Path database, String customer, String python) {
        if (root == null || !root.isAbsolute() || !Files.isRegularFile(root.resolve(SCRIPT))
                || database == null || !database.isAbsolute() || !Files.isRegularFile(database)
                || customer == null || customer.isBlank() || python == null || python.isBlank()) {
            throw new Rejected("PURCHASE_SKILL_SOURCE_UNAVAILABLE");
        }
        this.root = root;
        this.database = database;
        this.customer = customer;
        this.python = python;
    }

    static FundPurchaseSkill configured() {
        try {
            var configuredRoot = System.getProperty("app.project-root", System.getenv("APP_PROJECT_ROOT"));
            var root = configuredRoot == null || configuredRoot.isBlank()
                    ? Path.of(System.getProperty("user.dir")).toAbsolutePath() : Path.of(configuredRoot);
            String source = AccountTruthProvider.configuredLocation();
            return new FundPurchaseSkill(root, source == null ? null : Path.of(source),
                    AccountTruthProvider.configuredCustomerId(),
                    System.getProperty("workflow.bank.purchase.python", "python"));
        } catch (IllegalStateException | java.nio.file.InvalidPathException invalid) {
            throw new Rejected("PURCHASE_SKILL_SOURCE_UNAVAILABLE");
        }
    }

    Offer prepare(String session, String code, String product, String rawAmount) {
        BigDecimal amount;
        try {
            amount = new BigDecimal(rawAmount).stripTrailingZeros();
        } catch (NumberFormatException invalid) {
            throw new Rejected("PURCHASE_AMOUNT_INVALID");
        }
        if (amount.signum() <= 0 || amount.scale() > 2 || !Double.isFinite(amount.doubleValue())) {
            throw new Rejected("PURCHASE_AMOUNT_INVALID");
        }
        var fund = code == null || code.isBlank()
                ? run("resolve_fund", "--fund-name", product).data()
                : run("resolve_fund", "--fund-code", code).data();
        if (!fund.path("matches").isIntegralNumber() || fund.path("matches").asInt() != 1) {
            throw new Rejected("PURCHASE_FUND_UNRESOLVED");
        }
        String resolvedCode = required(fund, "fundCode");
        var eligibility = checkEligibility(resolvedCode);
        checkAmount(eligibility, amount);
        var accounts = listAccounts();
        if (accounts.isEmpty()) throw new Rejected("PURCHASE_NO_ACCOUNT");
        return new Offer(session, resolvedCode, required(fund, "fundName"), amount, accounts);
    }

    Preview preview(Offer offer, Account account) {
        if (!offer.accounts().contains(account) || !listAccounts().contains(account)) {
            throw new Rejected("PURCHASE_ACCOUNT_UNAVAILABLE");
        }
        var result = assemble(offer, account);
        return new Preview(this, offer, account, required(result.data(), "previewRef"));
    }

    Map<String, Object> submit(Preview preview, String session) {
        if (preview == null || preview.owner != this || !preview.offer.sessionId().equals(session)
                || !preview.submitted.compareAndSet(false, true)) {
            throw new Rejected("PURCHASE_PREVIEW_BINDING_INVALID");
        }
        var offer = preview.offer;
        var account = preview.account;
        checkAmount(checkEligibility(offer.code()), offer.amount());
        if (!listAccounts().contains(account)) throw new Rejected("PURCHASE_ACCOUNT_UNAVAILABLE");
        // Revalidate amount and funds against live demo data, retaining the preview already shown.
        assemble(offer, account);

        var confirmation = run("verify_confirm", "--confirmed", "true").data();
        if (!truth(confirmation, "confirmed") || required(confirmation, "confirmationId").isBlank()) {
            throw new Rejected("PURCHASE_SKILL_CONFIRMATION_REJECTED");
        }
        var auth = run("perform_auth").data();
        if (!"SUCCESS".equals(auth.path("authStatus").asText())) throw new Rejected("PURCHASE_AUTH_REJECTED");
        String authId = required(auth, "authId");

        // The shared Spring CLI contract uses the preview reference as both submit binding and idempotency key.
        var accepted = run("submit", "--confirmation-id", preview.ref, "--idempotency-key", preview.ref,
                "--account-id", account.id(), "--auth-id", authId).data();
        if (!"ACCEPTED".equals(accepted.path("orderStatus").asText()) || !account.id().equals(accepted.path("accountId").asText())
                || !account.label().equals(accepted.path("accountLabel").asText())) {
            throw new Rejected("PURCHASE_ORDER_OUTCOME_UNKNOWN");
        }
        String orderId = required(accepted, "orderId");
        var status = run("get_order_status", "--order-id", orderId).data();
        if (!"ACCEPTED".equals(status.path("status").asText()) || !orderId.equals(status.path("orderId").asText())) {
            throw new Rejected("PURCHASE_ORDER_OUTCOME_UNKNOWN");
        }
        return Map.of("status", "COMPLETED", "currency", "CNY", "product", offer.product(),
                "amount", offer.amount(), "account", account.label(), "purchaseId", orderId);
    }

    private JsonNode checkEligibility(String code) {
        var prerequisites = run("get_prerequisites").data();
        if (!truth(prerequisites, "kycPassed") || !truth(prerequisites, "amlPassed")
                || !truth(prerequisites, "agreementsSigned")) {
            throw new Rejected("PURCHASE_CUSTOMER_INELIGIBLE");
        }
        if (!"valid".equals(prerequisites.path("riskAssessmentStatus").asText())) {
            throw new Rejected("PURCHASE_RISK_ASSESSMENT_UNAVAILABLE");
        }
        var eligibility = run("eligibility_batch", "--fund-code", code).data();
        if (!truth(eligibility, "isOnSale")) throw new Rejected("PURCHASE_FUND_NOT_ON_SALE");
        if (!"matched".equals(eligibility.path("suitabilityResult").asText())) {
            throw new Rejected("PURCHASE_SUITABILITY_REJECTED");
        }
        return eligibility;
    }

    private List<Account> listAccounts() {
        var accounts = run("list_accounts").data().path("accounts");
        if (!accounts.isArray()) throw new Rejected("PURCHASE_SKILL_RESPONSE_INVALID");
        var result = new ArrayList<Account>();
        for (JsonNode row : accounts) {
            String last4 = required(row, "last4");
            String label = required(row, "label");
            if (!LAST4.matcher(last4).matches() || label.contains("\n") || label.contains("\r")) {
                throw new Rejected("PURCHASE_SKILL_RESPONSE_INVALID");
            }
            result.add(new Account(required(row, "accountId"), label, last4, required(row, "type")));
        }
        return List.copyOf(result);
    }

    private Result assemble(Offer offer, Account account) {
        var result = run("assembly_build", "--fund-code", offer.code(), "--amount", offer.amount().toPlainString(),
                "--account-id", account.id());
        if (!truth(result.data(), "passed")) throw new Rejected("PURCHASE_AMOUNT_OR_BALANCE_INVALID");
        if (!"transaction_enabled".equals(result.data().path("mode").asText())
                || !account.id().equals(result.updates().path("fundPurchase.debitAccount").asText())
                || !account.label().equals(result.updates().path("fundPurchase.debitAccountLabel").asText())) {
            throw new Rejected("PURCHASE_PREVIEW_BINDING_INVALID");
        }
        return result;
    }

    private static void checkAmount(JsonNode eligibility, BigDecimal amount) {
        var minimum = eligibility.path("minAmount");
        var maximum = eligibility.path("maxAmount");
        if (!minimum.isNumber() || !maximum.isNumber()
                || amount.compareTo(minimum.decimalValue()) < 0 || amount.compareTo(maximum.decimalValue()) > 0) {
            throw new Rejected("PURCHASE_AMOUNT_INVALID");
        }
    }

    private static String required(JsonNode result, String key) {
        var field = result.path(key);
        if (!field.isTextual() || field.asText().isBlank()) throw new Rejected("PURCHASE_SKILL_RESPONSE_INVALID");
        return field.asText();
    }

    private static boolean truth(JsonNode node, String key) {
        return node.path(key).isBoolean() && node.path(key).asBoolean();
    }

    private Result run(String action, String... args) {
        Path output = null;
        Process process = null;
        try {
            output = Files.createTempFile("jiuwen-purchase-", ".json");
            var command = new ArrayList<>(List.of(python, root.resolve(SCRIPT).toString(),
                    "--action", action, "--customer-id", customer));
            command.addAll(List.of(args));
            var builder = new ProcessBuilder(command).directory(root.toFile())
                    .redirectOutput(output.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
            builder.environment().put(AccountTruthProvider.DB_ENV, database.toString());
            builder.environment().put("PYTHONDONTWRITEBYTECODE", "1");
            builder.environment().put("PYTHONUTF8", "1");
            process = builder.start();
            if (!process.waitFor(15, TimeUnit.SECONDS) || process.exitValue() != 0 || Files.size(output) > 256 * 1024) {
                throw new Rejected("PURCHASE_SKILL_PROCESS_FAILED");
            }
            var envelope = JSON.readTree(output.toFile());
            if (envelope == null || !truth(envelope, "success")
                    || !envelope.path("data").isObject() || !envelope.path("stateUpdates").isObject()) {
                throw new Rejected("PURCHASE_SKILL_ACTION_REJECTED");
            }
            LOG.info("Fund purchase skill action={} outcome=completed", action);
            return new Result(envelope.get("data"), envelope.get("stateUpdates"));
        } catch (IOException unavailable) {
            throw new Rejected("PURCHASE_SKILL_PROCESS_FAILED");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Rejected("PURCHASE_SKILL_PROCESS_INTERRUPTED");
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            if (output != null) {
                try {
                    Files.deleteIfExists(output);
                } catch (IOException cleanup) {
                    LOG.warn("Fund purchase skill output cleanup failed");
                }
            }
        }
    }
}
