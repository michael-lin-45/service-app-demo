package com.mobileagent.app.observability;

import com.mobileagent.app.rag.RagConstants;
import com.mobileagent.app.observability.trace.GraphTraceLifecycleListener;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Tracer;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;

/**
 * Injected tracers installed into static helpers that historically called
 * {@code GlobalOpenTelemetry.getTracer} with ad-hoc names.
 */
@Component
public class AgentTracers {

    private final Tracer app;
    private final Tracer graph;
    private final Tracer chat;
    private final Tracer wealthRecommend;
    private final Tracer mcp;
    private final Tracer rag;

    public AgentTracers(OpenTelemetry openTelemetry) {
        this.app = openTelemetry.getTracer(SpanNaming.APP);
        this.graph = openTelemetry.getTracer(SpanNaming.GRAPH);
        this.chat = openTelemetry.getTracer(SpanNaming.CHAT);
        this.wealthRecommend = openTelemetry.getTracer("saa-wealth-recommend", "1");
        this.mcp = openTelemetry.getTracer(SpanNaming.MCP, "1.0.0");
        this.rag = openTelemetry.getTracer(RagConstants.TRACER_NAME);
    }

    @PostConstruct
    void install() {
        AgentSpanContext.installTracer(app);
        GraphTraceLifecycleListener.installDefaultTracer(graph);
        ObsChatModel.installTracer(chat);
        ObsChatModel.installReasoningTracer(wealthRecommend);
        WealthToolProcessFacts.installTracer(wealthRecommend);
        McpToolCallback.installTracer(mcp);
        com.mobileagent.app.observability.rag.ObsDocumentRetriever.installTracer(rag);
        com.mobileagent.app.observability.rag.ObsReRanker.installTracer(rag);
    }

    public Tracer app() {
        return app;
    }

    public Tracer graph() {
        return graph;
    }

    public Tracer chat() {
        return chat;
    }
}
