package com.bankdemo.jiuwen.workflow;

import java.net.http.HttpHeaders;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Optional v1 response headers from the authenticated shared product knowledge route. */
record SharedRagStageTimings(Retrieval retrieval, Rerank rerank) {
    static final String VERSION_HEADER = "X-Bank-Rag-Stage-Timings";
    static final String VERSION = "v1";
    private static final String RETRIEVE_HEADER = "X-Bank-Rag-Retrieve";
    private static final String RERANK_HEADER = "X-Bank-Rag-Rerank";
    private static final String LABEL = "([A-Za-z0-9._-]{1,64})";
    private static final Pattern RETRIEVE = Pattern.compile("([0-9]{1,11});" + LABEL + ";" + LABEL + ";([0-9]{1,10})");
    private static final Pattern RERANK = Pattern.compile("([0-9]{1,11});" + LABEL + ";([0-9]{1,10});([0-9]{1,10})");
    private static final long MAX_NANOS = TimeUnit.SECONDS.toNanos(15);
    private static final SharedRagStageTimings EMPTY = new SharedRagStageTimings(null, null);

    record Retrieval(long nanos, String store, String index, int topK) { }

    record Rerank(long nanos, String model, int topK, int candidateCount) { }

    static SharedRagStageTimings from(HttpHeaders headers) {
        if (!VERSION.equals(singleHeader(headers, VERSION_HEADER))) {
            return EMPTY;
        }
        return new SharedRagStageTimings(
                retrieval(RETRIEVE.matcher(singleHeader(headers, RETRIEVE_HEADER))),
                rerank(RERANK.matcher(singleHeader(headers, RERANK_HEADER))));
    }

    private static String singleHeader(HttpHeaders headers, String name) {
        var values = headers.allValues(name);
        return values.size() == 1 ? values.get(0) : "";
    }

    private static Retrieval retrieval(Matcher match) {
        if (!match.matches()) {
            return null;
        }
        long nanos = Long.parseLong(match.group(1));
        long topK = Long.parseLong(match.group(4));
        return nanos <= MAX_NANOS && topK > 0 && topK <= Integer.MAX_VALUE
                ? new Retrieval(nanos, match.group(2), match.group(3), (int) topK) : null;
    }

    private static Rerank rerank(Matcher match) {
        if (!match.matches()) {
            return null;
        }
        long nanos = Long.parseLong(match.group(1));
        long topK = Long.parseLong(match.group(3));
        long candidates = Long.parseLong(match.group(4));
        return nanos <= MAX_NANOS && topK > 0 && topK <= Integer.MAX_VALUE && candidates <= Integer.MAX_VALUE
                ? new Rerank(nanos, match.group(2), (int) topK, (int) candidates) : null;
    }
}
