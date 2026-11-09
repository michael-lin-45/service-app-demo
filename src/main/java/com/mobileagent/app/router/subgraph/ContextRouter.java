package com.mobileagent.app.router.subgraph;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.RoutingResult;
import com.mobileagent.app.observability.AgentSpanContext;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import com.mobileagent.app.util.JsonParseUtils;
import com.mobileagent.app.util.TemplateUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 上下文路由器 - Phase1: 使用LLM判断意图类型 (FOLLOW / SWITCH / CANCEL)
 *
 * 设计:
 * - 无活跃意图时(hasActiveAgent=false)直接短路返回SWITCH，省一次LLM调用
 * - 有活跃意图时走LLM判断FOLLOW/SWITCH/CANCEL
 * - 调用方传入已格式化的chatHistory字符串，本类不再自行读取ChatMemory
 * - 不依赖AgentStateManager，由L1 Service传入状态字符串(currentAgent, sessionState)
 *
 * RESUME是纯粹的代码行为: executeRoute根据suspendedAgents状态决定是否resume，
 * 不由LLM判断，也不经过本路由器输出。
 *
 * 支持两种模板:
 * - 默认(l1-context.st): 理财L1使用,包含FOLLOW/SWITCH/CANCEL三种
 * - 简化(l1-context-simple.st): 转账/账单L1使用,包含FOLLOW/SWITCH/CANCEL三种
 */
@Slf4j
@Service
public class ContextRouter {

    private final ChatClient chatClient;
    private final SubGraphRegistry subGraphRegistry;
    private final ObjectMapper objectMapper;

    public ContextRouter(@Qualifier("contextChatClient") ChatClient chatClient,
                        SubGraphRegistry subGraphRegistry,
                        ObjectMapper objectMapper) {
        this.chatClient = chatClient;
        this.subGraphRegistry = subGraphRegistry;
        this.objectMapper = objectMapper;
    }

    /**
     * Phase1: 判断意图类型
     *
     * @param sessionId 会话ID
     * @param userInput 用户输入
     * @param currentAgent 当前活跃意图名称(如"TRANSFER")，无活跃意图时传null
     * @param hasActiveAgent 是否存在活跃意图(用于短路判断，避免魔法字符串)
     * @param templatePath 提示词模板路径(纯规则模板)
     * @param domainName 领域名称
     * @param chatHistoryMessages 对话历史Message对象列表(由调用方从MemorySessionStateStoreAdapter获取)
     * @param lastQuestion 子智能体最后的提问，null表示无
     * @return 路由结果(至少包含routeType)
     */
    public RoutingResult route(String sessionId, String userInput,
                               String currentAgent, boolean hasActiveAgent,
                               String templatePath, String domainName, List<Message> chatHistoryMessages,
                               String lastQuestion) {
        // 无活跃意图 → FOLLOW/CANCEL无意义，直接 SWITCH，但仍开 span 以便看见判断结果
        if (!hasActiveAgent) {
            log.info("[ContextRouter] No active agent -> short-circuit SWITCH");
            AgentSpanContext spanContext = AgentSpanContext.openRouterSpan(
                    "L1-LLM1", "ContextRouter", sessionId, null, userInput);
            spanContext.commitIntent("SWITCH", Map.of("routing.mode", "short_circuit"));
            return RoutingResult.builder()
                    .routeType("SWITCH")
                    .reasoning("无活跃意图，必定为新意图")
                    .build();
        }

        try {
            String currentAgentDisplay = currentAgent != null ? currentAgent
                    : (com.mobileagent.app.i18n.AppLocale.isEnglish(
                        com.mobileagent.app.i18n.TurnContext.locale()) ? "none" : "无");
            String sessionState = buildSessionStateDescription(currentAgentDisplay);

            // 静态规则 + 动态上下文分离 (参照 DomainRouter + l0-domain-rules.st 的范式)
            String staticRules = loadTemplate(templatePath);
            boolean english = com.mobileagent.app.i18n.AppLocale.isEnglish(
                com.mobileagent.app.i18n.TurnContext.locale());
            String dynamicContext = buildDynamicContext(sessionState, currentAgentDisplay,
                    domainName, lastQuestion, subGraphRegistry.getIntentListDescription(english));
            String systemPrompt = staticRules + "\n\n" + dynamicContext;

            long startMs = System.currentTimeMillis();
            AgentSpanContext spanContext = AgentSpanContext.openRouterSpan(
                    "L1-LLM1", "ContextRouter", sessionId, null, userInput);
            String content;
            try {
                content = chatClient.prompt()
                        .messages(com.mobileagent.app.util.ChatPromptComposer.compose(
                                systemPrompt, chatHistoryMessages, userInput))
                        .call()
                        .content();
            } catch (Exception exception) {
                spanContext.commitIntent("SWITCH", Map.of("routing.mode", "llm_error"));
                throw exception;
            }
            long elapsedMs = System.currentTimeMillis() - startMs;
            log.info("[ContextRouter] LLM call completed: durationMs={}, template={}, domain={}, inputChars={}, responseChars={}",
                    elapsedMs, templatePath, domainName,
                    userInput == null ? 0 : userInput.length(),
                    content == null ? 0 : content.length());

            RoutingResult result = parseRoutingResponse(content, templatePath);
            spanContext.commitIntent(result.getRouteType(), Map.of("routing.mode", "llm"));
            log.info("[ContextRouter] LLM result: routeType={}",
                    result.getRouteType());
            return result;

        } catch (Exception e) {
            com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(e);
            log.error("[ContextRouter] LLM call failed, defaulting to SWITCH: errorType={}",
                    e.getClass().getSimpleName());
            return RoutingResult.builder()
                    .routeType("SWITCH")
                    .build();
        }
    }

    private String buildSessionStateDescription(String currentAgent) {
        if (currentAgent != null && !"无".equals(currentAgent)) {
            return "当前活跃意图: " + currentAgent;
        }
        return "当前无活跃意图";
    }

    /**
     * 构建动态上下文section — 追加到system末尾，与静态规则分离
     * (参照 DomainRouter.buildDynamicContext 的范式)
     */
    private String buildDynamicContext(String sessionState, String currentAgent,
                                       String domainName, String lastQuestion,
                                       String intentList) {
        if (com.mobileagent.app.i18n.AppLocale.isEnglish(com.mobileagent.app.i18n.TurnContext.locale())) {
            return "=== Current session context ===\nDomain: " + domainName + "\nActive intent: " + currentAgent
                    + "\nPending assistant question (verbatim):\n" + (lastQuestion == null ? "none" : lastQuestion)
                    + "\nA direct answer/parameter supplement is FOLLOW; explicit cancellation is CANCEL; a conceptual question or unrelated action is SWITCH."
                    + "\nRegistered intents (source values):\n" + intentList + "\n=== End context ===";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("=== 当前会话上下文 ===\n");

        if (domainName != null) {
            sb.append("当前领域: ").append(domainName).append("\n");
        }
        sb.append(sessionState).append("\n");
        sb.append("当前活跃意图: ").append(currentAgent).append("\n");

        if (lastQuestion != null && !lastQuestion.isBlank()) {
            sb.append("\n=== 子智能体正在等待回答的问题 ===\n");
            sb.append(lastQuestion).append("\n");
            sb.append("=== 问题结束 ===\n");
            sb.append("\n★ 关键判断 ★\n");
            sb.append("如果子智能体的问题非空，首要判断: 用户当前消息是否是在回答这个问题？\n");
            sb.append("  - 是(语义上直接回答/补充参数) → FOLLOW\n");
            sb.append("    例: 问题\"风险偏好？\"，用户\"稳健\" → FOLLOW\n");
            sb.append("    例: 问题\"转给谁？\"，用户\"张三\" → FOLLOW\n");
            sb.append("    例: 问题\"金额？\"，用户\"500\" → FOLLOW\n");
            sb.append("  - 取消/放弃(如\"算了\"\"不转了\"\"取消\") → CANCEL\n");
            sb.append("    例: 问题\"转给谁？\"，用户\"不转了\" → CANCEL\n");
            sb.append("    例: 问题\"金额？\"，用户\"算了\" → CANCEL\n");
            sb.append("  - 否(用户提出了新问题/新需求/与问题无关) → SWITCH\n");
            sb.append("    例: 问题\"风险偏好？\"，用户\"什么是风险等级\" → SWITCH\n");
            sb.append("    例: 问题\"转给谁？\"，用户\"查账单\" → SWITCH\n");
        }

        sb.append("\n=== 已注册意图列表 ===\n");
        sb.append(intentList).append("\n");
        sb.append("=== 意图列表结束 ===\n");

        sb.append("=== 上下文结束 ===");
        return sb.toString();
    }

    private RoutingResult parseRoutingResponse(String content, String templatePath) {
        try {
            String json = JsonParseUtils.extractJson(content);
            var node = objectMapper.readTree(json);

            String routeType = node.has("route_type") ? node.get("route_type").asText() : "SWITCH";
            boolean simpleMode = templatePath != null && templatePath.contains("simple");
            routeType = normalizeRouteType(routeType, simpleMode);

            return RoutingResult.builder()
                    .routeType(routeType)
                    .build();
        } catch (Exception e) {
            com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(e);
            log.warn("[ContextRouter] Failed to parse routing response: responseChars={}, errorType={}",
                    content == null ? 0 : content.length(), e.getClass().getSimpleName());
            return RoutingResult.builder()
                    .routeType("SWITCH")
                    .build();
        }
    }

    private String normalizeRouteType(String routeType, boolean simpleMode) {
        if (routeType == null) return "SWITCH";
        return switch (routeType.toUpperCase()) {
            case "CONTINUE_FOLLOWUP", "FOLLOW" -> "FOLLOW";
            case "CANCEL_OPERATION", "CANCEL" -> "CANCEL";
            case "SWITCH_DIRECT", "SWITCH_COMPLEX", "SWITCH" -> "SWITCH";
            // RESUME — 代码根据suspendedAgents状态决定，不由LLM输出。
            // 若LLM意外输出RESUME，视为SWITCH（下游executeRoute根据状态自动resume）
            case "CONTINUE_RESUME", "RESUME_PENDING", "RESUME" -> "SWITCH";
            default -> "SWITCH";
        };
    }

    private String loadTemplate(String path) {
        return com.mobileagent.app.i18n.PromptTemplateResolver.current(path);
    }
}
