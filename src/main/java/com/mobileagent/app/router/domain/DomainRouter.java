package com.mobileagent.app.router.domain;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.observability.AgentSpanContext;
import com.mobileagent.app.observability.ObservabilityMetrics;
import com.mobileagent.app.observability.security.DataClassificationPolicy;
import com.mobileagent.app.observability.security.RedactingObservationHandler;
import com.mobileagent.app.observability.security.RedactionService;
import com.mobileagent.app.util.JsonParseUtils;
import com.mobileagent.app.util.TemplateUtils;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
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
    private static final RedactingObservationHandler SAFE_ATTRIBUTES =
            new RedactingObservationHandler(
                    new RedactionService(DataClassificationPolicy.bankDefaults()));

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
        // Orchestration-aware routing: if orchestration is active (WAITING_USER), force route to ORCHESTRATION
        String orchStatus = globalSessionStore.readOrchStatus(sessionId, orchestrationGraph);
        if ("WAITING_USER".equals(orchStatus)) {
            log.info("[DomainRouter] Orchestration active (WAITING_USER), forcing route to ORCHESTRATION");
            observabilityMetrics.recordIntentRecognized(ORCHESTRATION_DOMAIN, 1.0);
            observabilityMetrics.recordRouterDecision("L0", "orch_active", ORCHESTRATION_DOMAIN);
            return new DomainResult("ORCHESTRATION", null, "ORCHESTRATION:active");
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

        // 2. 模型路由: system(静态规则+动态上下文) + messages(对话历史) + user(当前输入)
        try {
            String staticRules = loadTemplate("prompts/l0-domain-rules.st");
            String dynamicContext = buildDynamicContext(sessionId, safeExcludedDomains);
            String systemPrompt = staticRules + "\n\n" + dynamicContext;

            List<Message> chatHistoryMessages = globalSessionStore.formatChatHistoryAsMessages(sessionId, l0MaxPairs);

            long startMs = System.currentTimeMillis();

            AgentSpanContext spanContext = AgentSpanContext.setWithHeldSpan(
                    "L0", "DomainRouter", null, sessionId, null);
            String content;
            try {
                content = domainChatClient.prompt()
                        .system(systemPrompt)
                        .messages(chatHistoryMessages)
                        .user(userInput)
                        .call()
                        .content();
            } catch (Exception exception) {
                spanContext.commitIntent("CHAT", Map.of("routing.mode", "llm_error"));
                throw exception;
            }
            long elapsedMs = System.currentTimeMillis() - startMs;
            log.info("[DomainRouter] LLM call completed: durationMs={}, inputChars={}, responseChars={}",
                    elapsedMs, userInput == null ? 0 : userInput.length(),
                    content == null ? 0 : content.length());

            DomainResult result = parseDomainResponse(content);
            log.info("[DomainRouter] Model resolved: domain={}, featurePresent={}",
                    result.domain(), result.unsupportedFeature() != null);
            spanContext.commitIntent(result.domain(), Map.of("routing.mode", "llm_fallback"));
            observabilityMetrics.recordRouterLlmFallback();
            observabilityMetrics.recordIntentRecognized(result.domain(), 0.5);
            observabilityMetrics.recordRouterDecision("L0", "llm_fallback", result.domain());

            if (!"CHAT".equals(result.domain()) && !result.isUnsupported()) {
                updateLastDomain(sessionId, result.domain());
            }
            return result;

        } catch (Exception e) {
            String lastDomain = globalSessionStore.getLastDomain(sessionId);
            log.warn("[DomainRouter] LLM route failed, falling back to lastDomain={}, inputChars={}",
                    lastDomain, userInput == null ? 0 : userInput.length());
            observabilityMetrics.recordRouterFail();
            observabilityMetrics.recordRouterDecision("L0", "fail", "CHAT");
            return new DomainResult(lastDomain != null ? lastDomain : "CHAT", null, null);
        }
    }

    // ==================== 确定性路由 ====================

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

        List<String> hitDomains = new ArrayList<>();
        for (var entry : domainKeywords.entrySet()) {
            if (UNSUPPORTED_DOMAIN.equals(entry.getKey())) continue;
            if (containsAny(input, entry.getValue())) {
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
        String input = userInput.trim();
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
            log.warn("[DomainRouter] Failed to parse domain response: responseChars={}, errorType={}",
                    content == null ? 0 : content.length(), e.getClass().getSimpleName());
            return new DomainResult("CHAT", null, content);
        }
    }

    private void recordDeterministicSpan(String sessionId, String domain) {
        Span span = GlobalOpenTelemetry.getTracer("mobile-ai-bank").spanBuilder("agent.router L0")
                .setSpanKind(SpanKind.INTERNAL)
                .startSpan();
        try {
            SAFE_ATTRIBUTES.setAttribute(span, "agent.layer", "L0");
            SAFE_ATTRIBUTES.setAttribute(span, "agent.name", "DomainRouter");
            SAFE_ATTRIBUTES.setAttribute(span, "intent", domain);
            SAFE_ATTRIBUTES.setAttribute(span, "routing.mode", "deterministic");
            SAFE_ATTRIBUTES.setAttribute(span, "session.id.token", SAFE_ATTRIBUTES.token("session", sessionId));
        } finally {
            span.end();
        }
    }

    private DomainResult completeDeterministicRoute(
            String sessionId,
            String userInput,
            DomainResult result) {
        recordDeterministicSpan(sessionId, result.domain());
        updateLastDomain(sessionId, result.domain());
        log.info("[DomainRouter] Deterministic route: domain={}, inputChars={}",
                result.domain(), userInput == null ? 0 : userInput.length());
        observabilityMetrics.recordRouterHit();
        observabilityMetrics.recordIntentRecognized(result.domain(), 1.0);
        observabilityMetrics.recordRouterDecision("L0", "hit", result.domain());
        return result;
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
        return TemplateUtils.loadTemplate(path);
    }
}
