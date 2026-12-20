package com.mobileagent.app.i18n;

import com.mobileagent.app.observability.security.RedactingObservationHandler;
import io.opentelemetry.api.trace.Span;

import java.util.Map;

/**
 * 受控 span 显示名。只对已登记的稳定角色生成，不从用户输入推导，不改 agent.name。
 */
public final class SpanDisplayNames {

    private static final Map<String, String> ZH = Map.ofEntries(
            Map.entry("DomainRouter", "领域路由"),
            Map.entry("planNode", "编排规划"),
            Map.entry("summarizeNode", "结果汇总"),
            Map.entry("extractParams", "参数提取"),
            Map.entry("paramRouter", "参数路由"),
            Map.entry("executeWealthFilter", "产品筛选"),
            Map.entry("executeWealthInterpret", "产品解读"),
            Map.entry("askClarify", "补充提问"),
            Map.entry("askProductName", "确认产品"),
            Map.entry("executeBalanceQuery", "账户查询"),
            Map.entry("formatOutput", "结果整理"),
            Map.entry("graph.run", "图执行"),
            Map.entry("mcp.tool", "工具调用"),
            Map.entry("rag.retrieve", "知识检索"),
            Map.entry("rag.rerank", "知识重排"));

    private static final Map<String, String> EN = Map.ofEntries(
            Map.entry("DomainRouter", "Domain routing"),
            Map.entry("planNode", "Orchestration planning"),
            Map.entry("summarizeNode", "Result summary"),
            Map.entry("extractParams", "Parameter extraction"),
            Map.entry("paramRouter", "Parameter routing"),
            Map.entry("executeWealthFilter", "Product screening"),
            Map.entry("executeWealthInterpret", "Product explanation"),
            Map.entry("askClarify", "Clarifying question"),
            Map.entry("askProductName", "Confirm product"),
            Map.entry("executeBalanceQuery", "Account inquiry"),
            Map.entry("formatOutput", "Format result"),
            Map.entry("graph.run", "Graph run"),
            Map.entry("mcp.tool", "Tool call"),
            Map.entry("rag.retrieve", "Knowledge retrieval"),
            Map.entry("rag.rerank", "Knowledge rerank"));

    private SpanDisplayNames() {
    }

    public static String nameFor(String roleId, String locale) {
        if (roleId == null || roleId.isBlank()) {
            return null;
        }
        Map<String, String> dictionary = AppLocale.isEnglish(locale) ? EN : ZH;
        return dictionary.get(roleId);
    }

    public static void apply(RedactingObservationHandler handler, Span span, String roleId, String locale) {
        if (handler == null || span == null) {
            return;
        }
        String name = nameFor(roleId, locale);
        if (name == null) {
            return;
        }
        String canonical = AppLocale.orDefault(locale);
        handler.setAttribute(span, "display.name", name);
        handler.setAttribute(span, "display.locale", canonical);
    }
}
