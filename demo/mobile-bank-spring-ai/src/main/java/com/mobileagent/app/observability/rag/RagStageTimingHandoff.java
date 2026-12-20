package com.mobileagent.app.observability.rag;

import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;
import java.time.Duration;
import java.util.regex.Pattern;
import org.springframework.http.HttpHeaders;

/** Transfers stage timings for an internal lookup whose instrumented caller owns the hit-rate sample. */
public final class RagStageTimingHandoff {
    public static final String VERSION_HEADER = "X-Bank-Rag-Stage-Timings";
    public static final String VERSION = "v1";
    private static final String RETRIEVE_HEADER = "X-Bank-Rag-Retrieve";
    private static final String RERANK_HEADER = "X-Bank-Rag-Rerank";
    private static final ContextKey<RagStageTimingHandoff> CURRENT = ContextKey.named("bank-rag-stage-timing");
    private static final Pattern LABEL = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    private String retrieve;
    private String rerank;

    public Scope bind() {
        return Context.current().with(CURRENT, this).makeCurrent();
    }

    public HttpHeaders responseHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(VERSION_HEADER, VERSION);
        if (retrieve != null) {
            headers.set(RETRIEVE_HEADER, retrieve);
        }
        if (rerank != null) {
            headers.set(RERANK_HEADER, rerank);
        }
        return headers;
    }

    static boolean callerRecordsHitRate() {
        return Context.current().get(CURRENT) != null;
    }

    static boolean transferRetrieval(Duration elapsed, String store, String index, int topK) {
        RagStageTimingHandoff current = Context.current().get(CURRENT);
        if (current == null || current.retrieve != null || !valid(elapsed, topK)
                || !LABEL.matcher(store).matches() || !LABEL.matcher(index).matches()) {
            return false;
        }
        // v1: nanoseconds;vector_store;index;top_k. query_type is always text in this pipeline.
        current.retrieve = elapsed.toNanos() + ";" + store + ";" + index + ";" + topK;
        return true;
    }

    static boolean transferRerank(Duration elapsed, String model, int topK, int candidateCount) {
        RagStageTimingHandoff current = Context.current().get(CURRENT);
        if (current == null || current.rerank != null || !valid(elapsed, topK)
                || !LABEL.matcher(model).matches() || candidateCount < 0) {
            return false;
        }
        // v1: nanoseconds;rerank_model;top_k;candidate_count.
        current.rerank = elapsed.toNanos() + ";" + model + ";" + topK + ";" + candidateCount;
        return true;
    }

    private static boolean valid(Duration elapsed, int topK) {
        return elapsed != null && !elapsed.isNegative() && elapsed.compareTo(Duration.ofSeconds(15)) <= 0
                && topK > 0;
    }
}
