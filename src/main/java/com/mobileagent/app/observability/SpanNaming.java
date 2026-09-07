package com.mobileagent.app.observability;

/** Canonical OpenTelemetry tracer names used by the agent process. */
public final class SpanNaming {

    public static final String APP = "mobile-ai-bank";
    public static final String GRAPH = "mobile-ai-bank-graph";
    public static final String CHAT = "obs-chat-model";
    public static final String MCP = "mcp-tool";
    public static final String RAG = "obs-rag";

    private SpanNaming() {
    }
}
