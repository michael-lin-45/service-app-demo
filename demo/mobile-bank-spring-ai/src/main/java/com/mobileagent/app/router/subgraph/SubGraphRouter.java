package com.mobileagent.app.router.subgraph;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.RoutingResult;
import com.mobileagent.app.observability.AgentSpanContext;
import com.mobileagent.app.observability.MetricsRegistry;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import com.mobileagent.app.util.JsonParseUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 意图识别+上下文改写服务 - Phase2: 使用LLM同时完成意图识别和上下文改写
 *
 * 设计:
 * - 意图识别是主要目的,上下文改写是为子Graph提参服务的手段
 * - 调用方传入已格式化的chatHistory字符串(统一历史,含本域+他域),本类不再自行读取ChatMemory
 * - 改写后的输入传递给子Graph,使子Graph参数提取更准确
 * - 不依赖AgentStateManager，由调用方传入状态字符串
 *
 * RESUME不由本层输出: 本层只做意图识别和改写，RESUME由executeRoute根据suspendedAgents状态决定。
 */
@Slf4j
@Service
public class SubGraphRouter {

    private final ChatClient chatClient;
    private final SubGraphRegistry subGraphRegistry;
    private final ObjectMapper objectMapper;
    private final MetricsRegistry metrics;

    public SubGraphRouter(ChatClient chatClient, SubGraphRegistry subGraphRegistry, ObjectMapper objectMapper) {
        this(chatClient, subGraphRegistry, objectMapper, null);
    }

    @Autowired
    public SubGraphRouter(@Qualifier("intentChatClient") ChatClient chatClient,
                          SubGraphRegistry subGraphRegistry, ObjectMapper objectMapper, MetricsRegistry metrics) {
        this.chatClient = chatClient;
        this.subGraphRegistry = subGraphRegistry;
        this.objectMapper = objectMapper;
        this.metrics = metrics;
    }

    private static final String DEFAULT_TEMPLATE_PATH = "prompts/l1-intention.st";

    /**
     * Phase2: 意图识别 + 上下文改写
     *
     * @param sessionId 会话ID
     * @param userInput 用户原始输入
     * @param phase1Result Phase1的路由结果
     * @param currentAgent 当前活跃意图名称
     * @param sessionState 会话状态描述
     * @param disambigContext 消歧上下文
     * @param templatePath 提示词模板路径(纯规则模板)
     * @param chatHistoryMessages 对话历史Message对象列表(由调用方从MemorySessionStateStoreAdapter获取)
     * @param domainIntentScopeList 本领域意图的范围描述
     * @return 包含意图名称、改写后输入、归属判断的完整路由结果
     */
    public RoutingResult rewriteAndIdentify(String sessionId, String userInput,
                                             RoutingResult phase1Result,
                                             String currentAgent,
                                             String sessionState, String disambigContext,
                                             String templatePath,
                                             List<Message> chatHistoryMessages,
                                             String domainIntentScopeList) {
        try {
            // 静态规则 + 动态上下文分离 (参照 DomainRouter + l0-domain-rules.st 的范式)
            String staticRules = loadTemplate(templatePath != null ? templatePath : DEFAULT_TEMPLATE_PATH);
            String dynamicContext = buildDynamicContext(domainIntentScopeList, disambigContext);
            String systemPrompt = staticRules + "\n\n" + dynamicContext;

            long startMs = System.currentTimeMillis();
            AgentSpanContext spanContext = AgentSpanContext.openRouterSpan(
                    "L1-LLM2", "SubGraphRouter", sessionId, null, userInput);
            String content;
            try {
                content = chatClient.prompt()
                        .messages(com.mobileagent.app.util.ChatPromptComposer.compose(
                                systemPrompt, chatHistoryMessages, userInput))
                        .call()
                        .content();
            } catch (Exception exception) {
                spanContext.commitIntent("UNKNOWN", Map.of("routing.mode", "llm_error"));
                throw exception;
            }
            long elapsedMs = System.currentTimeMillis() - startMs;
            log.info("[SubGraphRouter] LLM call completed: durationMs={}, inputChars={}, responseChars={}",
                    elapsedMs, userInput == null ? 0 : userInput.length(),
                    content == null ? 0 : content.length());

            RoutingResult result = parseRewriteResponse(content, phase1Result, userInput);
            spanContext.commitIntent(result.getIntentName(), Map.of("routing.mode", "llm"));
            log.info("[SubGraphRouter] Result: intent={}, rewritten={}",
                    result.getIntentName(),
                    result.getRewrittenInput());
            return result;

        } catch (Exception e) {
            com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(e);
            log.error("[SubGraphRouter] LLM call failed: errorType={}",
                    e.getClass().getSimpleName());
            return RoutingResult.builder()
                    .routeType(phase1Result.getRouteType())
                    .intentName("UNKNOWN")
                    .rewrittenInput(userInput)
                    .reasoning("LLM调用失败,降级处理")
                    .build();
        }
    }

    /**
     * 构建动态上下文section — 追加到system末尾，与静态规则分离
     * (参照 DomainRouter.buildDynamicContext 的范式)
     */
    private String buildDynamicContext(String domainIntentScopeList, String disambigContext) {
        if (com.mobileagent.app.i18n.AppLocale.isEnglish(com.mobileagent.app.i18n.TurnContext.locale())) {
            String scope = domainIntentScopeList != null ? domainIntentScopeList : subGraphRegistry.getIntentListDescription(true);
            return "=== Registered domain intents (source values) ===\n" + scope
                    + "\n=== End intents ===\nDisambiguation context (verbatim):\n" + (disambigContext == null ? "none" : disambigContext)
                    + "\nIf answering a disambiguation question, map the choice to a candidate intent. A clear selection is not ambiguous. Unrelated input is UNKNOWN.";
        }
        String scopeList = domainIntentScopeList != null ? domainIntentScopeList
                : subGraphRegistry.getIntentListDescription();

        StringBuilder sb = new StringBuilder();
        sb.append("=== 当前领域意图 ===\n");
        sb.append(scopeList).append("\n");
        sb.append("=== 意图结束 ===\n");

        // 消歧上下文: 仅在消歧模式时注入
        if (disambigContext != null && !"无".equals(disambigContext) && !disambigContext.isBlank()) {
            sb.append("\n=== 消歧上下文 ===\n");
            sb.append("消歧回答处理:\n");
            sb.append("- 用户正在回答消歧追问，简短回答是对候选意图的选择\n");
            sb.append("- 必须将用户回答映射到候选意图之一\n");
            sb.append("- 明确选择后不再标记is_ambiguous=true\n");
            sb.append("- 回答与候选意图都不相关 → intent_name=UNKNOWN\n");
            sb.append("\n消歧上下文:\n");
            sb.append(disambigContext).append("\n");
            sb.append("=== 消歧结束 ===\n");
        }

        return sb.toString();
    }

    RoutingResult parseRewriteResponse(String content, RoutingResult phase1Result, String userInput) {
        try {
            String json = JsonParseUtils.extractJson(content);
            var node = objectMapper.readTree(json);

            String intentName = node.has("intent_name") ? node.get("intent_name").asText() : "UNKNOWN";
            String rewrittenInput = node.has("rewritten_input") ? node.get("rewritten_input").asText() : null;
            rewrittenInput = IntentRewriteSanitizer.usableRewritten(rewrittenInput, userInput);
            boolean ambiguous = node.has("is_ambiguous") && node.get("is_ambiguous").asBoolean();
            java.util.List<String> candidateIntents = null;
            if (node.has("candidate_intents") && node.get("candidate_intents").isArray()) {
                candidateIntents = new java.util.ArrayList<>();
                for (var candidate : node.get("candidate_intents")) {
                    candidateIntents.add(candidate.asText());
                }
            }

            RoutingResult result = RoutingResult.builder()
                    .routeType(phase1Result.getRouteType())
                    .intentName(intentName)
                    .rewrittenInput(rewrittenInput)
                    .reasoning(phase1Result.getReasoning())
                    .ambiguous(ambiguous)
                    .candidateIntents(candidateIntents)
                    .belongsToDomain(!node.has("belongs_to_domain") || node.get("belongs_to_domain").asBoolean(true))
                    .build();
            if (node.path("is_ambiguous").isBoolean() && node.path("intent_name").isTextual()
                    && !intentName.isBlank()) {
                recordRoutingAmbiguity(ambiguous);
            }
            return result;
        } catch (Exception e) {
            com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(e);
            log.warn("[SubGraphRouter] Failed to parse rewrite response: responseChars={}, errorType={}",
                    content == null ? 0 : content.length(), e.getClass().getSimpleName());
            return RoutingResult.builder()
                    .routeType(phase1Result.getRouteType())
                    .intentName("UNKNOWN")
                    .rewrittenInput(userInput)
                    .reasoning("解析失败")
                    .build();
        }
    }

    private void recordRoutingAmbiguity(boolean ambiguous) {
        if (metrics == null) {
            return;
        }
        try {
            metrics.recordIntentRouting(ambiguous);
        } catch (RuntimeException unavailableMetric) {
            // A telemetry failure must not turn a parsed routing decision into a fallback.
        }
    }

    private String loadTemplate(String path) {
        return com.mobileagent.app.i18n.PromptTemplateResolver.current(path);
    }
}
