package com.mobileagent.app.router.domain;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.memory.model.ActiveAgentInfo;
import com.mobileagent.app.memory.model.DomainState;
import com.mobileagent.app.observability.AgentSpanContext;
import com.mobileagent.app.observability.HandoffKeyword;
import com.mobileagent.app.observability.ObservabilityMetrics;
import com.mobileagent.app.util.ChatPromptComposer;
import com.mobileagent.app.util.JsonParseUtils;
import com.mobileagent.app.util.TemplateUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * L0领域路由器 - 确定性优先 + 模型兜底
 *
 * 路由优先级:
 * 1. 确定性路由: 关键词匹配 → 意图明确直接路由(0ms)
 * 2. 模型路由: chatHistory + lastActiveDomain → 意图不明确时调LLM
 *    2a. 先结合对话历史判断
 *    2b. 历史也判断不出 → lastActiveDomain兜底
 *
 * 领域关键词从 application.yml 的 routing.domains 读取，
 * 新增领域只需改yml，无需改Java代码。
 */
@Slf4j
@Component
public class DomainRouter {

    private final Map<String, Set<String>> domainKeywords;
    private final Pattern shortAnswerPattern;

    private static final String UNSUPPORTED_DOMAIN = "UNSUPPORTED";
    private static final String ORCHESTRATION_DOMAIN = "ORCHESTRATION";
    private static final String WEALTH_DOMAIN = "WEALTH";
    private static final String WEALTH_STATE_KEY = "_wealthState";
    private static final String WEALTH_PURCHASE = "WEALTH_PURCHASE";
    private static final String SLOT_FILL_ROUTE = "DETERMINISTIC:slot_fill";
    private static final Pattern TRANSACTION_START = Pattern.compile(
            "^(?:确认|请帮我|请|帮我|我要|我想|我想要)?(?:购买|买入|买基金|买理财|转账|转钱|汇款|转给)");
    private static final Pattern PAYMENT_ACCOUNT_ROLE = Pattern.compile("(?:扣款|付款|支付)(?:账户|账号)");
    private static final String FORM_SEPARATOR = "\\h*(?:[,，;；]|\\R)\\s*";
    private static final String YUAN_AMOUNT =
            "(?<amount>(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\\.[0-9]+)?)\\h*元";
    private static final Pattern PURCHASE_CONFIRMATION_REPLY = Pattern.compile(
            "基金名称\\h*[:：]\\h*(?<fund>[^,，;；\\r\\n]+)" + FORM_SEPARATOR
                    + "购买金额\\h*[:：]\\h*" + YUAN_AMOUNT + FORM_SEPARATOR
                    + "扣款账户\\h*[:：]\\h*(?<account>.+)");
    private static final Pattern PURCHASE_PREVIEW_FIELD = Pattern.compile(
            "^\\h*(?:(?:•|[123]\\.)\\h+)?(?<bold>\\*\\*|)(?<label>基金名称|购买金额|扣款账户)"
                    + "\\k<bold>\\h*[:：]\\h*(?<value>.+)$", Pattern.MULTILINE);
    private static final Pattern PURCHASE_PREVIEW_AMOUNT = Pattern.compile(YUAN_AMOUNT);
    private static final Pattern DISPLAYED_FUND_CODE = Pattern.compile(
            "\\h+\\((?:[A-Z][A-Z0-9]+(?:-[A-Z0-9]+)+|[0-9]{6})\\)$");
    private static final Pattern ACCOUNT_TAIL_SPACING = Pattern.compile("^尾号\\h+");

    private final ChatClient domainChatClient;
    private final MemorySessionStateStoreAdapter globalSessionStore;
    private final ObservabilityMetrics observabilityMetrics;
    private final ObjectMapper objectMapper;
    private final int l0MaxPairs;
    private final long lastDomainExpireMinutes;
    private final CompiledGraph orchestrationGraph;

    public DomainRouter(@Qualifier("domainChatClient") ChatClient domainChatClient,
                        MemorySessionStateStoreAdapter globalSessionStore,
                        ObservabilityMetrics observabilityMetrics,
                        SubGraphProperties routingProperties,
                        ObjectMapper objectMapper,
                        @org.springframework.beans.factory.annotation.Value("${routing.history.l0-max-pairs:10}") int l0MaxPairs,
                        @org.springframework.beans.factory.annotation.Value("${session.last-domain.expire-minutes:5}") long lastDomainExpireMinutes,
                        CompiledGraph orchestrationGraph) {
        this.domainChatClient = domainChatClient;
        this.globalSessionStore = globalSessionStore;
        this.observabilityMetrics = observabilityMetrics;
        this.objectMapper = objectMapper;
        this.l0MaxPairs = l0MaxPairs;
        this.lastDomainExpireMinutes = lastDomainExpireMinutes;
        this.orchestrationGraph = orchestrationGraph;

        Map<String, Set<String>> keywords = new LinkedHashMap<>();
        for (var entry : routingProperties.getDomains().entrySet()) {
            keywords.put(entry.getKey(), new HashSet<>(entry.getValue().getKeywords()));
        }
        this.domainKeywords = Collections.unmodifiableMap(keywords);
        this.shortAnswerPattern = compileShortAnswerPattern(routingProperties);
        log.info("[DomainRouter] Loaded domain keywords from config: {}", domainKeywords.keySet());
    }

    // ==================== 路由结果 ====================

    public record DomainResult(String domain, String unsupportedFeature, String rawResponse) {
        public boolean isUnsupported() {
            return "UNSUPPORTED".equals(domain);
        }
    }

    // ==================== 主入口 ====================

    public DomainResult route(String sessionId, String userInput, Set<String> excludedDomains) {
        Set<String> safeExcludedDomains = excludedDomains == null ? Set.of() : excludedDomains;

        // Explicit human-service intent must outrank the broad transfer keyword
        // "转" (and any active/multi-intent routing). Otherwise "转人工" is
        // deterministically classified as TRANSFER before the L0 prompt runs.
        if (HandoffKeyword.matches(userInput)
                && !safeExcludedDomains.contains("CHAT")) {
            return completeDeterministicRoute(
                    sessionId, userInput,
                    new DomainResult("CHAT", null, "DETERMINISTIC:handoff"));
        }

        // Orchestration-aware routing: if orchestration is active (WAITING_USER), force route to ORCHESTRATION
        String orchStatus = globalSessionStore.readOrchStatus(sessionId, orchestrationGraph);
        if ("WAITING_USER".equals(orchStatus)) {
            log.info("[DomainRouter] Orchestration active (WAITING_USER), forcing route to ORCHESTRATION");
            observabilityMetrics.recordIntentRecognized(ORCHESTRATION_DOMAIN, 1.0);
            observabilityMetrics.recordRouterDecision("L0", "orch_active", ORCHESTRATION_DOMAIN);
            return new DomainResult("ORCHESTRATION", null, "ORCHESTRATION:active");
        }

        if (isActivePurchaseConfirmationReply(sessionId, userInput, safeExcludedDomains)) {
            return completeDeterministicRoute(sessionId, userInput,
                    new DomainResult(WEALTH_DOMAIN, null, SLOT_FILL_ROUTE));
        }

        DomainResult shortAnswer = routeShortAnswer(sessionId, userInput, safeExcludedDomains);
        if (shortAnswer != null) {
            return completeDeterministicRoute(sessionId, userInput, shortAnswer);
        }

        // 1. 确定性路由: 关键词匹配
        DomainResult deterministic = routeDeterministic(userInput);
        if (deterministic != null && !safeExcludedDomains.contains(deterministic.domain())) {
            return completeDeterministicRoute(sessionId, userInput, deterministic);
        }

        DomainResult slotFill = routeSlotFill(sessionId, userInput, safeExcludedDomains);
        if (slotFill != null) {
            return completeDeterministicRoute(sessionId, userInput, slotFill);
        }

        // 2. 模型路由: system(静态规则+动态上下文) + messages(对话历史) + user(当前输入)
        try {
            String staticRules = loadTemplate("prompts/l0-domain-rules.st");
            String dynamicContext = buildDynamicContext(sessionId, safeExcludedDomains);
            String systemPrompt = staticRules + "\n\n" + dynamicContext;

            List<Message> chatHistoryMessages = globalSessionStore.formatChatHistoryAsMessages(
                    sessionId, l0MaxPairs, userInput);
            List<Message> promptMessages = ChatPromptComposer.compose(
                    systemPrompt, chatHistoryMessages, userInput);

            long startMs = System.currentTimeMillis();

            String content;
            try {
                content = domainChatClient.prompt()
                        .messages(promptMessages)
                        .call()
                        .content();
            } catch (Exception exception) {
                com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(exception);
                annotateEnvelope("CHAT", "llm_error");
                throw exception;
            }
            long elapsedMs = System.currentTimeMillis() - startMs;
            log.info("[DomainRouter] LLM call completed: durationMs={}, inputChars={}, responseChars={}",
                    elapsedMs, userInput == null ? 0 : userInput.length(),
                    content == null ? 0 : content.length());

            DomainResult result = parseDomainResponse(content);
            if (ORCHESTRATION_DOMAIN.equals(result.domain()) && !looksLikeMultiIntent(userInput)) {
                String lastDomain = globalSessionStore.getLastDomain(sessionId);
                if (lastDomain != null && shouldRememberDomain(lastDomain)
                        && !safeExcludedDomains.contains(lastDomain)) {
                    log.info("[DomainRouter] Coerce LLM ORCHESTRATION → lastDomain={}, inputChars={}",
                            lastDomain, userInput == null ? 0 : userInput.length());
                    result = new DomainResult(lastDomain, null, "LLM:coerced_from_orchestration");
                }
            }
            log.info("[DomainRouter] Model resolved: domain={}, featurePresent={}",
                    result.domain(), result.unsupportedFeature() != null);
            String routingMode = result.rawResponse() != null
                    && result.rawResponse().startsWith("LLM:coerced_from_orchestration")
                    ? "llm_coerced" : "llm_fallback";
            annotateEnvelope(result.domain(), routingMode);
            if ("llm_fallback".equals(routingMode)) {
                observabilityMetrics.recordRouterLlmFallback();
            }
            observabilityMetrics.recordIntentRecognized(result.domain(), 0.5);
            observabilityMetrics.recordRouterDecision("L0", routingMode, result.domain());

            if (shouldRememberDomain(result.domain())) {
                updateLastDomain(sessionId, result.domain());
            }
            return result;

        } catch (Exception e) {
            com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(e);
            String lastDomain = globalSessionStore.getLastDomain(sessionId);
            log.warn("[DomainRouter] LLM route failed, falling back to lastDomain={}, inputChars={}",
                    lastDomain, userInput == null ? 0 : userInput.length());
            observabilityMetrics.recordRouterFail();
            observabilityMetrics.recordRouterDecision("L0", "fail", "CHAT");
            return new DomainResult(lastDomain != null ? lastDomain : "CHAT", null, null);
        }
    }

    // ==================== 确定性路由 ====================

    /** Keep a matching purchase preview reply on the existing WEALTH confirmation path. */
    private boolean isActivePurchaseConfirmationReply(
            String sessionId, String userInput, Set<String> excludedDomains) {
        if (userInput == null || excludedDomains.contains(WEALTH_DOMAIN)
                || !domainKeywords.containsKey(WEALTH_DOMAIN)) {
            return false;
        }
        var reply = PURCHASE_CONFIRMATION_REPLY.matcher(userInput.strip());
        if (!reply.matches()) {
            return false;
        }

        DomainState wealthState = globalSessionStore.getDomainState(sessionId, WEALTH_STATE_KEY);
        ActiveAgentInfo active = wealthState != null ? wealthState.getActiveAgent() : null;
        if (active == null || !WEALTH_PURCHASE.equals(active.getIntent()) || active.isExpired()
                || active.getThreadId() == null || active.getThreadId().isBlank()) {
            return false;
        }
        String question = active.getLastQuestion();
        if (question == null || !question.contains("确认")) {
            return false;
        }

        Map<String, String> preview = new HashMap<>();
        var field = PURCHASE_PREVIEW_FIELD.matcher(question);
        while (field.find()) {
            String label = field.group("label");
            String value = normalizePurchasePreviewValue(label, field.group("value"));
            if (value == null) {
                return false;
            }
            String previousValue = preview.putIfAbsent(label, value);
            if (previousValue != null && !previousValue.equals(value)) {
                return false;
            }
        }
        return reply.group("fund").strip().equals(preview.get("基金名称"))
                && normalizeAccountLabel(reply.group("account")).equals(preview.get("扣款账户"))
                && normalizeAmount(reply.group("amount")).equals(preview.get("购买金额"));
    }

    private static String normalizePurchasePreviewValue(String label, String fieldValue) {
        String value = fieldValue.strip();
        if (value.length() > 4 && value.startsWith("**") && value.endsWith("**")) {
            value = value.substring(2, value.length() - 2).strip();
        }
        return switch (label) {
            case "基金名称" -> DISPLAYED_FUND_CODE.matcher(value).replaceFirst("");
            case "购买金额" -> {
                var amount = PURCHASE_PREVIEW_AMOUNT.matcher(value);
                yield amount.matches() ? normalizeAmount(amount.group("amount")) : null;
            }
            case "扣款账户" -> normalizeAccountLabel(value);
            default -> null;
        };
    }

    private static String normalizeAccountLabel(String value) {
        return ACCOUNT_TAIL_SPACING.matcher(value.strip()).replaceFirst("尾号");
    }

    private static String normalizeAmount(String value) {
        return new BigDecimal(value.replace(",", "")).stripTrailingZeros().toPlainString();
    }

    private DomainResult routeDeterministic(String userInput) {
        if (userInput == null || userInput.isBlank()) return null;

        String input = userInput.trim();

        String keywordDomain = matchDomainKeywords(input);
        if (keywordDomain != null) {
            String unsupportedFeature = "UNSUPPORTED".equals(keywordDomain) ? extractUnsupportedFeature(input) : null;
            return new DomainResult(keywordDomain, unsupportedFeature, "DETERMINISTIC:keyword");
        }

        return null;
    }

    private DomainResult routeShortAnswer(
            String sessionId,
            String userInput,
            Set<String> excludedDomains) {
        if (shortAnswerPattern == null || userInput == null
                || !shortAnswerPattern.matcher(userInput.trim()).matches()) {
            return null;
        }
        String lastDomain = globalSessionStore.getLastDomain(sessionId);
        if (lastDomain == null) {
            return null;
        }
        String normalized = lastDomain.toUpperCase(Locale.ROOT);
        if (UNSUPPORTED_DOMAIN.equals(normalized)
                || !domainKeywords.containsKey(normalized)
                || excludedDomains.contains(normalized)) {
            return null;
        }
        return new DomainResult(normalized, null, "DETERMINISTIC:short_answer");
    }

    /**
     * L1 追问中的槽位填空（「转给谁？」→「奥特曼」）不要再走 L0 LLM。
     * 模型偶发会把短回答标成 ORCHESTRATION。最近助手在提问、且当前句无领域关键词时，粘在 lastDomain。
     */
    private DomainResult routeSlotFill(
            String sessionId,
            String userInput,
            Set<String> excludedDomains) {
        if (userInput == null || userInput.isBlank()) {
            return null;
        }
        String lastDomain = globalSessionStore.getLastDomain(sessionId);
        if (lastDomain == null) {
            return null;
        }
        String normalized = lastDomain.toUpperCase(Locale.ROOT);
        if (!shouldRememberDomain(normalized) || excludedDomains.contains(normalized)) {
            return null;
        }
        if (looksLikeMultiIntent(userInput)) {
            return null;
        }
        if (matchDomainKeywords(userInput.trim()) != null) {
            return null;
        }
        if (!lastAssistantAskedQuestion(sessionId)) {
            return null;
        }
        return new DomainResult(normalized, null, SLOT_FILL_ROUTE);
    }

    private boolean looksLikeMultiIntent(String userInput) {
        if (userInput == null || userInput.isBlank()) {
            return false;
        }
        String input = userInput.trim();
        if (matchesSingleDomainMultiStep(input)) {
            return true;
        }
        List<String> clauses = splitIntentClauses(input);
        if (clauses.size() < 2) {
            return false;
        }
        int domainHits = 0;
        for (String clause : clauses) {
            if (singleDomainHit(clause) != null) {
                domainHits++;
            }
        }
        return domainHits >= 2;
    }

    private boolean lastAssistantAskedQuestion(String sessionId) {
        try {
            List<Message> history = globalSessionStore.formatChatHistoryAsMessages(sessionId, l0MaxPairs);
            if (history == null || history.isEmpty()) {
                return false;
            }
            for (int i = history.size() - 1; i >= 0; i--) {
                Message message = history.get(i);
                if (message == null || message.getMessageType() == null) {
                    continue;
                }
                if (!"ASSISTANT".equalsIgnoreCase(message.getMessageType().name())) {
                    continue;
                }
                String text = message.getText();
                return text != null && (text.contains("？") || text.contains("?"));
            }
        } catch (Exception e) {
            com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(e);
            log.debug("[DomainRouter] Failed to inspect chat history for slot-fill: errorType={}",
                    e.getClass().getSimpleName());
        }
        return false;
    }

    private static Pattern compileShortAnswerPattern(SubGraphProperties properties) {
        String configured = properties.getDeterministic() == null
                ? null : properties.getDeterministic().getShortAnswerPattern();
        if (configured == null || configured.isBlank()) {
            return null;
        }
        try {
            return Pattern.compile(configured);
        } catch (PatternSyntaxException exception) {
            log.warn("[DomainRouter] Invalid short-answer pattern: errorType={}",
                    exception.getClass().getSimpleName());
            return null;
        }
    }

    private String matchDomainKeywords(String input) {
        Set<String> unsupportedKw = domainKeywords.get(UNSUPPORTED_DOMAIN);
        if (unsupportedKw != null && containsAny(input, unsupportedKw)) return UNSUPPORTED_DOMAIN;

        if (matchesSingleDomainMultiStep(input)) {
            log.info("[DomainRouter] Rule C multi-step route selected");
            return ORCHESTRATION_DOMAIN;
        }

        List<String> clauses = splitIntentClauses(input);
        if (clauses.size() >= 2) {
            List<String> clauseDomains = new ArrayList<>();
            for (String clause : clauses) {
                String domain = singleDomainHit(clause);
                if (domain != null) {
                    clauseDomains.add(domain);
                }
            }
            if (clauseDomains.size() >= 2) {
                log.info("[DomainRouter] Rule A/D multi-intent route selected: domains={}", clauseDomains);
                return ORCHESTRATION_DOMAIN;
            }
        }

        List<String> hitDomains = new ArrayList<>();
        String keywordInput = domainKeywordText(input);
        for (var entry : domainKeywords.entrySet()) {
            if (UNSUPPORTED_DOMAIN.equals(entry.getKey())) continue;
            if (containsAny(keywordInput, entry.getValue())) {
                hitDomains.add(entry.getKey());
            }
        }

        if (hitDomains.size() > 1) {
            log.info("[DomainRouter] Multi-domain route selected: domains={}", hitDomains);
            return ORCHESTRATION_DOMAIN;
        }

        if (hitDomains.size() == 1) return hitDomains.get(0);
        return null;
    }

    /** 规则 C：单域多步骤协作（理财规划 / 综合分析 / 资产配置）。 */
    private static boolean matchesSingleDomainMultiStep(String input) {
        return input.contains("理财规划")
                || input.contains("资产配置")
                || input.contains("综合理财")
                || input.contains("全面分析")
                || (input.contains("帮我做") && input.contains("规划"));
    }

    private static List<String> splitIntentClauses(String input) {
        String[] parts = input.split("然后|接着|还有|同时|之后|以后|，再|再");
        List<String> clauses = new ArrayList<>();
        for (String part : parts) {
            String trimmed = part == null ? "" : part.trim();
            if (!trimmed.isEmpty()) {
                clauses.add(trimmed);
            }
        }
        return clauses;
    }

    private String singleDomainHit(String clause) {
        clause = domainMatchText(clause);
        String hit = null;
        for (var entry : domainKeywords.entrySet()) {
            if (UNSUPPORTED_DOMAIN.equals(entry.getKey())) continue;
            if (containsAny(clause, entry.getValue())) {
                if (hit != null && !hit.equals(entry.getKey())) {
                    return ORCHESTRATION_DOMAIN;
                }
                hit = entry.getKey();
            }
        }
        return hit;
    }

    /** Match operation words without treating a transaction's payment-account field as another operation. */
    private static String domainMatchText(String clause) {
        boolean transaction = TRANSACTION_START.matcher(clause).find() && !clause.contains("查");
        // A query about 付款账户 is still BILL, not the TRANSFER action 付款.
        return PAYMENT_ACCOUNT_ROLE.matcher(clause).replaceAll(transaction ? "资金来源" : "账户");
    }

    private static String domainKeywordText(String input) {
        return splitIntentClauses(input).stream().map(DomainRouter::domainMatchText)
                .collect(java.util.stream.Collectors.joining("\n"));
    }

    private boolean containsAny(String input, Set<String> keywords) {
        for (String keyword : keywords) {
            if (input.contains(keyword)) return true;
        }
        return false;
    }

    /**
     * Find which domains have keywords matching the given input.
     * Used by OrchestrationAgent for L1 context classification (inherit vs preserve).
     *
     * @param userInput user input to match against domain keywords
     * @return set of domain names whose keywords match the input
     */
    public Set<String> findDomainsInInput(String userInput) {
        if (userInput == null || userInput.isBlank()) return Set.of();
        String input = domainKeywordText(userInput.trim());
        Set<String> result = new LinkedHashSet<>();
        for (var entry : domainKeywords.entrySet()) {
            if (UNSUPPORTED_DOMAIN.equals(entry.getKey())) continue;
            if (containsAny(input, entry.getValue())) {
                result.add(entry.getKey());
            }
        }
        return result;
    }

    private String extractUnsupportedFeature(String input) {
        Set<String> unsupportedKw = domainKeywords.get(UNSUPPORTED_DOMAIN);
        if (unsupportedKw != null) {
            for (String keyword : unsupportedKw) {
                if (input.contains(keyword)) return keyword;
            }
        }
        return "该";
    }

    // ==================== lastDomain管理 ====================

    private void updateLastDomain(String sessionId, String domain) {
        long expireAt = System.currentTimeMillis() + lastDomainExpireMinutes * 60 * 1000;
        globalSessionStore.setLastDomain(sessionId, domain, expireAt);
        log.debug("[DomainRouter] Updated last domain: domain={}", domain);
    }

    /** UNSUPPORTED / CHAT / ORCHESTRATION 不写入 lastDomain，关键词与 LLM 路径同一口径。 */
    private static boolean shouldRememberDomain(String domain) {
        return domain != null
                && !"CHAT".equals(domain)
                && !UNSUPPORTED_DOMAIN.equals(domain)
                && !ORCHESTRATION_DOMAIN.equals(domain);
    }

    private String formatLastDomainContext(String sessionId) {
        String domain = globalSessionStore.getLastDomain(sessionId);
        if (domain == null) return "(无)";
        return "最近活跃领域: " + domain;
    }

    public void clearLastDomain(String sessionId) {
        globalSessionStore.clearLastDomain(sessionId);
    }

    private String formatExcludedDomainsContext(Set<String> excludedDomains) {
        if (excludedDomains == null || excludedDomains.isEmpty()) return "(无)";
        return "以下领域已被排除，不要路由到: " + String.join(", ", excludedDomains);
    }

    // ==================== Prompt构建 ====================

    /** 构建动态上下文section — 追加到system末尾，与静态规则分离 */
    private String buildDynamicContext(String sessionId, Set<String> excludedDomains) {
        if (com.mobileagent.app.i18n.AppLocale.isEnglish(com.mobileagent.app.i18n.TurnContext.locale())) {
            String last = globalSessionStore.getLastDomain(sessionId);
            return "=== Current session context ===\nLast active domain: " + (last == null ? "none" : last)
                    + "\nExcluded domains (never select): " + (excludedDomains == null ? "[]" : excludedDomains)
                    + "\n=== End context ===";
        }
        String lastDomainContext = formatLastDomainContext(sessionId);
        String excludedDomainsContext = formatExcludedDomainsContext(excludedDomains);
        StringBuilder sb = new StringBuilder();
        sb.append("=== 当前会话上下文 ===\n");
        sb.append(lastDomainContext).append("\n");
        sb.append(excludedDomainsContext).append("\n");
        sb.append("=== 上下文结束 ===");
        return sb.toString();
    }

    // ==================== 响应解析 ====================

    private DomainResult parseDomainResponse(String content) {
        try {
            String json = JsonParseUtils.extractJson(content);
            var node = objectMapper.readTree(json);

            String domain = node.has("domain") ? node.get("domain").asText() : "CHAT";
            domain = normalizeDomain(domain);

            String unsupportedFeature = null;
            if ("UNSUPPORTED".equals(domain) && node.has("unsupported_feature") && !node.get("unsupported_feature").isNull()) {
                unsupportedFeature = node.get("unsupported_feature").asText();
            }

            return new DomainResult(domain, unsupportedFeature, content);

        } catch (Exception e) {
            com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(e);
            log.warn("[DomainRouter] Failed to parse domain response: responseChars={}, errorType={}",
                    content == null ? 0 : content.length(), e.getClass().getSimpleName());
            return new DomainResult("CHAT", null, content);
        }
    }

    private DomainResult completeDeterministicRoute(
            String sessionId,
            String userInput,
            DomainResult result) {
        annotateEnvelope(result.domain(), "deterministic");
        if (shouldRememberDomain(result.domain())) {
            updateLastDomain(sessionId, result.domain());
        }
        log.info("[DomainRouter] Deterministic route: domain={}, inputChars={}",
                result.domain(), userInput == null ? 0 : userInput.length());
        observabilityMetrics.recordRouterHit();
        observabilityMetrics.recordIntentRecognized(result.domain(), 1.0);
        observabilityMetrics.recordRouterDecision("L0", "hit", result.domain());
        return result;
    }

    private void annotateEnvelope(String intent, String routingMode) {
        AgentSpanContext ctx = AgentSpanContext.get();
        if (ctx == null) {
            return;
        }
        ctx.annotateIntent(intent, Map.of("routing.mode", routingMode));
    }

    private String normalizeDomain(String domain) {
        if (domain == null) return "CHAT";
        String upper = domain.toUpperCase();
        if (domainKeywords.containsKey(upper)) return upper;
        if (ORCHESTRATION_DOMAIN.equals(upper)) return upper;
        return "CHAT";
    }

    // ==================== 模板加载 ====================

    private String loadTemplate(String path) {
        return com.mobileagent.app.i18n.PromptTemplateResolver.current(path);
    }
}
