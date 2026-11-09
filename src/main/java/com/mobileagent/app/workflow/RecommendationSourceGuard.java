package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.agent.hook.*;
import com.alibaba.cloud.ai.graph.agent.interceptor.*;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.banking.BankingPort;
import com.mobileagent.app.execution.CancellationGuard;
import com.mobileagent.app.i18n.*;
import com.mobileagent.app.mock.ProductCatalog;
import com.mobileagent.app.tools.WealthProductQueryTool;
import org.springframework.ai.chat.messages.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/** Recommendation identity/source boundary. Never validates arbitrary investment reasoning. */
final class RecommendationSourceGuard {
    static final String SOURCES = "recommendation.productEvidence";
    static final String READY = "recommendation.evidenceReady";
    private static final String BOUNDARY = "recommendation.inputMessageCount";
    private static final ObjectMapper JSON = new ObjectMapper();
    private RecommendationSourceGuard() {}

    static Map<String, KeyStrategy> keys() {
        return Map.of(SOURCES, new ReplaceStrategy(), READY, new ReplaceStrategy(), BOUNDARY, new ReplaceStrategy());
    }

    /** Tool-only wrapper: keeps the native query, adds identities without another query. */
    static final class QueryTool extends WealthProductQueryTool {
        QueryTool(BankingPort banking, boolean observeProcess) {
            super(banking, observeProcess);
        }

        QueryTool(BankingPort banking) {
            this(banking, false);
        }
        @Override public String call(String input) {
            try {
                var actual = query(input);
                String content = actual.message() == null ? "" : actual.message();
                var codes = actual.success() ? codesInToolDisplay(content) : Set.<String>of();
                return JSON.writeValueAsString(Map.of("success", actual.success(), "content", content,
                        "verifiedProductCodes", codes));
            } catch (Exception failure) {
                CancellationGuard.rethrowIfCancelled(failure);
                return "{\"success\":false,\"content\":\"Product query unavailable\",\"verifiedProductCodes\":[]}";
            }
        }
    }

    private static Set<String> codesInToolDisplay(String display) {
        var codes = new LinkedHashSet<String>();
        for (String code : ProductReferences.references(display)) {
            ProductCatalog.find(code).filter(p -> p.code().equals(code)).ifPresent(p -> codes.add(p.code()));
        }
        // The native Chinese response has exact catalog-name rows; don't fuzzy-match model prose.
        for (String line : display.split("\\R")) {
            String row = line.stripLeading();
            if (!row.startsWith("- ")) continue;
            for (var product : ProductCatalog.all())
                if (row.startsWith("- " + product.name() + ":") || row.startsWith("- " + product.name() + "："))
                    codes.add(product.code());
        }
        return Set.copyOf(codes);
    }

    @HookPositions({HookPosition.BEFORE_AGENT, HookPosition.AFTER_AGENT})
    static final class SourceHook extends AgentHook {
        @Override public String getName() { return "RecommendationSources"; }
        @Override public Map<String, KeyStrategy> getKeyStrategys() { return keys(); }
        @Override public CompletableFuture<Map<String, Object>> beforeAgent(OverAllState state, RunnableConfig config) {
            int count = state.<List<?>>value("messages").orElse(List.of()).size();
            return CompletableFuture.completedFuture(Map.of(BOUNDARY, count, SOURCES, List.of(), READY, false));
        }
        @Override public CompletableFuture<Map<String, Object>> afterAgent(OverAllState state, RunnableConfig config) {
            List<?> messages = state.<List<?>>value("messages").orElse(List.of());
            int start = state.<Integer>value(BOUNDARY).orElse(messages.size());
            var actual = new ArrayList<Map<String, Object>>();
            for (int i = Math.max(0, start); i < messages.size(); i++) {
                if (!(messages.get(i) instanceof ToolResponseMessage message)) continue;
                for (var response : message.getResponses()) {
                    if (!"query_products".equals(response.name())) continue;
                    try {
                        var data = JSON.readTree(response.responseData());
                        if (!data.path("success").asBoolean(false) || !data.path("content").isTextual()) continue;
                        String content = data.path("content").asText();
                        Set<String> supported = codesInToolDisplay(content);
                        var codes = new LinkedHashSet<String>();
                        for (var value : data.path("verifiedProductCodes")) {
                            String code = value.asText();
                            if (supported.contains(code)) codes.add(code);
                        }
                        if (!codes.isEmpty()) actual.add(Map.of("content", content, "codes", List.copyOf(codes)));
                    } catch (Exception malformedToolData) {
                        // Unparseable/missing evidence cannot authorize generated product identities.
                    }
                }
            }
            return CompletableFuture.completedFuture(Map.of(SOURCES, List.copyOf(actual), READY, true));
        }
    }

    record Projection(String content, boolean rejected) {}
    static Projection project(OverAllState state, String generated, String locale) {
        var allowed = new HashSet<String>(); var recorded = new LinkedHashSet<String>();
        if (Boolean.TRUE.equals(state.value(READY).orElse(false))) {
            for (Object value : state.<List<?>>value(SOURCES).orElse(List.of())) {
                if (!(value instanceof Map<?, ?> source) || !(source.get("content") instanceof String text)
                        || !(source.get("codes") instanceof List<?> codes)) continue;
                Set<String> supported = codesInToolDisplay(text);
                for (Object code : codes) if (code instanceof String id && supported.contains(id)) allowed.add(id);
                if (!supported.isEmpty()) recorded.add(text);
            }
        }
        Set<String> claimed = ProductReferences.references(generated == null ? "" : generated);
        if (!claimed.isEmpty() && allowed.containsAll(claimed)) return new Projection(generated, false);
        String reason = allowed.isEmpty() ? "NO_VERIFIED_PRODUCTS" : claimed.isEmpty() ? "MISSING_PRODUCT_IDENTIFIERS" : "UNGROUNDED_PRODUCT_REFERENCE";
        org.slf4j.LoggerFactory.getLogger(RecommendationSourceGuard.class).warn("Recommendation source check rejected generated text: reason={}", reason);
        String fallback = recorded.isEmpty() ? Messages.get("recommendation.unavailable", locale)
                : Messages.get("recommendation.verifiedResults", locale) + "\n\n" + String.join("\n\n", recorded);
        return new Projection(fallback, true);
    }

    static ModelInterceptor instructions() {
        return new ModelInterceptor() {
            @Override public String getName() { return "RecommendationIdentityContract"; }
            @Override public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
                String system = request.getSystemMessage() == null ? "" : request.getSystemMessage().getText();
                return handler.call(ModelRequest.builder(request).systemMessage(new SystemMessage(system + "\n\n"
                        + Messages.get("recommendation.identityRule", TurnContext.locale()))).build());
            }
        };
    }
}
