package com.mobileagent.app.router.subgraph;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.RoutingResult;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import com.mobileagent.app.util.JsonParseUtils;
import com.mobileagent.app.util.TemplateUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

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

    public SubGraphRouter(@Qualifier("intentChatClient") ChatClient chatClient,
                           SubGraphRegistry subGraphRegistry,
                           ObjectMapper objectMapper) {
        this.chatClient = chatClient;
        this.subGraphRegistry = subGraphRegistry;
        this.objectMapper = objectMapper;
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
     * @param templatePath 提示词模板路径
     * @param chatHistory 已格式化的对话历史字符串(由调用方从MemorySessionStateStoreAdapter获取)
     * @param domainIntentScopeList 本领域意图的范围描述
     * @return 包含意图名称、改写后输入、归属判断的完整路由结果
     */
    public RoutingResult rewriteAndIdentify(String sessionId, String userInput,
                                             RoutingResult phase1Result,
                                             String currentAgent,
                                             String sessionState, String disambigContext,
                                             String templatePath,
                                             String chatHistory,
                                             String domainIntentScopeList) {
        try {
            String systemPrompt = buildIntentionSystemPrompt(userInput, phase1Result,
                    currentAgent, sessionState, disambigContext, chatHistory,
                    templatePath != null ? templatePath : DEFAULT_TEMPLATE_PATH,
                    domainIntentScopeList);

            long startMs = System.currentTimeMillis();
            String content = chatClient.prompt()
                    .system(systemPrompt)
                    .user(userInput)
                    .call()
                    .content();
            long elapsedMs = System.currentTimeMillis() - startMs;
            log.info("[SubGraphRouter] LLM call completed in {}ms | sessionId={}, userInput={}", elapsedMs, sessionId, userInput);
            log.debug("[SubGraphRouter] LLM raw response: {}", content);

            RoutingResult result = parseRewriteResponse(content, phase1Result);
            log.info("[SubGraphRouter] Result: intent={}, rewritten={}, confidence={}",
                    result.getIntentName(),
                    result.getRewrittenInput(), result.getConfidence());
            return result;

        } catch (Exception e) {
            log.error("[SubGraphRouter] LLM call failed", e);
            return RoutingResult.builder()
                    .routeType(phase1Result.getRouteType())
                    .intentName("UNKNOWN")
                    .rewrittenInput(userInput)
                    .confidence(0.3)
                    .reasoning("LLM调用失败,降级处理")
                    .build();
        }
    }

    private String buildIntentionSystemPrompt(String userInput,
                                               RoutingResult phase1Result,
                                               String currentAgent,
                                               String sessionState, String disambigContext,
                                               String chatHistory,
                                               String templatePath,
                                               String domainIntentScopeList) {
        String template = loadTemplate(templatePath);
        String allIntentList = subGraphRegistry.getIntentListDescription();
        String scopeList = domainIntentScopeList != null ? domainIntentScopeList : allIntentList;

        // Disambiguation section: only inject when disambigContext has real content
        String disambigSection = "";
        if (disambigContext != null && !"无".equals(disambigContext) && !disambigContext.isBlank()) {
            disambigSection = "\n消歧回答处理:\n"
                + "- 用户正在回答消歧追问，简短回答是对候选意图的选择\n"
                + "- 必须将用户回答映射到候选意图之一\n"
                + "- 明确选择后不再标记is_ambiguous=true\n"
                + "- 回答与候选意图都不相关 → intent_name=UNKNOWN\n"
                + "\n消歧上下文:\n" + disambigContext;
        }

        return template
                .replace("{intent_scope_list}", scopeList)
                .replace("{message}", userInput)
                .replace("{chat_history}", chatHistory)
                .replace("{domain_name}", "")
                .replace("{disambig_section}", disambigSection);
    }

    private RoutingResult parseRewriteResponse(String content, RoutingResult phase1Result) {
        try {
            String json = JsonParseUtils.extractJson(content);
            var node = objectMapper.readTree(json);

            String intentName = node.has("intent_name") ? node.get("intent_name").asText() : "UNKNOWN";
            String rewrittenInput = node.has("rewritten_input") ? node.get("rewritten_input").asText() : phase1Result.getReasoning();
            double confidence = node.has("confidence") ? node.get("confidence").asDouble() : 0.5;

            boolean ambiguous = node.has("is_ambiguous") && node.get("is_ambiguous").asBoolean();
            java.util.List<String> candidateIntents = null;
            if (node.has("candidate_intents") && node.get("candidate_intents").isArray()) {
                candidateIntents = new java.util.ArrayList<>();
                for (var candidate : node.get("candidate_intents")) {
                    candidateIntents.add(candidate.asText());
                }
            }

            return RoutingResult.builder()
                    .routeType(phase1Result.getRouteType())
                    .intentName(intentName)
                    .rewrittenInput(rewrittenInput)
                    .confidence(confidence)
                    .reasoning(phase1Result.getReasoning())
                    .ambiguous(ambiguous)
                    .candidateIntents(candidateIntents)
                    .belongsToDomain(!node.has("belongs_to_domain") || node.get("belongs_to_domain").asBoolean(true))
                    .build();
        } catch (Exception e) {
            log.warn("[SubGraphRouter] Failed to parse rewrite response: {}", content, e);
            return RoutingResult.builder()
                    .routeType(phase1Result.getRouteType())
                    .intentName("UNKNOWN")
                    .rewrittenInput(phase1Result.getReasoning())
                    .confidence(0.3)
                    .reasoning("解析失败")
                    .build();
        }
    }

    private String loadTemplate(String path) {
        return TemplateUtils.loadTemplate(path);
    }
}
