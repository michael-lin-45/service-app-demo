package com.mobileagent.app.rag;

import com.mobileagent.app.rag.adapter.ProductCatalogDocumentSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RAG 编排结果判定测试（用例 OUT-001~003、RET-005/006、MET-005）。
 *
 * <p>本类钉住设计 v1.1 §5.3 的核心收敛：<b>命中判定只在一处发生</b>。
 * 改造前 {@code ObsDocumentRetriever} 与 {@code RagPipeline} 各算一次 hit，
 * 于是同一轮业务可能产生两个 hit-rate 样本，QLT-011 的分母随之失真。
 * 现在装饰器只负责"操作记录"（耗时、候选数），{@code RagPipeline} 负责"结果判定"，
 * 且每轮<b>恰好一次</b>。
 *
 * <p>另一条不可退让的性质是 <b>ERROR 也进分母</b>（MET-006 的前置）：
 * 异常若只是记个 counter 就抛出去，QLT-011 的分母会只剩成功请求，
 * "空结果率"会被稀释成一个虚假的好数字。
 */
class RagPipelineOutcomeTest {

    private static final double MIN_SCORE = 0.50;
    private static final String KNOWLEDGE_VERSION = "product-catalog-v1";

    // ==================== OUT-001：HIT ====================

    @Test
    @DisplayName("OUT-001 有效向量证据 → HIT，且恰好产生一个 hit 样本")
    void out001HitFromVectorEvidence() {
        StubRetriever retriever = new StubRetriever(List.of(doc("WL-KJ-JJ", 0.72, MatchType.NONE)));
        RecordingRecorder recorder = new RecordingRecorder();
        RagPipeline pipeline = pipeline(retriever, recorder);

        RagRetrieveResult result = pipeline.retrieveAndRerank("科技主题理财", 8, 3);

        assertThat(result.getOutcome()).isEqualTo(RagOutcome.HIT);
        assertThat(result.getDocuments()).hasSize(1);
        assertThat(recorder.outcomes).as("每轮只能有一个结果样本").containsExactly(RagOutcome.HIT);
        assertThat(result.getCandidateCount()).isEqualTo(1);
        assertThat(result.getCandidateK()).isEqualTo(8);
        assertThat(result.getKnowledgeVersion()).isEqualTo(KNOWLEDGE_VERSION);
    }

    @Test
    @DisplayName("OUT-001b 目录实体命中 → HIT，即使向量分为 0")
    void out001bCatalogEntityHitBeatsZeroScore() {
        StubRetriever retriever = new StubRetriever(List.of(doc("WLB-WJ", 0.0, MatchType.EXACT_NAME)));
        RecordingRecorder recorder = new RecordingRecorder();
        RagPipeline pipeline = pipeline(retriever, recorder);

        RagRetrieveResult result = pipeline.retrieveAndRerank("稳利宝稳健版", 8, 3);

        assertThat(result.getOutcome())
                .as("规范名/编码/别名命中目录即视为有可用产品事实，不看向量分")
                .isEqualTo(RagOutcome.HIT);
        assertThat(recorder.outcomes).containsExactly(RagOutcome.HIT);
    }

    // ==================== OUT-002：EMPTY ====================

    @Test
    @DisplayName("OUT-002 无实体命中且最佳分低于阈值 → EMPTY，hit 样本为 0")
    void out002EmptyWhenBestScoreBelowThreshold() {
        StubRetriever retriever = new StubRetriever(List.of(
                doc("WL-KJ-JJ", 0.31, MatchType.NONE),
                doc("JJ-KJ-CZ", 0.22, MatchType.NONE)));
        RecordingRecorder recorder = new RecordingRecorder();
        RagPipeline pipeline = pipeline(retriever, recorder);

        RagRetrieveResult result = pipeline.retrieveAndRerank("今天天气怎么样", 8, 3);

        assertThat(result.getOutcome()).isEqualTo(RagOutcome.EMPTY);
        assertThat(recorder.outcomes).containsExactly(RagOutcome.EMPTY);
        assertThat(recorder.lastLatency).isNotNull();
    }

    @Test
    @DisplayName("OUT-002b 空候选 → EMPTY（不是 HIT，也不是异常）")
    void out002bEmptyOnNoCandidates() {
        StubRetriever retriever = new StubRetriever(List.of());
        RecordingRecorder recorder = new RecordingRecorder();
        RagPipeline pipeline = new RagPipeline(retriever, (q, docs, k) -> {
            throw new AssertionError("No candidates must bypass the instrumented reranker");
        }, 0.62, "test", recorder);

        RagRetrieveResult result = pipeline.retrieveAndRerank("查无此物", 8, 3);

        assertThat(result.getOutcome()).isEqualTo(RagOutcome.EMPTY);
        assertThat(result.getDocuments()).isEmpty();
        assertThat(result.getCandidateCount()).isZero();
        assertThat(recorder.outcomes).containsExactly(RagOutcome.EMPTY);
    }

    // ==================== OUT-003：ERROR ====================

    @Test
    @DisplayName("OUT-003 检索异常 → ERROR，hit 样本为 0，且异常不外抛给业务")
    void out003ErrorEntersDenominator() {
        StubRetriever retriever = new StubRetriever(List.of());
        retriever.failure = new IllegalStateException("索引未就绪");
        RecordingRecorder recorder = new RecordingRecorder();
        RagPipeline pipeline = pipeline(retriever, recorder);

        RagRetrieveResult result = pipeline.retrieveAndRerank("稳利宝稳健版", 8, 3);

        assertThat(result.getOutcome())
                .as("Provider/索引故障是业务受控回退分支，不是调用方的编程错误")
                .isEqualTo(RagOutcome.ERROR);
        assertThat(recorder.outcomes).as("ERROR 必须进分母，否则 QLT-011 会被异常稀释").containsExactly(RagOutcome.ERROR);
        assertThat(result.getDiagnostics()).containsEntry("error_type", "IllegalStateException");
    }

    // ==================== RET-005 / RET-006：K 边界 ====================

    @Test
    @DisplayName("RET-005b candidateK 传给检索器，最终结果不超过 topK")
    void ret005bCandidateKAndTopKAreIndependent() {
        List<RagDocument> many = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            many.add(doc("P-" + i, 0.60 + i * 0.01, MatchType.NONE));
        }
        StubRetriever retriever = new StubRetriever(many);
        RecordingRecorder recorder = new RecordingRecorder();
        RagPipeline pipeline = pipeline(retriever, recorder);

        RagRetrieveResult result = pipeline.retrieveAndRerank("随便问一句", 8, 3);

        assertThat(retriever.lastTopK).as("检索阶段必须按 candidateK 取候选").isEqualTo(8);
        assertThat(result.getDocuments()).as("最终结果必须被 topK 截断").hasSize(3);
        assertThat(result.getRequestedTopK()).isEqualTo(3);
    }

    @Test
    @DisplayName("RET-006 非法 K（candidateK<1 或 candidateK<topK）被拒绝，不自动交换")
    void ret006IllegalKIsRejected() {
        StubRetriever retriever = new StubRetriever(List.of());
        RecordingRecorder recorder = new RecordingRecorder();
        RagPipeline pipeline = pipeline(retriever, recorder);

        assertThatThrownBy(() -> pipeline.retrieveAndRerank("稳利宝稳健版", 0, 3))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> pipeline.retrieveAndRerank("稳利宝稳健版", 2, 3))
                .as("candidateK < topK 是无意义的配置，静默交换只会掩盖错误")
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(retriever.calls).as("参数非法时不得触碰检索器").isZero();
        assertThat(recorder.outcomes).as("参数非法属编程错误，不产生业务结果样本").isEmpty();
    }

    // ==================== MET-005：不重复采样 ====================

    @Test
    @DisplayName("MET-005 单次调用只产生一个 hit 样本（无论候选多少篇）")
    void met005ExactlyOneSamplePerCall() {
        List<RagDocument> many = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            many.add(doc("P-" + i, 0.90, MatchType.NONE));
        }
        StubRetriever retriever = new StubRetriever(many);
        RecordingRecorder recorder = new RecordingRecorder();
        RagPipeline pipeline = pipeline(retriever, recorder);

        pipeline.retrieveAndRerank("随便问一句", 8, 3);

        assertThat(recorder.outcomes).as("8 篇候选只能产生 1 个样本，不能每篇一个").hasSize(1);
    }

    // ==================== helpers ====================

    private static RagPipeline pipeline(DocumentRetriever retriever, RagOutcomeRecorder recorder) {
        return new RagPipeline(retriever, new PassThroughReRanker(), MIN_SCORE, KNOWLEDGE_VERSION, recorder);
    }

    private static RagDocument doc(String code, double score, MatchType matchType) {
        Map<String, Object> meta = new LinkedHashMap<>();
        if (code != null) {
            meta.put(ProductCatalogDocumentSource.METADATA_PRODUCT_CODE, code);
        }
        if (matchType != null) {
            meta.put(MatchType.METADATA_KEY, matchType.name());
        }
        return RagDocument.builder()
                .id("product:" + code)
                .content("产品名称：" + code)
                .metadata(meta)
                .score(score)
                .build();
    }

    /** 可控返回值的假检索器。 */
    static final class StubRetriever implements DocumentRetriever {

        private final List<RagDocument> result;
        volatile RuntimeException failure;
        volatile int calls;
        volatile int lastTopK = -1;

        StubRetriever(List<RagDocument> result) {
            this.result = result;
        }

        @Override
        public List<RagDocument> retrieve(String query, int topK) {
            calls++;
            lastTopK = topK;
            if (failure != null) {
                throw failure;
            }
            return result;
        }
    }

    /** 保持检索顺序、只做 topK 截断的精排桩（本用例验证的是流水线判定，不是排序规则）。 */
    static final class PassThroughReRanker implements ReRanker {

        @Override
        public List<RagDocument> rerank(String query, List<RagDocument> candidates, int topK) {
            if (candidates == null || candidates.isEmpty()) {
                return List.of();
            }
            int k = (topK <= 0) ? candidates.size() : Math.min(topK, candidates.size());
            return new ArrayList<>(candidates.subList(0, k));
        }
    }

    /** 记录结果样本及其时长的假记录器。 */
    static final class RecordingRecorder implements RagOutcomeRecorder {

        final List<RagOutcome> outcomes = new ArrayList<>();
        volatile Duration lastLatency;
        volatile int lastCandidateCount = -1;
        volatile int lastTopK = -1;

        @Override
        public void recordOutcome(RagOutcome outcome, Duration latency, int candidateCount, int topK) {
            outcomes.add(outcome);
            lastLatency = latency;
            lastCandidateCount = candidateCount;
            lastTopK = topK;
        }
    }
}
