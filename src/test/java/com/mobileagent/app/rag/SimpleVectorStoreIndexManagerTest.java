package com.mobileagent.app.rag;

import com.mobileagent.app.rag.adapter.SimpleVectorStoreIndexManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 向量索引生命周期测试（用例 IDX-001~005）。
 *
 * <p>本类钉住两条不可退让的性质：
 * <ol>
 *   <li><b>原子发布</b>：任何批次失败或维度不一致，都不允许把半成品索引暴露给查询（IDX-003）；</li>
 *   <li><b>建索引不是查询</b>：索引构建不得产生 RUN-006 查询样本（IDX-005）。</li>
 * </ol>
 *
 * <p>测试刻意<b>不使用真实的 {@code SimpleVectorStore}</b>：本用例要验证的是分批、维度锁定、
 * 状态机与原子发布这套<b>自有逻辑</b>，而不是 Spring AI 内部的向量写入细节。
 * 故通过 {@code storeFactory} 注入记录型假 store、通过 {@code EmbeddingModel} 注入可控维度/故障，
 * 让每条断言都指向本项目自己的代码。
 */
class SimpleVectorStoreIndexManagerTest {

    private static final int DIM = 1024;

    private final StubDocumentSource source = new StubDocumentSource(48);

    // ==================== IDX-001：就绪前不接受检索 ====================

    @Test
    @DisplayName("IDX-001 刚构造（未建索引）时为 INITIALIZING，且不暴露任何 store")
    void idx001InitializingBeforeBuild() throws Exception {
        SimpleVectorStoreIndexManager m = newManager(new StubEmbeddingModel(i -> DIM, Set.of()),
                new RecordingVectorStore(), 16);

        assertThat(m.state()).isEqualTo(SimpleVectorStoreIndexManager.State.INITIALIZING);
        assertThat(m.isReady()).isFalse();
        assertThat(m.publishedStore()).as("就绪前不得暴露半成品索引").isNull();
        assertThat(m.lockedDimension()).isEqualTo(-1);
        assertThat(m.awaitReady(Duration.ofMillis(50))).as("未就绪时等待应超时返回 false").isFalse();
    }

    // ==================== IDX-002：恰好 3 批 + 一次性 READY ====================

    @Test
    @DisplayName("IDX-002 48 篇 / batch=16 → 恰好 3 批，成功后一次性 READY")
    void idx002ExactlyThreeBatchesThenReady() {
        RecordingVectorStore store = new RecordingVectorStore();
        SimpleVectorStoreIndexManager m = newManager(new StubEmbeddingModel(i -> DIM, Set.of()), store, 16);

        m.build();

        assertThat(store.batchSizes()).as("必须恰好 3 批，且每批 16 篇").containsExactly(16, 16, 16);
        assertThat(m.batchCount()).isEqualTo(3);
        assertThat(m.state()).isEqualTo(SimpleVectorStoreIndexManager.State.READY);
        assertThat(m.isReady()).isTrue();
        assertThat(m.lockedDimension()).as("维度必须锁定为首次成功响应的维度").isEqualTo(DIM);
        assertThat(m.publishedStore()).isSameAs(store);
        assertThat(m.lastFailure()).isNull();
    }

    // ==================== IDX-003：批次失败 / 维度不一致都不得发布半成品 ====================

    @Test
    @DisplayName("IDX-003 第 2 批失败 → DEGRADED，且查询看不到第 1 批半成品")
    void idx003SecondBatchFailureDoesNotPublish() {
        RecordingVectorStore store = new RecordingVectorStore();
        SimpleVectorStoreIndexManager m = newManager(new StubEmbeddingModel(i -> DIM, Set.of(2)), store, 16);

        m.build();

        assertThat(m.state()).isEqualTo(SimpleVectorStoreIndexManager.State.DEGRADED);
        assertThat(m.isReady()).isFalse();
        assertThat(m.publishedStore()).as("半成品索引绝不可发布").isNull();
        assertThat(m.lockedDimension()).isEqualTo(-1);
        assertThat(m.lastFailure()).isInstanceOf(IllegalStateException.class);
        // 批次写到了临时 store 上，但那个 store 从未被发布。
        assertThat(store.batchSizes()).as("只写到了未发布的临时索引").containsExactly(16);
        assertThat(store).isNotSameAs(m.publishedStore());
    }

    @Test
    @DisplayName("IDX-003b 后续批次维度不一致 → 整次建索引失败，不形成混合维度索引")
    void idx003bDimensionMismatchFailsWholeBuild() {
        RecordingVectorStore store = new RecordingVectorStore();
        // 第 1 批 1024 维，第 2 批漂移到 768 维。
        SimpleVectorStoreIndexManager m =
                newManager(new StubEmbeddingModel(i -> i == 2 ? 768 : DIM, Set.of()), store, 16);

        m.build();

        assertThat(m.state()).isEqualTo(SimpleVectorStoreIndexManager.State.DEGRADED);
        assertThat(m.publishedStore()).isNull();
        assertThat(m.lockedDimension()).isEqualTo(-1);
        assertThat(String.valueOf(m.lastFailure().getMessage()))
                .as("失败原因必须指明维度不一致，便于定位 Provider 换模")
                .contains("dimension");
        assertThat(store.batchSizes()).containsExactly(16);
    }

    // ==================== IDX-004：原子替换，不经过空窗 ====================

    @Test
    @DisplayName("IDX-004 重建成功 → 原子替换，重建期间查询仍由旧索引服务（无空窗）")
    void idx004AtomicReplaceWithoutDrought() {
        RecordingVectorStore first = new RecordingVectorStore();
        RecordingVectorStore second = new RecordingVectorStore();

        AtomicReference<SimpleVectorStoreIndexManager> ref = new AtomicReference<>();
        List<Boolean> readyWhileRebuilding = new CopyOnWriteArrayList<>();
        StubEmbeddingModel stub = new StubEmbeddingModel(i -> DIM, Set.of());
        stub.onCall = () -> {
            SimpleVectorStoreIndexManager cur = ref.get();
            if (cur != null) {
                readyWhileRebuilding.add(cur.isReady());
            }
        };

        AtomicInteger created = new AtomicInteger();
        SimpleVectorStoreIndexManager m = new SimpleVectorStoreIndexManager(
                source, stub,
                () -> created.getAndIncrement() == 0 ? first : second,
                16, Duration.ofSeconds(5));
        ref.set(m);

        m.build();
        assertThat(m.publishedStore()).isSameAs(first);

        readyWhileRebuilding.clear();
        m.build();

        assertThat(m.publishedStore()).as("必须原子替换为新索引").isSameAs(second);
        assertThat(m.state()).isEqualTo(SimpleVectorStoreIndexManager.State.READY);
        assertThat(m.batchCount()).isEqualTo(3);
        assertThat(readyWhileRebuilding)
                .as("重建全过程查询必须持续可用，不得出现空窗")
                .isNotEmpty()
                .containsOnly(true);
    }

    @Test
    @DisplayName("IDX-004b 重建失败 → 不破坏已发布的旧索引")
    void idx004bFailedRebuildKeepsOldIndex() {
        RecordingVectorStore first = new RecordingVectorStore();
        AtomicInteger created = new AtomicInteger();

        // 首轮必须成功，才能在"已有可用旧索引"的前提下考察重建失败。
        StubEmbeddingModel stub = new StubEmbeddingModel(i -> DIM, Set.of());
        SimpleVectorStoreIndexManager m = new SimpleVectorStoreIndexManager(
                source, stub,
                () -> created.getAndIncrement() == 0 ? first : new RecordingVectorStore(),
                16, Duration.ofSeconds(5));

        m.build();
        assertThat(m.publishedStore()).isSameAs(first);

        // 第二轮注入故障（首批即失败）。
        stub.failOnCalls = Set.of(1);
        stub.reset();
        m.build();

        assertThat(m.publishedStore()).as("重建失败不得丢弃旧索引").isSameAs(first);
        assertThat(m.state()).isEqualTo(SimpleVectorStoreIndexManager.State.DEGRADED);
        assertThat(m.lastFailure()).isNotNull();
    }

    // ==================== IDX-005：建索引不计入 RUN-006 ====================

    @Test
    @DisplayName("IDX-005 索引构建不产生 RUN-006 查询样本（结构上不依赖 RagMetrics）")
    void idx005IndexBuildIsNotAQuery() throws Exception {
        // 结构证明：管理器及其构造依赖中不存在 RagMetrics。
        // 若将来有人把 RagMetrics 注入本类来"顺手记点耗时"，本测试会立刻失败。
        for (Field f : SimpleVectorStoreIndexManager.class.getDeclaredFields()) {
            assertThat(f.getType().getName())
                    .as("索引管理器不得依赖 RagMetrics（建索引不是查询，不进 RUN-006）：字段 %s", f.getName())
                    .doesNotContain("RagMetrics");
        }
        for (Class<?> p : SimpleVectorStoreIndexManager.class.getDeclaredConstructors()[0].getParameterTypes()) {
            assertThat(p.getName())
                    .as("索引管理器构造参数不得为 RagMetrics：%s", p.getName())
                    .doesNotContain("RagMetrics");
        }

        // 行为证明：完整构建一轮不触碰任何指标门面。
        RecordingVectorStore store = new RecordingVectorStore();
        SimpleVectorStoreIndexManager m = newManager(new StubEmbeddingModel(i -> DIM, Set.of()), store, 16);
        m.build();
        assertThat(m.state()).isEqualTo(SimpleVectorStoreIndexManager.State.READY);
        assertThat(store.batchSizes()).hasSize(3);
    }

    // ==================== helpers ====================

    private SimpleVectorStoreIndexManager newManager(
            EmbeddingModel model, VectorStore store, int batchSize) {
        return new SimpleVectorStoreIndexManager(source, model, () -> store, batchSize, Duration.ofSeconds(5));
    }

    /** 固定规模的文档源，避免测试与 48 这个数字以外的目录内容耦合。 */
    static final class StubDocumentSource implements RagDocumentSource {

        private final int count;

        StubDocumentSource(int count) {
            this.count = count;
        }

        @Override
        public String knowledgeVersion() {
            return "product-catalog-v1";
        }

        @Override
        public String sourceType() {
            return "DEMO_PRODUCT_CATALOG";
        }

        @Override
        public List<RagDocument> loadAll() {
            List<RagDocument> docs = new ArrayList<>();
            for (int i = 1; i <= count; i++) {
                docs.add(RagDocument.builder()
                        .id("product:STUB-" + i)
                        .content("产品名称：桩产品" + i)
                        .metadata(java.util.Map.of("product_code", "STUB-" + i))
                        .score(0.0)
                        .build());
            }
            return docs;
        }
    }

    /** 可注入维度与故障的假 EmbeddingModel。第 n 次调用（1-based）的行为由构造参数决定。 */
    static final class StubEmbeddingModel implements EmbeddingModel {

        private final IntFunction<Integer> dimForCall;
        volatile Set<Integer> failOnCalls;
        private final AtomicInteger calls = new AtomicInteger();
        /** 每次 embed(List) 被调用时的回调，用于观测调用瞬间的外部状态。 */
        volatile Runnable onCall;

        StubEmbeddingModel(IntFunction<Integer> dimForCall, Set<Integer> failOnCalls) {
            this.dimForCall = dimForCall;
            this.failOnCalls = failOnCalls;
        }

        void reset() {
            calls.set(0);
        }

        @Override
        public EmbeddingResponse call(EmbeddingRequest request) {
            throw new UnsupportedOperationException("本测试只用 embed(List<String>)");
        }

        @Override
        public float[] embed(Document document) {
            int dim = dimForCall.apply(calls.get());
            return new float[dim];
        }

        @Override
        public List<float[]> embed(List<String> texts) {
            int n = calls.incrementAndGet();
            if (onCall != null) {
                onCall.run();
            }
            if (failOnCalls.contains(n)) {
                throw new IllegalStateException("stub embedding failure on call " + n);
            }
            int dim = dimForCall.apply(n);
            List<float[]> out = new ArrayList<>();
            for (int i = 0; i < texts.size(); i++) {
                out.add(new float[dim]);
            }
            return out;
        }
    }

    /** 记录每批大小的假 VectorStore；不实现检索（本用例不涉及）。 */
    static final class RecordingVectorStore implements VectorStore {

        private final List<Integer> batchSizes = new ArrayList<>();
        private final List<String> deleted = new ArrayList<>();

        List<Integer> batchSizes() {
            return batchSizes;
        }

        @Override
        public void add(List<Document> documents) {
            batchSizes.add(documents.size());
        }

        @Override
        public void delete(List<String> ids) {
            deleted.addAll(ids);
        }

        @Override
        public void delete(Filter.Expression filterExpression) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Document> similaritySearch(SearchRequest request) {
            return List.of();
        }

        @Override
        public String getName() {
            return "recording-vector-store";
        }
    }
}
