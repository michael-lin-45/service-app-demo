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
 * 上下文路由器 - Phase1: 使用LLM判断意图类型 (FOLLOW / SWITCH / CANCEL)
 *
 * 设计:
 * - 全部走LLM判断,不做确定性规则短路(避免误判)
 * - 调用方传入已格式化的chatHistory字符串，本类不再自行读取ChatMemory
 * - 不依赖AgentStateManager，由L1 Service传入状态字符串(currentAgent, pendingAgents, sessionState)
 *
 * 支持两种模板:
 * - 默认(l1-context.st): 理财L1使用,包含FOLLOW/SWITCH/CANCEL三种
 * - 简化(l1-context-simple.st): 转账/账单L1使用,包含FOLLOW/SWITCH/CANCEL三种
 *
 * RESUME语义不再由4B模型判断(需理解ABA历史模式，4B难以胜任)，
 * 改为SWITCH→代码自动升级：intentRouter识别意图后，若在suspendedAgents中存在则自动升级为RESUME。
 * CANCEL语义简单(取消性关键词)，4B模型可准确识别，识别后L1直接调cancelGraph干净终止L2子图。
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
     * @param currentAgent 当前活跃意图名称(如"TRANSFER"或"无")
     * @param pendingAgents 挂起的意图列表描述(如"WEALTH_CONSULT, WEALTH_INTERPRET"或"无")
     * @param templatePath 提示词模板路径
     * @param domainName 领域名称
     * @param chatHistory 已格式化的对话历史字符串(由调用方从GlobalSessionContext.messages获取)
     * @param lastQuestion 子智能体最后的提问，null表示无
     * @return 路由结果(至少包含routeType)
     */
    public RoutingResult route(String sessionId, String userInput,
                               String currentAgent, String pendingAgents,
                               String templatePath, String domainName, String chatHistory,
                               String lastQuestion) {
        try {
            String sessionState = buildSessionStateDescription(currentAgent, pendingAgents);
            String systemPrompt = buildRoutingSystemPrompt(userInput, currentAgent, pendingAgents,
                    sessionState, templatePath, domainName, chatHistory, lastQuestion);

            long startMs = System.currentTimeMillis();
            String content = chatClient.prompt()
                    .system(systemPrompt)
                    .user(userInput)
                    .call()
                    .content();
            long elapsedMs = System.currentTimeMillis() - startMs;
            log.info("[ContextRouter] LLM call completed in {}ms | sessionId={}, template={}, domain={}",
                    elapsedMs, sessionId, templatePath, domainName);
            log.debug("[ContextRouter] LLM raw response: {}", content);

            RoutingResult result = parseRoutingResponse(content, templatePath);
            log.info("[ContextRouter] LLM result: routeType={}, confidence={}",
                    result.getRouteType(), result.getConfidence());
            return result;

        } catch (Exception e) {
            log.error("[ContextRouter] LLM call failed, defaulting to SWITCH", e);
            return RoutingResult.builder()
                    .routeType("SWITCH")
                    .confidence(0.3)
                    .build();
        }
    }

    private String buildSessionStateDescription(String currentAgent, String pendingAgents) {
        StringBuilder sb = new StringBuilder();
        if (currentAgent != null && !"无".equals(currentAgent)) {
            sb.append("当前活跃意图: ").append(currentAgent);
        } else {
            sb.append("当前无活跃意图");
        }
        if (pendingAgents != null && !"无".equals(pendingAgents)) {
            sb.append("\n挂起的意图: ").append(pendingAgents);
        }
        return sb.toString();
    }

    private String buildRoutingSystemPrompt(String userInput,
                                             String currentAgent, String pendingAgents,
                                             String sessionState,
                                             String templatePath, String domainName,
                                             String chatHistory, String lastQuestion) {
        String template = loadTemplate(templatePath);
        String intentList = subGraphRegistry.getIntentListDescription();

        String lastQuestionContext;
        if (lastQuestion != null && !lastQuestion.isBlank()) {
            lastQuestionContext = """
                
                ===子智能体正在等待回答的问题===
                %s
                ===问题结束===
                
                ★ 关键判断 ★
                如果【子智能体的问题】非空，首要判断: 用户当前消息是否是在回答这个问题？
                  - 是(语义上直接回答/补充参数) → FOLLOW
                    例: 问题"风险偏好？"，用户"稳健" → FOLLOW
                    例: 问题"转给谁？"，用户"张三" → FOLLOW
                    例: 问题"金额？"，用户"500" → FOLLOW
                  - 取消/放弃(如"算了""不转了""取消") → CANCEL
                    例: 问题"转给谁？"，用户"不转了" → CANCEL（取消当前操作，不是回答问题）
                    例: 问题"金额？"，用户"算了" → CANCEL
                  - 否(用户提出了新问题/新需求/与问题无关) → SWITCH
                    例: 问题"风险偏好？"，用户"什么是风险等级" → SWITCH（不是在回答，是在反问）
                    例: 问题"转给谁？"，用户"查账单" → SWITCH（完全无关）
                """.formatted(lastQuestion);
        } else {
            lastQuestionContext = "";
        }

        String prompt = template
                .replace("{intent_list}", intentList)
                .replace("{message}", userInput)
                .replace("{current_agent}", currentAgent)
                .replace("{last_agent}", currentAgent)
                .replace("{pending_agents}", pendingAgents)
                .replace("{session_state}", sessionState)
                .replace("{chat_history}", chatHistory)
                .replace("{last_question_context}", lastQuestionContext);

        if (domainName != null) {
            prompt = prompt.replace("{domain_name}", domainName);
        }

        return prompt;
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
                    .confidence(node.has("confidence") ? node.get("confidence").asDouble() : 0.5)
                    .build();
        } catch (Exception e) {
            log.warn("[ContextRouter] Failed to parse routing response: {}", content, e);
            return RoutingResult.builder()
                    .routeType("SWITCH")
                    .confidence(0.3)
                    .build();
        }
    }

    private String normalizeRouteType(String routeType, boolean simpleMode) {
        if (routeType == null) return "SWITCH";
        return switch (routeType.toUpperCase()) {
            case "CONTINUE_FOLLOWUP", "FOLLOW" -> "FOLLOW";
            case "CANCEL_OPERATION", "CANCEL" -> "CANCEL";
            case "SWITCH_DIRECT", "SWITCH_COMPLEX", "SWITCH" -> "SWITCH";
            // Legacy RESUME mappings — 4B model should no longer output RESUME,
            // but handle gracefully if it does: treat as SWITCH (auto-upgrade to RESUME happens downstream)
            case "CONTINUE_RESUME", "RESUME_PENDING", "RESUME" -> "SWITCH";
            default -> "SWITCH";
        };
    }

    private String loadTemplate(String path) {
        return TemplateUtils.loadTemplate(path);
    }
}
