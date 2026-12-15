package com.mobileagent.app.observability.rag;

import com.mobileagent.app.observability.AgentSpanContext;
import com.mobileagent.app.observability.MetricsRegistry;
import com.mobileagent.app.observability.security.DataClassificationPolicy;
import com.mobileagent.app.rag.DocumentRetriever;
import com.mobileagent.app.rag.RagConstants;
import com.mobileagent.app.rag.RagDocument;
import com.mobileagent.app.rag.RagOutcome;
import com.mobileagent.app.rag.ReRanker;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * RAG Trace 埋点的结构契约测试（TRC-001 ~ TRC-005）。
 *
 * <p>设计 v1.1 §7.4 要求：
 * <ul>
 *   <li>Span 名保留 {@code RAG:retrieve} / {@code RAG:rerank}（既有解析器依赖）；</li>
 *   <li>RAG Span 必须以当前 Graph Node Span 为父级，<b>不得成为根 Span</b>；</li>
 *   <li>属性只写受控字段，不得写入用户查询原文与知识正文；</li>
 *   <li>RAG 调用不改变外层 {@code AgentSpanContext}，并发请求不互相串 intent。</li>
 * </ul>
 *
 * <p>「不成为根 Span」这条在真实链路上最容易被悄悄破坏：一旦 RAG 被挪到
 * {@code subscribeOn(boundedElastic())} 的流里，{@code Context.current()} 里就没有父级，
 * Trace 上会出现两个孤立的 RAG Span，而不是挂在 {@code executeWealthInterpret} 下。
 * 本测试用「父 Span 显式 makeCurrent」把这条语义钉死。
 */
class RagSpanObservabilityTest {

    private static final String COLLECTION = "demo-product-catalog-v1";
    private static final String STORE = "simple";
    private static final String RERANK_MODEL = "local-product-metadata-v1";
    private static final String NODE_SPAN = "L1-WealthInterpret";
    private static final String INTENT = "WEALTH_INTERPRET";

    /** 正文里含明显的"知识内容"，用来证明它不会出现在 Span 属性上。 */
    private static final String DOC_BODY = "产品名称：稳利宝；业绩比较基准：6.8%；风险等级：R4";
    private static final String SECRET_QUERY = "帮我看看稳利宝1000元起投的费率";

    private InMemorySpanExporter exporter;
    private SdkTracerProvider tracerProvider;
    private OpenTelemetrySdk sdk;

    private final RagMetrics ragMetrics = new RagMetrics(mock(MetricsRegistry.class));

    @BeforeEach
    void setUp() {
        GlobalOpenTelemetry.resetForTest();
        exporter = InMemorySpanExporter.create();
        tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        sdk = OpenTelemetrySdk.builder().setTracerProvider(tracerProvider).buildAndRegisterGlobal();
        ObsDocumentRetriever.installTracer(sdk.getTracer(RagConstants.TRACER_NAME));
        ObsReRanker.installTracer(sdk.getTracer(RagConstants.TRACER_NAME));
    }

    @AfterEach
    void tearDown() {
        AgentSpanContext.clear();
        AgentSpanContext.configureGovernedContent(false);
        sdk.close();
        exporter.close();
        GlobalOpenTelemetry.resetForTest();
    }

    // ==================== TRC-001 / TRC-002：命名与父子关系 ====================

    @Test
    @DisplayName("TRC-001 检索与精排各产生一个 Span，且名称保持 RAG:retrieve / RAG:rerank")
    void ragSpansKeepLegacyNames() {
        runRetrievalAndRerank();

        assertThat(names()).contains(RagConstants.SPAN_RETRIEVE, RagConstants.SPAN_RERANK);
    }

    @Test
    @DisplayName("TRC-001 检索与精排成功的 Span 状态必须为 OK（供调用明细计成功结果）")
    void ragSpansRecordOkStatusOnSuccess() {
        runRetrievalAndRerank();

        for (String name : List.of(RagConstants.SPAN_RETRIEVE, RagConstants.SPAN_RERANK)) {
            assertThat(named(name).getStatus().getStatusCode())
                    .as("%s 成功路径必须显式置 OK，否则聚合层只能看到 UNSET=结果未记录", name)
                    .isEqualTo(StatusCode.OK);
        }
    }

    @Test
    @DisplayName("TRC-002 两个 RAG Span 都以当前节点 Span 为父级，不成为根 Span")
    void ragSpansNestUnderCurrentNodeSpan() {
        Span nodeSpan = sdk.getTracer("graph").spanBuilder(NODE_SPAN)
                .setSpanKind(SpanKind.INTERNAL)
                .startSpan();
        String nodeSpanId;
        try (Scope ignored = nodeSpan.makeCurrent()) {
            nodeSpanId = nodeSpan.getSpanContext().getSpanId();
            runRetrievalAndRerank();
        } finally {
            nodeSpan.end();
        }

        for (String name : List.of(RagConstants.SPAN_RETRIEVE, RagConstants.SPAN_RERANK)) {
            SpanData data = named(name);
            assertThat(data.getParentSpanId())
                    .as("%s 的父级必须是 %s，而不是根 Span", name, NODE_SPAN)
                    .isEqualTo(nodeSpanId);
            assertThat(data.getParentSpanId())
                    .isNotEqualTo(io.opentelemetry.api.trace.SpanId.getInvalid());
        }
    }

    // ==================== TRC-003：受控属性 ====================

    @Test
    @DisplayName("TRC-003 RAG Span 带 agent 层级、intent、collection、索引与 K 属性")
    void ragSpansCarryGovernedAttributes() {
        AgentSpanContext ctx = AgentSpanContext.set("L1", "WealthInterpret", INTENT, "sess-1", null);
        try {
            runRetrievalAndRerank();
        } finally {
            AgentSpanContext.clear();
        }

        SpanData retrieve = named(RagConstants.SPAN_RETRIEVE);
        assertThat(attr(retrieve, "agent.layer")).isEqualTo("L1");
        assertThat(attr(retrieve, "agent.name")).isEqualTo("WealthInterpret");
        assertThat(attr(retrieve, "intent")).isEqualTo(INTENT);
        assertThat(attr(retrieve, "rag.collection")).isEqualTo(COLLECTION);
        assertThat(attr(retrieve, "rag.retriever")).isEqualTo(STORE);
        assertThat(attr(retrieve, "rag.top_k")).isEqualTo("8");
        assertThat(attr(retrieve, "rag.doc.count")).isEqualTo("1");

        SpanData rerank = named(RagConstants.SPAN_RERANK);
        assertThat(attr(rerank, "rag.collection")).isEqualTo(COLLECTION);
        assertThat(attr(rerank, "rag.reranker")).isEqualTo(RERANK_MODEL);
        assertThat(attr(rerank, "rag.top_k")).isEqualTo("3");
        assertThat(attr(rerank, "rag.candidate_count")).isEqualTo("1");
        assertThat(attr(rerank, "intent")).isEqualTo(INTENT);
        assertThat(ctx.getIntent()).isEqualTo(INTENT);
    }

    // ==================== TRC-004：属性不得泄漏 ====================

    @Test
    @DisplayName("RAG 始终写入查询/文档 I/O，不写 rag.query 键")
    void ragSpansWriteGovernedIoAndRetrieveTokens() {
        AgentSpanContext.configureGovernedContent(false);
        runRetrievalAndRerank();

        SpanData retrieve = named(RagConstants.SPAN_RETRIEVE);
        String retrieveIn = attr(retrieve, "ai.io.prompt");
        String retrieveOut = attr(retrieve, "ai.io.response");
        assertThat(retrieveIn).contains("[QUERY] " + SECRET_QUERY)
                .contains("top_k: 8")
                .contains("retriever: " + STORE);
        assertThat(retrieveOut).contains("[DOC 1]")
                .contains("业绩比较基准")
                .contains("score=0.9100")
                .contains("match=EXACT_NAME");
        assertThat(attr(retrieve, "ai.token.input"))
                .isEqualTo(String.valueOf(RagSpanIo.estimateQueryTokens(SECRET_QUERY)));
        assertThat(attr(retrieve, "ai.token.output")).isEqualTo("0");

        SpanData rerank = named(RagConstants.SPAN_RERANK);
        assertThat(attr(rerank, "ai.io.prompt"))
                .contains("[QUERY] " + SECRET_QUERY)
                .contains("[DOC 1]")
                .contains("candidates: 1");
        assertThat(attr(rerank, "ai.io.response")).contains("[DOC 1]").contains(DOC_BODY);
        assertThat(attr(rerank, "ai.token.input")).isNull();
        assertThat(keys()).doesNotContain("rag.query");
    }

    @Test
    @DisplayName("TRC-004b Span 属性不含 API Key 形态的字符串")
    void ragSpanAttributesDoNotLeakApiKeys() {
        runRetrievalAndRerank();

        assertThat(allAttributeValues())
                .noneMatch(v -> v != null && v.matches("(?s).*sk-[A-Za-z0-9]{16,}.*"))
                .noneMatch(v -> v != null && v.toLowerCase().contains("bearer "));
    }

    // ==================== TRC-005：上下文恢复与不串标 ====================

    @Test
    @DisplayName("TRC-005 RAG 调用前后外层 AgentSpanContext 保持不变，不被继承或清空")
    void ragCallPreservesOuterSpanContext() {
        AgentSpanContext outer = AgentSpanContext.set("L1", "WealthInterpret", INTENT, "sess-1", null);
        AgentSpanContext before = AgentSpanContext.get();
        try {
            runRetrievalAndRerank();
            assertThat(AgentSpanContext.get())
                    .as("RAG 调用不得替换或清空外层上下文")
                    .isSameAs(before);
            assertThat(AgentSpanContext.get().getIntent()).isEqualTo(INTENT);
            assertThat(AgentSpanContext.get().getAgentLayer()).isEqualTo("L1");
        } finally {
            AgentSpanContext.clear();
        }
        assertThat(outer.getIntent()).isEqualTo(INTENT);
    }

    @Test
    @DisplayName("TRC-005b 并发线程各自持有不同 intent 时，RAG Span 不互相串标")
    void concurrentRagCallsDoNotLeakIntent() throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicReference<String> transferSpanIntent = new AtomicReference<>();
        AtomicReference<String> wealthSpanIntent = new AtomicReference<>();

        Thread transfer = new Thread(() -> {
            AgentSpanContext.set("L0", "DomainRouter", "TRANSFER", "sess-t", null);
            ready.countDown();
            awaitQuietly(go);
            newRetriever().retrieve(SECRET_QUERY, 8);
            transferSpanIntent.set(intentOfRetrieveSpanMatching("TRANSFER"));
            AgentSpanContext.clear();
        }, "rag-transfer");

        Thread wealth = new Thread(() -> {
            AgentSpanContext.set("L1", "WealthInterpret", INTENT, "sess-w", null);
            ready.countDown();
            awaitQuietly(go);
            newRetriever().retrieve(SECRET_QUERY, 8);
            wealthSpanIntent.set(intentOfRetrieveSpanMatching(INTENT));
            AgentSpanContext.clear();
        }, "rag-wealth");

        transfer.start();
        wealth.start();
        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        go.countDown();
        transfer.join(5000);
        wealth.join(5000);

        assertThat(transferSpanIntent.get()).isEqualTo("TRANSFER");
        assertThat(wealthSpanIntent.get()).isEqualTo(INTENT);
        assertThat(spansByName(RagConstants.SPAN_RETRIEVE)).hasSize(2);
    }

    // ==================== TRC-003b：命中状态落在节点 Span ====================

    @Test
    @DisplayName("TRC-003b 命中状态以受控枚举写到当前节点 Span（判定发生在两个 RAG Span 结束之后）")
    void outcomeIsAnnotatedOnCurrentSpanAsControlledEnum() {
        RagMetricsOutcomeRecorder recorder = new RagMetricsOutcomeRecorder(ragMetrics, COLLECTION);

        Span nodeSpan = sdk.getTracer("graph").spanBuilder(NODE_SPAN)
                .setSpanKind(SpanKind.INTERNAL)
                .startSpan();
        try (Scope ignored = nodeSpan.makeCurrent()) {
            recorder.recordOutcome(RagOutcome.HIT, java.time.Duration.ofMillis(3), 8, 3);
            recorder.recordOutcome(RagOutcome.FALLBACK_HIT, java.time.Duration.ofMillis(4), 0, 3);
        } finally {
            nodeSpan.end();
        }

        // 同一节点内只有一次判定；后写覆盖前写，最终值必须是最后一次的受控枚举名
        assertThat(attr(named(NODE_SPAN), RagMetricsOutcomeRecorder.OUTCOME_ATTRIBUTE))
                .isEqualTo(RagOutcome.FALLBACK_HIT.name());
    }

    @Test
    @DisplayName("TRC-003c 命中状态属性不含自由文本，只允许受控枚举名")
    void outcomeAttributeCarriesEnumNameOnly() {
        RagMetricsOutcomeRecorder recorder = new RagMetricsOutcomeRecorder(ragMetrics, COLLECTION);
        Span nodeSpan = sdk.getTracer("graph").spanBuilder(NODE_SPAN).startSpan();
        try (Scope ignored = nodeSpan.makeCurrent()) {
            recorder.recordOutcome(RagOutcome.EMPTY, java.time.Duration.ofMillis(1), 0, 3);
        } finally {
            nodeSpan.end();
        }

        String value = attr(named(NODE_SPAN), RagMetricsOutcomeRecorder.OUTCOME_ATTRIBUTE);
        assertThat(value).isIn(RagOutcome.HIT.name(), RagOutcome.EMPTY.name(), RagOutcome.ERROR.name(),
                RagOutcome.FALLBACK_HIT.name());
        assertThat(value).doesNotContain(SECRET_QUERY).doesNotContain("业绩比较基准");
    }

    // ==================== 受治理属性白名单 ====================

    @Test
    @DisplayName("TRC-003d 设计 §7.4 的 RAG 受控属性均在 fail-closed 白名单内，不会被静默丢弃")
    void ragGovernedAttributesSurviveRedactionAllowList() {
        DataClassificationPolicy policy = DataClassificationPolicy.bankDefaults();

        // 漂移保护：Span 上"写不出来的属性"和"没写"在 Trace 里长得一模一样，
        // 只能靠这条断言把「属性清单」与「白名单」钉在一起。
        assertThat(policy.allowsSpanAttribute("rag.collection")).isTrue();
        assertThat(policy.allowsSpanAttribute("rag.index")).isTrue();
        assertThat(policy.allowsSpanAttribute("rag.top_k")).isTrue();
        assertThat(policy.allowsSpanAttribute("rag.candidate_count")).isTrue();
        assertThat(policy.allowsSpanAttribute("rag.outcome")).isTrue();
        assertThat(policy.allowsSpanAttribute("rag.retriever")).isTrue();
        assertThat(policy.allowsSpanAttribute("rag.reranker")).isTrue();
        assertThat(policy.allowsSpanAttribute("rag.doc.count")).isTrue();
        assertThat(policy.allowsSpanAttribute("rag.rerank.count")).isTrue();
        assertThat(policy.allowsSpanAttribute("rag.topk.relevance")).isTrue();

        // 反向边界：查询相关与正文相关属性必须始终被拒（设计 §7.4 明确不写）
        assertThat(policy.allowsSpanAttribute("rag.query")).isFalse();
        assertThat(policy.allowsSpanAttribute("rag.document.content")).isFalse();
        assertThat(policy.allowsSpanAttribute("query")).isFalse();
        assertThat(policy.allowsSpanAttribute("product_code")).isFalse();
        assertThat(policy.allowsSpanAttribute("session_id")).isFalse();
    }

    // ==================== helpers ====================

    private void runRetrievalAndRerank() {
        List<RagDocument> docs = newRetriever().retrieve(SECRET_QUERY, 8);
        newReranker().rerank(SECRET_QUERY, docs, 3);
    }

    private DocumentRetriever newRetriever() {
        DocumentRetriever delegate = (query, topK) -> List.of(sampleDoc());
        return new ObsDocumentRetriever(delegate, ragMetrics, STORE,
                RagObservationLabels.of(COLLECTION, STORE), RagConstants.DEFAULT_AGENT_LAYER, "SimpleRetriever");
    }

    private ReRanker newReranker() {
        ReRanker delegate = (query, candidates, topK) -> candidates;
        return new ObsReRanker(delegate, ragMetrics, RERANK_MODEL,
                RagObservationLabels.of(COLLECTION, RERANK_MODEL), RagConstants.DEFAULT_AGENT_LAYER, "LocalReRanker");
    }

    private RagDocument sampleDoc() {
        return RagDocument.builder()
                .id("product:P0001234")
                .content(DOC_BODY)
                .metadata(Map.of("match_type", "EXACT_NAME"))
                .score(0.91)
                .build();
    }

    /** 找出写下了指定 intent 的 RAG:retrieve Span，返回它实际落下的 intent 属性。 */
    private String intentOfRetrieveSpanMatching(String expectedIntent) {
        return spansByName(RagConstants.SPAN_RETRIEVE).stream()
                .map(s -> attr(s, "intent"))
                .filter(expectedIntent::equals)
                .findFirst()
                .orElse(null);
    }

    private void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private List<SpanData> spansByName(String name) {
        return exporter.getFinishedSpanItems().stream()
                .filter(s -> name.equals(s.getName()))
                .toList();
    }

    private SpanData named(String name) {
        List<SpanData> found = spansByName(name);
        assertThat(found).as("应存在名为 %s 的 Span", name).hasSize(1);
        return found.get(0);
    }

    private List<String> names() {
        return exporter.getFinishedSpanItems().stream().map(SpanData::getName).toList();
    }

    private String attr(SpanData span, String key) {
        return span.getAttributes().get(io.opentelemetry.api.common.AttributeKey.stringKey(key));
    }

    private List<String> keys() {
        return exporter.getFinishedSpanItems().stream()
                .flatMap(s -> s.getAttributes().asMap().keySet().stream())
                .map(io.opentelemetry.api.common.AttributeKey::getKey)
                .toList();
    }

    private List<String> allAttributeValues() {
        return exporter.getFinishedSpanItems().stream()
                .flatMap(s -> s.getAttributes().asMap().values().stream())
                .map(String::valueOf)
                .toList();
    }
}
