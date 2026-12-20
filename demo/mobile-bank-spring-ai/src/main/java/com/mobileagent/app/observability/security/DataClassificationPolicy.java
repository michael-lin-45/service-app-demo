package com.mobileagent.app.observability.security;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * Code-level enforcement policy for telemetry fields.
 *
 * <p>The YAML policy is the governable catalogue. This small immutable policy is the runtime
 * fail-closed boundary: unknown attributes are dropped and content-bearing names are denied even
 * if a caller accidentally adds them to an allow-list later.</p>
 */
public record DataClassificationPolicy(
        Set<String> allowedSpanAttributes,
        Pattern deniedAttributeNamePattern) {

    public DataClassificationPolicy {
        allowedSpanAttributes = Set.copyOf(allowedSpanAttributes);
    }

    public static DataClassificationPolicy bankDefaults() {
        return new DataClassificationPolicy(
                Set.of(
                        "agent.layer",
                        "agent.name",
                        "ai.span.kind",
                        "cancelled",
                        "error.type",
                        "graph.error.type",
                        "graph.id",
                        "graph.node.id",
                        "graph.node.outcome",
                        "graph.outcome",
                        "graph.run.id",
                        "graph.start.node",
                        "graph.thread.id.token",
                        "intent",
                        "llm.first_token_time",
                        "mcp.category",
                        "mcp.tool.name",
                        "model.name",
                        "rag.collection",
                        "rag.index",
                        "rag.top_k",
                        "rag.candidate_count",
                        "rag.outcome",
                        "rag.doc.count",
                        "rag.hit",
                        "rag.rerank.count",
                        "rag.reranker",
                        "rag.retriever",
                        "rag.topk.relevance",
                        "routing.mode",
                        "routing.reroute_count",
                        "e2e.first_visible_time",
                        "session.id.token",
                        "session.id",
                        "user.id.token",
                        "user.id",
                        "ai.token.input",
                        "ai.token.output",
                        "gen_ai.operation.name",
                        "gen_ai.provider.name",
                        "gen_ai.request.model",
                        "gen_ai.response.model",
                        "gen_ai.usage.input_tokens",
                        "gen_ai.usage.output_tokens",
                        "display.name",
                        "display.locale"),
                Pattern.compile(
                        "(?i).*(prompt|completion|response|rag[._-]?query|graph[._-]?state|"
                                + "password|secret|api[_-]?key|authorization|account|card|phone|"
                                + "mobile|identity|id[_-]?card).*"));
    }

    public boolean allowsSpanAttribute(String key) {
        return key != null
                && !deniedAttributeNamePattern.matcher(key).matches()
                && allowedSpanAttributes.contains(key);
    }
}
