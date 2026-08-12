package com.mobileagent.app.orchestration.tool;

import com.alibaba.cloud.ai.graph.agent.tool.StateAwareToolCallback;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.Map;

/**
 * MemoryQueryTool — 查询冷存储历史记录的工具 (StateAwareToolCallback)
 *
 * <p>chatAgent 和 ChatService 共享此工具。LLM 自主决定何时查记忆。
 *
 * <h3>调用链</h3>
 * <pre>
 * ReactAgent / ChatClient LLM 调用 memory_query(query, domain, days)
 *   → MemoryQueryTool.call(toolInput, toolContext)
 *   → OrchestrationStateAccessor.readSessionId(toolContext) 解析 sessionId
 *   → MemorySessionStateStoreAdapter.queryHistory(sessionId, query, domain, days)
 *   → 返回格式化历史记录文本
 * </pre>
 *
 * <h3>sessionId 解析</h3>
 * <p>编排层内（chatAgent）调用时，sessionId 从编排图 OverAllState 的 SESSION_ID 读取。
 * ChatService 调用时，sessionId 由 ChatService 通过 ToolContext 传入（或由 ChatClient 框架注入）。
 */
@Slf4j
public class MemoryQueryTool implements StateAwareToolCallback {

    // ★ C5 fix: ObjectMapper thread-safe, heavyweight — reuse as singleton (was: new per call())
    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();

    private static final String DEFAULT_INPUT_SCHEMA = """
        {
          "type": "object",
          "properties": {
            "query": {
              "type": "string",
              "description": "查询关键词或描述，如'上个月理财购买'、'转账记录'"
            },
            "domain": {
              "type": "string",
              "description": "域过滤（WEALTH/BILL/TRANSFER），默认 ALL 查所有域",
              "default": "ALL"
            },
            "days": {
              "type": "integer",
              "description": "时间窗口（天数），默认 180",
              "default": 180
            }
          },
          "required": ["query"]
        }
        """;

    private static final String TOOL_NAME = "memory_query";
    private static final String TOOL_DESCRIPTION = "查询用户历史交易和对话记录（跨会话冷存储）。当用户想回忆之前做过什么时调用此工具。";

    private final ToolDefinition toolDefinition;
    private final OrchestrationStateAccessor accessor;
    private final MemorySessionStateStoreAdapter sessionStore;

    public MemoryQueryTool(OrchestrationStateAccessor accessor,
                           MemorySessionStateStoreAdapter sessionStore) {
        this.accessor = accessor;
        this.sessionStore = sessionStore;
        this.toolDefinition = DefaultToolDefinition.builder()
            .name(TOOL_NAME)
            .description(TOOL_DESCRIPTION)
            .inputSchema(DEFAULT_INPUT_SCHEMA)
            .build();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return toolDefinition;
    }

    @Override
    public String call(String toolInput) {
        return call(toolInput, null);
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        // 1. Parse input
        String query = "";
        String domain = "ALL";
        int days = 180;
        if (toolInput != null && !toolInput.isEmpty()) {
            if (toolInput.startsWith("{")) {
                try {
                    Map<String, Object> parsed = MAPPER.readValue(toolInput,
                        new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
                    Object q = parsed.get("query");
                    if (q != null) query = q.toString();
                    Object d = parsed.get("domain");
                    if (d != null) domain = d.toString();
                    Object dys = parsed.get("days");
                    if (dys instanceof Number n) days = n.intValue();
                } catch (Exception e) {
                    log.debug("[MemoryQueryTool] Non-JSON input, using as query: {}", toolInput);
                    query = toolInput;
                }
            } else {
                query = toolInput;
            }
        }

        if (query.isEmpty()) {
            return "查询内容为空，请提供查询关键词。";
        }

        // 2. Resolve sessionId: first try ToolContext direct key (ChatService), then orchestration state (chatAgent)
        String sessionId = null;
        if (toolContext != null) {
            // ChatService path: sessionId injected directly into ToolContext
            Object sidObj = toolContext.getContext().get("sessionId");
            if (sidObj instanceof String s && !s.isEmpty()) {
                sessionId = s;
            }
            // Orchestration path: sessionId from OverAllState
            if (sessionId == null) {
                sessionId = accessor.readSessionId(toolContext).orElse(null);
            }
        }
        if (sessionId == null || sessionId.isEmpty()) {
            log.warn("[MemoryQueryTool] Cannot resolve sessionId from toolContext — memory query unavailable");
            return "无法查询历史记录：会话身份未知。";
        }

        // 3. Query long-term memory (cold storage agent_summary, cross-session by customerId)
        log.info("[MemoryQueryTool] Querying history: sessionId={}, query='{}', domain={}, days={}",
            sessionId, query, domain, days);
        try {
            String result = sessionStore.queryLongTermHistory(sessionId, domain, days);
            log.info("[MemoryQueryTool] Query completed: resultLen={}", result != null ? result.length() : 0);
            return result;
        } catch (Exception e) {
            log.error("[MemoryQueryTool] Query failed: sessionId={}, error={}", sessionId, e.getMessage(), e);
            return "查询历史记录时出错: " + e.getMessage();
        }
    }

    @Override
    public String toString() { return "MemoryQueryTool{name='memory_query'}"; }
}
